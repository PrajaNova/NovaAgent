# Hands-free voice Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking. In this repo `agy` writes the code from a brief per task; Claude reviews, builds and tests on the phone (AGENTS.md).

**Goal:** The voice bubble keeps listening between turns, and "Hey Nova" starts a conversation from anywhere, screen off included, at near-zero idle cost.

**Architecture:**
- A new `ListenMode.BUBBLE` makes `VoiceController` loop like Talk mode while NovaAgent is in the background.
- A separate `WakeListener` runs a cheap cascade on its own mic: loudness gate, then Silero VAD, then sherpa-onnx `KeywordSpotter`. It hands the mic to the normal `Listener` on a hit.
- A `WakeService` (foreground service, type `microphone`) keeps the cascade alive.

**Tech Stack:** Kotlin, Android AudioRecord, sherpa-onnx 2.0.4 AAR (already shipped: `SileroVad`, `KeywordSpotter`), DataStore settings, JUnit + kotlinx-coroutines-test.

**Spec:** `docs/superpowers/specs/2026-12-23-hands-free-voice-design.md`

## Global Constraints
- No new dependencies. The keyword spotter is `com.k2fsa.sherpa.onnx.KeywordSpotter` from the existing AAR.
- `nova-policy` is unchanged. Confirm cards and every spoken-confirm check stay (`PERMISSION_ARM_MS`, `TTS_CONFIRM_COOLDOWN_MS`, same card at start and end).
- Write "NovaAgent" in all copy. The wake phrase is "Hey Nova".
- Fixed copy:
  - notification: "Listening for Hey Nova"; when paused: "Hey Nova paused";
  - notification action: "Turn off";
  - locked-screen result: "Unlock your phone first.";
  - settings: "Hey Nova" and "Also with screen off".
- Values: `BUBBLE_SILENCE_TIMEOUT_MS = 12_000L`; pre-roll `300` ms; wake read chunk `8 × 512` samples (256 ms); unload Moonshine and Supertonic after `60_000` ms of waiting.
- Defaults: "Hey Nova" off; "Also with screen off" on.
- Wake mic uses `VOICE_RECOGNITION` with no AEC. There is never more than one `AudioRecord` open at once.
- Phone tests follow AGENTS.md: check NovaAgent is in front, never tap Allow/Always/"Do it", silent requests only from 22:00 to 08:00.
- Unit tests: `cd apps/android && ./gradlew :app:testDebugUnitTest --tests '<pattern>'`.

## Review Focus
1. **Wake during a spoken reply or a bubble conversation:** NovaAgent's own voice or open mic must not wake it again, and the two mics must never be open together (Task 5 test `wakeMicClosedWhileConversationOwnsMic`).
2. **Incoming call while waiting:** the wake mic closes and the notification says "Hey Nova paused". It resumes when the call ends (Task 5 test `pausesInCallAndResumes`).
3. **Another app records (camera video, voice recorder):** `Silenced`/`MicBusy` pause the wake with backoff and must not spin the CPU (Task 5 test `micBusyBacksOffNotSpins`).
4. **Confirm card in a bubble conversation started by wake:** a spoken "yes" within `PERMISSION_ARM_MS` of the card, or right after TTS without AEC, is still refused (Task 1 test `bubbleModeKeepsConfirmChecks`).
5. **App killed or bubble ✕ while waiting:** ✕ keeps the wake running. If the system kills the service, the notification says so and nothing leaks a mic (Task 6 test `closeBubbleKeepsWake`, plus the phone check in Task 9).

---

### Task 1: `ListenMode.BUBBLE` in VoiceController

**Files:**
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/voice/Listener.kt` (enum at line 30)
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/voice/VoiceController.kt`
- Test: `apps/android/app/src/test/java/com/prajanova/agent/voice/VoiceControllerTest.kt`

**Interfaces:**
- Produces:
  - `internal enum class ListenMode { TAP, HOLD, TALK, BUBBLE }`
  - `fun VoiceController.startBubbleConversation()`
  - `fun VoiceController.endBubbleConversation()`
  - `val VoiceController.bubbleConversation: StateFlow<Boolean>`
  - `fun VoiceController.onBubbleTurnSettled()`: the bubble calls it when a turn ends with no spoken reply.
  - `const val BUBBLE_SILENCE_TIMEOUT_MS = 12_000L`

**Rules:**
- While `bubbleConversation` is true, the `inForeground` checks in `handleTranscript`, `finishSpeaking`, `finishNonSpeakingTurn`, `startCollectingTurns` and `enterThinking` count as passed.
- `onAppBackground()` and `onAppForeground()` don't end it.
- BUBBLE always speaks replies, as TALK does.
- After a reply, a non-speaking finish, or `onBubbleTurnSettled()`, it calls `listener.launchListen(ListenMode.BUBBLE, BUBBLE_SILENCE_TIMEOUT_MS)`.
- A silence timeout, 3 empty transcripts, a `TalkEndPhrases` match, or `endBubbleConversation()` ends it. Ending sets `bubbleConversation` to false and the phase to Idle.
- `tapMic()` while in BUBBLE and listening ends it.

- [ ] **Step 1: Write failing tests** in `VoiceControllerTest`, using the existing fakes:
  - `bubbleConversationRelistensAfterReply`: start, transcript "hi", reply spoken. Assert phase is `Listening` and mode is BUBBLE, with `inForeground = false` (after `onAppBackground()`).
  - `bubbleConversationRelistensWhenTurnSettlesWithoutSpeech`: `voiceReply = false`, then `onBubbleTurnSettled()`. Assert `Listening`.
  - `bubbleConversationEndsAfterSilence`: advance 12_000 ms with no speech. Assert `bubbleConversation.value == false` and phase `Idle`.
  - `bubbleConversationEndsOnStopPhrase`: transcript "stop". Assert ended and `submitFromVoice` not called.
  - `bubbleConversationEndsAfterThreeEmpty`: three empty transcripts, then ended.
  - `bubbleModeKeepsConfirmChecks`: confirm card shown at t, "yes" with audio start at t + `PERMISSION_ARM_MS` − 1. Assert `confirmFromVoice` not called. Then the same with TTS just stopped and `aecActive = false`: not called.
  - `backgroundDoesNotEndBubbleConversation`: `onAppBackground()` mid-listen, still `Listening`.
- [ ] **Step 2: Run** `--tests '*VoiceControllerTest*'`. Expected: the new tests FAIL (unresolved `startBubbleConversation`).
- [ ] **Step 3: Implement** the interfaces and rules above. Reuse the TALK paths (`noSpeechTimeoutFor`, `finishSpeaking`, `finishNonSpeakingTurn`, `handleTranscript`) by treating `TALK || BUBBLE` alike where they loop, and keep `_talkMode` for full-screen only.
- [ ] **Step 4: Run** `--tests '*VoiceControllerTest*'`. Expected: all PASS, including the 56 tests that passed before.
- [ ] **Step 5: Commit** `Voice: bubble conversation mode keeps listening between turns`.

### Task 2: BubbleController drives the conversation

**Files:**
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/platform/bubble/BubbleController.kt`
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/ui/bubble/BubbleOverlay.kt` (✕ path)
- Test: `apps/android/app/src/test/java/com/prajanova/agent/platform/bubble/BubbleControllerTest.kt`

**Interfaces:**
- Consumes: Task 1.
- Produces:
  - `fun BubbleController.startConversation()`: called by a tap and, later, by a wake.
  - `fun BubbleController.closeBubble()`: ✕ path; ends the conversation and detaches.

**Rules:**
- `onBubbleTap()` in Idle, Done or Failed calls `startConversation()` instead of `tapMic()`. Keep the existing mic-permission and pack-missing branches first.
- When the active turn ends (the existing Done/Failed branch in `init`), call `voice.onBubbleTurnSettled()`. It is a no-op if a reply is being spoken.
- `stop()` also calls `endBubbleConversation()`.
- Remove the `v.onAppForeground()` calls; Task 1 makes them unnecessary.

- [ ] **Step 1: Write failing tests:**
  - `tapStartsConversation`: tap, assert `voice.bubbleConversation.value`.
  - `turnDoneRelistens`: the turn goes Done with voice reply off. Assert look is `Listening` after the outcome hold.
  - `closeBubbleEndsConversation`.
  - `tapWhileWorkingStillStops` (an existing behavior kept).
- [ ] **Step 2: Run** `--tests '*BubbleControllerTest*'`. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** `--tests '*BubbleControllerTest*' --tests '*VoiceControllerTest*'`. Expected: PASS.
- [ ] **Step 5: Phone check (part 1).** Tell the owner before and after.
  - Bubble over another app: tap, say "what is the time". After the reply it listens again. Say "turn on the torch", then "save a note buy milk", then "stop" and check it goes idle.
  - Silence for 12 s: it goes idle.
  - A confirm card: say "no" and check it cancels. Never say or tap yes.
  - Record the results in `docs/features/phone-checks.md`.
- [ ] **Step 6: Commit** `Bubble: tap starts a conversation that keeps listening`.

### Task 2b: Microphone foreground service for the bubble conversation (added after the phone check)

The phone check on 2026-12-23 showed that once NovaAgent is in the background, Android feeds the app silence on the automatic re-listen after a reply. `MicCapture` throws `Silenced` after 63 zero frames, the conversation ends 2.1 s later, and only a listen started right after a tap gets real audio. So the bubble conversation needs a foreground service of type `microphone` now. Task 6 extends this same service for the wake word instead of adding a second one.

**Files:**
- Create: `apps/android/app/src/main/java/com/prajanova/agent/app/VoiceService.kt`
- Modify: `apps/android/app/src/main/AndroidManifest.xml` (service `.app.VoiceService`, `android:foregroundServiceType="microphone"`, `exported="false"`; `<uses-permission android:name="android.permission.FOREGROUND_SERVICE_MICROPHONE" />`)
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/platform/bubble/BubbleController.kt`
- Test: `apps/android/app/src/test/java/com/prajanova/agent/platform/bubble/BubbleControllerTest.kt`

**Interfaces:**
- Produces:
  - `object VoiceService.Companion { fun start(context: Context); fun stop(context: Context) }`
  - `BubbleController(..., voiceSession: VoiceSession = NoVoiceSession)`, where:
    - `interface VoiceSession { fun begin(); fun end() }`
    - `object NoVoiceSession : VoiceSession`
    - `AppGraph` passes an implementation that calls `VoiceService.start` and `VoiceService.stop`.

**Rules:**
- `startConversation()` calls `voiceSession.begin()` before `startBubbleConversation()`, so the service starts inside the tap, while Android still allows it.
- When `voice.bubbleConversation` turns false (collect it in `attachVoice`), and on `closeBubble()`, call `voiceSession.end()`.
- `VoiceService` behaves as follows:
  - It calls `startForeground(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)`, with failures caught and logged as in `TurnService.enterForeground()`.
  - Its notification is low importance, says "NovaAgent is listening" and has a "Stop" action. "Stop" calls `AppGraph.bubbleControllerIfCreated()?.stop()` and stops the service.
  - It returns `START_NOT_STICKY`.
- Log on start (tag `NovaVoiceService`): whether `startForeground` succeeded, so the phone check can see it.

- [ ] **Step 1: Write failing tests:**
  - `conversationBeginsVoiceSession`: tap, so the fake `VoiceSession.begin` is called once, before the voice controller's `startBubbleConversation`.
  - `conversationEndEndsVoiceSession`: the conversation ends by silence timeout, so `end` is called.
  - `closeBubbleEndsVoiceSession`.
- [ ] **Step 2: Run** `--tests '*BubbleControllerTest*'`. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** the voice and bubble tests and `:app:assembleDebug`. Expected: PASS and BUILD SUCCESSFUL.
- [ ] **Step 5: Phone check** (Claude). Repeat the Task 2 Step 5 check, and also confirm in `adb shell dumpsys audio` that the re-listen after a reply records for the full 12 s with no `Silenced` stop.
- [ ] **Step 6: Commit** `Bubble: microphone foreground service while a conversation runs`.

### Task 3: `WakeGate`, the cheap cascade (pure Kotlin)

**Files:**
- Create: `apps/android/app/src/main/java/com/prajanova/agent/voice/wake/WakeGate.kt`
- Create: `apps/android/app/src/main/java/com/prajanova/agent/voice/wake/KeywordEngine.kt`
- Test: `apps/android/app/src/test/java/com/prajanova/agent/voice/wake/WakeGateTest.kt`

**Interfaces:**
- Consumes: `VadEngine` (`voice/vad/SpeechDetector.kt`: `accept(FloatArray): Boolean`, `reset()`).
- Produces:
  - ```kotlin
    interface KeywordEngine : AutoCloseable {
        /** Feeds 16 kHz mono samples; returns true when the keyword was spotted in this call. */
        fun accept(samples: FloatArray): Boolean
        fun reset()
    }
    ```
  - `class WakeGate(vad: VadEngine, kws: KeywordEngine, frameSamples: Int = 512, preRollMs: Int = 300, sampleRate: Int = 16_000, minRms: Float = 0.004f, floorAdapt: Float = 0.02f, hangoverFrames: Int = 10)`
  - `fun WakeGate.accept(frame: FloatArray): Boolean`: true on a wake.
  - `val WakeGate.stats: WakeStats`, where `data class WakeStats(var frames: Long, var vadFrames: Long, var kwsFrames: Long)`, for measuring.

**Algorithm:**
1. Compute RMS per 512-sample frame and keep the noise floor as an exponential moving average (`floorAdapt`) of the quiet frames.
2. A frame passes the gate if `rms > max(minRms, floor * 3)`. Every frame goes into a ring buffer of `preRollMs` worth of frames.
3. Frames that pass go to the VAD. On the first VAD speech frame, feed the whole ring buffer to `kws`, then each frame while speech lasts, plus `hangoverFrames` after.
4. When speech ends with no hit: `kws.reset()` and `vad.reset()`. On a hit: reset both and return true.

- [ ] **Step 1: Write failing tests** with fake `VadEngine`/`KeywordEngine` that record calls:
  - `silenceNeverCallsVadOrKws`: 200 zero frames, so `vadFrames == 0` and `kwsFrames == 0`.
  - `loudNonSpeechCallsVadButNotKws`: the VAD fake returns false, so `kwsFrames == 0`.
  - `speechFeedsPreRollThenFrames`: on onset the KWS fake first receives the 10 buffered frames (ceil(300 / 32), the last being the onset frame), then each live frame.
  - `hitReturnsTrueAndResets`.
  - `noHitResetsKwsAfterHangover`.
  - `floorAdaptsToSteadyNoise`: steady noise at rms 0.02 for 300 frames, then the same noise no longer passes the gate.
- [ ] **Step 2: Run** `--tests '*WakeGateTest*'`. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** the same. Expected: PASS.
- [ ] **Step 5: Commit** `Voice: wake gate (loudness, VAD, keyword) with pre-roll`.

### Task 4: KWS model and the sherpa `KeywordEngine`

**Files:**
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/voice/models/VoiceModels.kt`
- Create: `apps/android/app/src/main/java/com/prajanova/agent/voice/wake/SherpaKeywordEngine.kt`
- Create: `apps/android/app/src/main/assets/wake/keywords.txt`
- Test: `apps/android/app/src/test/java/com/prajanova/agent/voice/models/VoiceModelsCatalogTest.kt`

**Interfaces:**
- Produces:
  - `VoiceModelId.KWS_EN`, which is not in `VoiceModels.pack`.
  - `class SherpaKeywordEngine(modelDir: File, keywordsFile: File, threshold: Float = 0.25f, score: Float = 1.5f) : KeywordEngine`

**Model entry** (checked on 2026-12-23 by downloading the archive):
- `url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01.tar.bz2"`
- `sha256 = "f170013b4716e41b62b9bfd809687c207cef798ef9bc6534d524e17af9b6561a"`
- `archive = true`, `license = "Apache-2.0"`, `approxBytes = 17_626_723L`
- `keep`, the runtime files only, about 5.2 MB on disk:
  - `encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx`
  - `decoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx`
  - `joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx`
  - `tokens.txt`

  The fp32 `.onnx` files, `bpe.model`, `keywords*.txt`, `README.md` and `test_wavs/` are dropped.

**Keyword file:** the asset `wake/keywords.txt` holds exactly this one line:
```
▁HE Y ▁NO V A :1.5 #0.25 @HEY_NOVA
```
- The model's own example spells "HEY SIRI" as `▁HE Y ▁S I RI`.
- For "NOVA", `tokens.txt` has `▁NO`, `V` and `A`, and no `OV`, `VA` or `▁N`, so `▁NO V A` is the only spelling.
- No tokenizer tool is needed. At runtime, copy the asset into the model dir, or to `filesDir`, and pass that path.

**Engine:** one `KeywordSpotter` and one `OnlineStream`. `accept` calls `acceptWaveform` and decodes while `isReady`, returning true if `getResult().keyword` is non-empty. `reset` calls `spotter.reset(stream)`.

- [ ] **Step 1: Write failing tests** in `VoiceModelsCatalogTest`:
  - `kwsIsPinnedAndNotInPack`: `VoiceModels[KWS_EN].sha256.length == 64` and `KWS_EN !in VoiceModels.pack`.
  - `kwsKeepsOnlyRuntimeFiles`: `keep` matches `tokens.txt` and does not match `bpe.model` or `*.fp32.onnx`.
- [ ] **Step 2: Run** `--tests '*VoiceModelsCatalogTest*'`. Expected: FAIL.
- [ ] **Step 3: Implement** the catalog entry, `keywords.txt` and the engine.
- [ ] **Step 4: Run** the same. Expected: PASS. Also check the `ModelManager` download on the Mac by running `ModelManagerTest` (it uses the catalog).
- [ ] **Step 5: Commit** `Voice: Hey Nova keyword model and sherpa keyword engine`.

### Task 5: `WakeListener`, mic ownership and auto-pause

**Files:**
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/voice/audio/MicCapture.kt` (add `framesPerRead: Int = 1`; one read of `framesPerRead × 512` samples is split into 512-sample frames)
- Create: `apps/android/app/src/main/java/com/prajanova/agent/voice/wake/WakeListener.kt`
- Create: `apps/android/app/src/main/java/com/prajanova/agent/voice/audio/MicOwner.kt`
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/voice/Listener.kt`, `Speaker.kt` (take the mic through `MicOwner`)
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/voice/VoiceEngines.kt` (`releaseIdleSpeech()`)
- Test: `apps/android/app/src/test/java/com/prajanova/agent/voice/wake/WakeListenerTest.kt`, `apps/android/app/src/test/java/com/prajanova/agent/voice/audio/MicCaptureTest.kt` (existing)

**Interfaces:**
- Consumes: `WakeGate` and `KeywordEngine` (Task 3), `SherpaKeywordEngine` (Task 4), `MicStream`.
- Produces:
  - ```kotlin
    object MicOwner {
        enum class Who { WAKE, VOICE }
        val owner: StateFlow<Who?>
        fun claimVoice()          // VOICE always wins; WAKE is told to release
        fun releaseVoice()
        fun tryClaimWake(): Boolean
        fun releaseWake()
    }
    ```
  - `class WakeListener(scope: CoroutineScope, micFactory: () -> MicStream, gateFactory: () -> WakeGate, pauseSignals: Flow<PauseReason?>, onWake: () -> Unit, idleUnload: () -> Unit, clockMs: () -> Long)`
  - `fun WakeListener.start()`, `fun WakeListener.stop()`
  - `val WakeListener.state: StateFlow<WakeState>`, where `enum class WakeState { Off, Waiting, Paused }`
  - `enum class PauseReason { Call, MicBusy, BatterySaver, ScreenOff, VoiceInUse }`
  - `fun VoiceEngines.releaseIdleSpeech()`: releases STT and TTS, keeps the VAD.

**Rules:**
- While `Waiting`, the wake mic is opened with `framesPerRead = 8` and each frame is fed to the gate. A hit calls `MicOwner.releaseWake()`, plays `ToneGenerator(AudioManager.STREAM_NOTIFICATION, 60).startTone(TONE_PROP_BEEP, 120)`, then `onWake()`.
- After 60_000 ms of `Waiting`, call `idleUnload()` once.
- Any non-null `PauseReason` closes the mic and sets `Paused`. Null resumes.
- `MicException.MicBusy`/`Silenced` set `Paused` with backoff of 2 s, 4 s, 8 s and so on up to 60 s, then retry.
- `pauseSignals` is built in Task 6 from the `AudioManager` mode, `PowerManager.isPowerSaveMode`, screen-off (when the "Also with screen off" switch is off) and `MicOwner.owner == VOICE`.

- [ ] **Step 1: Write failing tests:**
  - `MicCaptureTest.framesPerReadSplitsIntoFrames`: a fake input returns 4096 samples per read, so 8 frames of 512 are emitted per read.
  - `WakeListenerTest.wakeMicClosedWhileConversationOwnsMic`: `MicOwner.claimVoice()`, so the fake mic is not collected and the state is `Paused`; `releaseVoice()` returns it to `Waiting`.
  - `pausesInCallAndResumes`: emit `PauseReason.Call`, then `Paused`, then null and `Waiting`.
  - `micBusyBacksOffNotSpins`: the mic throws `MicBusy`. Over 30 s of virtual time there are at most 5 opens.
  - `hitCallsOnWakeOnce`: the gate fake returns true once, so `onWake` is called exactly once and the mic is released before the call.
  - `idleUnloadAfterSixtySeconds`.
- [ ] **Step 2: Run** `--tests '*WakeListenerTest*' --tests '*MicCaptureTest*'`. Expected: FAIL.
- [ ] **Step 3: Implement**, with `Listener` and `Speaker` calling `MicOwner.claimVoice()` before opening the mic and `releaseVoice()` when capture ends.
- [ ] **Step 4: Run** the voice tests: `--tests 'com.prajanova.agent.voice.*'`. Expected: PASS.
- [ ] **Step 5: Commit** `Voice: wake listener with shared mic owner and auto-pause`.

### Task 6: Wake mode in `VoiceService`, wiring and wake routing

In this task "WakeService" means `VoiceService` from Task 2b, kept running in wake mode while the "Hey Nova" setting is on. The manifest entry and permission already exist from Task 2b.

**Files:**
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/app/VoiceService.kt` (wake mode: runs `WakeListener`, uses the wake notification text, stays running between conversations)
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/app/AppGraph.kt`
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/app/MainActivity.kt`
- Test: `apps/android/app/src/test/java/com/prajanova/agent/app/WakeRouterTest.kt`

**Interfaces:**
- Consumes: Tasks 1, 2 and 5.
- Produces:
  - `class WakeRouter(isAppInFront: () -> Boolean, startTalk: () -> Unit, startBubble: () -> Unit, showBubble: () -> Unit)`, with `fun onWake()`. It is pure, so it can be unit-tested.
  - `WakeService.start(context)` and `WakeService.stop(context)`; action `ACTION_TURN_OFF`.
  - `fun AppGraph.wakeEnabled(): Boolean`

**Rules:**
- With NovaAgent in front, `startTalk()` (that is `VoiceController.startTalkMode()`). Otherwise `showBubble()` then `startBubble()` (`BubbleController.startConversation()`).
- The overlay is also shown over the lock screen (`WindowManager.LayoutParams` flag for showing over the keyguard, set by `BubbleOverlay` when it shows for a wake).
- The service posts a low-importance notification: "Listening for Hey Nova", or "Hey Nova paused" when paused, with a "Turn off" action that sets the setting off and stops the service.
- `startForeground(..., FOREGROUND_SERVICE_TYPE_MICROPHONE)` is caught as in `TurnService.enterForeground()`.
- The service is started when the setting turns on and from `MainActivity.onStart` while the setting is on.
- LLM keep-loaded: while the wake is on, `AppGraph.onBubbleChanged` passes `bubbleConversation` (not bubble visibility) to `slot.setBubbleOn`.
- ✕ (`closeBubble`) leaves the service running.

- [ ] **Step 1: Write failing tests:**
  - `WakeRouterTest.inFrontStartsTalk`.
  - `WakeRouterTest.elsewhereShowsAndStartsBubble`: the order is show, then start.
  - `BubbleControllerTest.closeBubbleKeepsWake`: after `closeBubble()`, a fake wake flag stays on.
- [ ] **Step 2: Run** `--tests '*WakeRouterTest*' --tests '*BubbleControllerTest*'`. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** the same, then `./gradlew :app:assembleDebug`. Expected: PASS and BUILD SUCCESSFUL.
- [ ] **Step 5: Phone check.** Tell the owner first.
  - Turn the setting on through a debug toggle until Task 7. Check the notification shows and the green mic dot is on.
  - Lock the phone and wait 5 min. The service is still running: `adb shell dumpsys activity services com.prajanova.agent | grep WakeService`.
  - Check whether a start from the visible bubble is allowed (`adb logcat -s WakeService`), and record the answer in the spec.
- [ ] **Step 6: Commit** `Voice: wake service and routing of Hey Nova to chat or bubble`.

### Task 7: Settings switches

**Files:**
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/core/LauncherSettings.kt` (`val wakeWord: Boolean = false`, `val wakeScreenOff: Boolean = true`)
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/core/SettingsRepository.kt` (keys `wake_word` and `wake_screen_off`; `setWakeWord`, `setWakeScreenOff`)
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/ui/settings/VoiceSettingsScreen.kt`
- Test: `apps/android/app/src/test/java/com/prajanova/agent/ui/chat/VoiceSettingsTest.kt`

**Rules:**
- "Hey Nova" switch: when turned on, it asks for the overlay permission if it is missing (the same intent the bubble uses), then starts the `KWS_EN` download with the progress shown in the row, then starts `WakeService`.
- "Also with screen off" is shown only while "Hey Nova" is on.
- Styling uses `NovaColors`/`NovaType` and the existing switch row that "Hands-free" uses.

- [ ] **Step 1: Write failing tests:** `wakeDefaultsOffScreenOffOn` and `wakeSettingsRoundTrip`.
- [ ] **Step 2: Run** `--tests '*VoiceSettingsTest*'`. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** the same. Expected: PASS.
- [ ] **Step 5: Commit** `Settings: Hey Nova and screen-off switches`.

### Task 8: Unlock first for app operations when locked

**Files:**
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/host/phone/AgentTool.kt` (`val needsUnlocked: Boolean get() = false` on `AgentTool`; `val isLocked: () -> Boolean` on `ToolEnv`)
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/host/phone/ToolExecutor.kt` (`ToolTexts.UNLOCK_FIRST = "Unlock your phone first."`; check in `prepareOne`)
- Modify: the tools that set `needsUnlocked = true`: `OpenApp.kt`, `OpenLink.kt`, `OpenFile.kt`, `OpenSettings.kt`, `Navigate.kt`, `ScreenTools.kt`, `YouTubeTools.kt`, and the tools in `host/apptools/whatsapp/`
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/core/PhoneBrain.kt` (`runScreenTask` returns `FfiToolResult(UNLOCK_FIRST, isError = true, ...)` when locked)
- Test: `apps/android/app/src/test/java/com/prajanova/agent/host/phone/AllToolsTest.kt`

**Rules:**
- `isLocked` is `KeyguardManager.isKeyguardLocked`.
- In `prepareOne`, after validation: if the tool has `needsUnlocked` and `env.isLocked()`, return `PreparedStep.Unavailable(ToolTexts.UNLOCK_FIRST)`.
- This is not a policy rule. It sits next to the existing "Unavailable" results.

- [ ] **Step 1: Write failing tests:**
  - `lockedOpenAppIsUnavailable`: a fake `isLocked = { true }` gives `Unavailable("Unlock your phone first.")`.
  - `lockedGetTimeStillReady`.
  - `appToolsNeedUnlocked`: every tool named above has `needsUnlocked`, and `get_time`, `flashlight`, `note`, `set_alarm` and `set_timer` do not.
- [ ] **Step 2: Run** `--tests '*AllToolsTest*'`. Expected: FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** the same. Expected: PASS.
- [ ] **Step 5: Commit** `Tools: say unlock first for app actions on a locked phone`.

### Task 9: Measure, tune, document

**Files:**
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/voice/wake/WakeListener.kt` (debug-only line every 60 s to `AgentEngine.TIMING_LOG_TAG`: `wake frames=… vad=… kws=… cpuMs=…` using `Process.getElapsedCpuTime()`)
- Modify: `docs/features/phone-checks.md`, `FEATURES.md`, the spec (bubble start result from Task 6)

- [ ] **Step 1:** Install a debug build and tell the owner. Turn "Hey Nova" on through the UI. Don't tap any Allow except the overlay and mic permission screens, and only if the owner says so.
- [ ] **Step 2:** Quiet room, screen off, 30 min. Record CPU ms per minute from the log, PSS (`adb shell dumpsys meminfo com.prajanova.agent | grep TOTAL`), and battery % at the start and end. Repeat with the wake off.
- [ ] **Step 3:** TV or talk nearby, 30 min: count false wakes (beeps, logged as `wake hit`).
- [ ] **Step 4:** Say "Hey Nova" 20 times at arm's length: count hits, and log the delay from the hit to the beep.
- [ ] **Step 5:** If false wakes are above 1 per hour, raise `threshold` in 0.05 steps. If hits are below 17/20, lower it. Re-run Steps 3 and 4.
- [ ] **Step 6:** Write the numbers into `docs/features/phone-checks.md`, add hands-free voice to `FEATURES.md`, and commit `Docs: hands-free voice measured on the S22`.
