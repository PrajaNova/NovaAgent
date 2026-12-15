# Stage 2 Phase 3: On-device Voice Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans. Steps use checkbox (`- [ ]`) syntax. Builders: agy (Antigravity CLI) or Claude subagents; Claude coordinates.

**Goal:** Fully on-device voice for the Draco chat:
- you talk, with live words appearing as you speak
- the brain answers
- a natural voice speaks the reply from its first sentence
- tapping or talking interrupts it
- a spoken "yes" confirms safe cards
- a hands-free mode keeps the conversation going

**Architecture:**
- sherpa-onnx (prebuilt Android AAR) provides Silero VAD, offline Whisper ASR (Whisper base by default, "small" optional), and offline TTS. The TTS voice is Kokoro for English and Piper `hi_IN` for Hindi (Devanagari) text.
- Models are downloaded once from the sherpa-onnx GitHub releases into app storage, with pinned SHA-256s.
- A `VoiceController` state machine (Idle → Listening → Thinking → Speaking) sits between the mic button, `HomeViewModel` and the TTS player.

**Tech Stack:** Kotlin, Compose, coroutines, `AudioRecord` (16 kHz mono PCM16), `AudioTrack` (streaming), sherpa-onnx `sherpa-onnx-static-link-onnxruntime-2.0.4.aar` (arm64-v8a only), Apache Commons Compress (tar.bz2), OkHttp (download).

**Spec:** `docs/superpowers/specs/2026-12-15-mobile-agent-stage2-design.md` §7 (voice), §4.8 (latency), §6 (anti-goals), §13B.5 (spoken length)

**Research notes:** `.superpowers/research-sherpa-onnx.md`. These are agy's research; verify identifiers by compiling.

## Global Constraints

- Package `dev.draco.launcher`; minSdk 31; compileSdk/targetSdk 36; JDK 17; Kotlin + Compose; no DI framework; glass UI components.
- **On-device only:** no audio or text is sent anywhere for speech recognition or synthesis. The only network use is the model download from `https://github.com/k2-fsa/sherpa-onnx/releases/download/...`.
- **The APK stays light:**
  - Models are **never bundled**. They're downloaded into `filesDir/voice/<model>/`.
  - The AAR is limited to `abiFilters += "arm64-v8a"`.
  - Voice code loads lazily on first mic use, and home stays instant.
- **Default models** (Settings shows the sizes):
  - VAD `silero_vad.int8.onnx` (~0.2 MB)
  - ASR `sherpa-onnx-whisper-base` int8 files only (~153 MB on disk)
  - TTS English `kokoro-int8-multi-lang-v1_0` (~126 MB)
  - TTS Hindi `vits-piper-hi_IN-pratham-medium-int8` (~20 MB)
  - Options: ASR "Better Hindi" = `whisper-small` int8 (~358 MB); TTS "Light English voice" = `vits-piper-en_US-ljspeech-medium-int8` (~20 MB)
- **Download integrity:**
  - Each archive has a pinned SHA-256 in code. The builder downloads each once, computes the hash and commits it.
  - A mismatch deletes the file and shows an error.
  - Downloads resume, and only `.onnx`, `tokens`, `voices.bin`, lexicon and `espeak-ng-data` are kept; fp32 files and test WAVs are deleted.
- **Latency targets** (S22/S26):
  - end of speech → final text < 0.8 s for utterances up to 8 s
  - first spoken audio < 1 s after the first sentence arrives
  - live partial words update about every 0.7 s
- **Speech length (§13B.5):** speak sentences as they stream, but stop after **2 sentences or 20 s** of audio, whichever comes first. Code blocks, lists and tables are never spoken. Markdown markers are stripped. If more text exists, the card shows "more on screen".
- **Spoken confirm:**
  - A recognised **yes / yeah / haan / ha / confirm / do it** approves **only the single visible card**, and only after its 600 ms guard.
  - A recognised **no / nahi / cancel / stop** denies it.
  - **Never for `risky` (AlwaysAsk) permission prompts.** Those need a tap. Voice says "This one needs a tap."
  - It never approves a card that changed while you were speaking: compare card identity at speech start and at recognition.
- **Barge-in:** a tap anywhere on the voice UI, or VAD speech detected while TTS is playing, stops TTS within 150 ms and starts listening.
- **Microphone:**
  - `RECORD_AUDIO` is requested on first mic tap.
  - Listening happens only while Draco is in the foreground (no background mic).
  - Hands-free stops when the app leaves the foreground.
- **Fallback:** if voice models aren't downloaded, the mic uses Android `SpeechRecognizer`, replies use system TTS (the existing `VoiceController.kt` behaviour), and a one-time hint shows "Download better voice in Settings".
- Licenses: Whisper (MIT), Kokoro (Apache-2.0), Piper voices (per-voice; record each in an in-app "Open-source licenses" list), sherpa-onnx (Apache-2.0). espeak-ng data is GPL-3.0 (fine for this personal sideloaded app; list it).
- No regressions: all existing tests pass. The agent permission and tool tap guards are unchanged for taps.

## Review Focus

1. **Spoken "yes" while the visible card changes** (a new permission arrives mid-utterance) → nothing is approved; the user is asked again. (Task 5)
2. **Risky permission plus spoken "yes"** → not approved; Draco asks for a tap. (Task 5)
3. **Download interrupted, or the phone runs out of storage** → resumable, no corrupt model used, a clear error with the space needed. (Task 1)
4. **Mic in use by another app / permission denied / no models** → falls back or shows a clear message; never a crash and never a stuck "Listening". (Tasks 2 and 5)
5. **Very long reply or code-heavy reply** → speaks ≤ 2 sentences/20 s, skips code, and stops instantly on tap or speech. (Tasks 4 and 5)

---

### Task 1: Voice model manager (download, verify, extract, status)

**Files:**
- Create: `voice/models/VoiceModels.kt` (catalog), `voice/models/ModelManager.kt`
- Modify: `app/build.gradle.kts` (Commons Compress), `AppGraph.kt`
- Test: `voice/models/ModelManagerTest.kt` (MockWebServer)

**Interfaces:**
- `enum class VoiceModelId { VAD, ASR_WHISPER_BASE, ASR_WHISPER_SMALL, TTS_KOKORO_EN, TTS_PIPER_EN_LIGHT, TTS_PIPER_HI }`
- `data class VoiceModelSpec(id, url, sha256, archive: Boolean, keep: List<Regex>, approxBytes: Long, license: String)`
- `sealed interface ModelState`, with variants:
  - `Missing`
  - `Downloading(bytes, total)`
  - `Extracting`
  - `Ready(dir: File)`
  - `Failed(reason, retryable)`
- `class ModelManager(context, http: OkHttpClient, io)`, with:
  - `fun state(id): StateFlow<ModelState>`
  - `suspend fun download(id)`: resumes with `Range`, verifies SHA-256, extracts tar.bz2 to a temp dir, then atomically renames it into place
  - `fun delete(id)`
  - `fun ready(id): File?`
  - `fun freeSpaceOk(id): Boolean`, which needs 2.2× approxBytes free
- Defaults set (VAD + whisper-base + kokoro + piper-hi) through `suspend fun downloadDefaults()`.
- [ ] Tests:
  - a full download and verify gives Ready
  - a hash mismatch gives Failed and no files
  - an interrupted download resumes using Range
  - not enough space gives Failed("Needs X MB free")
  - extraction keeps only allowed files
  - delete gives Missing
  - a concurrent `download` of the same id is de-duplicated
- [ ] Commit `Voice model manager`

### Task 2: Audio capture + VAD

**Files:**
- Create: `voice/audio/MicCapture.kt`, `voice/vad/SpeechDetector.kt`
- Test: `voice/vad/SpeechDetectorTest.kt` (fake VAD + synthetic frames)

**Interfaces:**
- `interface VadEngine { fun accept(samples: FloatArray): Boolean /*speech in frame*/; fun reset() }`
- `SileroVad(modelDir)` implements it with sherpa-onnx `Vad`.
- `class SpeechDetector(vad: VadEngine, frameMs=32, startMs=96, endSilenceMs=700, maxUtteranceMs=15_000)`:
  - `fun feed(samples: FloatArray): DetectorEvent?`, where `DetectorEvent` is `SpeechStart`, `SpeechEnd(audio: FloatArray)` or `Level(rms)`
- `MicCapture`:
  - `AudioRecord` at 16 kHz mono with `VOICE_RECOGNITION` source
  - a `Flow<FloatArray>` of 32 ms frames
  - releases the mic on cancel
  - mic busy or `RECORD_AUDIO` denied gives a typed error
- [ ] Tests:
  - silence → nothing
  - 200 ms speech → SpeechStart
  - then 700 ms silence → SpeechEnd with all audio including the pre-roll (keep the 300 ms before start)
  - longer than 15 s → forced SpeechEnd
  - a short click (< 96 ms) → no start
- [ ] Commit `Mic capture and speech detection`

### Task 3: Speech-to-text (Whisper) with live partials

**Files:**
- Create: `voice/asr/SpeechToText.kt`, `voice/asr/WhisperStt.kt`
- Test: `voice/asr/LiveTranscriberTest.kt` (fake recognizer)

**Interfaces:**
- `interface SpeechToText { suspend fun transcribe(audio: FloatArray, sampleRate: Int = 16000): Transcript }`, where `Transcript(text, language)`
- `WhisperStt(modelDir, threads = 4)`:
  - uses sherpa-onnx `OfflineRecognizer` and `OfflineWhisperModelConfig`
  - language auto-detected (en or hi); task transcribe
  - loaded lazily, created once, freed on Settings "delete"
- `class LiveTranscriber(stt, scope)`:
  - `fun onAudio(all: FloatArray)` re-decodes the rolling audio at most every 700 ms and emits `partial: StateFlow<String>`
  - `suspend fun finish(all): Transcript` does the final decode, cancelling any in-flight partial decode
- [ ] Tests:
  - partials are throttled to ≥ 700 ms
  - finish cancels the in-flight partial and returns the final text
  - empty or whitespace transcript → `Transcript("")`, which is treated as "didn't catch that"
- [ ] Commit `On-device speech recognition`

### Task 4: Text-to-speech with streaming playback

**Files:**
- Create: `voice/tts/SpeechText.kt` (markdown → speakable sentences), `voice/tts/TtsEngine.kt`, `voice/tts/SpeechPlayer.kt`
- Test: `voice/tts/SpeechTextTest.kt`, `SpeechPlayerTest.kt` (fake TTS + fake audio sink)

**Interfaces:**
- `object SpeechText { fun sentences(markdown: String): List<String> }`:
  - strips `**`, links → their text
  - skips code blocks, tables and list items beyond the first
  - splits on `. ! ? । \n` while keeping numbers like 3.5 whole
- `interface TtsEngine { suspend fun synth(text: String, onChunk: (FloatArray) -> Unit); val sampleRate: Int }`:
  - `KokoroTts(dir, speakerId = 0 /*af_*/, speed = 1.0f)` and `PiperTts(dir)`
  - both use `generateWithCallback`
- `class SpeechPlayer(engines: (lang) -> TtsEngine, sink: AudioSink)`, with:
  - `fun speakStreaming(textFlow: Flow<String>)`: speaks complete sentences as they arrive, routing Devanagari sentences to Piper hi and others to English; it stops after 2 sentences or 20 s and returns `moreOnScreen: Boolean`
  - `fun stop()`: within 150 ms, flushes the `AudioTrack`
  - `val speaking: StateFlow<Boolean>`
- [ ] Tests:
  - the sentence split on mixed text
  - code blocks are not spoken
  - the 2-sentence and 20 s caps
  - Hindi routing
  - `stop()` mid-sentence halts the sink within 150 ms
  - the first audio chunk starts before the second sentence is synthesised
- [ ] Commit `On-device text to speech`

### Task 5: Voice controller + chat integration + spoken confirm

**Files:**
- Create: `voice/VoiceController.kt`, replacing `ui/home/VoiceController.kt` behind the same call sites; the old one becomes `SystemVoiceFallback`
- Modify: `HomeViewModel.kt`, `AgentBar.kt`, `HomeScreen.kt`, `AgentCardView.kt`, `MainActivity.kt` (lifecycle), `AppGraph.kt`
- Test: `voice/VoiceControllerTest.kt`, `HomeViewModelVoiceTest.kt`

**Interfaces:**
- `enum class VoicePhase { Idle, Listening, Thinking, Speaking }`
- `class VoiceController(...)`, with:
  - `phase: StateFlow<VoicePhase>`
  - `partial: StateFlow<String>`
  - `level: StateFlow<Float>`
  - `tapMic()`, `holdStart()`, `holdEnd()`, `bargeIn()`
  - `onAppBackground()`, `onAppForeground()`
- Flow:
  1. Listening ends at SpeechEnd, giving the final transcript.
  2. If a **voice-confirmable card is visible**, the transcript is matched against yes/no words (spoken-confirm rules in the Global Constraints).
  3. Otherwise `vm.submitFromVoice(text)` runs, and the phase becomes Thinking.
  4. When the turn's stream text arrives, `SpeechPlayer.speakStreaming` runs and the phase becomes Speaking.
  5. With hands-free on, it listens again for 6 s after speaking (VAD start within 6 s continues; otherwise Idle).
  6. VAD speech during Speaking triggers a barge-in.
- Spoken reply when the user spoke (setting `voiceReply`, default on). Typed turns are silent unless "Always speak replies" is on.
- [ ] Tests:
  - tap → Listening → speech → Thinking → Speaking → Idle
  - hands-free loop and timeout
  - barge-in stops the player
  - spoken "yes" with a visible Confirm card → `onConfirm` for **that** card only, after the guard
  - spoken "yes" with a risky permission → not approved, and "This one needs a tap" is spoken
  - the card changing mid-utterance → nothing approved
  - "didn't catch that" for an empty transcript
  - permission denied or mic busy → Idle with a message, never stuck
  - background → stops listening and speaking
  - no models → the fallback path is used
- [ ] Commit `Voice controller and chat integration`

### Task 6: Voice UI + Settings

**Files:** Modify `AgentBar.kt` (mic states: idle / listening with waveform from `level` / thinking / speaking with a stop button; hold-to-talk), `HomeScreen.kt` (live partial text in the bar), `SettingsScreen.kt` ("Voice" section)
- Settings "Voice" section:
  - model rows with size, a Download/Delete button and progress
  - "Better Hindi recognition"
  - "Light English voice"
  - "Speak replies" (on), "Hands-free" (off), "Always speak replies" (off)
  - voice pick (Kokoro English speakers list), speed 0.8–1.3
  - "Open-source licenses"
- [ ] VM/settings tests for toggles and download triggers. Screenshots on the phone.
- [ ] Commit `Voice UI and settings`

### Task 7: On-phone check

- [ ] Download the default models on the S22 over Wi-Fi.
- [ ] Measure the following, from DracoTiming logs:
  - end-of-speech → final text for a 3 s and an 8 s utterance (English, and a Hindi phrase)
  - first-audio latency
- [ ] Check barge-in and the hands-free loop.
- [ ] Spoken "yes" on a Confirm card: **not "Do it" for SMS. Use a safe test card** such as a `delete_note` on a test note created for the purpose, or say "no".
- [ ] Spoken "yes" on a risky card: it must refuse.
- [ ] Report the numbers and screenshots. Commit any fixes.
