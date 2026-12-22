Note: paths in this document predate the workspace layout (core/crates/X and core/crates/adapters/X are now packages/X, android/ is apps/android/).

# Layered core + llama.cpp, LiteRT-LM removed: Implementation Plan

> Note (2026-12-22): the `experiments/` folder named in this document was deleted after the work was merged; the probe code is in git history (commits d9c34fc, 19bad62, 90e084a).

> **For agentic workers:** In this repo `agy` writes the code (AGENTS.md); Claude reviews each task, builds, and tests on the S22. Steps use checkbox (`- [ ]`) syntax for tracking. One task at a time, one commit per task, on branch `llamacpp-core` in one worktree.

**Goal:** Put every swappable piece of the Rust core behind a port, run models through llama.cpp in Rust, and delete LiteRT-LM, in one project.

**Architecture:** New `nova-ports` crate holds only traits. `nova-brain` depends on ports, policy and types only. Adapters (`runtime-llamacpp`, `runtime-hosted`, `format-qwen`, `source-hf`) are crates under `core/crates/adapters/`. `nova-ffi` is the only crate that picks adapters, in `compose.rs`. A test reads `cargo metadata` and fails on any edge outside the rules.

**Tech Stack:** Rust (workspace in `core/`), llama.cpp pinned at `8fc9d4a` (binding chosen in Task 2), `cargo-ndk` for arm64-v8a, UniFFI 0.33, Kotlin/Compose, Python `jinja2` (golden-file generation only, not a runtime dependency).

**Spec:** `docs/superpowers/specs/2026-12-22-layered-core-llamacpp-design.md`

## Global Constraints

- Rust: `cargo fmt`, `cargo clippy -D warnings`, `cargo test` must pass before review (AGENTS.md). Run from `core/` with `PATH` including `~/.rustup/toolchains/stable-aarch64-apple-darwin/bin`.
- Kotlin: `cd android && ./gradlew :app:testDebugUnitTest --offline -q` passes at the end of every task that touches `android/`.
- Any rule that decides whether something runs, asks or is refused lives in `nova-policy` and nowhere else.
- No new dependencies except those in `docs/migration/rust-core.md` section 8; Task 1 adds llama.cpp (and the binding the spike picks) to that list and removes LiteRT-LM before any other code lands.
- Never print or commit `.env`, keys, model files (`*.gguf`, `*.litertlm`), `*.aar` or `.avm.json`.
- Always write "NovaAgent" in the app. Replies are English only.
- Move code without editing its logic in Tasks 3 to 5: tests are unchanged except for `use` paths.
- Phone: check NovaAgent is on screen before every tap; never tap Allow, Always or "Do it"; Deny or Cancel only; one agent on the Galaxy S22 Ultra at a time, and tell the owner before and after.
- Layer rules: `nova-brain` -> {`nova-types`, `nova-policy`, `nova-ports`}; adapters -> {`nova-types`, `nova-ports`, own libs}; only `nova-ffi` -> adapters.
- Defaults pending owner answers (spec, "Owner decisions needed"): vision dropped for this release; Q4_0 default unless Task 2 says otherwise; last LiteRT commit tagged `pre-llamacpp`.

## Review Focus

1. **Cancel, then ask again at once:** the next `generate` after a cancelled one works and the old stream emits nothing more. Pinned in Task 6 (`cancel_then_generate_immediately`).
2. **Prompt longer than the context:** returns the existing too-long error, never aborts the process. Task 6 (`prompt_over_context_is_an_error`).
3. **Truncated or corrupt `.gguf`:** `LoadFailed` with a readable reason; the app stays usable; the file is not marked verified. Tasks 6 and 8 (`corrupt_gguf_is_load_failed`, `partial_download_is_not_ready`).
4. **Low free memory at load:** the memory gate refuses before llama.cpp allocates. Task 5 (`gate_runs_before_load`).
5. **Emoji and split multi-byte characters across token pieces:** streamed text is valid UTF-8 and equals the full detokenised text. Task 6 (`utf8_split_across_pieces_is_joined`).
6. **OpenCL fails to start:** loads on CPU and reports backend `CPU`. Task 6 (`gpu_init_failure_falls_back_to_cpu`).
7. **Image attached:** `LlmError::NoVision` before any work. Task 6 (`images_are_refused`).

---

### Task 1: Rules first (docs only)

**Files:**
- Modify: `AGENTS.md`, `docs/migration/rust-core.md` (sections 1, 8, 10), `README.md` (requirements line), `FEATURES.md` if it names LiteRT-LM.

- [ ] **Step 1:** In `AGENTS.md` "Code": replace the dependency exception list so it names llama.cpp (and the binding from Task 2 once known; write "llama.cpp binding (Task 2)" for now) and drops LiteRT-LM. Add an "Owner decisions" line dated 2026-12-22: runtime is llama.cpp in the Rust core; LiteRT-LM removed; layers and rules as in the spec; vision paused.
- [ ] **Step 2:** In `docs/migration/rust-core.md`: section 1 picture and section 8 dependency list say llama.cpp, not LiteRT-LM; add `nova-ports` and the adapter crates to the crate table in section 4 with the layer rules.
- [ ] **Step 3:** Run `grep -rniE 'litert' AGENTS.md docs/migration README.md FEATURES.md`. Expected: only historical notes that say "removed" remain.
- [ ] **Step 4:** Commit `Docs: llama.cpp in the Rust core replaces LiteRT-LM (rules first)`.

### Task 2: Spike, llama.cpp from Rust on the phone (Claude runs the phone steps)

**Files:**
- Create: `experiments/2026-12-22-llamacpp-rust-spike/` (own `Cargo.toml`, not a workspace member), `docs/superpowers/specs/2026-12-22-llamacpp-spike-results.md`.

**Interfaces:**
- Produces: a written decision for later tasks: binding (`llama-cpp-2` crate or own C-API binding), GPU backend flags, default quantisation (Q4_0 or Q4_K_M), measured peak memory with a 4,096-token context.

- [ ] **Step 1:** Build a small CLI (`probe --model <gguf> --prompt <text> --ctx 4096 --gpu on|off`) that loads a model, generates 64 tokens with streaming output and prints tokens/s and the process's peak RSS. Try `llama-cpp-2` first with an OpenCL build; if its build for `aarch64-linux-android` cannot enable OpenCL, write the minimum C-API binding (`llama_model_load_from_file`, `llama_init_from_model`, `llama_decode`, sampler chain, `llama_token_to_piece`) through `cc`/`cmake` against llama.cpp `8fc9d4a`.
- [ ] **Step 2:** Build with `cargo ndk -t arm64-v8a build --release` from the spike folder. Expected: a `probe` binary for arm64.
- [ ] **Step 3 (Claude):** Push to `/data/local/tmp/llama/probe`, run with `Qwen3.5-4B-Q4_0.gguf` and `Qwen3.5-4B-Q4_K_M.gguf`, GPU on and off, as in `~/bench-llamacpp/run-gpu.sh`. Record speed and peak memory (RSS plus `MemAvailable` drop).
- [ ] **Step 4 (Claude):** Run 10 fixed NovaAgent prompts (5 plain, 5 needing a tool) on both quantisations; note which produce a well-formed tool call. Write results and the decisions to the results doc.
- [ ] **Step 5:** Gate: continue only if GPU decode is at least 7 tok/s and memory is under 4.5 GB at 4,096 context. Otherwise stop and tell the owner. Commit `Spike: llama.cpp from Rust on the S22`.

### Task 3: `nova-ports` and the layer test

**Files:**
- Create: `core/crates/nova-ports/{Cargo.toml,src/lib.rs}`, `core/crates/nova-layers/{Cargo.toml,tests/layers.rs}` (test-only crate).
- Modify: `core/Cargo.toml` (members), `core/crates/nova-brain/{Cargo.toml,src/llm.rs,src/turn.rs,src/lib.rs}`, `core/crates/nova-ffi/src/lib.rs` (delete duplicated trait definitions; use the ports).

**Interfaces:**
- Produces (all in `nova_ports`, depend only on `nova-types`):
  - `trait TokenSink { fn on_chunk(&self, chunk: String); }`
  - `trait TurnListener { fn on_event(&self, event: TurnEvent); }` and `trait PhoneHost` exactly as in `turn.rs` today
  - `trait SlotHost` exactly as in `llm.rs` today
  - `struct LoadOptions { context_tokens: u32, cpu_only: bool, threads: u32 }`
  - `struct GenOptions { max_tokens: u32, temperature: f32, top_k: u32, top_p: f32, stop: Vec<String> }`
  - `struct RuntimeInfo { backend: String, model_bytes: u64, kv_bytes: u64, max_context: u32 }`
  - `trait ModelRuntime: Send + Sync { fn load(&self, path: &str, opts: LoadOptions) -> Result<(), LlmError>; fn is_loaded(&self) -> bool; fn info(&self) -> Option<RuntimeInfo>; fn generate(&self, gen_id: u64, prompt: &str, opts: GenOptions, sink: Arc<dyn TokenSink>) -> Result<(), LlmError>; fn cancel(&self, gen_id: u64); fn unload(&self); }`
  - `struct Prompt { text: String, stop: Vec<String> }`, `struct Reply { text: String, thinking: String, tool_calls: Vec<ToolCall> }`
  - `trait ChatFormat: Send + Sync { fn id(&self) -> &'static str; fn render(&self, req: &LlmRequest) -> Prompt; fn parse(&self, raw: &str) -> Reply; }`
  - `trait ModelSource` mirroring today's `nova-net` model functions (`probe_size`, `install_llm_model`) with the same argument and error types.
  - `LlmError` lives in `nova-types` (move it there from wherever it is if needed).

- [ ] **Step 1: Write the failing test** `core/crates/nova-layers/tests/layers.rs::layer_rules_hold`: run `cargo metadata --format-version 1`, build the workspace dependency edges, assert (a) `nova-brain` depends only on `nova-types`, `nova-policy`, `nova-ports`, (b) no adapter crate depends on `nova-brain` or another adapter, (c) only `nova-ffi` depends on adapters, (d) `nova-ports` depends only on `nova-types`. Add `layers_test_catches_a_bad_edge`: the same checker run on a hand-written edge list with `nova-brain -> runtime-hosted` returns an error naming that edge.
- [ ] **Step 2:** Run `cargo test -p nova-layers`. Expected: FAIL (`nova-ports` missing, brain depends on `nova-net`).
- [ ] **Step 3:** Create `nova-ports` with the interfaces above. Move the trait definitions out of `nova-brain` and delete the copies in `nova-ffi`; brain and ffi `use nova_ports::*`. Keep `nova-brain` depending on `nova-net` only if still needed for non-model code; otherwise remove; if a rule still fails, list the remaining edge in the commit message and fix in Task 4.
- [ ] **Step 4:** Run `cargo test --workspace && cargo clippy --workspace --all-targets -- -D warnings && cargo fmt --check`. Expected: all pass (layer test may still fail only on edges that Task 4 removes; if so mark it `#[ignore = "fixed in task 4"]` with that exact reason and un-ignore in Task 4).
- [ ] **Step 5:** Commit `Core: nova-ports and the layer test`.

### Task 4: Move adapters out, split `turn.rs` (no behaviour change)

**Files:**
- Create: `core/crates/adapters/runtime-hosted/` (from `nova-net/src/hosted_llm.rs`), `core/crates/adapters/source-hf/` (from `nova-net/src/{models.rs,hf_catalog.rs,resumable_fetch.rs}`), `core/crates/nova-brain/src/turn/{mod.rs,loop_.rs,tools.rs,confirm.rs,taint.rs,history.rs}`.
- Modify: `core/Cargo.toml`, `nova-net/{Cargo.toml,src/lib.rs}` (keeps `brave_search`, `page_fetch`), `nova-ffi/{Cargo.toml,src/net.rs}` (depend on the adapters).

**Interfaces:**
- Consumes: ports from Task 3.
- Produces: `runtime_hosted::HostedRuntime: ModelRuntime`, `source_hf::HfSource: ModelSource`; `nova_brain::turn` public items unchanged.

- [ ] **Step 1:** Un-ignore `layer_rules_hold` (it is the failing test for this task). Run it. Expected: FAIL on `nova-brain -> nova-net`.
- [ ] **Step 2:** Move the files; implement the port traits on the moved types without changing their logic; split `turn.rs` by responsibility using the names above, keeping every public item at `nova_brain::turn::*` through `pub use`.
- [ ] **Step 3:** Run `cargo test --workspace` before and after: the set of passing test names must be identical (`cargo test --workspace -- --list` diff is empty apart from moved paths). Expected: all pass, `layer_rules_hold` passes.
- [ ] **Step 4:** Clippy and fmt as in the Global Constraints. Commit `Core: adapters in their own crates, turn.rs split`.

### Task 5: ModelRuntime drives the slot; compose root; no Kotlin engine callback

**Files:**
- Modify: `nova-brain/src/llm.rs` (slot calls `ModelRuntime` instead of the host `ModelEngine`), `nova-ffi/src/{lib.rs,compose.rs (new)}`, `nova-ffi/Cargo.toml` (`[features] runtime-llamacpp, runtime-hosted`).
- Create: `core/crates/adapters/runtime-fake/` (test double).

**Interfaces:**
- Consumes: `ModelRuntime`, `SlotHost` (Task 3).
- Produces: `nova_ffi::compose::build_runtime(features) -> Arc<dyn ModelRuntime>`; UniFFI no longer exports the host `ModelEngine` callback interface.

- [ ] **Step 1: Write failing tests** in `nova-brain/src/llm.rs` tests: `gate_runs_before_load` (a `FakeRuntime` that panics in `load`; `SlotHost::gate` returns `LlmError::OutOfMemory`; assert the slot returns that error and `load` was never called), `slot_calls_runtime_unload_on_evict`, `info_feeds_the_memory_estimate` (fake `info()` with `kv_bytes` 400 MB raises `memory_need`).
- [ ] **Step 2:** Run `cargo test -p nova-brain llm::`. Expected: FAIL (slot still takes the host engine).
- [ ] **Step 3:** Switch the slot to `Arc<dyn ModelRuntime>`; build `LoadOptions` from `PhoneHost::options()` (`context_tokens`, `cpu_only` from the existing `cpu` flag). In `compose.rs` select `runtime-fake` when no runtime feature is on (so `cargo test` works), `HostedRuntime` for the hosted model, `LlamaRuntime` once Task 7 lands.
- [ ] **Step 4:** Run `cargo test --workspace` and the layer test. Expected: pass. Do not touch Kotlin yet: keep the generated bindings building by leaving a no-op `ModelEngine` callback interface in `nova-ffi` for exactly one task; Task 9 deletes it.
- [ ] **Step 5:** Commit `Core: slot runs through ModelRuntime, compose root`.

### Task 6: `format-qwen` (ChatFormat for Qwen 3.5)

**Files:**
- Create: `core/crates/adapters/format-qwen/{Cargo.toml,src/lib.rs,tests/golden.rs,tests/fixtures/*.txt}`, `scripts/gen-chat-goldens.py`.
- Modify: `nova-brain` turn code to render with `ChatFormat` and parse with `ChatFormat::parse`.

**Interfaces:**
- Consumes: `ChatFormat`, `Prompt`, `Reply` (Task 3), the tolerant parser in `nova-brain/src/tool_call_parser.rs` (move the generic parts to this crate if the layer rules need it).
- Produces: `format_qwen::QwenFormat: ChatFormat` with `id() == "qwen3.5"`.

- [ ] **Step 1:** `scripts/gen-chat-goldens.py`: read `tokenizer.chat_template` from the Qwen3.5 GGUF metadata (the spike's file), render with `jinja2` the 6 conversations (plain, system, tools, tool call, tool result, thinking on and off) to `tests/fixtures/<name>.txt`, one expected prompt per file. Commit the fixtures, not the model.
- [ ] **Step 2: Write failing tests** in `tests/golden.rs`: `renders_plain_chat`, `renders_system_prompt`, `renders_tool_list`, `renders_tool_call_and_result`, `renders_thinking_off`, each comparing `QwenFormat.render(&req).text` to its fixture byte for byte; `parse_extracts_tool_call` (raw text with one tool call yields one `ToolCall` with the same name and arguments the old parser produced), `parse_strips_thinking`, `parse_plain_text_has_no_tool_calls`.
- [ ] **Step 3:** Run `cargo test -p format-qwen`. Expected: FAIL (no crate).
- [ ] **Step 4:** Implement `QwenFormat` to match the fixtures; `render().stop` holds the model's end-of-turn markers; `parse` reuses the existing tolerant parser and think filter.
- [ ] **Step 5:** Brain renders with `ChatFormat` before `ModelRuntime::generate` and parses after; existing turn tests keep passing with a `FakeFormat` that mimics the old pass-through.
- [ ] **Step 6:** Full Rust checks. Commit `Core: Qwen chat format with golden tests`.

### Task 7: `runtime-llamacpp`

**Files:**
- Create: `core/crates/adapters/runtime-llamacpp/{Cargo.toml,build.rs (if own binding),src/{lib.rs,backend.rs,stream.rs}}`.
- Modify: `core/crates/nova-ffi/Cargo.toml` (feature `runtime-llamacpp`, default on for Android builds), `scripts/build-core-android.sh` (OpenCL and KleidiAI flags from the spike).

**Interfaces:**
- Consumes: `ModelRuntime`, `LoadOptions`, `GenOptions`, `RuntimeInfo`, `TokenSink` (Task 3), the binding choice from Task 2.
- Produces: `runtime_llamacpp::LlamaRuntime::new() -> Self` implementing `ModelRuntime`; a private `trait Backend` (decode, sample, token_to_piece, free) so the streaming and cancel logic is testable without a model.

- [ ] **Step 1: Write failing tests** against a `FakeBackend`: `images_are_refused` (request path returns `LlmError::NoVision` when the caller passes images through the slot), `prompt_over_context_is_an_error` (prompt of ctx+1 tokens returns the too-long error and the backend is never asked to decode), `cancel_then_generate_immediately` (cancel after 3 tokens; the sink receives no further chunk; a new `generate` yields its full output), `utf8_split_across_pieces_is_joined` (backend pieces `[0xF0,0x9F]` then `[0x98,0x80]` stream as one chunk `"😀"`), `stop_string_ends_the_stream` (stop `"</s>"` is not emitted and generation stops), `gpu_init_failure_falls_back_to_cpu` (backend GPU init errors; `info().backend == "CPU"`), `corrupt_gguf_is_load_failed` (backend load error yields `LlmError::LoadFailed` with the file name and a reason).
- [ ] **Step 2:** `cargo test -p runtime-llamacpp`. Expected: FAIL.
- [ ] **Step 3:** Implement `LlamaRuntime` over `Backend`; the real backend uses the binding from Task 2 with `n_gpu_layers = 99` when GPU is allowed, sampler chain top-k, top-p, temperature (greedy when 0); one model, one context; `info()` returns the model buffer size and KV size the library reports.
- [ ] **Step 4:** Add `#[ignore]` integration test `real_model_answers_hello` reading `NOVA_TEST_GGUF`; run on the Mac with Q4_0 on CPU: `NOVA_TEST_GGUF=... cargo test -p runtime-llamacpp -- --ignored`. Expected: non-empty answer.
- [ ] **Step 5:** `scripts/build-core-android.sh`. Expected: `android/app/src/main/jniLibs/arm64-v8a/libnova_ffi.so` rebuilt. Commit `Core: llama.cpp runtime adapter`.

### Task 8: GGUF catalog, downloads, memory numbers (Kotlin + `source-hf`)

**Files:**
- Modify: `android/app/src/main/java/com/prajanova/agent/core/{LlmModel.kt,LlmModels.kt,ModelRegistry.kt,MemoryGate.kt}`, `ui/models/*` strings that say `.litertlm`, tests `ModelRegistryTest.kt`, `PhoneBrainSettingsTest.kt`, `MemoryGateTest.kt`.
- Modify: `source-hf` (accept `.gguf` links only; keep SHA-256 and resume).

**Interfaces:**
- Consumes: `ModelSource` (Task 3); spike results for the default file and its SHA-256, size and measured memory.
- Produces: `BuiltInModels.QWEN35_4B` (default, GGUF URL pinned by commit, `minTotalRamGb = 8`, `memoryBytes` from the spike plus margin) and `BuiltInModels.QWEN` (Qwen3 1.7B GGUF); `LlmModel.vision` is always false for now.

- [ ] **Step 1: Write failing tests:** `ModelRegistryTest.only_gguf_links_are_accepted` (a `.litertlm` link returns `AddResult.Invalid`), `ModelRegistryTest.default_is_qwen35_4b_gguf`, `LlmModelsTest.partial_download_is_not_ready` (a `.part` or a file whose size mismatches the marker is `Missing`, not `Ready`), `MemoryGateTest.qwen35_need_uses_measured_peak`.
- [ ] **Step 2:** Run the four tests with `./gradlew :app:testDebugUnitTest --tests '*ModelRegistryTest' --tests '*LlmModelsTest' --tests '*MemoryGateTest' --offline -q`. Expected: FAIL.
- [ ] **Step 3:** Update catalog and registry; remove `ModelMarketplace` entries that have no GGUF yet (keep an empty list rather than dead entries); on first launch delete `files/voice/llm_*` folders whose file ends in `.litertlm` and show the existing one-line notice component with "NovaAgent now runs models with llama.cpp. Download Qwen3.5 4B to continue."
- [ ] **Step 4:** Run all Kotlin unit tests. Expected: pass. Commit `Android: GGUF model catalog`.

### Task 9: Delete LiteRT-LM

**Files:**
- Delete: `android/app/src/main/java/com/prajanova/agent/host/llm/{LiteRtEngine.kt,NativeTools.kt}`, `android/app/src/test/java/com/prajanova/agent/host/llm/LiteRtEngineTest.kt`, the LiteRT `libs.versions.toml` entry and `implementation(libs.litertlm.android)` in `android/app/build.gradle.kts`, `core/crates/nova-ffi` no-op `ModelEngine` callback from Task 5.
- Modify: `core/LocalLlm.kt` and its users (`PhoneBrain.kt`, `ModelSlot.kt`, `ChatViewModel.kt`) so Kotlin keeps only options and error types; `AndroidManifest.xml` adds `<uses-native-library android:name="libOpenCL.so" android:required="false"/>`; settings text that mentions LiteRT or speculative decoding.

**Interfaces:**
- Consumes: the compose root (Task 5) now owning the runtime; `PhoneHost.options()` still supplies `LlmOptions`.
- Produces: no Kotlin class implements a model engine.

- [ ] **Step 1: Write failing test:** `ModelSlotTest` rewritten to drive the Rust slot through the generated bindings with a fake runtime feature, `slot_loads_and_generates_through_rust` (asserts a streamed reply arrives and `backend` reads `"CPU"`); and a source check `scripts/check-kotlin-imports.sh` extended to fail on any `com.google.ai.edge.litertlm` import.
- [ ] **Step 2:** Run both. Expected: FAIL.
- [ ] **Step 3:** Delete the listed files, regenerate bindings, fix compile errors by removing dead paths only (no new behaviour).
- [ ] **Step 4:** `grep -rniE 'litert|litertlm' android core scripts --include='*' -l | grep -v build/`. Expected: no output except docs that say "removed".
- [ ] **Step 5:** `./gradlew :app:testDebugUnitTest --offline -q` and `./gradlew :app:assembleDebug --offline -q`. Expected: pass; APK size drops. Commit `Android: delete LiteRT-LM`.

### Task 10: Phone test and benchmark (Claude, not agy)

**Files:**
- Create: `docs/superpowers/specs/2026-12-22-llamacpp-phone-results.md`.

- [ ] **Step 1:** Tell the owner the S22 is in use. Install the debug APK; download Qwen3.5 4B in the app.
- [ ] **Step 2:** Send "Say hello in one word", then the 10 fixed prompts from Task 2 (Deny on every confirm card). Record backend, time to first token, decode speed, peak memory (`dumpsys meminfo`), and whether each tool call parsed.
- [ ] **Step 3:** Pull the app to the background with a voice bubble turn; confirm chat and bubble still share one history.
- [ ] **Step 4:** Compare with the LiteRT numbers (43 prefill, 9.6 decode, 5.9 GB) and the Task 2 targets. Write results. Tell the owner the phone is free.
- [ ] **Step 5:** If a target fails, stop and report; do not merge. If it passes: `git tag pre-llamacpp <last main commit before the branch>` and open the PR.

### Task 11: Close out

**Files:**
- Modify: `AGENTS.md` (replace "Task 2 binding" placeholder with the chosen binding), `docs/migration/rust-core.md` (status), `README.md` (requirements: default model, RAM), `docs/features/02-model-memory-requirements.md`, `docs/features/01-litertlm-native-tool-calling.md` (mark superseded), memory note `runtime-benchmark-2026-12-22.md` (decision changed).

- [ ] **Step 1:** Make the edits; run `grep -rniE 'litert' docs README.md AGENTS.md`. Expected: only "superseded" or history lines.
- [ ] **Step 2:** Commit `Docs: llama.cpp is the runtime`.

---

## Self-review notes

- Spec coverage: layers and ports (Tasks 3, 4), llama.cpp adapter (7), ChatFormat (6), downloads and catalog (8), LiteRT removal (9), phone test and rollback tag (10), AGENTS and docs (1, 11), layer test (3, 4). Image input is deliberately absent (non-goal) and covered by `images_are_refused`.
- Types: `ModelRuntime`, `ChatFormat`, `ModelSource`, `LoadOptions`, `GenOptions`, `RuntimeInfo`, `Prompt`, `Reply` are defined once in Task 3 and used with those names after.
- Tasks 4 and 9 are large moves; each has an objective check (identical passing test names; zero LiteRT references).
