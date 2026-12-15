# Phone Brain Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans. Steps use checkbox (`- [ ]`) syntax. Builders: agy or Claude subagents; Claude coordinates.

> **Revised 2026-12-15 (owner): Qwen3 1.7B only, on LiteRT-LM (GPU, CPU fallback). Drop Gemma, llama.cpp and model switching. Router = local parser → Qwen. Keep the model loaded in the foreground. Tasks 2–3 simplify accordingly; Task 1 is done (llm-bench 3310508).**

> **Owner 2026-12-15: Phone brain replies in English only (Qwen 1.7B Hindi quality too low).**

**Goal:** On-device Gemma 3 1B and Qwen3 1.7B become Draco's default brain, routed per task, with new Draco-native tools (find/read files, device info, Shizuku toggles). agy becomes an optional "Cloud agent".

**Architecture:**
- A `LocalLlm` interface wraps the chosen runtime (decided by Task 1's speed test).
- `PhoneBrain` routes each turn: local parser → Gemma (chat) → Qwen (tools / non-English).
- It emits the existing `TurnEvent`s, so the chat UI, cards and voice work unchanged.
- Tool calls go through the existing `ToolRegistry` → `ToolExecutor` → confirm cards.

**Tech Stack:** Kotlin, coroutines, LiteRT-LM or llama.cpp (JNI) per Task 1, the existing `ModelManager` (from Phase 3 Task 1), Shizuku API (`dev.rikka.shizuku:api`).

**Spec:** `docs/superpowers/specs/2026-12-15-phone-brain-design.md`

## Global Constraints

- Package `dev.draco.launcher`; minSdk 31; compileSdk/targetSdk 36; JDK 17; arm64-v8a; no DI framework.
- Models are never bundled. They're downloaded via `ModelManager` with a pinned SHA-256.
- Only one model is loaded at a time. Loading is lazy on the first agent message. The model unloads after 2 min in the background.
- **Targets (S22 Ultra, warm):** first token < 1.0 s for a short question; Gemma ≥ 15 tok/s, Qwen ≥ 10 tok/s.
- **Safety:**
  - `toggle`, `message`, `call` and `delete_note` always show a Confirm card (Cancel primary, 600 ms guard).
  - `find_files`, `read_file` and `device_info` are read-only, limited to shared storage via the existing canonical path gate, and run without a card.
- agy code stays. `Brain` becomes `{ PHONE (default), AGY }`. AGY is visible only when enabled in Settings. Stored AUTO / ON_DEVICE migrate to PHONE.
- No regressions: all existing tests pass.

## Review Focus

1. A model outputs malformed or partial tool-call JSON → treated as text, or retried once with Qwen; never executes a half-parsed call. (Task 4)
2. A tool call from a small model that hallucinates a tool or arguments → validated by `ToolRegistry`; invalid calls are shown as "I couldn't do that", never executed. (Task 4)
3. Low memory / model load failure / model not downloaded → a clear card ("Download the phone brain in Settings"), not a crash. The launcher stays responsive. (Tasks 2 and 5)
4. Switching models mid-conversation → the context is carried over and the previous model is unloaded with no leak. (Task 3)
5. A Hindi/Hinglish request → goes to Qwen like any other; the answer comes back in English (owner 2026-12-15: English only). (Task 3)

---

### Task 1: Speed test spike (throwaway; decides the runtime)

**Goal:** measure LiteRT-LM vs llama.cpp for Gemma 3 1B (instruct) and Qwen3 1.7B (instruct) on the S22 Ultra (adb serial `R5CW41X50ZT`).
- Build a **separate debug-only benchmark app module** (`:llmbench`) or an instrumented screen.
  - It loads a model file pushed to `/sdcard/Download/llm/` via adb.
  - It runs a fixed 200-token prompt 3×, then logs load ms, time to first token in ms, and decode tok/s (CPU and GPU where the runtime supports it).
  - It also runs one tool-calling prompt per model and logs the raw output.
- Use official sources for model files:
  - LiteRT-LM: `litert-community` on Hugging Face (`.litertlm`/`.task`)
  - llama.cpp: official GGUF (Q4_K_M) from the model owners or ggml-org
  - Record exact repos, files, sizes and SHA-256.
- **Report** a table and a recommendation using the spec's pick rule. **Don't merge the benchmark module into the app.** Keep it on its own branch.
- **Device safety:** install only the benchmark APK and push model files. Don't change settings, permissions or the default home app.

### Task 2: LocalLlm runtime + model catalog

**Files:**
- Create: `brain/llm/LocalLlm.kt` (interface), `brain/llm/<Runtime>Llm.kt`
- Modify: `voice/models/VoiceModels.kt` → generalize to a model catalog, adding `LLM_GEMMA3_1B`, `LLM_QWEN3_1_7B` with pinned URLs and SHA-256 from Task 1
- Modify: `app/build.gradle.kts`

**Interfaces:**
- `interface LocalLlm`, with:
  - `suspend fun load(dir: File)`
  - `fun generate(prompt: String, maxTokens: Int, stop: List<String>): Flow<String>`, a token stream that is cancellable
  - `fun unload()`
  - `val loaded: Boolean`
- `class ModelSlot(manager, factory)`: holds at most one loaded model, swaps on demand, unloads after 2 min backgrounded.
- [ ] Tests (with a fake runtime):
  - only one model is loaded
  - a swap unloads the previous model
  - cancelling generation stops the token flow
  - a load failure gives a typed error
- [ ] Commit `Local LLM runtime and model slot`

### Task 3: PhoneBrain router + prompts

**Files:** Create `brain/PhoneBrain.kt`, `brain/Router.kt`, `brain/Prompts.kt`; Modify `agent/AgentEngine.kt` (Brain.PHONE path), `settings/*` (Brain migration)

**Interfaces:**
- `object Router { fun pick(input: String, history: List<ChatTurn>): Pick }`, where `Pick` is `LOCAL_PARSER`, `GEMMA` or `QWEN`:
  - action verbs and tool-shaped requests → QWEN
  - Devanagari or a Hinglish lexicon hit → QWEN
  - else GEMMA
- `PhoneBrain.run(turnId, input, history): Flow<TurnEvent>`:
  - streams `TextDelta`s
  - Gemma's reply containing an action intent, or empty or garbled → one retry on Qwen
  - uses the chat templates of each model (Gemma `<start_of_turn>`, Qwen ChatML with `<tool_call>` JSON)
  - Qwen gets the tool schema from `ToolRegistry` plus the new tools
- [ ] Tests:
  - router table (English chat → GEMMA; "set an alarm…" → QWEN; "मेरी बैटरी कितनी है" → QWEN; "kal 7 baje alarm laga do" → QWEN)
  - retry-once logic
  - the history carry
  - Brain migration AUTO/ON_DEVICE → PHONE
- [ ] Commit `Phone brain router`

### Task 4: Tool calling for local models

**Files:** Create `brain/ToolCallParser.kt`; Modify `PhoneBrain.kt` (tool loop: model → call → ToolExecutor/cards → result fed back → final answer, max 3 tool rounds)
- Parse Qwen `<tool_call>{"name":…,"arguments":{…}}</tool_call>` and a plain JSON fallback.
- Validate with `ToolRegistry.validate`.
- An invalid or hallucinated tool returns "I couldn't do that", and the call is never executed.
- Confirm-required tools go through the existing VM ToolRequest cards: reuse the MCP path's `TurnEvent.ToolRequest` with a `CompletableDeferred` reply.
- [ ] Tests:
  - valid call → executed → result fed back
  - malformed JSON → text
  - an unknown tool → refusal
  - the confirm-required tool waits on a card
  - a 3-round cap
  - cancel mid-tool
- [ ] Commit `Local model tool calling`

### Task 5: Draco-native tools

**Files:**
- Create: `agent/tools/FindFiles.kt`, `agent/tools/ReadFile.kt`, `agent/tools/DeviceInfo.kt`, `agent/tools/Toggle.kt` (Shizuku)
- Modify: `ToolRegistry`, `ToolExecutor`, `AndroidManifest.xml` (Shizuku provider/permission)
- `find_files`:
  - MediaStore queries, or a walk of the shared-storage folders, newest first, top 10, behind the canonical gate
  - results → `ResourceLink`-like file cards
- `read_file`: text, md and PDF text (via `PdfRenderer` → no text; use a light text extractor or PDFBox-Android; the builder decides and notes the APK size), ≤ 8 000 chars.
- `device_info`: BatteryManager, StatFs, WifiManager (SSID only with permission).
- `toggle`:
  - Shizuku `newProcess`/binder wrappers for `svc wifi|bluetooth|data` and `cmd uimode night`
  - Confirm card always
  - no Shizuku → open the settings page
- [ ] Tests for each (fakes for MediaStore/Shizuku). Commit `Draco-native phone tools`

### Task 6: Settings + brain picker + downloads UI

- Settings → **Phone brain**:
  - download/delete the two models with sizes and progress
  - a "Fast mode (Gemma only)" toggle
  - the model in use
- Brain picker shows Phone, plus Cloud agent when enabled. The Agent setup checklist moves under "Cloud agent (optional)".
- [ ] VM tests. Screenshots on the phone. Commit `Phone brain settings`

### Task 7: On-phone check

- [ ] Download both models on the S22.
- [ ] Measure from DracoTiming:
  - first word for "what's the capital of France" (Gemma)
  - "set a timer for 1 minute" (local parser)
  - "find my latest PDF" (Qwen + find_files)
  - "मेरी बैटरी कितनी है" (Qwen + device_info)
  - "turn off wifi" (Confirm card; tap **Cancel** only)
- [ ] Report the numbers and screenshots. Commit any fixes.
