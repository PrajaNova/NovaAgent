import Foundation

enum VoicePhase: String {
    case idle = "Idle"
    case listening = "Listening"
    case thinking = "Thinking"
    case speaking = "Speaking"
}

/// On-device voice controller for Apple (macOS + iOS): Silero VAD -> Moonshine v2 base (English) ->
/// the shared `ChatController` turn loop -> Supertonic 3 TTS (English), with Talk mode, hold-to-talk,
/// barge-in, mute, read-aloud, and voice preview. Wake word and bubble stay Android-only.
@MainActor
final class VoiceController {
    static let handsFreeTimeoutMs: Int64 = 6_000
    static let noSpeechTimeoutMs: Int64 = 7_000
    static let talkSilenceTimeoutMs: Int64 = 20_000
    static let thinkingTimeoutMs: Int64 = 120_000
    static let maxEmptyTalkTranscripts = 3
    static let maxSentences = 2
    static let singleMaxSeconds: Double = 30
    static let talkMaxSeconds: Double = 45
    static let moreOnScreen = "The rest is on your screen."
    static let allOnScreen = "It's on your screen."
    static let previewSample = "Here's how I'll sound. I'll pause between sentences, like this."
    static let ttsConfirmCooldownMs: Int64 = 1_000
    static let micDeniedMessage = "Microphone permission denied"
    static let tapCardMessage = "Tap the card"
    static let sayAgainMessage = "Say that again"
    static let levelFrameNs: UInt64 = 33_000_000

    private enum ListenMode { case tap, hold, talk }

    private unowned let engine: NovaEngine
    let models: VoiceModelManager

    let stateSubject = HostSubject<[String: Any]>([:])
    let levelsSubject = HostSubject<[String: Any]>(["in": 0.0, "out": 0.0])

    private var phase: VoicePhase = .idle { didSet { emitState() } }
    private var partial = "" { didSet { emitState() } }
    private var talkMode = false { didSet { emitState() } }
    private var message: String? = nil { didSet { emitState() } }
    private var readingAloud = false { didSet { emitState() } }
    private var muted = false { didSet { emitState() } }

    private var inputLevel: Double = 0
    private var outputLevel: Double = 0
    private var lastLevelEmitMs: Int64 = 0
    private var lastTtsStoppedAtMs: Int64 = .min
    private var ttsPlaying = false
    private var readingAloudSession: Int64 = -1

    private var sessionId: Int64 = 0
    private var activeListenMode: ListenMode?
    private var consecutiveEmpty = 0
    private var inForeground = true
    private var pendingHoldEnd = false

    private var listenTask: Task<Void, Never>?
    private var speakTask: Task<Void, Never>?
    private var thinkingTimeoutTask: Task<Void, Never>?
    private var bargeInMic: AppleMicCapture?
    private var activeMic: AppleMicCapture?
    private let audioSink = AppleAudioSink()
    private let audioQueue = DispatchQueue(label: "com.prajanova.agent.voice.audio")

    // Cached native engines, dropped when their model directory changes or is deleted.
    private var cachedVad: SileroVad?
    private var cachedVadDir: URL?
    private var cachedStt: MoonshineStt?
    private var cachedSttDir: URL?
    private var cachedTts: SupertonicTts?
    private var cachedTtsDir: URL?
    private var modelObservers: [HostCancel] = []

    init(engine: NovaEngine, models: VoiceModelManager) {
        self.engine = engine
        self.models = models
        audioSink.onLevel = { [weak self] lvl in
            Task { @MainActor in self?.setOutputLevel(Double(lvl)) }
        }
        observeModels()
        emitState()
    }

    private func observeModels() {
        modelObservers.append(models.stateSubject(for: .vad).observe { [weak self] st in
            guard let self else { return }
            if case .ready(let dir) = st, self.cachedVadDir == dir { return }
            self.releaseVad()
        })
        modelObservers.append(models.stateSubject(for: .asrMoonshineBaseEn).observe { [weak self] st in
            guard let self else { return }
            if case .ready(let dir) = st, self.cachedSttDir == dir { return }
            self.releaseStt()
        })
        modelObservers.append(models.stateSubject(for: .ttsSupertonicEn).observe { [weak self] st in
            guard let self else { return }
            if case .ready(let dir) = st, self.cachedTtsDir == dir { return }
            if self.phase == .speaking { self.stopSpeakingNow() }
            self.releaseTts()
        })
    }

    static var idleState: [String: Any] {
        [
            "phase": "Idle",
            "partial": "",
            "talkMode": false,
            "message": NSNull(),
            "readingAloud": false,
            "bubbleConversation": false,
            "muted": false,
        ]
    }

    private func emitState() {
        stateSubject.send([
            "phase": phase.rawValue,
            "partial": partial,
            "talkMode": talkMode,
            "message": message as Any? ?? NSNull(),
            "readingAloud": readingAloud,
            "bubbleConversation": false,
            "muted": muted,
        ])
    }

    private func setInputLevel(_ v: Double) {
        inputLevel = max(0, min(1, v))
        maybeEmitLevels(force: v == 0)
    }

    private func setOutputLevel(_ v: Double) {
        outputLevel = max(0, min(1, v))
        maybeEmitLevels(force: v == 0)
    }

    private func maybeEmitLevels(force: Bool = false) {
        let now = permissionClockMs()
        if !force && now - lastLevelEmitMs < 33 { return }
        lastLevelEmitMs = now
        levelsSubject.send(["in": inputLevel, "out": outputLevel])
    }

    // MARK: Public API (called by VoiceBridge)

    func tapMic() -> Bool {
        guard models.isPackReady else { return true }
        guard inForeground else { return false }
        switch phase {
        case .speaking:
            bargeIn()
        case .listening:
            if talkMode { endTalkMode() } else { stopListeningNow() }
        case .thinking, .idle:
            startWithPermission(talkMode ? .talk : .tap)
        }
        return false
    }

    func startTalkMode() -> Bool {
        guard models.isPackReady else { return true }
        guard inForeground else { return false }
        if talkMode {
            if phase == .speaking { bargeIn() }
            return false
        }
        stopAll(clearTalkMode: true)
        consecutiveEmpty = 0
        talkMode = true
        startWithPermission(.talk)
        return false
    }

    func endTalkMode() {
        stopAll(clearTalkMode: true)
    }

    func setMuted(_ newMuted: Bool) {
        if newMuted && !talkMode { return }
        guard muted != newMuted else { return }
        muted = newMuted
        if newMuted {
            if phase == .listening && activeListenMode == .talk {
                stopListeningNow()
            }
        } else if talkMode && phase == .idle && inForeground {
            startWithPermission(.talk)
        }
    }

    func holdStart() {
        guard models.isPackReady, inForeground else { return }
        if phase == .speaking { stopSpeakingNow() }
        if phase == .listening { return }
        pendingHoldEnd = false
        startWithPermission(.hold)
    }

    func holdEnd() {
        if phase == .listening && activeListenMode == .hold {
            pendingHoldEnd = true
        }
    }

    func bargeIn() {
        guard phase == .speaking else { return }
        let stopOnly = readingAloudSession == sessionId
        stopSpeakingNow()
        if stopOnly { return }
        if inForeground {
            startWithPermission(talkMode ? .talk : .tap)
        }
    }

    func stop() {
        stopAll(clearTalkMode: true)
    }

    func clearMessage() {
        message = nil
    }

    func readAloud(text: String) {
        let speakable = SpeechText.speakable(text)
        guard !speakable.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return }
        guard let ttsDir = models.readyDir(for: .ttsSupertonicEn) else {
            message = "Download the voice pack to hear replies."
            return
        }
        stopAll(clearTalkMode: false)
        let mySession = nextSession()
        readingAloudSession = mySession
        readingAloud = true
        speakStaticText(mySession: mySession, ttsDir: ttsDir, text: speakable, allowBargeIn: false, maxSentences: Int.max, maxSeconds: 300)
    }

    func previewVoice() {
        guard let ttsDir = models.readyDir(for: .ttsSupertonicEn) else { return }
        let settings = currentVoiceSettings()
        stopSpeakingNow()
        let mySession = nextSession()
        speakStaticText(mySession: mySession, ttsDir: ttsDir, text: Self.previewSample, allowBargeIn: false, maxSentences: 4, maxSeconds: 12, override: settings)
    }

    func onForeground() {
        inForeground = true
    }

    func onBackground() {
        inForeground = false
        stopAll(clearTalkMode: true)
    }

    func shutdown() {
        stopAll(clearTalkMode: true)
        audioSink.release()
        releaseVad()
        releaseStt()
        releaseTts()
        for obs in modelObservers { obs.cancel() }
        modelObservers.removeAll()
    }

    // MARK: Permission

    private func startWithPermission(_ mode: ListenMode) {
        switch MicPermission.state {
        case .granted:
            launchListen(mode: mode, timeoutMs: timeoutFor(mode))
        case .denied:
            talkMode = false
            muted = false
            phase = .idle
            message = Self.micDeniedMessage
        case .undetermined:
            Task { @MainActor [weak self] in
                let granted = await MicPermission.request()
                guard let self else { return }
                if granted {
                    if self.inForeground {
                        self.launchListen(mode: mode, timeoutMs: self.timeoutFor(mode))
                    }
                } else {
                    self.talkMode = false
                    self.muted = false
                    self.phase = .idle
                    self.message = Self.micDeniedMessage
                }
            }
        }
    }

    private func timeoutFor(_ mode: ListenMode) -> Int64? {
        switch mode {
        case .tap: return Self.noSpeechTimeoutMs
        case .hold: return nil
        case .talk: return Self.talkSilenceTimeoutMs
        }
    }

    // MARK: Listening (AVAudioEngine + Silero VAD + Moonshine)

    private func launchListen(mode: ListenMode, timeoutMs: Int64?, clearMessage: Bool = true) {
        if muted && mode == .talk {
            stopSpeakingNow()
            partial = ""
            setInputLevel(0)
            phase = .idle
            return
        }
        thinkingTimeoutTask?.cancel()
        thinkingTimeoutTask = nil
        stopSpeakingNow()

        let mySession = nextSession()
        activeListenMode = mode
        pendingHoldEnd = false
        partial = ""
        setInputLevel(0)
        if clearMessage { message = nil }
        phase = .listening

        guard let vadDir = models.readyDir(for: .vad),
              let sttDir = models.readyDir(for: .asrMoonshineBaseEn)
        else {
            talkMode = false
            phase = .idle
            message = "Download the voice pack in Settings"
            return
        }

        // Prewarm TTS in background while the user speaks.
        if let ttsDir = models.readyDir(for: .ttsSupertonicEn) {
            Task.detached { [weak self] in
                _ = try? await self?.ensureTts(dir: ttsDir)
            }
        }
        // Warm up the active chat LLM while user speaks so reply latency drops.
        engine.modelSlot.onForeground()

        let settings = currentVoiceSettings()
        let endSilenceMs = ListenSensitivity.from(settings.listenSensitivity).endSilenceMs
        let echoCancel = ttsPlaying || (lastTtsStoppedAtMs != .min && permissionClockMs() - lastTtsStoppedAtMs < Self.ttsConfirmCooldownMs)

        listenTask = Task { @MainActor [weak self] in
            guard let self else { return }
            await self.runListen(
                mySession: mySession,
                mode: mode,
                vadDir: vadDir,
                sttDir: sttDir,
                endSilenceMs: endSilenceMs,
                echoCancel: echoCancel,
                timeoutMs: timeoutMs
            )
        }
    }

    private func runListen(
        mySession: Int64,
        mode: ListenMode,
        vadDir: URL,
        sttDir: URL,
        endSilenceMs: Int,
        echoCancel: Bool,
        timeoutMs: Int64?
    ) async {
        let vad: SileroVad
        let stt: MoonshineStt
        do {
            vad = try await ensureVad(dir: vadDir)
            stt = try await ensureStt(dir: sttDir)
        } catch {
            if sessionId == mySession {
                talkMode = false
                phase = .idle
                message = error.localizedDescription
            }
            return
        }
        guard sessionId == mySession, inForeground else { return }

        let detector = SpeechDetector(vad: vad, endSilenceMs: endSilenceMs)
        let mic = AppleMicCapture()
        activeMic = mic
        defer {
            mic.stop()
            if activeMic === mic { activeMic = nil }
            setInputLevel(0)
        }

        let startCard = visibleVoiceCard()
        let listenStartMs = permissionClockMs()
        var speechStarted = false
        var audioStartMs: Int64 = listenStartMs
        var partialInFlight = false
        var nextPartialMs: Int64 = .min
        var partialEnding = false
        var lastPartialSamples = 0
        var lastPartialText = ""
        var finalAudio: [Float]?
        var endedByTimeout = false

        let stream = AsyncStream<[Float]> { cont in
            do {
                try mic.start(echoCancel: echoCancel) { frame in
                    cont.yield(frame)
                }
            } catch {
                cont.finish()
                Task { @MainActor [weak self] in
                    if let self, self.sessionId == mySession {
                        self.talkMode = false
                        self.phase = .idle
                        self.message = error.localizedDescription
                    }
                }
            }
        }

        let timeoutTask: Task<Void, Never>? = timeoutMs.map { limit in
            Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: UInt64(limit) * 1_000_000)
                guard let self, !Task.isCancelled, self.sessionId == mySession, !speechStarted else { return }
                endedByTimeout = true
                mic.stop()
            }
        }
        defer { timeoutTask?.cancel() }

        for await frame in stream {
            if Task.isCancelled || sessionId != mySession || !inForeground { return }
            if endedByTimeout { break }
            if mode == .hold && pendingHoldEnd {
                if speechStarted { finalAudio = detector.currentAudio() }
                break
            }

            let events = detector.feed(frame)
            var done = false
            for ev in events {
                switch ev {
                case .level(let rms):
                    setInputLevel(Double(rms))
                case .speechStart:
                    speechStarted = true
                    timeoutTask?.cancel()
                    audioStartMs = permissionClockMs() - detector.speechStartLeadMs
                    partialEnding = false
                case .speechEnding:
                    partialEnding = true
                case .speechResumed:
                    partialEnding = false
                case .speechEnd(let audio):
                    finalAudio = audio
                    done = true
                }
            }
            if done { break }

            // Rolling tail partial decode (throttled so CPU stays cool).
            if speechStarted && !partialEnding && !partialInFlight {
                let now = permissionClockMs()
                if nextPartialMs == .min || now >= nextPartialMs {
                    let full = detector.currentAudio()
                    if !full.isEmpty {
                        let windowSamples = 12 * SileroVad.sampleRate
                        let tail = full.count > windowSamples ? Array(full.suffix(windowSamples)) : full
                        let fullCount = full.count
                        partialInFlight = true
                        let sttRef = stt
                        let startedAt = now
                        Task { @MainActor [weak self] in
                            let text = await Task.detached { sttRef.transcribe(tail) }.value
                            guard let self else { return }
                            partialInFlight = false
                            let finishedAt = permissionClockMs()
                            nextPartialMs = finishedAt + max(700, ((finishedAt - startedAt) * 3) / 2)
                            guard self.sessionId == mySession, self.phase == .listening else { return }
                            if fullCount <= windowSamples {
                                lastPartialSamples = fullCount
                                lastPartialText = text
                            }
                            if !text.isEmpty { self.partial = text }
                        }
                    }
                }
            }
        }

        guard sessionId == mySession, inForeground else { return }
        mic.stop()
        setInputLevel(0)

        guard let audio = finalAudio, !audio.isEmpty else {
            if endedByTimeout {
                talkMode = false
                partial = ""
                phase = .idle
                return
            }
            talkMode = false
            partial = ""
            phase = .idle
            return
        }

        // Reuse last partial if it already covered the exact same buffer.
        let transcript: String
        if lastPartialSamples == audio.count && !lastPartialText.isEmpty {
            transcript = lastPartialText
        } else {
            let maxSamples = 28 * SileroVad.sampleRate
            let capped = audio.count > maxSamples ? Array(audio.suffix(maxSamples)) : audio
            let sttRef = stt
            transcript = await Task.detached { sttRef.transcribe(capped) }.value
        }

        guard sessionId == mySession, inForeground else { return }
        partial = ""
        handleTranscript(
            mySession: mySession,
            rawText: transcript,
            startCard: startCard,
            audioStartMs: speechStarted ? audioStartMs : listenStartMs,
            aecActive: mic.aecActive
        )
    }

    // MARK: Transcript handling & confirm cards

    private struct VisibleCard {
        let turnId: Int64
        let cardId: String
        let shownAtMs: Int64
        let voiceConfirmable: Bool
    }

    private func visibleVoiceCard() -> VisibleCard? {
        guard let turnId = engine.chat.actionableTurnId,
              let turn = engine.chat.turns.first(where: { $0.id == turnId }),
              let card = turn.toolCard
        else { return nil }
        return VisibleCard(turnId: turnId, cardId: card.cardId, shownAtMs: card.shownAtMs, voiceConfirmable: false)
    }

    private func handleTranscript(
        mySession: Int64,
        rawText: String,
        startCard: VisibleCard?,
        audioStartMs: Int64,
        aecActive: Bool
    ) {
        guard sessionId == mySession, inForeground else { return }
        let isTalk = talkMode
        let text = rawText.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.isEmpty {
            message = "Didn't catch that"
            if isTalk {
                consecutiveEmpty += 1
                if consecutiveEmpty >= Self.maxEmptyTalkTranscripts {
                    endTalkMode()
                    return
                }
            }
            finishNonSpeakingTurn(isTalk: isTalk)
            return
        }
        consecutiveEmpty = 0

        if isTalk && TalkEndPhrases.isEndPhrase(text) {
            endTalkMode()
            return
        }

        let endCard = visibleVoiceCard()
        if startCard != nil || endCard != nil {
            let same = startCard?.cardId == endCard?.cardId && startCard != nil
            guard same, let card = endCard else {
                message = endCard != nil ? Self.tapCardMessage : Self.sayAgainMessage
                finishNonSpeakingTurn(isTalk: isTalk)
                return
            }
            guard let decision = SpokenConfirm.parse(text) else {
                message = Self.sayAgainMessage
                finishNonSpeakingTurn(isTalk: isTalk)
                return
            }
            let cooldown = !aecActive && lastTtsStoppedAtMs != .min && (audioStartMs - lastTtsStoppedAtMs) < Self.ttsConfirmCooldownMs
            if cooldown || audioStartMs - card.shownAtMs < ChatController.armMs {
                message = Self.tapCardMessage
                finishNonSpeakingTurn(isTalk: isTalk)
                return
            }
            switch decision {
            case .yes:
                if !card.voiceConfirmable {
                    if let ttsDir = models.readyDir(for: .ttsSupertonicEn) {
                        speakStaticText(mySession: nextSession(), ttsDir: ttsDir, text: "This one needs a tap.", allowBargeIn: false, maxSentences: 1, maxSeconds: 5)
                    } else {
                        message = Self.tapCardMessage
                        finishNonSpeakingTurn(isTalk: isTalk)
                    }
                    return
                }
                _ = engine.chat.confirm(turnId: card.turnId, cardId: card.cardId, choice: "once")
                finishNonSpeakingTurn(isTalk: isTalk)
            case .no:
                engine.chat.cancelCard(turnId: card.turnId)
                finishNonSpeakingTurn(isTalk: isTalk)
            }
            return
        }

        enterThinking()
        guard let turnId = engine.chat.submit(text, fromVoice: true) else {
            message = Self.sayAgainMessage
            finishNonSpeakingTurn(isTalk: isTalk)
            return
        }
        let settings = currentVoiceSettings()
        if isTalk || settings.voiceReply {
            watchAndSpeakTurn(turnId: turnId, mySession: mySession, allowHandsFree: settings.handsFree)
        } else {
            thinkingTimeoutTask?.cancel()
            thinkingTimeoutTask = nil
            phase = .idle
        }
    }

    private func enterThinking() {
        phase = .thinking
        thinkingTimeoutTask?.cancel()
        thinkingTimeoutTask = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(Self.thinkingTimeoutMs) * 1_000_000)
            guard let self, !Task.isCancelled, self.phase == .thinking, self.inForeground else { return }
            if self.talkMode {
                self.launchListen(mode: .talk, timeoutMs: Self.talkSilenceTimeoutMs)
            } else {
                self.stopAll(clearTalkMode: true)
            }
        }
    }

    private func finishNonSpeakingTurn(isTalk: Bool) {
        thinkingTimeoutTask?.cancel()
        thinkingTimeoutTask = nil
        if isTalk && talkMode && inForeground {
            launchListen(mode: .talk, timeoutMs: Self.talkSilenceTimeoutMs, clearMessage: false)
        } else {
            phase = .idle
        }
    }

    // MARK: Speaking (Supertonic 3 + AVAudioEngine)

    private func watchAndSpeakTurn(turnId: Int64, mySession: Int64, allowHandsFree: Bool) {
        speakTask?.cancel()
        speakTask = Task { @MainActor [weak self] in
            guard let self else { return }
            var waitText = ""
            var gotText = false
            var observer: HostCancel?
            let stream = AsyncStream<(text: String, done: Bool)> { cont in
                observer = self.engine.chat.changes.observe { [weak self] _ in
                    guard let self, let turn = self.engine.chat.turns.first(where: { $0.id == turnId }) else {
                        cont.finish()
                        return
                    }
                    cont.yield((turn.text, !turn.running))
                    if !turn.running { cont.finish() }
                }
            }
            defer { observer?.cancel() }

            var speakStarted = false
            var speakEpoch = -1
            var pushed = 0
            let maxSent = Self.maxSentences
            let maxSec = self.talkMode ? Self.talkMaxSeconds : Self.singleMaxSeconds
            var secondsPlayed: Double = 0
            var ttsEngine: SupertonicTts?
            let settings = self.currentVoiceSettings()
            let gapMs = VoicePacing.from(settings.pacing).gapMs

            for await snap in stream {
                if Task.isCancelled || self.sessionId != mySession { break }
                waitText = snap.text
                if !gotText && !waitText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    gotText = true
                    self.thinkingTimeoutTask?.cancel()
                    self.thinkingTimeoutTask = nil
                    self.phase = .speaking
                    guard let ttsDir = self.models.readyDir(for: .ttsSupertonicEn) else {
                        self.message = "Download the voice pack to hear replies."
                        break
                    }
                    do {
                        ttsEngine = try await self.ensureTts(dir: ttsDir)
                    } catch {
                        self.message = error.localizedDescription
                        break
                    }
                    speakEpoch = self.audioSink.begin()
                    speakStarted = true
                    self.ttsPlaying = true
                    self.startBargeInMonitor(mySession: mySession)
                }

                guard speakStarted, let tts = ttsEngine else { continue }
                let opening = SpeechText.opening(waitText, final: snap.done, maxSentences: maxSent)
                var toSpeak: [String] = []
                while pushed < opening.sentences.count {
                    toSpeak.append(opening.sentences[pushed])
                    pushed += 1
                }
                if opening.cut && snap.done && secondsPlayed < maxSec {
                    toSpeak.append(pushed == 0 ? Self.allOnScreen : Self.moreOnScreen)
                }
                for sentence in toSpeak {
                    if Task.isCancelled || self.sessionId != mySession || secondsPlayed >= maxSec { break }
                    if gapMs > 0 && secondsPlayed > 0 {
                        let gapSamples = [Float](repeating: 0, count: (gapMs * tts.sampleRate) / 1000)
                        self.audioSink.write(epoch: speakEpoch, samples: gapSamples, sampleRate: tts.sampleRate, silent: true)
                    }
                    let synthText = sentence
                    let rate = tts.sampleRate
                    let sink = self.audioSink
                    let sid = settings.speakerId
                    let spd = Float(settings.speed)
                    let epochCopy = speakEpoch
                    let remaining = max(0, maxSec - secondsPlayed)
                    let added = await Task.detached { () -> Double in
                        var produced: Double = 0
                        tts.synthesize(text: synthText, speakerId: sid, speed: spd) { chunk in
                            let room = Int((remaining - produced) * Double(rate))
                            if room <= 0 { return false }
                            let slice = chunk.count > room ? Array(chunk.prefix(room)) : chunk
                            produced += Double(slice.count) / Double(rate)
                            sink.write(epoch: epochCopy, samples: slice, sampleRate: rate)
                            return slice.count == chunk.count
                        }
                        return produced
                    }.value
                    secondsPlayed += added
                }
                if snap.done || (opening.cut && !toSpeak.isEmpty) { break }
            }

            if speakStarted {
                await self.audioSink.waitUntilDrained(epoch: speakEpoch)
                self.stopBargeInMonitor()
                if self.ttsPlaying {
                    self.ttsPlaying = false
                    self.lastTtsStoppedAtMs = permissionClockMs()
                }
                self.setOutputLevel(0)
            }
            guard self.sessionId == mySession else { return }
            self.finishSpeaking(gotText: gotText, allowHandsFree: allowHandsFree)
        }
    }

    private func speakStaticText(
        mySession: Int64,
        ttsDir: URL,
        text: String,
        allowBargeIn: Bool,
        maxSentences: Int,
        maxSeconds: Double,
        override: VoiceRuntimeSettings? = nil
    ) {
        let settings = override ?? currentVoiceSettings()
        let gapMs = VoicePacing.from(settings.pacing).gapMs
        let sentences = Array(SpeechText.sentences(text).prefix(maxSentences))
        guard !sentences.isEmpty else {
            if readingAloudSession == mySession {
                readingAloudSession = -1
                readingAloud = false
            }
            phase = .idle
            return
        }
        phase = .speaking
        speakTask = Task { @MainActor [weak self] in
            guard let self else { return }
            let tts: SupertonicTts
            do {
                tts = try await self.ensureTts(dir: ttsDir)
            } catch {
                if self.sessionId == mySession {
                    if self.readingAloudSession == mySession {
                        self.readingAloudSession = -1
                        self.readingAloud = false
                    }
                    self.phase = .idle
                    self.message = error.localizedDescription
                }
                return
            }
            guard self.sessionId == mySession else { return }
            let speakEpoch = self.audioSink.begin()
            self.ttsPlaying = true
            if allowBargeIn { self.startBargeInMonitor(mySession: mySession) }

            var secondsPlayed: Double = 0
            for (idx, sentence) in sentences.enumerated() {
                if Task.isCancelled || self.sessionId != mySession || secondsPlayed >= maxSeconds { break }
                if idx > 0 && gapMs > 0 {
                    let gapSamples = [Float](repeating: 0, count: (gapMs * tts.sampleRate) / 1000)
                    self.audioSink.write(epoch: speakEpoch, samples: gapSamples, sampleRate: tts.sampleRate, silent: true)
                }
                let rate = tts.sampleRate
                let sink = self.audioSink
                let epochCopy = speakEpoch
                let remaining = max(0, maxSeconds - secondsPlayed)
                let added = await Task.detached { () -> Double in
                    var produced: Double = 0
                    tts.synthesize(text: sentence, speakerId: settings.speakerId, speed: Float(settings.speed)) { chunk in
                        let room = Int((remaining - produced) * Double(rate))
                        if room <= 0 { return false }
                        let slice = chunk.count > room ? Array(chunk.prefix(room)) : chunk
                        produced += Double(slice.count) / Double(rate)
                        sink.write(epoch: epochCopy, samples: slice, sampleRate: rate)
                        return slice.count == chunk.count
                    }
                    return produced
                }.value
                secondsPlayed += added
            }
            await self.audioSink.waitUntilDrained(epoch: speakEpoch)
            self.stopBargeInMonitor()
            if self.ttsPlaying {
                self.ttsPlaying = false
                self.lastTtsStoppedAtMs = permissionClockMs()
            }
            self.setOutputLevel(0)
            guard self.sessionId == mySession else { return }
            if self.readingAloudSession == mySession {
                self.readingAloudSession = -1
                self.readingAloud = false
            }
            self.phase = .idle
        }
    }

    private func finishSpeaking(gotText: Bool, allowHandsFree: Bool) {
        thinkingTimeoutTask?.cancel()
        thinkingTimeoutTask = nil
        if talkMode && inForeground {
            launchListen(mode: .talk, timeoutMs: Self.talkSilenceTimeoutMs)
        } else if gotText && allowHandsFree && inForeground && currentVoiceSettings().handsFree {
            launchListen(mode: .tap, timeoutMs: Self.handsFreeTimeoutMs)
        } else {
            phase = .idle
        }
    }

    // MARK: Barge-in monitor

    private func startBargeInMonitor(mySession: Int64) {
        stopBargeInMonitor()
        guard inForeground, MicPermission.isGranted, let vadDir = models.readyDir(for: .vad) else { return }
        Task { @MainActor [weak self] in
            guard let self else { return }
            guard let vad = try? await self.ensureVad(dir: vadDir) else { return }
            guard self.sessionId == mySession, self.phase == .speaking else { return }
            let mic = AppleMicCapture()
            self.bargeInMic = mic
            let gate = BargeInGate()
            let startedAt = permissionClockMs()
            do {
                try mic.start(echoCancel: true) { [weak self] frame in
                    guard let self else { return }
                    let elapsed = permissionClockMs() - startedAt
                    let speech = vad.accept(frame)
                    let micRms = frameRms(frame)
                    let outPeak = self.audioSink.outputPeak
                    if gate.onFrame(elapsedMs: elapsed, vadSpeech: speech, micRms: micRms, outputLevel: outPeak) {
                        Task { @MainActor in
                            if self.sessionId == mySession && self.phase == .speaking {
                                self.bargeIn()
                            }
                        }
                    }
                }
            } catch {
                mic.stop()
                if self.bargeInMic === mic { self.bargeInMic = nil }
            }
        }
    }

    private func stopBargeInMonitor() {
        bargeInMic?.stop()
        bargeInMic = nil
    }

    // MARK: Stop / teardown

    private func nextSession() -> Int64 {
        sessionId += 1
        return sessionId
    }

    private func stopListeningNow() {
        sessionId += 1
        activeListenMode = nil
        pendingHoldEnd = false
        listenTask?.cancel()
        listenTask = nil
        activeMic?.stop()
        activeMic = nil
        partial = ""
        setInputLevel(0)
        if phase == .listening { phase = .idle }
    }

    private func stopSpeakingNow() {
        sessionId += 1
        readingAloudSession = -1
        readingAloud = false
        stopBargeInMonitor()
        speakTask?.cancel()
        speakTask = nil
        audioSink.stop()
        if ttsPlaying {
            ttsPlaying = false
            lastTtsStoppedAtMs = permissionClockMs()
        }
        setOutputLevel(0)
        if phase == .speaking { phase = .idle }
    }

    private func stopAll(clearTalkMode: Bool) {
        sessionId += 1
        readingAloudSession = -1
        readingAloud = false
        consecutiveEmpty = 0
        thinkingTimeoutTask?.cancel()
        thinkingTimeoutTask = nil
        if clearTalkMode {
            talkMode = false
            muted = false
        }
        activeListenMode = nil
        pendingHoldEnd = false
        listenTask?.cancel()
        listenTask = nil
        activeMic?.stop()
        activeMic = nil
        stopBargeInMonitor()
        speakTask?.cancel()
        speakTask = nil
        audioSink.stop()
        if ttsPlaying {
            ttsPlaying = false
            lastTtsStoppedAtMs = permissionClockMs()
        }
        partial = ""
        setInputLevel(0)
        setOutputLevel(0)
        phase = .idle
    }

    // MARK: Settings & lazy engine loading

    private struct VoiceRuntimeSettings {
        let voiceReply: Bool
        let handsFree: Bool
        let speakerId: Int
        let speed: Double
        let pacing: String
        let listenSensitivity: String
    }

    private func currentVoiceSettings() -> VoiceRuntimeSettings {
        let s = engine.settings.snapshot()
        return VoiceRuntimeSettings(
            voiceReply: s["voiceReply"] as? Bool ?? false,
            handsFree: s["voiceHandsFree"] as? Bool ?? false,
            speakerId: Int(s["voiceSpeakerId"] as? Int64 ?? 0),
            speed: s["voiceSpeed"] as? Double ?? 1.0,
            pacing: s["voicePacing"] as? String ?? "NATURAL",
            listenSensitivity: s["voiceListenSensitivity"] as? String ?? "NORMAL"
        )
    }

    private func ensureVad(dir: URL) async throws -> SileroVad {
        if let cached = cachedVad, cachedVadDir == dir { return cached }
        releaseVad()
        let created = try await Task.detached { try SileroVad(modelDir: dir) }.value
        cachedVad = created
        cachedVadDir = dir
        return created
    }

    private func ensureStt(dir: URL) async throws -> MoonshineStt {
        if let cached = cachedStt, cachedSttDir == dir { return cached }
        releaseStt()
        let created = try await Task.detached { try MoonshineStt(modelDir: dir) }.value
        cachedStt = created
        cachedSttDir = dir
        return created
    }

    private func ensureTts(dir: URL) async throws -> SupertonicTts {
        if let cached = cachedTts, cachedTtsDir == dir { return cached }
        releaseTts()
        let created = try await Task.detached { try SupertonicTts(modelDir: dir) }.value
        cachedTts = created
        cachedTtsDir = dir
        return created
    }

    private func releaseVad() {
        cachedVad?.close()
        cachedVad = nil
        cachedVadDir = nil
    }

    private func releaseStt() {
        cachedStt?.release()
        cachedStt = nil
        cachedSttDir = nil
    }

    private func releaseTts() {
        cachedTts?.release()
        cachedTts = nil
        cachedTtsDir = nil
    }
}
