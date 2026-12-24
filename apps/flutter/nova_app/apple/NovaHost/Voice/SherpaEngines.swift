import Foundation
import SherpaOnnxC

// MARK: - Tuning & text helpers (ports of Android VoiceTuning.kt, SpokenPhrases.kt, BargeInGate.kt, SpeechText.kt)

enum VoicePacing: String {
    case tight = "TIGHT"
    case natural = "NATURAL"
    case relaxed = "RELAXED"

    var gapMs: Int {
        switch self {
        case .tight: return 0
        case .natural: return 250
        case .relaxed: return 450
        }
    }

    static func from(_ name: String?) -> VoicePacing {
        name.flatMap(VoicePacing.init(rawValue:)) ?? .natural
    }
}

enum ListenSensitivity: String {
    case quick = "QUICK"
    case normal = "NORMAL"
    case patient = "PATIENT"

    var endSilenceMs: Int {
        switch self {
        case .quick: return 700
        case .normal: return 1200
        case .patient: return 1600
        }
    }

    static func from(_ name: String?) -> ListenSensitivity {
        name.flatMap(ListenSensitivity.init(rawValue:)) ?? .normal
    }
}

enum SupertonicVoices {
    static let count = 10
    static func clamp(_ id: Int, count: Int = count) -> Int {
        max(0, min(id, max(0, count - 1)))
    }
}

enum SpokenDecision { case yes, no }

enum SpokenConfirm {
    private static let yesPhrases: Set<String> = ["yes", "yeah", "yes do it", "do it", "confirm"]
    private static let noPhrases: Set<String> = ["no", "nope", "cancel", "stop", "deny"]

    static func parse(_ transcript: String) -> SpokenDecision? {
        let norm = normalizeSpokenPhrase(transcript)
        if yesPhrases.contains(norm) { return .yes }
        if noPhrases.contains(norm) { return .no }
        return nil
    }
}

enum TalkEndPhrases {
    private static let phrases: Set<String> = ["stop", "bye", "goodbye", "that's all"]
    static func isEndPhrase(_ transcript: String) -> Bool {
        phrases.contains(normalizeSpokenPhrase(transcript))
    }
}

private func normalizeSpokenPhrase(_ text: String) -> String {
    let trimmed = text.trimmingCharacters(in: CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn: ".,!?\"'`")))
    return trimmed
        .replacingOccurrences(of: ",", with: " ")
        .split(whereSeparator: { $0.isWhitespace })
        .joined(separator: " ")
        .lowercased()
}

/// Level-based barge-in gate matching Android `BargeInGate.kt`: ignores echo during the grace period and
/// requires speech clearly louder than the assistant's recent output peak for consecutive frames.
final class BargeInGate {
    static let graceMs: Int64 = 1500
    static let minRms: Float = 0.04
    static let ratio: Float = 1.5
    static let framesNeeded = 5
    static let holdFrames = 32

    private var run = 0
    private var recentOutput = [Float](repeating: 0, count: holdFrames)
    private var next = 0
    private var graceMic: Float = 0
    private var graceOutput: Float = 0

    func onFrame(elapsedMs: Int64, vadSpeech: Bool, micRms: Float, outputLevel: Float) -> Bool {
        recentOutput[next] = outputLevel
        next = (next + 1) % Self.holdFrames
        if elapsedMs < Self.graceMs {
            graceMic = max(graceMic, micRms)
            graceOutput = max(graceOutput, outputLevel)
            run = 0
            return false
        }
        let recentPeak = recentOutput.max() ?? 0
        let echoGain: Float = graceOutput > 0 ? max(1, graceMic / graceOutput) : 1
        let loudEnough = micRms >= Self.minRms && micRms >= Self.ratio * echoGain * recentPeak
        run = (vadSpeech && loudEnough) ? run + 1 : 0
        return run >= Self.framesNeeded
    }
}

/// Turns markdown replies into short speakable sentences (port of Android `SpeechText.kt`).
enum SpeechText {
    private static let listItemRegex = try! NSRegularExpression(pattern: #"^\s*(?:[-*+]|\d+[.)])\s+"#)
    private static let linkRegex = try! NSRegularExpression(pattern: #"!?\[([^\]]*)]\((?:[^()]|\([^()]*\))*\)"#)
    private static let headingRegex = try! NSRegularExpression(pattern: #"^\s{0,3}#{1,6}\s+"#)
    private static let quoteRegex = try! NSRegularExpression(pattern: #"^\s*(?:>\s?)+"#)
    private static let urlRegex = try! NSRegularExpression(pattern: #"https?://\S*[^\s.,;:!?)\]>"'”’]"#)
    private static let italicRegex = try! NSRegularExpression(pattern: #"(?<![\w*])\*(?=\S)|(?<=\S)\*(?![\w*])"#)
    private static let spaceBeforePunctRegex = try! NSRegularExpression(pattern: #"\s+([.,!?;:])"#)
    private static let initialsRegex = try! NSRegularExpression(pattern: #"^(?:\p{L}\.)*\p{L}$"#)
    private static let terminators = Set<Character>(".!?…。")
    private static let closers = Set<Character>("\"')]”’")
    private static let abbreviations: Set<String> = [
        "dr", "mr", "mrs", "ms", "st", "vs", "approx", "no", "etc", "e.g", "i.e", "u.s", "prof", "jr", "sr",
    ]

    struct Opening {
        let sentences: [String]
        let cut: Bool
    }

    static func speakable(_ markdown: String) -> String {
        sentences(markdown).joined(separator: "\n")
    }

    static func sentences(_ markdown: String) -> [String] {
        parse(markdown).sentences
    }

    static func opening(_ buffer: String, final: Bool, maxSentences: Int) -> Opening {
        var logical: [String] = []
        var stoppedAtStructure = false
        for raw in buffer.split(separator: "\n", omittingEmptySubsequences: false).map(String.init) {
            let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.isEmpty { continue }
            if trimmed.hasPrefix("```") || trimmed.hasPrefix("~~~") || trimmed.hasPrefix("|")
                || matches(listItemRegex, raw) || matches(headingRegex, raw) {
                stoppedAtStructure = true
                break
            }
            logical.append(raw)
        }
        var all: [String] = []
        for line in logical { splitLine(clean(line), into: &all) }
        let ready: [String]
        if final || stoppedAtStructure || all.isEmpty {
            ready = all
        } else {
            let last = all[all.count - 1]
            let endChar = last.reversed().first(where: { !closers.contains($0) })
            let ended = buffer.hasSuffix("\n") || endChar == "!" || endChar == "?" || endChar == "。"
            ready = ended ? all : Array(all.dropLast())
        }
        let capped = maxSentences <= 0 ? [] : Array(ready.prefix(maxSentences))
        return Opening(sentences: capped, cut: stoppedAtStructure || all.count > maxSentences)
    }

    static func completed(_ buffer: String, final: Bool) -> [String] {
        let parsed = parse(buffer)
        let all = parsed.sentences
        if final || all.isEmpty || parsed.inFence { return all }
        let last = all[all.count - 1]
        let endChar = last.reversed().first(where: { !closers.contains($0) })
        let ended = buffer.hasSuffix("\n") || endChar == "!" || endChar == "?" || endChar == "。"
        return ended ? all : Array(all.dropLast())
    }

    static func splitFirst(_ sentence: String, maxChars: Int = 60) -> [String] {
        let trimmed = sentence.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.count <= maxChars || maxChars < 20 { return [trimmed] }
        let chars = Array(trimmed)
        let minHead = max(12, maxChars / 4)
        let minTail = 10
        let upper = min(maxChars, chars.count - minTail)
        if upper <= minHead { return [trimmed] }

        var punctBreak = -1
        for i in stride(from: upper, through: minHead, by: -1) {
            let c = chars[i]
            if c == "," || c == ";" || c == ":" || c == "—" || c == "–" {
                let after = i + 1
                if after >= chars.count || chars[after].isWhitespace {
                    punctBreak = after
                    break
                }
            }
        }
        let cut: Int
        if punctBreak > 0 {
            cut = punctBreak
        } else {
            var spaceBreak = -1
            let spaceMin = max(minHead, maxChars / 2)
            for i in stride(from: upper, through: spaceMin, by: -1) {
                if chars[i].isWhitespace {
                    spaceBreak = i
                    break
                }
            }
            cut = spaceBreak
        }
        if cut <= 0 { return [trimmed] }
        let first = String(chars[..<cut]).trimmingCharacters(in: .whitespacesAndNewlines)
        let second = String(chars[cut...]).trimmingCharacters(in: .whitespacesAndNewlines)
        if first.isEmpty || second.isEmpty { return [trimmed] }
        return [first, second]
    }

    private struct Parsed {
        let sentences: [String]
        let inFence: Bool
    }

    private static func parse(_ markdown: String) -> Parsed {
        var logical: [String] = []
        var inFence = false
        var listItems = 0
        var itemKept = false
        var inItem = false
        for raw in markdown.split(separator: "\n", omittingEmptySubsequences: false).map(String.init) {
            let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.hasPrefix("```") || trimmed.hasPrefix("~~~") {
                inFence.toggle()
                inItem = false
                continue
            }
            if inFence { continue }
            if trimmed.hasPrefix("|") { inItem = false; continue }
            if trimmed.isEmpty { inItem = false; continue }
            if matches(listItemRegex, raw) {
                inItem = true
                listItems += 1
                itemKept = listItems == 1
                if itemKept { logical.append(replace(listItemRegex, raw, with: "")) }
                continue
            }
            if inItem, let first = raw.first, first.isWhitespace {
                if itemKept, !logical.isEmpty { logical[logical.count - 1] += " " + trimmed }
                continue
            }
            inItem = false
            listItems = 0
            logical.append(raw)
        }
        var out: [String] = []
        for line in logical { splitLine(clean(line), into: &out) }
        return Parsed(sentences: out, inFence: inFence)
    }

    private static func clean(_ raw: String) -> String {
        var s = replace(quoteRegex, raw, with: "")
        s = replace(headingRegex, s, with: "")
        s = replace(linkRegex, s, with: "$1")
        s = replace(urlRegex, s, with: "link")
        s = s.replacingOccurrences(of: "**", with: "")
            .replacingOccurrences(of: "__", with: "")
            .replacingOccurrences(of: "`", with: "")
        s = replace(italicRegex, s, with: "")
        var stripped = String.UnicodeScalarView()
        var removed = false
        for scalar in s.unicodeScalars {
            let v = scalar.value
            let emoji = (0x1F000...0x1FAFF).contains(v) || (0x2600...0x27BF).contains(v)
                || (0x2B00...0x2BFF).contains(v) || v == 0xFE0F || v == 0x200D || v == 0x20E3
            if emoji { removed = true } else { stripped.append(scalar) }
        }
        let result = String(stripped)
        return removed ? replace(spaceBeforePunctRegex, result, with: "$1") : s
    }

    private static func splitLine(_ line: String, into out: inout [String]) {
        let chars = Array(line)
        var buf = ""
        var i = 0
        func flush() {
            let s = buf.trimmingCharacters(in: .whitespacesAndNewlines)
            buf = ""
            if s.contains(where: { $0.isLetter || $0.isNumber }) { out.append(s) }
        }
        while i < chars.count {
            let c = chars[i]
            buf.append(c)
            i += 1
            if !terminators.contains(c) { continue }
            let tokenBefore = c == "." ? Self.tokenBefore(buf) : ""
            while i < chars.count && (terminators.contains(chars[i]) || closers.contains(chars[i])) {
                buf.append(chars[i])
                i += 1
            }
            let atEnd = i >= chars.count || chars[i].isWhitespace
            if c == "。" {
                flush()
            } else if !atEnd {
                continue
            } else if c == "." || c == "…" {
                let next = chars[i...].first(where: { !$0.isWhitespace })
                let isAbbrev = c == "." && (abbreviations.contains(tokenBefore) || matches(initialsRegex, tokenBefore))
                let continues = c == "." && (next.map { $0.isLowercase || $0.isNumber } ?? false)
                if !isAbbrev && !continues { flush() }
            } else {
                flush()
            }
        }
        flush()
    }

    private static func tokenBefore(_ buf: String) -> String {
        let chars = Array(buf)
        var j = chars.count - 2
        while j >= 0 && (chars[j].isLetter || chars[j] == ".") { j -= 1 }
        if j + 1 >= chars.count - 1 { return "" }
        return String(chars[(j + 1)..<(chars.count - 1)]).lowercased()
    }

    private static func matches(_ regex: NSRegularExpression, _ s: String) -> Bool {
        regex.firstMatch(in: s, range: NSRange(s.startIndex..., in: s)) != nil
    }

    private static func replace(_ regex: NSRegularExpression, _ s: String, with template: String) -> String {
        regex.stringByReplacingMatches(in: s, range: NSRange(s.startIndex..., in: s), withTemplate: template)
    }
}

// MARK: - SpeechDetector (port of Android SpeechDetector.kt)

enum DetectorEvent {
    case speechStart
    case speechEnding
    case speechResumed
    case speechEnd([Float])
    case level(Float)
}

/// Frame-level utterance segmenter with onset hysteresis, pre-roll, end-of-speech hangover, and max cap.
final class SpeechDetector {
    static let maxUtteranceMs = 30_000

    private let vad: SileroVad
    private let frameMs: Int
    private let startFrames: Int
    private let endSilenceFrames: Int
    private let maxUtteranceFrames: Int
    private let preRollFrames: Int

    private var preRoll: [[Float]] = []
    private var candidate: [[Float]] = []
    private var utterance: [[Float]] = []

    private var inSpeech = false
    private var activeFrames = 0
    private var silenceFrames = 0
    private(set) var currentSpeechSamples = 0
    private(set) var speechStartLeadMs: Int64 = 0

    init(
        vad: SileroVad,
        frameMs: Int = 32,
        startMs: Int = 96,
        endSilenceMs: Int = 1200,
        maxUtteranceMs: Int = SpeechDetector.maxUtteranceMs,
        preRollMs: Int = 300
    ) {
        self.vad = vad
        self.frameMs = frameMs
        self.startFrames = max(1, Int(ceil(Double(startMs) / Double(frameMs))))
        self.endSilenceFrames = max(1, Int(ceil(Double(endSilenceMs) / Double(frameMs))))
        self.maxUtteranceFrames = max(1, Int(ceil(Double(maxUtteranceMs) / Double(frameMs))))
        self.preRollFrames = max(0, Int(ceil(Double(preRollMs) / Double(frameMs))))
    }

    func currentAudio() -> [Float] {
        inSpeech ? flatten(utterance) : []
    }

    func feed(_ samples: [Float]) -> [DetectorEvent] {
        guard !samples.isEmpty else { return [] }
        let level = DetectorEvent.level(frameRms(samples))
        let isSpeech = vad.accept(samples)

        if !inSpeech {
            if isSpeech {
                candidate.append(samples)
                if candidate.count >= startFrames {
                    inSpeech = true
                    utterance.append(contentsOf: preRoll)
                    utterance.append(contentsOf: candidate)
                    activeFrames = candidate.count
                    silenceFrames = 0
                    currentSpeechSamples = utterance.reduce(0) { $0 + $1.count }
                    speechStartLeadMs = Int64(utterance.count * frameMs)
                    preRoll.removeAll(keepingCapacity: true)
                    candidate.removeAll(keepingCapacity: true)
                    return [level, .speechStart]
                }
            } else {
                if !candidate.isEmpty {
                    for f in candidate { pushPreRoll(f) }
                    candidate.removeAll(keepingCapacity: true)
                }
                pushPreRoll(samples)
            }
            return [level]
        }

        utterance.append(samples)
        activeFrames += 1
        let wasInHangover = silenceFrames > 0
        if isSpeech {
            silenceFrames = 0
            currentSpeechSamples = utterance.reduce(0) { $0 + $1.count }
        } else {
            silenceFrames += 1
        }

        if silenceFrames >= endSilenceFrames || activeFrames >= maxUtteranceFrames {
            let audio = flatten(utterance)
            reset()
            return [level, .speechEnd(audio)]
        }
        if isSpeech && wasInHangover { return [level, .speechResumed] }
        if !isSpeech && silenceFrames == 1 { return [level, .speechEnding] }
        return [level]
    }

    func reset() {
        inSpeech = false
        activeFrames = 0
        silenceFrames = 0
        currentSpeechSamples = 0
        speechStartLeadMs = 0
        preRoll.removeAll(keepingCapacity: true)
        candidate.removeAll(keepingCapacity: true)
        utterance.removeAll(keepingCapacity: true)
        vad.reset()
    }

    private func pushPreRoll(_ frame: [Float]) {
        guard preRollFrames > 0 else { return }
        while preRoll.count >= preRollFrames { preRoll.removeFirst() }
        preRoll.append(frame)
    }

    private func flatten(_ frames: [[Float]]) -> [Float] {
        var out: [Float] = []
        out.reserveCapacity(frames.reduce(0) { $0 + $1.count })
        for f in frames { out.append(contentsOf: f) }
        return out
    }
}

func frameRms(_ samples: [Float], start: Int = 0, end: Int? = nil) -> Float {
    let hi = min(end ?? samples.count, samples.count)
    let count = hi - start
    guard count > 0 else { return 0 }
    var sum: Double = 0
    for i in start..<hi {
        let s = Double(samples[i])
        sum += s * s
    }
    return Float(sqrt(sum / Double(count)))
}

// MARK: - Native sherpa-onnx C API wrappers (Silero VAD, Moonshine v2, Supertonic 3)

struct SherpaError: Error, LocalizedError {
    let message: String
    var errorDescription: String? { message }
}

/// Silero VAD via sherpa-onnx C API on 16 kHz mono 512-sample (32 ms) frames.
/// Thread-safe: calls are serialized with an NSLock so barge-in monitoring and listening cannot race.
final class SileroVad: @unchecked Sendable {
    static let sampleRate = 16_000
    static let windowSize = 512
    static let modelFiles = ["silero_vad.int8.onnx", "silero_vad.onnx"]

    private let lock = NSLock()
    private var handle: OpaquePointer?

    init(modelDir: URL, threshold: Float = 0.5) throws {
        guard let modelFile = Self.modelFiles
            .map({ modelDir.appendingPathComponent($0) })
            .first(where: { FileManager.default.isReadableFile(atPath: $0.path) })
        else {
            throw SherpaError(message: "No Silero VAD model in \(modelDir.path)")
        }

        let created: OpaquePointer? = modelFile.path.withCString { modelPtr in
            "cpu".withCString { providerPtr in
                var silero = SherpaOnnxSileroVadModelConfig()
                silero.model = modelPtr
                silero.threshold = threshold
                silero.min_silence_duration = 0.25
                silero.min_speech_duration = 0.0
                silero.window_size = Int32(Self.windowSize)
                silero.max_speech_duration = 30.0

                var cfg = SherpaOnnxVadModelConfig()
                cfg.silero_vad = silero
                cfg.sample_rate = Int32(Self.sampleRate)
                cfg.num_threads = 1
                cfg.provider = providerPtr
                cfg.debug = 0
                return SherpaOnnxCreateVoiceActivityDetector(&cfg, 30.0)
            }
        }
        guard let created else { throw SherpaError(message: "Could not load Silero VAD model") }
        self.handle = created
    }

    deinit { close() }

    func accept(_ samples: [Float]) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard let handle, samples.count == Self.windowSize else { return false }
        samples.withUnsafeBufferPointer { buf in
            SherpaOnnxVoiceActivityDetectorAcceptWaveform(handle, buf.baseAddress, Int32(buf.count))
        }
        let detected = SherpaOnnxVoiceActivityDetectorDetected(handle) != 0
        // SpeechDetector owns segments; drain sherpa's internal queue so memory stays bounded.
        while SherpaOnnxVoiceActivityDetectorEmpty(handle) == 0 {
            SherpaOnnxVoiceActivityDetectorPop(handle)
        }
        return detected
    }

    func reset() {
        lock.lock()
        defer { lock.unlock() }
        if let handle { SherpaOnnxVoiceActivityDetectorReset(handle) }
    }

    func close() {
        lock.lock()
        defer { lock.unlock() }
        if let handle {
            SherpaOnnxDestroyVoiceActivityDetector(handle)
            self.handle = nil
        }
    }
}

/// Offline Moonshine v2 base (English) via sherpa-onnx C API. Thread-safe (serialized by NSLock).
final class MoonshineStt: @unchecked Sendable {
    static let encoderName = "encoder_model.ort"
    static let decoderName = "decoder_model_merged.ort"
    static let tokensName = "tokens.txt"
    private static let noiseRegex = try! NSRegularExpression(pattern: #"^(?:\[[^\]]*]|\([^)]*\)|[♪*.\s])+$"#)

    private let lock = NSLock()
    private var handle: OpaquePointer?

    init(modelDir: URL, threads: Int = 4) throws {
        func find(_ name: String) throws -> String {
            let url = modelDir.appendingPathComponent(name)
            guard FileManager.default.isReadableFile(atPath: url.path) else {
                throw SherpaError(message: "Moonshine model file \(name) not found in \(modelDir.path)")
            }
            return url.path
        }
        let encoder = try find(Self.encoderName)
        let decoder = try find(Self.decoderName)
        let tokens = try find(Self.tokensName)

        let created: OpaquePointer? = encoder.withCString { encPtr in
            decoder.withCString { decPtr in
                tokens.withCString { tokPtr in
                    "cpu".withCString { provPtr in
                        "greedy_search".withCString { methodPtr in
                            var cfg = SherpaOnnxOfflineRecognizerConfig()
                            cfg.feat_config.sample_rate = 16_000
                            cfg.feat_config.feature_dim = 80
                            cfg.model_config.moonshine.encoder = encPtr
                            cfg.model_config.moonshine.merged_decoder = decPtr
                            cfg.model_config.tokens = tokPtr
                            cfg.model_config.num_threads = Int32(threads)
                            cfg.model_config.provider = provPtr
                            cfg.model_config.debug = 0
                            cfg.decoding_method = methodPtr
                            return SherpaOnnxCreateOfflineRecognizer(&cfg)
                        }
                    }
                }
            }
        }
        guard let created else { throw SherpaError(message: "Could not load Moonshine model") }
        self.handle = created
    }

    deinit { release() }

    func transcribe(_ audio: [Float], sampleRate: Int = 16_000) -> String {
        guard !audio.isEmpty else { return "" }
        lock.lock()
        defer { lock.unlock() }
        guard let handle else { return "" }
        guard let stream = SherpaOnnxCreateOfflineStream(handle) else { return "" }
        defer { SherpaOnnxDestroyOfflineStream(stream) }
        audio.withUnsafeBufferPointer { buf in
            SherpaOnnxAcceptWaveformOffline(stream, Int32(sampleRate), buf.baseAddress, Int32(buf.count))
        }
        SherpaOnnxDecodeOfflineStream(handle, stream)
        guard let res = SherpaOnnxGetOfflineStreamResult(stream) else { return "" }
        defer { SherpaOnnxDestroyOfflineRecognizerResult(res) }
        guard let textPtr = res.pointee.text else { return "" }
        let trimmed = String(cString: textPtr).trimmingCharacters(in: .whitespacesAndNewlines)
        return Self.dropNoiseLabel(trimmed)
    }

    func release() {
        lock.lock()
        defer { lock.unlock() }
        if let handle {
            SherpaOnnxDestroyOfflineRecognizer(handle)
            self.handle = nil
        }
    }

    static func dropNoiseLabel(_ text: String) -> String {
        let range = NSRange(text.startIndex..., in: text)
        return noiseRegex.firstMatch(in: text, range: range) != nil ? "" : text
    }
}

private final class TtsCallbackBox {
    let onChunk: ([Float]) -> Bool
    init(_ onChunk: @escaping ([Float]) -> Bool) { self.onChunk = onChunk }
}

private func ttsProgressTrampoline(samples: UnsafePointer<Float>?, n: Int32, progress: Float, arg: UnsafeMutableRawPointer?) -> Int32 {
    guard let arg, let samples, n > 0 else { return 1 }
    let box = Unmanaged<TtsCallbackBox>.fromOpaque(arg).takeUnretainedValue()
    let chunk = Array(UnsafeBufferPointer(start: samples, count: Int(n)))
    return box.onChunk(chunk) ? 1 : 0
}

/// Offline Supertonic 3 TTS (English, int8) via sherpa-onnx C API. Thread-safe (serialized by NSLock).
final class SupertonicTts: @unchecked Sendable {
    static let numSteps = 4
    static let durationPredictor = "duration_predictor.int8.onnx"
    static let textEncoder = "text_encoder.int8.onnx"
    static let vectorEstimator = "vector_estimator.int8.onnx"
    static let vocoder = "vocoder.int8.onnx"
    static let ttsJson = "tts.json"
    static let unicodeIndexer = "unicode_indexer.bin"
    static let voiceStyle = "voice.bin"

    private let lock = NSLock()
    private var handle: OpaquePointer?
    private(set) var sampleRate: Int = 44_100
    private(set) var numSpeakers: Int = SupertonicVoices.count

    init(modelDir: URL, threads: Int = 4) throws {
        func find(_ name: String) throws -> String {
            let url = modelDir.appendingPathComponent(name)
            guard FileManager.default.isReadableFile(atPath: url.path) else {
                throw SherpaError(message: "Supertonic voice file \(name) not found in \(modelDir.path)")
            }
            return url.path
        }
        let dp = try find(Self.durationPredictor)
        let te = try find(Self.textEncoder)
        let ve = try find(Self.vectorEstimator)
        let voc = try find(Self.vocoder)
        let json = try find(Self.ttsJson)
        let idx = try find(Self.unicodeIndexer)
        let style = try find(Self.voiceStyle)

        let created: OpaquePointer? = dp.withCString { dpPtr in
            te.withCString { tePtr in
                ve.withCString { vePtr in
                    voc.withCString { vocPtr in
                        json.withCString { jsonPtr in
                            idx.withCString { idxPtr in
                                style.withCString { stylePtr in
                                    "cpu".withCString { provPtr in
                                        var cfg = SherpaOnnxOfflineTtsConfig()
                                        cfg.model.supertonic.duration_predictor = dpPtr
                                        cfg.model.supertonic.text_encoder = tePtr
                                        cfg.model.supertonic.vector_estimator = vePtr
                                        cfg.model.supertonic.vocoder = vocPtr
                                        cfg.model.supertonic.tts_json = jsonPtr
                                        cfg.model.supertonic.unicode_indexer = idxPtr
                                        cfg.model.supertonic.voice_style = stylePtr
                                        cfg.model.num_threads = Int32(threads)
                                        cfg.model.provider = provPtr
                                        cfg.model.debug = 0
                                        return SherpaOnnxCreateOfflineTts(&cfg)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        guard let created else { throw SherpaError(message: "Could not load Supertonic voice model") }
        self.handle = created
        let sr = Int(SherpaOnnxOfflineTtsSampleRate(created))
        if sr > 0 { self.sampleRate = sr }
        let speakers = Int(SherpaOnnxOfflineTtsNumSpeakers(created))
        if speakers > 0 { self.numSpeakers = speakers }
    }

    deinit { release() }

    func synthesize(
        text: String,
        speakerId: Int,
        speed: Float,
        onChunk: @escaping ([Float]) -> Bool
    ) {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        lock.lock()
        defer { lock.unlock() }
        guard let handle else { return }
        let sid = Int32(max(0, min(speakerId, max(0, numSpeakers - 1))))
        var emitted = false
        let box = TtsCallbackBox { chunk in
            emitted = true
            return onChunk(chunk)
        }
        let arg = Unmanaged.passUnretained(box).toOpaque()
        trimmed.withCString { textPtr in
            "{\"lang\":\"en\"}".withCString { extraPtr in
                var cfg = SherpaOnnxGenerationConfig()
                cfg.sid = sid
                cfg.speed = speed
                cfg.num_steps = Int32(Self.numSteps)
                cfg.extra = extraPtr
                if let audio = SherpaOnnxOfflineTtsGenerateWithConfig(handle, textPtr, &cfg, ttsProgressTrampoline, arg) {
                    if !emitted, let ptr = audio.pointee.samples, audio.pointee.n > 0 {
                        _ = onChunk(Array(UnsafeBufferPointer(start: ptr, count: Int(audio.pointee.n))))
                    }
                    SherpaOnnxDestroyOfflineTtsGeneratedAudio(audio)
                }
            }
        }
    }

    func release() {
        lock.lock()
        defer { lock.unlock() }
        if let handle {
            SherpaOnnxDestroyOfflineTts(handle)
            self.handle = nil
        }
    }
}
