# LFM3-Omni all-in-one Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** LFM3-Omni-2B (with its projector) becomes the default model and the only voice and vision engine: speech goes straight into the turn, Omni speaks the reply, photos are read; Moonshine, Supertonic and the system voice fallback are removed.

**Architecture:** The Rust core gains media: `nova_chat` links llama.cpp's `mtmd`, the runtime loads a projector next to the model, feeds images and audio through `mtmd` chunks, and speaks with `mtmd`'s audio-generation helper in a second sequence. `nova-brain`'s `ModelSlot` exposes `transcribe` and `speak`, and the turn loop puts the recording on the first step. On Android, `OmniStt` and `OmniTts` implement the existing `SpeechToText` and `TtsEngine` interfaces, so the mic, Silero VAD, barge-in, confirm cards and the bubble keep their code.

**Tech Stack:** Rust (Cargo workspace), C++ shim over llama.cpp `8fc9d4a` (`mtmd`), UniFFI, Kotlin/Compose, sherpa-onnx 2.0.4 (VAD and keyword spotter only).

**Spec:** `docs/superpowers/specs/2026-12-24-omni-all-in-one-design.md`

**Who builds:** Claude implements this itself (owner, 2026-12-24), not `agy`.

## Global Constraints
- Model: `LiquidAI/LFM3-Omni-2B-GGUF`, `LFM3-Omni-2B-Q4_0.gguf` (1 049 617 920 bytes) and `mmproj-LFM3-Omni-2B-Q8_0.gguf` (506 842 528 bytes), pinned by commit and SHA-256 (read both from the HF API at implementation time).
- Built-in id `lfm3_omni_2b`, name `LFM3 Omni 2B`; it becomes `BuiltInModels.DEFAULT`; `vision = true`, `tools = true`, `minTotalRamGb = 6`.
- Images: 256 tokens max per image (`--image-max-tokens 256` equivalent).
- Transcript pass: system prompt `Perform ASR in English.`, user content the audio only, temperature 0, no tools, max 128 tokens, thinking off.
- Speech: language `en`; voice `female` (default) or `male`; model-card sampling (audio temperature 0.4, repetition penalty 1.2, which the GGUF stores: pass no overrides).
- No new dependencies beyond llama.cpp's own `mtmd` (AGENTS.md updated 2026-12-24).
- `nova-policy`, confirm cards and the always-allow list are not changed.
- English only. Rust: `cargo fmt`, `cargo clippy -D warnings`, `cargo test` pass from the repo root before each commit.
- Phone tests between 22:00 and 08:00: no audible speech (mute media volume or write WAVs); Deny/Cancel only on cards.

## Review Focus
1. Speaking while the prompt cache holds the last turn: after `speak`, the next turn must still reuse its cached prompt (speech runs in sequence 1 and is removed after). Test in Task 2.
2. A voice turn with tool steps: step 1 carries the audio, steps 2+ carry the transcript text, and the reply is still right. Test in Task 4.
3. Silence or noise only: the transcript comes back empty, so the turn is not started and the user hears "didn't catch that" as today. Test in Task 6.
4. A non-Omni main model (Qwen, LFM3-1.7B, hosted): images still fail with the "needs LFM3-Omni" message, the mic is hidden, typed chat works. Tests in Tasks 3 and 7.
5. A download stopped after the model file but before the projector: the model is not "installed" and resuming fetches only what is missing. Test in Task 5.

---

### Task 1: `nova_chat` media API (C++ shim)

**Files:**
- Modify: `packages/runtime-llamacpp/shim/CMakeLists.txt` (link `mtmd`), `packages/runtime-llamacpp/shim/nova_chat.h`, `packages/runtime-llamacpp/shim/nova_chat.cpp`
- Modify: `packages/runtime-llamacpp/build.rs` (link the `mtmd` static lib, add `tools/mtmd` to bindgen includes), `packages/runtime-llamacpp/src/lib.rs` `ffi` module (bindings)

**Interfaces:**
- Produces (C):
  - `nova_media * nova_media_init(const struct llama_model * model, const char * mmproj_path, int32_t n_threads, int32_t image_max_tokens, char ** err)`; `void nova_media_free(nova_media *)`
  - `const char * nova_media_marker(void)` (returns `mtmd_default_marker()`)
  - `int32_t nova_media_eval(nova_media *, struct llama_context * ctx, const char * prompt_from_first_marker, const char * const * media_paths, size_t n_media, int32_t n_past, int32_t n_batch, int32_t * new_n_past, char ** err)`: tokenizes the prompt tail with `mtmd_tokenize` (bitmaps via `mtmd_helper_bitmap_init_from_file`; WAV for audio, image files for images), evaluates with `mtmd_helper_eval_chunks` on seq 0 with logits for the last token.
  - `int32_t nova_media_speak(nova_media *, struct llama_context * ctx, const char * text, const char * voice, float ** pcm, size_t * n_samples, int32_t * sample_rate, char ** err)` and `void nova_free_pcm(float *)`: the `tools/tts/tts.cpp` loop (`mtmd_helper::gen_audio` set_input → step_prompt → sample/step_gen → get_output) on **seq_id 1**, with `llama_set_embeddings(ctx, true)` only for its duration and `llama_memory_seq_rm(mem, 1, -1, -1)` afterwards; output decoded from the WAV buffer to mono float PCM.

- [ ] **Step 1:** Add the `mtmd` link and bindgen header, build with `cargo build -p runtime-llamacpp --features native` on the Mac. Expected: builds, `nm` on the static lib shows `mtmd_init_from_file`.
- [ ] **Step 2:** Implement the four functions above, porting `tools/tts/tts.cpp` (sampler: `common_sampler` with the GGUF's audio defaults) and `tools/mtmd/mtmd-cli.cpp`'s eval path. Errors set `*err`, never abort.
- [ ] **Step 3:** Commit: `Runtime shim: link mtmd; media eval and speech in nova_chat`.

### Task 2: Runtime: projector, media prompts, speech

**Files:**
- Modify: `packages/nova-ports/src/lib.rs` (`LoadOptions.projector: Option<String>`; `ModelRuntime::speak`; `ModelRuntime::has_media`), `packages/nova-types/src/lib.rs` (`LlmRequest.audio: Vec<String>` with `#[serde(default)]`; `pub struct Speech { pub sample_rate: u32, pub samples: Vec<f32> }`)
- Modify: `packages/runtime-llamacpp/src/{backend.rs,real.rs,lib.rs,request_json.rs}`; `packages/runtime-fake` (implement the new trait methods)
- Test: `packages/runtime-llamacpp/src/lib.rs` tests (stub backend) and new `#[ignore]` real tests

**Interfaces:**
- Consumes: Task 1 C API.
- Produces: `ModelRuntime::speak(&self, text: &str, voice: &str) -> Result<Speech, LlmError>`; `ModelRuntime::has_media(&self) -> bool`; `LoadOptions { context_tokens, cpu_only, threads, projector }`; requests with non-empty `images`/`audio` accepted only when `has_media()`, else `LlmError::NoVision`.
- Rules: load with a projector sets `n_seq_max = 2`. `to_chat_json` puts one `nova_media_marker()` per image, then per audio, each followed by `\n`, before the user text (images first). Prefill with media: reuse the prompt cache for tokens before the first marker (existing `prefill` on that prefix), then `nova_media_eval` for the rest; a media turn does not save a prompt-cache snapshot past the prefix.

- [ ] **Step 1: Failing tests (stub backend):** `media_request_without_projector_is_no_vision` (`req.audio = vec!["a.wav"]`, no projector → `Err(LlmError::NoVision)`); `media_markers_go_before_user_text` (`to_chat_json` user content == `"<__media__>\n<__media__>\nhi"` for one image and one audio).
- [ ] **Step 2:** Run `cargo test -p runtime-llamacpp`. Expected: both FAIL.
- [ ] **Step 3:** Implement the fields, the trait methods and the media prefill path.
- [ ] **Step 4: Real tests**, `#[ignore = "requires NOVA_TEST_OMNI_GGUF and NOVA_TEST_OMNI_MMPROJ"]`:
  - `omni_transcribes_wav`: audio `say`-made "Set a timer for ten minutes." (generate in the test with `say` on macOS or a checked-in 16 kHz WAV under `packages/runtime-llamacpp/tests/data/`) with the transcript-pass settings → text contains `"timer"` and `"10"`.
  - `omni_reads_image`: the receipt PNG (`tests/data/receipt.png`, total $20.70) → reply contains `"20.70"`.
  - `omni_speaks`: `speak("Your timer is set.", "female")` → `sample_rate == 24000`, duration between 1.0 and 4.0 s.
  - `speech_keeps_prompt_cache`: generate a text request, `speak`, the same request again → `last_reused() > 0` on the second.
- [ ] **Step 5:** Run `cargo test -p runtime-llamacpp` and, with the env vars set to `~/bench-llamacpp/models/omni/*`, `cargo test -p runtime-llamacpp --features native -- --ignored omni_ speech_keeps`. Expected: all PASS. Then `cargo fmt`, `cargo clippy --workspace -- -D warnings`.
- [ ] **Step 6:** Commit: `Runtime: projector, image and audio prompts, speech`.

### Task 3: `ModelSlot`: media gate, transcribe, speak

**Files:**
- Modify: `packages/nova-brain/src/llm.rs`
- Test: `packages/nova-brain/src/llm.rs` tests

**Interfaces:**
- Consumes: Task 2 runtime methods.
- Produces: `ModelSlot::transcribe(&self, wav_path: &str) -> Result<String, LlmError>` (Global Constraints transcript settings; result trimmed, `<think>…</think>` stripped); `ModelSlot::speak(&self, text: &str, voice: &str) -> Result<Speech, LlmError>`; `ModelSlot::has_media(&self) -> bool`; `pub fn projector_for(model_path: &str) -> Option<String>` (sibling file named `mmproj.gguf` if it exists). Load passes `projector_for(path)` and `vision = projector.is_some()` to `SlotHost::gate`/`on_loaded`.
- `generate` no longer refuses `images` up front; the runtime decides (`NoVision` when no projector).

- [ ] **Step 1: Failing tests:** replace `images_are_refused` with `images_refused_without_projector` (fake runtime `has_media = false` → `NoVision`) and `images_pass_with_projector` (fake `has_media = true` → `Ok`); add `transcribe_uses_asr_prompt` (fake runtime records the request: `system == Some("Perform ASR in English.")`, `audio == ["x.wav"]`, `tools.is_empty()`, `max_tokens == 128`); `projector_found_next_to_model` (temp dir with `model.gguf` and `mmproj.gguf`).
- [ ] **Step 2:** `cargo test -p nova-brain llm::` → FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** `cargo test -p nova-brain` → PASS; fmt, clippy.
- [ ] **Step 5:** Commit: `Brain: ModelSlot transcribe and speak; images need a projector`.

### Task 4: Turn loop carries the recording

**Files:**
- Modify: `packages/nova-brain/src/turn/mod.rs` (`TurnConfig.audio: Option<String>`), `packages/nova-brain/src/turn/loop_.rs`
- Modify: `packages/nova-ffi/src/lib.rs` (`TurnConfig` FFI record gets `audio_path: Option<String>`; export `ModelSlot.transcribe`, `ModelSlot.speak` returning `FfiSpeech { sample_rate: u32, samples: Vec<f32> }`)
- Test: `packages/nova-brain/src/turn/` tests, `packages/nova-layers` test if it covers `run_turn`

**Interfaces:**
- Consumes: Task 3.
- Produces: the first `LlmRequest` of a turn whose `config.audio` is `Some(p)` has `audio == [p]` and `user == input` (the transcript); every later step's request has `audio` empty. The hosted engine ignores `audio`.

- [ ] **Step 1: Failing tests:** `first_step_carries_audio_later_steps_text` (fake engine scripted: step 1 `search_tools`, step 2 `set_timer`, step 3 reply; assert recorded requests' `audio` = `[["v.wav"], [], []]`); `typed_turn_has_no_audio`.
- [ ] **Step 2:** `cargo test -p nova-brain turn::` → FAIL.
- [ ] **Step 3:** Implement; regenerate Kotlin bindings with `scripts/build-core-android.sh`.
- [ ] **Step 4:** `cargo test` (workspace) → PASS; fmt, clippy.
- [ ] **Step 5:** Commit: `Turn: voice turns pass the recording on the first step`.

### Task 5: Omni built-in model with its projector

**Files:**
- Modify: `apps/android/app/src/main/java/com/prajanova/agent/core/LlmModel.kt` (`@Serializable data class ModelFile(val url: String, val sha256: String, val sizeBytes: Long)`; `LlmModel.projector: ModelFile? = null`; `BuiltInModels.LFM3_OMNI_2B`; `DEFAULT = LFM3_OMNI_2B`; `all = listOf(LFM3_OMNI_2B, LFM3_1_7B, QWEN35_2B, QWEN35_4B)`; `LFM3_1_7B.vision` stays false)
- Modify: `core/LlmModels.kt` (download model then projector into the model folder as `mmproj.gguf`, each verified; `readyFile` is non-null only when every file is verified; free-space check counts both), `core/ModelRegistry.kt` / `core/SettingsRepository.kt` (users whose active model is `lfm3_1_7b` and who never picked it move to `lfm3_omni_2b`, mirroring the 2026-12-23 move)
- Test: `apps/android/app/src/test/java/com/prajanova/agent/core/ModelRegistryTest.kt`, the downloader's test

- [ ] **Step 1: Failing tests:** update `ModelRegistryTest` lines asserting `"lfm3_1_7b"` as default/first to `"lfm3_omni_2b"` and the built-in list; add `omni_pins_projector` (url ends `mmproj-LFM3-Omni-2B-Q8_0.gguf`, size 506842528); `old_default_moves_to_omni`; `model_without_projector_file_is_not_ready` (model file verified, `mmproj.gguf` missing → `readyFile == null`); `resume_fetches_only_projector`.
- [ ] **Step 2:** `cd apps/android && ./gradlew :app:testDebugUnitTest --tests '*ModelRegistryTest*' --tests '*LlmModels*'` → FAIL. (Put `~/.cargo/bin` on `PATH` first; see memory note on `cargo: command not found`.)
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Same command → PASS.
- [ ] **Step 5:** Commit: `Models: LFM3-Omni with projector is the default`.

### Task 6: Voice through Omni; Moonshine, Supertonic and the fallback removed

**Files:**
- Create: `voice/asr/OmniStt.kt` (`class OmniStt(private val slot: ModelSlot, private val cacheDir: File) : SpeechToText`; writes the 16 kHz float PCM as a 16-bit WAV `cacheDir/voice-<n>.wav`, calls `slot.transcribe`; exposes `val lastWav: File?` for the turn), `voice/tts/OmniTts.kt` (`class OmniTts(private val slot: ModelSlot, private val voice: () -> String) : TtsEngine`; `sampleRate = 24000`; `synth` calls `slot.speak` and delivers the whole sentence in one `onChunk`)
- Delete: `voice/asr/MoonshineStt.kt`, `voice/tts/TtsEngine.kt`'s Supertonic parts (keep the `TtsEngine` interface; move it to `voice/tts/TtsEngine.kt` alone), `voice/SystemVoiceFallback.kt`, their tests (`MoonshineSttTest.kt`, Supertonic tests)
- Modify: `voice/VoiceEngines.kt` (factories become `OmniStt`/`OmniTts`; no model folders for them), `voice/models/VoiceModels.kt` (`pack = setOf(VAD)`; remove `ASR_MOONSHINE_BASE_EN`, `TTS_SUPERTONIC_EN`; add `"asr_moonshine_base_en"`, `"tts_supertonic_en"` to `legacyDirs`), `voice/asr/LiveTranscriber.kt` (no partial passes: `canSchedulePartial()` false when the engine is `OmniStt`), `voice/Listener.kt` and `voice/Speaker.kt` (drop the fallback branches and `preferFallback`), `voice/VoiceController.kt` (`chatHost.submitFromVoice(text, audioPath)`), `voice/VoiceChatHost.kt` (`fun submitFromVoice(text: String, audioPath: String?): Long?`), `ui/chat/ChatViewModel.kt` (`runTurn` passes `audioPath` into `TurnConfig.audioPath`; delete the WAV when the turn ends), `ui/settings/VoiceSettingsScreen.kt` (remove Supertonic voice/speed and voice-model rows; add Voice: Female/Male), `core/LauncherSettings.kt` (`voiceName: String = "female"`; drop the Supertonic speaker id and speed)
- Test: `VoiceControllerTest.kt`, `ChatViewModelVoiceTest.kt`, new `OmniSttTest.kt`, `OmniTtsTest.kt`

**Interfaces:**
- Consumes: Task 4 FFI (`ModelSlot.transcribe`, `ModelSlot.speak`, `TurnConfig.audioPath`).
- Produces: `VoiceChatHost.submitFromVoice(text, audioPath)`; `LauncherSettings.voiceName`.

- [ ] **Step 1: Failing tests:** `OmniSttTest.writesWavAndReturnsTranscript` (fake slot returns `"Set a timer for 10 minutes."`; the WAV header says 16000 Hz mono 16-bit and `lastWav` exists); `OmniSttTest.blankTranscriptIsEmpty` (slot returns `"  "` → `Transcript("")`, so the existing "didn't catch that" path runs); `OmniTtsTest.oneChunkPerSentence`; `ChatViewModelVoiceTest.voiceTurnPassesAudioPath`; `VoiceControllerTest` card yes/no still decided by `SpokenPhrases` on the transcript and never submits a turn.
- [ ] **Step 2:** `./gradlew :app:testDebugUnitTest` → new tests FAIL.
- [ ] **Step 3:** Implement and delete; `scripts/check-kotlin-imports.sh`.
- [ ] **Step 4:** `./gradlew :app:testDebugUnitTest` → PASS; `./gradlew :app:assembleDebug` builds.
- [ ] **Step 5:** Commit: `Voice: LFM3-Omni hears and speaks; remove Moonshine, Supertonic and the system fallback`.

### Task 7: Voice and images only with Omni

**Files:**
- Modify: `ui/chat/HomeScreen.kt` and the bubble UI (`platform/bubble/`): hide the mic when the active model has no `projector`, and show `Voice needs LFM3 Omni.` with a `Model settings` link (`TurnAction.OPEN_PHONE_BRAIN_SETTINGS`)
- Modify: `platform/attach/AttachmentTurn.kt` (`NO_VISION = "To look at pictures and scans I need LFM3 Omni. You can switch in Model settings."`)
- Modify: `FEATURES.md` (voice and photos lines)
- Test: `ChatViewModelVoiceTest.kt` / `BubbleControllerTest.kt`

- [ ] **Step 1: Failing tests:** `micHiddenWithoutOmni` (active model `qwen3_5_2b` → `micVisible == false`, note shown); `micShownWithOmni`; `pictureWithoutOmniSaysSwitch` (`AttachmentTurn` emits `Failed(NO_VISION…)` with the new text).
- [ ] **Step 2–4:** run `./gradlew :app:testDebugUnitTest` → FAIL, implement, → PASS.
- [ ] **Step 5:** Commit: `UI: voice and photos need LFM3 Omni`.

### Task 8: On the phone

- [ ] **Step 1:** Tell the owner before using the phone. Build and install with `scripts/build-core-android.sh` and `./gradlew :app:installDebug`; check NovaAgent is on screen before every tap.
- [ ] **Step 2:** Download LFM3 Omni in Model settings; confirm both files verified and the Moonshine/Supertonic folders gone (`run-as com.prajanova.agent ls files/voice`).
- [ ] **Step 3:** Silent checks (media volume muted at night): voice "hi", "what is the time", "turn on the torch", "save a note buy milk"; check the transcript shows in chat, the right tool runs, the reply speaks (log `NovaTiming`), and barge-in stops it. Spoken "no" on a confirm card cancels it.
- [ ] **Step 4:** Attach the receipt photo in chat; reply has the total.
- [ ] **Step 5:** Record warm timings and app PSS after the first reply (`dumpsys meminfo com.prajanova.agent`) in the PR description; tell the owner the phone is free.
