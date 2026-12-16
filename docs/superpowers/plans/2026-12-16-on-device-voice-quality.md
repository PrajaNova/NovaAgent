# On-device Voice Quality Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make Draco's existing on-device voice assistant sound natural (pauses, whole replies), hear the user without cutting off, suppress mic noise, and let the owner tune all of it in Settings → Voice.

**Architecture:** No new engine. Tune and harden the current sherpa-onnx pipeline. A pure `VoiceTuning` mapper turns owner-facing presets into millisecond values; `SpeechPlayer` gains an inter-sentence silence gap; `SpeechDetector` is constructed with longer end-silence / max-utterance; `MicCapture` attaches `NoiseSuppressor` + `AutomaticGainControl` alongside the existing `AcousticEchoCanceler`; three new settings fields drive it; the Settings UI gains pacing/sensitivity/noise controls and a voice Preview button.

**Tech Stack:** Kotlin, Coroutines/Flow, Jetpack Compose, DataStore Preferences, sherpa-onnx (Kokoro TTS / Whisper / Silero), `android.media.audiofx`, JUnit.

**Spec:** `docs/superpowers/specs/2026-12-16-on-device-voice-quality-design.md`

## Global Constraints

- Fully on-device; no cloud, no new network calls, no new dependencies.
- English-only product; Kokoro `kokoro-int8-multi-lang-v1_0`, voices mapped in `KokoroVoices`.
- TDD: every behavior change is test-first; existing tests under `app/src/test/.../voice` and `.../settings` must stay green.
- Audio effects never fail capture: guard each with `isAvailable()`/verify-enabled/release-on-teardown, exactly like the existing `MicCapture.attachAec`.
- Do not rewrite `VoiceController`'s session/Talk-mode state machine; only the values/objects it wires up change.
- Phone rules (TASK.md): one builder on adb `R5CW41X50ZT` at a time, tell the owner before/after; during tests tap only Deny/Cancel; don't change the default home app or device settings.

## Review Focus

- **Pause gap must not count as "speech left on screen" or move the level meter** — a silent inter-sentence chunk must not set `spoke`/`more` or register as audio time. (Task 2 tests.)
- **A device missing NoiseSuppressor or AGC must still record** — unavailable effect returns null, capture proceeds, nothing thrown. (Task 4 tests.)
- **Settings coercion** — out-of-range / unknown stored enum values fall back to the documented default, never crash. (Task 3 tests.)
- **Longer max-utterance still terminates** — `SpeechDetector` with the new cap still emits `SpeechEnd` at the cap, not never. (Task 1 covers mapper; existing `SpeechDetector` tests cover termination — add one at the new cap value in Task 5 wiring if not present.)
- **Preview while a real reply is speaking** — `previewVoice()` must not corrupt or deadlock the shared `SpeechPlayer`/sink (reuses the same stop-current path). (Task 6 seam test.)

---

### Task 1: `VoiceTuning` preset→ms mapper and raised reply caps

**Files:**
- Create: `app/src/main/java/dev/draco/launcher/voice/VoiceTuning.kt`
- Modify: `app/src/main/java/dev/draco/launcher/voice/VoiceController.kt` (cap constants only)
- Test: `app/src/test/java/dev/draco/launcher/voice/VoiceTuningTest.kt`

**Interfaces:**
- Produces:
  - `enum class VoicePacing { TIGHT, NATURAL, RELAXED }` with `VoicePacing.gapMs: Int` (TIGHT=0, NATURAL=250, RELAXED=450).
  - `enum class ListenSensitivity { QUICK, NORMAL, PATIENT }` with `ListenSensitivity.endSilenceMs: Int` (QUICK=700, NORMAL=1200, PATIENT=1600).
  - `object VoiceTuning { const val MAX_UTTERANCE_MS = 30_000 }`.
  - `VoicePacing.fromName(String?): VoicePacing` and `ListenSensitivity.fromName(String?): ListenSensitivity` — default (NATURAL / NORMAL) on null/unknown.

- [ ] **Step 1: Write the failing test**

```kotlin
class VoiceTuningTest {
    @Test fun pacingGaps() {
        assertEquals(0, VoicePacing.TIGHT.gapMs)
        assertEquals(250, VoicePacing.NATURAL.gapMs)
        assertEquals(450, VoicePacing.RELAXED.gapMs)
    }
    @Test fun sensitivityEndSilence() {
        assertEquals(700, ListenSensitivity.QUICK.endSilenceMs)
        assertEquals(1200, ListenSensitivity.NORMAL.endSilenceMs)
        assertEquals(1600, ListenSensitivity.PATIENT.endSilenceMs)
    }
    @Test fun fromNameFallsBackToDefault() {
        assertEquals(VoicePacing.NATURAL, VoicePacing.fromName(null))
        assertEquals(VoicePacing.NATURAL, VoicePacing.fromName("bogus"))
        assertEquals(ListenSensitivity.NORMAL, ListenSensitivity.fromName("bogus"))
        assertEquals(VoicePacing.RELAXED, VoicePacing.fromName("RELAXED"))
    }
}
```

- [ ] **Step 2: Run test to verify it fails** — Run: `./gradlew :app:testDebugUnitTest --tests '*VoiceTuningTest'` Expected: FAIL (unresolved reference `VoicePacing`).
- [ ] **Step 3: Implement `VoiceTuning.kt`** with the two enums, their `gapMs`/`endSilenceMs` properties, `fromName`, and `VoiceTuning.MAX_UTTERANCE_MS`, using the exact values above.
- [ ] **Step 4: Raise caps in `VoiceController` companion** — `SINGLE_MAX_SENTENCES = 4`, `SINGLE_MAX_SECONDS = 30f`; leave `TALK_MAX_SENTENCES = 6`, `TALK_MAX_SECONDS = 45f` (builder may raise after phone test). Do not change usage sites.
- [ ] **Step 5: Run tests** — Run: `./gradlew :app:testDebugUnitTest --tests '*VoiceTuningTest' --tests '*VoiceController*'` Expected: PASS (and existing VoiceController tests still green).
- [ ] **Step 6: Commit**

```bash
git add app/src/main/java/dev/draco/launcher/voice/VoiceTuning.kt app/src/test/java/dev/draco/launcher/voice/VoiceTuningTest.kt app/src/main/java/dev/draco/launcher/voice/VoiceController.kt
git commit -m "Voice tuning presets and larger reply caps"
```

---

### Task 2: Inter-sentence silence in `SpeechPlayer`

**Files:**
- Modify: `app/src/main/java/dev/draco/launcher/voice/tts/SpeechPlayer.kt`
- Test: `app/src/test/java/dev/draco/launcher/voice/tts/SpeechPlayerTest.kt` (extend)

**Interfaces:**
- Consumes: `VoicePacing.gapMs` (Task 1), but takes it as a plain constructor param to stay engine-agnostic.
- Produces: new constructor param `gapMs: Int = 0` on `SpeechPlayer`. When `gapMs > 0`, after each spoken sentence (except before the first and not after a stop/cap), a silent `FloatArray` of `gapMs * rate / 1000` samples at the sentence's engine rate is enqueued to the audio channel. The gap must not set `spoke`, must not count toward `maxSeconds`, and must not raise `more`.

- [ ] **Step 1: Write the failing test** — assert that speaking two sentences with `gapMs = 200` writes, between the two sentence chunks, a contiguous run of zero samples of length ≈ `0.2 * rate` to the sink (use the existing test `AudioSink`/dispatcher seam and a fake engine that emits a known non-zero chunk per sentence). Assert `result.spoke == true` and `result.moreOnScreen == false`.

```kotlin
@Test fun insertsSilenceBetweenSentences() { /* fake engine: 2 sentences -> one 100-sample tone each; gapMs=200 */ }
@Test fun noGapWhenGapMsZero() { /* same, gapMs=0 -> no zero run between */ }
```

- [ ] **Step 2: Run test to verify it fails** — Run: `./gradlew :app:testDebugUnitTest --tests '*SpeechPlayerTest'` Expected: FAIL.
- [ ] **Step 3: Implement** the gap in the `synthesize` loop: track whether a sentence was actually synthesized; before synthesizing sentence N>0, enqueue a silent `Chunk(FloatArray(gapSamples), rate)` where `rate` is the previous sentence's engine rate; skip if `stopped`/`timeCapped`. Do not increment `seconds` for the gap.
- [ ] **Step 4: Run tests** — `./gradlew :app:testDebugUnitTest --tests '*SpeechPlayerTest'` Expected: PASS.
- [ ] **Step 5: Commit** — `git commit -m "SpeechPlayer: breathe between sentences"`.

---

### Task 3: New settings fields

**Files:**
- Modify: `app/src/main/java/dev/draco/launcher/settings/LauncherSettings.kt`
- Modify: `app/src/main/java/dev/draco/launcher/settings/SettingsRepository.kt`
- Test: `app/src/test/java/dev/draco/launcher/settings/SettingsRepositoryTest.kt` (extend)

**Interfaces:**
- Produces on `LauncherSettings`: `voicePacing: String = "NATURAL"`, `voiceListenSensitivity: String = "NORMAL"`, `voiceNoiseReduction: Boolean = true`. (Stored as enum `name` strings for forward-compatibility; mapped via `VoicePacing.fromName` at the call site.)
- Produces on `SettingsRepository`: preference keys `voice_pacing`, `voice_listen_sensitivity`, `voice_noise_reduction`; reads with the defaults above; setters `setVoicePacing(VoicePacing)`, `setVoiceListenSensitivity(ListenSensitivity)`, `setVoiceNoiseReduction(Boolean)` storing the enum `name`.

- [ ] **Step 1: Write the failing test** — defaults are NATURAL / NORMAL / true on an empty store; a round-trip of `setVoicePacing(VoicePacing.RELAXED)` reads back `"RELAXED"`; an unknown stored string still yields a usable value via `VoicePacing.fromName` (assert `fromName(settings.voicePacing)` == default). Follow the existing `SettingsRepositoryTest` harness.
- [ ] **Step 2: Run to verify fail** — `./gradlew :app:testDebugUnitTest --tests '*SettingsRepositoryTest'` Expected: FAIL.
- [ ] **Step 3: Implement** the three fields on the data class, the keys/reads/setters in the repository (mirror the `voiceSpeakerId`/`voiceSpeed` style; no coercion needed beyond default-on-missing).
- [ ] **Step 4: Run** — Expected: PASS.
- [ ] **Step 5: Commit** — `git commit -m "Settings: voice pacing, listening sensitivity, noise reduction"`.

---

### Task 4: `MicCapture` noise suppression + AGC

**Files:**
- Modify: `app/src/main/java/dev/draco/launcher/voice/audio/MicCapture.kt`
- Test: `app/src/test/java/dev/draco/launcher/voice/audio/MicCaptureTest.kt` (extend)

**Interfaces:**
- Produces: new constructor param `noiseReduction: Boolean = true` on `MicCapture`. New companion helpers mirroring `attachAec`: `attachNoiseSuppressor(sessionId, enabled, isAvailable, create)` and `attachAgc(sessionId, enabled, isAvailable, create)`, each returning an `AecHandle?`-style handle (reuse the `AecHandle` interface or a shared `EffectHandle`). When `noiseReduction` is true and the effect is available, it is created, enabled, verified, and released on teardown; unavailable → null, capture proceeds.
- Consumes: `LauncherSettings.voiceNoiseReduction` is read by `VoiceController` (Task 5), not here; `MicCapture` only takes the boolean.

- [ ] **Step 1: Write the failing test** — using injected `isAvailable`/`create` seams (as `attachAec` tests do): (a) `noiseReduction=true` + available → handle created and enabled; (b) `isAvailable=false` → null, no throw; (c) `create` throws → null, no throw; (d) `noiseReduction=false` → not created. Same four for AGC.
- [ ] **Step 2: Run to verify fail** — `./gradlew :app:testDebugUnitTest --tests '*MicCaptureTest'` Expected: FAIL.
- [ ] **Step 3: Implement** `attachNoiseSuppressor` / `attachAgc` (platform create via `NoiseSuppressor.create` / `AutomaticGainControl.create`, guarded like `createPlatformAec`), call them in `createAudioRecordInput` after the AEC attach, thread `noiseReduction` from the constructor, and release them in the existing `releaseRecord` path.
- [ ] **Step 4: Run** — Expected: PASS.
- [ ] **Step 5: Commit** — `git commit -m "MicCapture: noise suppression and automatic gain control"`.

---

### Task 5: Wire tuning into `VoiceController`

**Files:**
- Modify: `app/src/main/java/dev/draco/launcher/voice/VoiceController.kt`
- Test: `app/src/test/java/dev/draco/launcher/voice/VoiceControllerTest.kt` (extend only if a seam allows; otherwise rely on Tasks 1–4 unit tests + phone verification)

**Interfaces:**
- Consumes: `VoicePacing`/`ListenSensitivity`/`VoiceTuning` (Task 1), new settings fields (Task 3), `SpeechPlayer(gapMs=…)` (Task 2), `MicCapture(noiseReduction=…)` (Task 4).
- Produces: `suspend fun previewVoice()` on `VoiceController` — synthesizes a fixed sample sentence through the current Kokoro voice+speed+pacing via the shared `SpeechPlayer` (reusing `speakStreaming` with a single-element flow), usable from Settings.

- [ ] **Step 1:** Construct both `SpeechDetector(vad)` sites with `endSilenceMs = ListenSensitivity.fromName(settings.voiceListenSensitivity).endSilenceMs` and `maxUtteranceMs = VoiceTuning.MAX_UTTERANCE_MS`. Read `settings` from the same source already used for `voiceSpeakerId` at the capture call.
- [ ] **Step 2:** Pass `gapMs = VoicePacing.fromName(settings.voicePacing).gapMs` into the `SpeechPlayer(...)` built in `ensurePlayer` (thread `gapMs` through `ensurePlayer`'s params like `kokoroSpeakerId`/`kokoroSpeed`; rebuild the player when it changes, matching the existing speaker/speed invalidation).
- [ ] **Step 3:** Make the default `micFactory` read `voiceNoiseReduction`: `MicCapture(appContext, echoCancel = echoCancel, noiseReduction = <current settings>.voiceNoiseReduction)`. Keep the `(echoCancel) -> MicStream` factory signature so tests still inject a fake.
- [ ] **Step 4:** Add `previewVoice()` using a fixed sample string (e.g. `"Here's how I'll sound. I'll pause between sentences like this."`) through `speakStreaming(flowOf(sample), maxSentences = 4, maxSeconds = 12f)`.
- [ ] **Step 5:** Run the full voice+settings suites — `./gradlew :app:testDebugUnitTest --tests '*voice*' --tests '*Settings*'` Expected: PASS (existing tests green; no new engine behavior untested from Tasks 1–4).
- [ ] **Step 6: Commit** — `git commit -m "VoiceController: apply tuning, add voice preview"`.

---

### Task 6: Settings → Voice UI

**Files:**
- Modify: `app/src/main/java/dev/draco/launcher/ui/home/SettingsScreen.kt`
- Modify (if pure helpers extracted): `app/src/main/java/dev/draco/launcher/ui/home/VoiceSettings.kt`
- Test: `app/src/test/java/dev/draco/launcher/ui/home/VoiceSettingsTest.kt` (extend for any pure helper)

**Interfaces:**
- Consumes: Task 3 setters, `previewVoice()` (Task 5), `KokoroVoices` (existing).

- [ ] **Step 1:** If a label mapping is added (preset → display label), put it in `VoiceSettings`/`KokoroVoices` as a pure function and unit-test it; otherwise skip the test and note UI is phone-verified.
- [ ] **Step 2:** In the existing Voice section (after the speed slider), add: a **Pacing** selector (Tight/Natural/Relaxed → `setVoicePacing`), a **Listening sensitivity** selector (Quick/Normal/Patient → `setVoiceListenSensitivity`), a **Reduce background noise** `ToggleRow` (→ `setVoiceNoiseReduction`), and a **"Hear it"** `PillButton` next to the voice picker that calls `previewVoice()` via the existing scope. Reuse `GlassChip`/`ToggleRow`/`PillButton` already in the file.
- [ ] **Step 3:** Build to verify compile — `./gradlew :app:assembleDebug` Expected: BUILD SUCCESSFUL.
- [ ] **Step 4: Commit** — `git commit -m "Settings UI: pacing, listening sensitivity, noise toggle, voice preview"`.

---

### Task 7: Phone verification

**Files:** none (manual, per TASK.md phone rules).

- [ ] Install the debug build on `R5CW41X50ZT` (tell the owner first; only one builder on the phone).
- [ ] Verify: replies longer than two sentences are spoken in full with audible pauses; a mid-sentence pause while dictating no longer cuts you off; long sentences are captured; background noise is reduced; Settings → Voice: changing voice/speed/pacing/sensitivity/noise takes effect and **Hear it** plays a sample.
- [ ] Note tuned-value adjustments (caps, gap ms, end-silence ms) back into Task 1/2 constants if the owner wants them different; re-run unit tests after any change.
