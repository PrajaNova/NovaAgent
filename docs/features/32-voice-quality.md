# Feature 32: Voice quality — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

Status: **plan** (2026-12-21). Branch: `voice-quality`. Builder: `agy`. Claude reviews, builds and tests on the phone after each task (AGENTS.md).

**Goal:** Voice replies sound like a person (short, rest on screen), listening is faster, and voice is one download: Moonshine hears, Supertonic 3 speaks.

**Architecture:** Step 1 changes what is spoken: a voice-only line in the Rust system prompt plus a code cap in `SpeechText`. Step 2 swaps engines inside the existing Kotlin voice stack (`VoiceEngines`, `SpeechToText`, `TtsEngine`) through the sherpa-onnx AAR already shipped, and folds the per-model downloads into one "voice pack".

**Tech Stack:** Kotlin/Compose, Rust (`nova-brain`), sherpa-onnx 2.0.4 AAR (`com.k2fsa.sherpa.onnx`).

**Spec:** `docs/superpowers/specs/2026-12-21-voice-quality-design.md` (read it first; this plan argues from it).

## Global Constraints

- **No commits.** Owner decision 2026-12-21: leave every change uncommitted on branch `voice-quality`; the owner reviews. Ignore the skill's "commit" steps.
- No new dependencies. Remove `mediapipe-tasks-audio` (only Pocket uses it). Everything runs on the existing sherpa-onnx AAR.
- Colours, type and icons only from `NovaColors`, `NovaType`, `NovaGlow` (`ui/theme/NovaDesign.kt`) and `GlassIcons`. Screens are built without new Stitch designs (owner decision 2026-12-21).
- App name in all copy: "NovaAgent".
- Listening is English only. Replies are English only (unchanged).
- Rust: `cargo fmt`, `cargo clippy -D warnings`, `cargo test` pass before review (run from the repo root).
- Kotlin unit tests: `cd apps/android && ./gradlew :app:testDebugUnitTest` passes; build: `./gradlew :app:assembleDebug`.
- Never print or commit `.env`, keys, model files, `*.aar`.
- Chat and bubble stay one path (`TurnEngine`); `nova-policy` is untouched.

## Review Focus

1. **Reply that opens with a list** (no prose before it): speak exactly "It's on your screen." and nothing else. Test in Task 2.
2. **Pack download interrupted** (app killed, network lost) at any model: the pack is never reported ready unless all three models are verified; the next tap resumes. Test in Task 6.
3. **Not enough storage:** the error names how many MB are needed; no model is left marked ready from a half-done pack. Test in Task 6.
4. **Saved voice from Pocket** (`voiceSpeakerId` 0–7) after upgrade: maps to a valid Supertonic speaker (`coerceIn(0, numSpeakers - 1)`), never crashes. Test in Task 5.
5. ~~**Devanagari sentence in a reply:** still goes to `SystemTts`.~~ Dropped 2026-12-21: no Hindi, every sentence goes to Supertonic.

---

### Task 1: Voice line in the system prompt (Rust)

**Files:**
- Modify: `packages/nova-brain/src/prompts.rs` (`system()` at line 86, tests at ~225)
- Modify: `packages/nova-brain/src/turn.rs:406` and `:1151` (callers)
- Modify: `packages/nova-ffi/src/lib.rs:535` (caller)

**Interfaces:**
- Produces: `pub fn system(now_iso: &str, tools: &[ToolSpec], skills: &[Skill], active: &[Skill], facts: &str, summary: &str, voice: bool) -> String`

- [ ] **Step 1: Write the failing tests** in `prompts.rs` tests:

```rust
#[test]
fn system_has_voice_line_only_for_voice() {
    let v = system("2026-12-21T10:00:00", &[], &[], &[], "", "", true);
    let t = system("2026-12-21T10:00:00", &[], &[], &[], "", "", false);
    assert!(v.contains(VOICE_LINE));
    assert!(!t.contains(VOICE_LINE));
}
```

- [ ] **Step 2: Run** `cargo test -p nova-brain system_has_voice_line` — expect FAIL (arity / `VOICE_LINE` missing).
- [ ] **Step 3: Implement.** Add `const VOICE_LINE: &str` and append it when `voice` is true. Exact text:
  "You are speaking out loud. Answer the way a person would in conversation: one or two short sentences, no lists, no markdown in the spoken part. If the answer needs a list, steps or a recipe, first say in one short sentence that it's on the screen, then give the full content below."
  Callers: `turn.rs` passes `matches!(ctx.config.source, TurnSource::Voice | TurnSource::Bubble)` (same at 1151 with its config); `nova-ffi` passes `false`.
- [ ] **Step 4: Run** `cargo fmt && cargo clippy --all-targets -- -D warnings && cargo test` from the repo root — all PASS.

Phone check (Claude): voice "what time is it" → one natural sentence.

### Task 2: Speak only the opening of a reply in voice mode (Kotlin)

**Files:**
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/voice/tts/SpeechText.kt`
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/voice/tts/SpeechPlayer.kt` (streaming path)
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/voice/Speaker.kt:144, 241-247`
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/voice/VoiceController.kt:583-585`
- Test: `apps/android/app/src/test/java/com/prajanova/agent/voice/tts/SpeechTextTest.kt` (create if absent)

**Interfaces:**
- Produces: `data class Opening(val sentences: List<String>, val cut: Boolean)`; `fun SpeechText.opening(buffer: String, final: Boolean, maxSentences: Int): Opening` — sentences of the prose before the first list item, table row, code fence or heading, at most `maxSentences`; `cut` = anything was left unspoken. Non-final buffers hold back the last sentence exactly like `completed()`.
- Produces: `const val VOICE_MAX_SENTENCES = 2` in `VoiceController` (replaces `SINGLE_MAX_SENTENCES = 4` and `TALK_MAX_SENTENCES = 6` for voice turns); `const val MORE_ON_SCREEN = "The rest is on your screen."`; `const val ALL_ON_SCREEN = "It's on your screen."`

- [ ] **Step 1: Write the failing tests:**

```kotlin
@Test fun opening_stops_at_first_list() {
    val o = SpeechText.opening("Here's a pasta recipe.\n\n- 200 g pasta\n- salt", final = true, maxSentences = 2)
    assertEquals(listOf("Here's a pasta recipe."), o.sentences); assertTrue(o.cut)
}
@Test fun opening_caps_sentences() {
    val o = SpeechText.opening("One. Two. Three.", final = true, maxSentences = 2)
    assertEquals(listOf("One.", "Two."), o.sentences); assertTrue(o.cut)
}
@Test fun opening_of_list_only_reply_is_empty_and_cut() {
    val o = SpeechText.opening("1. Boil water\n2. Add pasta", final = true, maxSentences = 2)
    assertTrue(o.sentences.isEmpty()); assertTrue(o.cut)
}
@Test fun short_prose_is_not_cut() {
    val o = SpeechText.opening("It's 10 am.", final = true, maxSentences = 2)
    assertEquals(listOf("It's 10 am."), o.sentences); assertFalse(o.cut)
}
@Test fun opening_stops_at_heading_table_and_fence() {
    for (block in listOf("## Steps", "| a | b |", "```")) {
        assertTrue(SpeechText.opening("Sure.\n$block\nmore", final = true, maxSentences = 2).cut)
    }
}
```

- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*SpeechTextTest*'` — FAIL.
- [ ] **Step 3: Implement `opening()`** reusing `parse()`/`clean()`/`splitLine()`; stop collecting lines at the first structured line.
- [ ] **Step 4: Use it for voice turns only.** In `Speaker` (both the streaming and the collected path) voice turns speak `opening(…, VOICE_MAX_SENTENCES).sentences`; if `cut`, append `MORE_ON_SCREEN` (or speak `ALL_ON_SCREEN` alone when no sentences) and call `markMoreOnScreen(turnId)` as today. Read-aloud (`VoiceController.kt:294`, `maxSentences = Int.MAX_VALUE`) and the voice preview are unchanged.
- [ ] **Step 5: Run** the unit tests — PASS; `./gradlew :app:assembleDebug` — BUILD SUCCESSFUL.

Phone check (Claude): voice "give me a pasta recipe" → at most two sentences + "The rest is on your screen."; full recipe on screen.

### Task 3: Remove "always speak typed replies"

**Files:**
- Modify: `core/LauncherSettings.kt:20`, `core/SettingsRepository.kt:42,77,116`, `ui/settings/VoiceSettingsScreen.kt:82` (the toggle), `ui/chat/HomeScreen.kt:252-253`, `ui/chat/ChatViewModel.kt:247`, `voice/VoiceController.kt:314` (all under `apps/android/app/src/main/java/com/prajanova/agent/`)
- Test: `apps/android/app/src/test/java/com/prajanova/agent/voice/VoiceControllerTest.kt`

- [ ] **Step 1:** Change/add a test in `VoiceControllerTest`: a typed (non-voice) turn's reply is never spoken. Run — it fails only if the old flag path is still reachable; otherwise adjust any test that sets `voiceAlwaysSpeak`.
- [ ] **Step 2:** Delete the field, the preference key and setter, the settings toggle, the `HomeScreen` warm-up effect and the `ChatViewModel` override. `VoiceController.kt:314` becomes `val shouldSpeak = isTargetVoiceTurn`. Leave the stored DataStore key alone (unused keys are harmless).
- [ ] **Step 3:** `./gradlew :app:testDebugUnitTest :app:assembleDebug` — PASS.

### Task 4: Moonshine replaces Whisper

**Files:**
- Create: `apps/android/app/src/main/java/com/prajanova/agent/voice/asr/MoonshineStt.kt`
- Delete: `voice/asr/WhisperStt.kt`, `test/.../voice/asr/WhisperSttTest.kt` (port its pure-logic tests that still apply, e.g. noise-label dropping, to `MoonshineSttTest.kt`)
- Modify: `voice/models/VoiceModels.kt`, `voice/VoiceEngines.kt:77-81,125-141`, `ui/chat/VoiceSettings.kt:53-54,109-110`, `test/.../voice/models/VoiceModelsCatalogTest.kt`

**Interfaces:**
- Produces: `VoiceModelId.ASR_MOONSHINE_BASE_EN` (replaces `ASR_WHISPER_BASE`, `ASR_WHISPER_SMALL`)
- Produces: `class MoonshineStt(dir: File) : SpeechToText` — same lifecycle as `WhisperStt` (lazy recognizer, release); `OfflineModelConfig(moonshine = OfflineMoonshineModelConfig(encoder = "<dir>/encoder_model.ort", mergedDecoder = "<dir>/decoder_model_merged.ort"), tokens = "<dir>/tokens.txt", numThreads = 4)`. Returns `Transcript(text, "en")`.
- Catalog entry (exact):
  - url `https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-moonshine-base-en-quantized-2026-02-27.tar.bz2`
  - sha256 `43232c1d13013d37317163baec3135bd771a186a4356f28c889bab453bb0e891`, approxBytes `111_266_225L`, archive `true`, license `"MIT"`
  - keep `(?:^|/)encoder_model\.ort$`, `(?:^|/)decoder_model_merged\.ort$`, `(?:^|/)tokens\.txt$`

- [ ] **Step 1:** Update `VoiceModelsCatalogTest` to expect the Moonshine entry (id, url, sha, keep patterns match the three files and not `test_wavs/0.wav`). Run — FAIL.
- [ ] **Step 2:** Add the entry, `MoonshineStt`, and make `VoiceEngines.ensureStt()` build `MoonshineStt` from `models.ready(ASR_MOONSHINE_BASE_EN)`; drop the Hindi/small-model branch.
- [ ] **Step 3:** `./gradlew :app:testDebugUnitTest :app:assembleDebug` — PASS.

Phone check (Claude): "Set an alarm for six thirty tomorrow morning" by voice → transcribed correctly; log the transcription time.

### Task 5: Supertonic 3 replaces Pocket

**Files:**
- Create: `apps/android/app/src/main/java/com/prajanova/agent/voice/tts/SupertonicTts.kt`
- Modify: `voice/tts/TtsEngine.kt` (delete `PocketTts`, `PocketGenerator`, `PocketVoices`; keep `TtsEngine`, exceptions, `StartBuffer` only if still used), `voice/VoiceEngines.kt:35,89,157-226`, `voice/Speaker.kt:184,227`, `voice/VoiceController.kt:521`, `ui/settings/VoiceSettingsScreen.kt` (voice picker), `ui/chat/VoiceSettings.kt:55,111`, `voice/models/VoiceModels.kt`, `apps/android/app/build.gradle.kts:171` and `apps/android/gradle/libs.versions.toml:19,46` (remove MediaPipe audio)
- Test: `test/.../voice/tts/TtsEngineTest.kt` → `SupertonicTtsTest.kt`; `SpeechTextTest.kt`

**Interfaces:**
- Produces: `VoiceModelId.TTS_SUPERTONIC_EN` (replaces `TTS_POCKET_EN`)
- Produces: `class SupertonicTts(dir: File, speakerId: Int = 0, speed: Float = 1.0f) : TtsEngine` with `configure(speakerId, speed)`, `warmUp()`, `release()`, `isUsable`, `numSpeakers` (same roles as `PocketTts`). Generation: `OfflineTts(config = OfflineTtsConfig(model = OfflineTtsModelConfig(supertonic = OfflineTtsSupertonicModelConfig(durationPredictor, textEncoder, vectorEstimator, vocoder, ttsJson, unicodeIndexer, voiceStyle = "<dir>/voice.bin"), numThreads = 4)))`, then `generateWithConfigAndCallback(text, GenerationConfig(sid = speakerId.coerceIn(0, numSpeakers - 1), speed, numSteps = 4, lang "en"), onChunk)`. Check how sherpa-onnx 2.0.4's Kotlin API passes `lang` for Supertonic (field or `extra["lang"]`) against its `kotlin-api-examples`.
- Produces: `fun SpeechText.splitFirst(sentence: String, maxChars: Int = 60): List<String>` — splits an over-long first sentence once at the last comma before `maxChars` so the first audio comes sooner; unchanged if no comma.
- Catalog entry (exact):
  - url `https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/sherpa-onnx-supertonic-3-tts-int8-2026-05-11.tar.bz2`
  - sha256 `82fa96f91c4ef8abaae3a14a3f4153facf88bed821d1f7331cec2700f432c427`, approxBytes `128_774_318L`, archive `true`, license `"OpenRAIL-M"`
  - keep `(?:^|/)(?:duration_predictor|text_encoder|vector_estimator|vocoder)\.int8\.onnx$`, `(?:^|/)tts\.json$`, `(?:^|/)unicode_indexer\.bin$`, `(?:^|/)voice\.bin$`

- [ ] **Step 1: Write the failing tests:** catalog entry as above; `SupertonicTtsTest` with a fake generator: speaker id 7 with `numSpeakers = 5` → sid 4; `splitFirst("Hmm, it looks like it'll rain around four this afternoon, so take an umbrella.")` → two parts split at the second comma; Devanagari sentence still selects `SystemTts` in `SpeechPlayer` (existing `isHindi` routing). Run — FAIL.
- [ ] **Step 2:** Implement `SupertonicTts` behind the same `TtsGenerator` seam as Pocket had (so tests need no JNI); wire it in `VoiceEngines` where `ensurePocket` was (rename `ensureSpeech`), apply `splitFirst` to the first sentence in `SpeechPlayer`. The voice picker lists `numSpeakers` voices as "Voice 1…N" (README speaker names may be used if present).
- [ ] **Step 3:** Remove Pocket code and the MediaPipe audio dependency. `./gradlew :app:testDebugUnitTest :app:assembleDebug` — PASS; `grep -rn "mediapipe\|Pocket" apps/android/app/src` — no hits except history comments.

Phone check (Claude): sentence 4 of the spike ("…messaging Priya on WhatsApp…") spoken with both names; log time from end of user speech to first audio with Gemma loaded (no target yet — owner tunes later).

### Task 6: One voice pack, setup screen, upgrade cleanup

**Files:**
- Modify: `voice/models/VoiceModels.kt` (`defaults` → `pack`), `voice/models/ModelManager.kt`, `ui/chat/VoiceSettings.kt`, `ui/settings/VoiceSettingsScreen.kt`, `ui/models/MarketplaceScreen.kt:83,90,104,112,123`, `voice/VoiceController.kt` (mic without pack), `platform/bubble/BubbleController.kt` (bubble notice)
- Create: `apps/android/app/src/main/java/com/prajanova/agent/ui/settings/VoiceSetupScreen.kt`
- Test: `test/.../voice/models/ModelManagerTest.kt`

**Interfaces:**
- Consumes: catalog ids from Tasks 4–5.
- Produces: `VoiceModels.pack: Set<VoiceModelId> = setOf(VAD, ASR_MOONSHINE_BASE_EN, TTS_SUPERTONIC_EN)`; `VoiceModels.legacyDirs = listOf("asr_whisper_base", "asr_whisper_small", "tts_pocket_en")` (match the real dir names under `files/voice/`).
- Produces in `ModelManager`: `val pack: StateFlow<PackState>`; `fun downloadPack()`; `fun deletePack()`; `fun deleteLegacy()` (called once at startup).
  `sealed interface PackState { object Missing; object UpdateAvailable /* legacy files were found and removed */; data class Downloading(val bytes: Long, val total: Long); object Ready; data class Failed(val reason: PackError) }`;
  `sealed interface PackError { data class NoSpace(val neededMb: Long); object NoConnection; object DownloadFailed }`.
- `DOC_SEARCH` stays in the catalog, outside `pack`, and keeps its own download in Settings → Phone brain.

- [ ] **Step 1: Write the failing tests** in `ModelManagerTest`: pack is `Ready` only when all three are verified; one model failing → `Failed(DownloadFailed)` and pack not `Ready`; restart mid-download → `downloadPack()` resumes (existing part-file resume); free space below remaining bytes → `Failed(NoSpace(neededMb))` before any download starts; `deleteLegacy()` with old dirs present → dirs gone and state `UpdateAvailable`. Run — FAIL.
- [ ] **Step 2:** Implement on top of the existing per-model download/verify code (no new download path).
- [ ] **Step 3: UI.** Voice settings: one "Voice pack" row (Missing/Update available → "Download (≈ 245 MB)", Downloading → progress, Ready → "Ready" + Remove, Failed → plain message + Retry). Copy for errors: "Not enough space. Free up N MB and try again." / "No internet connection." / "Download failed. Try again." Marketplace: remove the Voice tab and `VoiceModel` rows. `VoiceSetupScreen`: one screen, title "Turn on voice", one line ("NovaAgent downloads its voice once (≈ 245 MB). It works offline after that."), one button, progress, the same error copy. Shown on a mic tap when the pack is not `Ready`; voice still works meanwhile through `SystemVoiceFallback`.
- [ ] **Step 4: Bubble.** If the pack is not `Ready`, the bubble speaks "Voice needs a download. Open NovaAgent to set it up." once per bubble session and keeps using the fallback.
- [ ] **Step 5:** `./gradlew :app:testDebugUnitTest :app:assembleDebug` — PASS.

Phone check (Claude): fresh install → mic tap → setup screen → one download → voice works; airplane mode mid-download → plain error, Retry resumes; upgrade over a build with Pocket/Whisper → old dirs deleted, "update available".

## Not in this plan

- GTCRN noise cleanup: waits for the owner's real noise recording (spec, "GTCRN timing"). Pinned for later: `gtcrn_simple.onnx`, size 535638, sha256 `e77603ac0c23dac3227dd2d7135b3a585cbee2679048aecfa886657d3ae1b534`, `OnlineSpeechDenoiser`, VAD copy only.
- Interrupt by voice (step 3 of the spec): own design later.
- ~~Deleting the Hindi `SystemTts` path.~~ Done 2026-12-21 (owner: no Hindi).
