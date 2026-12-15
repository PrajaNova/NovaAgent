# Phone-only Draco and a Model Registry — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Remove agy, Gemini Nano and the cloud API backends so the phone brain is Draco's only brain, and replace the single Qwen download with a registry where the owner adds any number of `.litertlm` models by link and switches between them.

**Architecture:** Deletions first, each leaving the app green (UI → engine → fallbacks). Then a model registry (DataStore JSON + encrypted tokens) with its own single-file downloader built on a resumable fetch extracted from `ModelManager`; a per-family `PromptDialect` (Qwen, Gemma) that PhoneBrain/Prompts use for tool blocks, call parsing and result wrapping; the active model wired into `ModelSlot` with a pre-load `MemoryGate`; and Settings → Phone brain rebuilt as the registry list.

**Tech Stack:** Kotlin, Jetpack Compose, coroutines/Flow, DataStore Preferences, kotlinx.serialization JSON, OkHttp, LiteRT-LM (`com.google.ai.edge.litertlm:litertlm-android`), JUnit4 + Robolectric + MockWebServer (as existing tests use).

**Spec:** `docs/superpowers/specs/2026-12-15-phone-only-models-design.md`

## Global Constraints

- Base: `main` (4f08489 + design commits). Package `dev.draco.launcher`. Phone: Galaxy S22 Ultra `R5CW41X50ZT`.
- Verify every task: `./gradlew :app:testDebugUnitTest :app:assembleDebug`, exit code checked directly. `DracoMcpServerTest.bindsLoopbackOnly` and `HomeViewModelAgentTest.streamMarkdownParsesOffMainThread` are known timing flakes: rerun alone before treating as failures (the MCP one disappears in Task 3).
- Never `git add` `.avm.json`, `.avm.json.lock`, `*.aar`, model files. `git add` only files the task changed. No push.
- Commit trailer: `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
- Phone rules: only tap Deny/Cancel on prompts; never change the default home app or device settings; no uninstalls; one builder on the phone at a time; tell the owner before and after.
- Qwen built-in entry: id `qwen3_1_7b`, name `Qwen3 1.7B`, URL `https://huggingface.co/litert-community/Qwen3-1.7B/resolve/3e71fdc616e563401dead2e0992fbf39c79390f6/Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm`, SHA-256 `2a72330b504a6596d53a2c00923c57173b10f1b83e6a541213ffec08d1fc5de8`, 977,184,032 bytes, folder `files/voice/llm_qwen3_1_7b/` (existing installs keep the file and its `.verified`).
- Added models: `https` only, path ends in `.litertlm` (query string ignored), no SHA; Ready when the downloaded size equals the server's size. A Hugging Face token is sent only to `huggingface.co`, never logged, shown masked after saving, stored encrypted.
- One active model; default Qwen. Nothing a user types leaves the phone.
- User-facing copy (exact): `Download the phone brain`; `Not enough free memory for <name> (needs about <X> GB, <Y> GB free)`; button `Use Qwen3 1.7B`; big-model download warning `This model may not fit in this phone's memory`.

## Review Focus

1. Switching or deleting the active model while a reply is streaming → the reply ends cleanly ("Stopped"/error card), the old model unloads before the new one loads, the next turn uses the new model. (Task 8 test `switchWhileGeneratingUnloadsFirst`.)
2. Removing the active added model → active falls back to Qwen; a stored active id that no longer exists reads as Qwen. (Task 5 tests `removingActiveFallsBackToQwen`, `unknownActiveIdReadsAsQwen`.)
3. Pasted links: `http://`, a page URL not ending `.litertlm`, `…/x.litertlm?download=true`, surrounding spaces, the same link twice → clear rejection or accepted as expected. (Task 5 test `addValidatesLinks`.)
4. Token leaking to other hosts, including Hugging Face's redirect to its CDN. (Task 6 test `tokenOnlySentToHuggingFace`.)
5. Server sends no `Content-Length` / connection drops mid-file / file shorter than announced → never Ready, resumes on retry. (Task 6 tests `noLengthIsNotReady`, `resumesAfterDrop`, `shortFileIsFailed`.)

---

### Task 1: Feasibility gate — Gemma 4 on LiteRT-LM on this phone

Manual, no app code kept. Decides the library version and the memory factor used in Task 8.

**Files:** none committed except the ledger note.

- [ ] **Step 1:** `git worktree add ../Android-Launcher-spike archive/llm-bench` (the throwaway bench app that loads `.litertlm` with the pinned `litertlm = 0.20.1`). Read `llmbench/src/main/java/dev/draco/llmbench/BenchActivity.kt` for how it picks the model path.
- [ ] **Step 2:** On the Mac download (public, no token) `https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm` (2,481,831,936 bytes) and `…/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm` (3,486,040,064 bytes); `adb push` each to the bench app's model location; point the bench at it.
- [ ] **Step 3:** For E2B then E4B record: loads on GPU? on CPU? load time, first token, `dumpsys meminfo` TOTAL PSS while loaded, `MemAvailable` before load. Prompt 1: "What is the capital of France?". Prompt 2: system text containing a Gemma tool declaration `<|tool>declaration:set_timer{description:<|"|>Set a timer<|"|>,parameters:{properties:{seconds:{type:<|"|>INTEGER<|"|>}},required:[<|"|>seconds<|"|>],type:<|"|>OBJECT<|"|>}}<tool|>` and user "set a timer for 2 minutes"; record the raw output (does it emit `<|tool_call>call:set_timer{seconds:120}<tool_call|>`?).
- [ ] **Step 4:** If Gemma fails to load or prompt 2 shows the special tokens were not understood: bump `litertlm` in `gradle/libs.versions.toml` (in the spike) to the newest release and repeat Step 3; then in the main repo apply the same bump as its own commit, re-run the Qwen phone checks (capital of France, battery, "turn off wifi" → Cancel) and record them.
- [ ] **Step 5:** Record in `.superpowers/sdd/phone-only/progress.md`: library version, per-model PSS, `LOAD_FACTOR = ceil(max(PSS / file size) over Qwen 977 MB→~3.0 GB and the Gemma results, to 0.1)`, `RESERVE_BYTES` (start 512 MiB), whether E4B loaded. `git worktree remove ../Android-Launcher-spike`.

---

### Task 2: Remove agy from Settings and the home screen

The engine still contains the agy path after this task, but nothing can select it.

**Files:**
- Modify: `settings/LauncherSettings.kt` (drop `Brain`, `brain`, `cloudAgent`, `brainChoices`, `alwaysAllow`), `settings/SettingsRepository.kt` (drop their keys' reads and setters; keep the keys' names in a `RETIRED_KEYS` list removed on first write so old values are cleared), `ui/home/SettingsScreen.kt` (remove Brain picker, "Cloud agent (optional)" section, Agent setup/Termux checklist, "Reset agent connection", relay health ping), `ui/home/HomeScreen.kt` + `ui/home/AgentBar.kt` (remove BrainChip and relay status), `ui/home/HomeViewModel.kt` (always runs `Brain`-less turns: pass nothing brain-related; remove `relayHealth`, `selectBrain`), `MainActivity.kt` (relay start/health hooks).
- Delete: `ui/home/AgentSetup.kt`, `ui/home/SettingsChecklistTest.kt`.
- Test: `settings/SettingsRepositoryTest.kt`, `ui/home/HomeViewModelTest.kt`.

**Interfaces:**
- Produces: `TurnEngine.run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent>` (the `brain` parameter is removed; `AgentEngine` routes every turn to the phone path).

- [ ] **Step 1: Failing tests** — `SettingsRepositoryTest.oldAgyAndCloudAgentValuesAreIgnored`: a DataStore pre-filled with `brain=AGY`, `cloud_agent=true`, `cloud_provider=TERMUX_AGY`, `always_allow={"prog:ls"}` reads as default `LauncherSettings()` and the next `setTheme(...)` removes those keys. `HomeViewModelTest.everyTurnRunsOnThePhoneBrain`: submitting text calls the fake engine's `run(turnId, input, history)`.
- [ ] **Step 2:** Run them; expect compile failure / FAIL.
- [ ] **Step 3:** Make the changes above. Delete or rewrite tests that only exercised the picker, cloud-agent toggle or migration (`setBrain`, `setCloudAgent`, brain chip).
- [ ] **Step 4:** Full verify (Global Constraints). Expected: PASS.
- [ ] **Step 5:** Commit `Remove agy from Settings and the home screen`.

---

### Task 3: Remove the agy engine path

**Files:**
- Modify: `agent/AgentEngine.kt` → keep only local parser + `PhoneTurns` routing, cancel, `setToolAwaitingApproval`, turn timing log; constructor becomes `AgentEngine(localParser, phoneBrain, clock, scope, onTurnStarted, debugLog, nanoTime)` (drop relay, token, allow-list, cwd, mcp, idle-timeout params). `TurnEvent`: delete `Permission`, `Media` only if no phone producer remains (check `PhoneBrain`/`HomeViewModel` first; keep it if used by file cards), `Thought` likewise. `TurnEngine`: delete `answerPermission`.
- Modify: `ui/home/HomeViewModel.kt` (remove permission-prompt queue/cards and `answerPermission` calls), `ui/home/AgentCardView.kt` (permission card UI), `AppGraph.kt` (drop relay manager, MCP server, ACP, relay token), `agent/ToolRegistry.kt` users only.
- Rename: `agent/AgentService.kt` → `agent/TurnService.kt` (class `TurnService`; notification text "Draco is replying"; remove the agy wake-lock), manifest entry updated.
- Delete: `agent/acp/`, `agent/relay/`, `agent/mcp/`, `agent/PermissionPolicy.kt`, `termux/`, and their tests (`AgyRealShapeTest`, `FewerPromptsPolicyTest`, `PermissionPolicyTest`, `AcpClientTest`, `RelayManagerTest`, `DracoMcpServerTest`, `PermissionPromptTest`, agy parts of `AgentEngineTest` and `HomeViewModelAgentTest`).

**Interfaces:**
- Consumes: Task 2's `TurnEngine.run(turnId, input, history)`.
- Produces: `class TurnService` with `companion fun start(context: Context)`.

- [ ] **Step 1: Failing test** — `AgentEngineTest.phoneTurnStartsTheTurnService`: `onTurnStarted` is invoked once per `run` collected; `AgentEngineTest.localParserRunsBeforePhoneBrain` kept/adapted to the new constructor.
- [ ] **Step 2:** Run; expect compile FAIL.
- [ ] **Step 3:** Make the changes. `grep -rn "acp\|relay\|Relay\|Mcp\|Permission\b\|agy" app/src` must only hit comments you then fix, and `ToolRegistry`/phone tools.
- [ ] **Step 4:** Full verify. Expected: PASS.
- [ ] **Step 5:** Commit `Remove the agy engine path`.

---

### Task 4: Remove Gemini Nano and the cloud API backends

**Files:**
- Modify: `brain/PhoneBrain.kt` (drop `fallback`, `fallbackAvailable`, `viaFallback`, `isFallbackAvailable`; `unavailable()` only emits the `Failed` cards), `agent/CommandRouter.kt` (delete if only cloud/Nano routing remains; otherwise drop `askCloud`), `agent/ModelBackend.kt`, `AppGraph.kt`, `ui/home/HomeViewModel.kt` + `AgentCardView.kt` (remove "Ask cloud" button and `canAskCloud`), `settings/LauncherSettings.kt` + `SettingsRepository.kt` (drop `cloudProvider`, `useCloud`; add their keys to `RETIRED_KEYS`), `ui/home/SettingsScreen.kt` (cloud provider + API key UI).
- Modify: `security/ApiKeyStore.kt` → `security/SecretStore.kt`: `interface SecretStore { fun get(name: String): String?; fun set(name: String, value: String?) }`, `class KeystoreSecretStore(context)` keeping the same AES/GCM Keystore scheme and prefs file `keys`; on construction delete the old `relay_token` and cloud-key entries.
- Delete: `agent/nano/`, `agent/cloud/`, their tests, `CommandRouterTest` if `CommandRouter` is deleted.

**Interfaces:**
- Produces: `SecretStore.get(name)` / `set(name, value)` (Task 5 stores tokens as `hf_token_<modelId>`).

- [ ] **Step 1: Failing tests** — `PhoneBrainTest.noModelSaysDownloadThePhoneBrain`: slot not available → single `TurnEvent.Failed("Download the phone brain", retryable = false, action = OPEN_PHONE_BRAIN_SETTINGS)`; `PhoneBrainTest.localParserStillWorksWithoutModel`: "set a timer for 1 minute" → `LocalOutcome` with `set_timer`. `SecretStoreTest.roundTripsAndClears` (Robolectric).
- [ ] **Step 2:** Run; expect FAIL/compile errors.
- [ ] **Step 3:** Make the changes; `DOWNLOAD_MESSAGE` text becomes exactly `Download the phone brain`.
- [ ] **Step 4:** Full verify. Expected: PASS.
- [ ] **Step 5:** Commit `Remove Gemini Nano and cloud API fallbacks`.

---

### Task 5: Model registry

**Files:**
- Create: `brain/models/LlmModel.kt`, `brain/models/ModelRegistry.kt`
- Test: `brain/models/ModelRegistryTest.kt`

**Interfaces:**
- Consumes: Task 4 `SecretStore`.
- Produces:
  - `enum class PromptStyle { QWEN, GEMMA; companion object { fun guess(text: String): PromptStyle } }` — `GEMMA` iff `text` contains "gemma" (case-insensitive).
  - `@Serializable data class LlmModel(val id: String, val name: String, val url: String, val style: PromptStyle, val sha256: String? = null, val sizeBytes: Long? = null, val builtIn: Boolean = false)`; `val LlmModel.folder: String` = `llm_qwen3_1_7b` for the built-in, else `llm_<id>`.
  - `object BuiltInModels { val QWEN: LlmModel; val all: List<LlmModel> }` (values in Global Constraints).
  - `class ModelRegistry(store: DataStore<Preferences>, secrets: SecretStore, newId: () -> String = { UUID…take(8) })` with `val models: Flow<List<LlmModel>>` (built-ins first, then added in insertion order), `val active: Flow<LlmModel>`, `suspend fun add(url: String, name: String?, style: PromptStyle?, token: String?): AddResult`, `suspend fun update(id: String, name: String, style: PromptStyle, token: TokenChange)`, `suspend fun remove(id: String)`, `suspend fun setActive(id: String)`, `suspend fun recordSize(id: String, bytes: Long)`, `fun token(id: String): String?`.
  - `sealed interface AddResult { data class Added(val model: LlmModel); data class Invalid(val reason: String) }`; `sealed interface TokenChange { data object Keep; data object Clear; data class Set(val value: String) }`.
  - Stored as one JSON string key `models` and a string key `active_id` in DataStore file `phone_brain_models`.

- [ ] **Step 1: Failing tests** (`ModelRegistryTest`, in-memory DataStore + fake `SecretStore`):
  - `qwenIsBuiltInAndDefaultActive` — `models.first() == [BuiltInModels.QWEN]`, `active.first().id == "qwen3_1_7b"`.
  - `addValidatesLinks` — `http://x/a.litertlm` → `Invalid`; `https://x/page` → `Invalid`; `  https://h/m/gemma-4-E2B-it.litertlm?download=true  ` → `Added` with url trimmed, name `gemma-4-E2B-it`, style `GEMMA`; same url again → `Invalid("Already added")`.
  - `styleCanBeOverridden` — `add(url, "Mine", PromptStyle.QWEN, null)` on a gemma URL keeps `QWEN`.
  - `tokenStoredEncryptedNotInJson` — after `add(..., token = "hf_abc")`, `token(id) == "hf_abc"`, secrets has `hf_token_<id>`, and the raw `models` JSON does not contain `hf_abc`.
  - `removingActiveFallsBackToQwen`; `unknownActiveIdReadsAsQwen`; `builtInCannotBeRemoved` (remove is a no-op); `updateChangesNameStyleAndToken` (Keep/Clear/Set).
- [ ] **Step 2:** Run `./gradlew :app:testDebugUnitTest --tests '*ModelRegistryTest'`; expect FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run; expect PASS. Full verify.
- [ ] **Step 5:** Commit `Model registry`.

---

### Task 6: Downloads for registry models

**Files:**
- Create: `voice/models/ResumableFetch.kt` (extracted from `ModelManager.fetchWithResume`, `parseContentRange`, `sha256Hex`), `brain/models/LlmModels.kt`
- Modify: `voice/models/ModelManager.kt` (use `ResumableFetch`; remove `LLM_QWEN3_1_7B` from `VoiceModelId`/`VoiceModels`, `readyFile`, `cancel` only if no voice caller), `ui/home/VoiceSettings.kt`, `voice/models/VoiceModels.kt` (drop `voice` filter added for Qwen)
- Test: `brain/models/LlmModelsTest.kt` (MockWebServer), existing `ModelManagerTest` stays green.

**Interfaces:**
- Consumes: Task 5 `ModelRegistry`, `LlmModel.folder`, `token(id)`, `recordSize`.
- Produces: `internal class ResumableFetch(http: OkHttpClient, io: CoroutineDispatcher)` with `suspend fun fetch(url: String, part: File, headers: Map<String, String>, onProgress: (bytes: Long, total: Long?) -> Unit): FetchResult` (`FetchResult(total: Long?)`), and `suspend fun sha256(file: File): String`.
- Produces: `class LlmModels(rootDir: File, fetch: ResumableFetch, registry: ModelRegistry, io: CoroutineDispatcher)` with `fun state(id: String): StateFlow<ModelState>` (reuses `voice.models.ModelState`), `suspend fun readyFile(id: String): File?`, `suspend fun freeSpaceOk(id: String): Boolean`, `suspend fun download(id: String)`, `suspend fun cancel(id: String)` (keeps `.part`), `suspend fun delete(id: String)`. Files: `<root>/<folder>/<file name from URL path>`, part `<root>/<folder>.part`, marker `<root>/<folder>/.verified` (contains SHA for built-ins, `size:<bytes>` for added).

- [ ] **Step 1: Failing tests** (`LlmModelsTest`):
  - `builtInVerifiesSha` — wrong body → `Failed`; right body → `Ready`, `.verified` holds the SHA.
  - `existingQwenInstallIsReady` — pre-create `llm_qwen3_1_7b/Qwen3-1.7B_dynamic_wi4b32_afp32.litertlm` + `.verified` with the SHA → `readyFile("qwen3_1_7b")` returns it with no request made.
  - `addedModelReadyWhenSizeMatches` and `recordSize` called with the server size.
  - `noLengthIsNotReady` — no `Content-Length` and no `Content-Range` total → `Failed(retryable = true)`.
  - `resumesAfterDrop` — first response cut at half, retry sends `Range: bytes=<half>-` and ends `Ready`.
  - `shortFileIsFailed` — announced 1000, body 600 then close → not Ready.
  - `tokenOnlySentToHuggingFace` — token set; request to `https://huggingface.co/...` has `Authorization: Bearer hf_abc`; after a 302 to another host (MockWebServer with two hosts, or an interceptor asserting) the second request has no `Authorization`; an added model on a non-HF host never sends it.
  - `cancelKeepsPart`, `deleteRemovesFolderAndPart`.
- [ ] **Step 2:** Run; expect FAIL.
- [ ] **Step 3:** Implement; OkHttp's cross-host redirect already drops `Authorization` — keep that client setting and add the header only when `HttpUrl.host == "huggingface.co"`.
- [ ] **Step 4:** Run `LlmModelsTest` and `ModelManagerTest`; PASS. Full verify.
- [ ] **Step 5:** Commit `Downloads for registry models`.

---

### Task 7: Prompt dialects (Qwen, Gemma)

**Files:**
- Create: `brain/dialect/PromptDialect.kt`, `brain/dialect/QwenDialect.kt`, `brain/dialect/GemmaDialect.kt`
- Modify: `brain/Prompts.kt` (`system(now, tools, dialect)`; FILE_HINTS examples rendered with `dialect.formatCall`), `brain/ToolCallParser.kt` (`ToolCallFilter(open: String, close: String, bareJson: Boolean)`; defaults = today's Qwen values), `brain/ThinkFilter.kt` (public constructor taking tags), `brain/PhoneBrain.kt` (takes `dialect: suspend () -> PromptDialect`, read once at turn start; replay and result wrapping via the dialect; `MARKUP` extended)
- Test: `brain/dialect/GemmaDialectTest.kt`, `brain/dialect/QwenDialectTest.kt`, existing `PhoneBrainTest`/`PhoneBrainToolsTest`/`PromptsTest` (pass `QwenDialect`, unchanged expectations).

**Interfaces:**
- Consumes: `ToolSpec`, `ToolCall`, `ToolRegistry.validate`, Task 5 `PromptStyle`.
- Produces:
  ```kotlin
  interface PromptDialect {
      fun toolBlock(tools: List<ToolSpec>): String          // appended to the system prompt
      fun formatCall(call: ToolCall): String                 // model-turn text for a call (replay + examples)
      fun wrapResult(tool: String, text: String): String     // user-turn text carrying a tool result
      fun callFilter(): ToolCallFilter                       // hides call markup while streaming, exposes .call
      fun parseCall(body: String): ToolCall?
      fun thinkFilter(): ThinkFilter                         // hidden reasoning
      fun fakeResultFilter(): ThinkFilter                    // results the model invents
  }
  fun PromptStyle.dialect(): PromptDialect                   // QWEN → QwenDialect, GEMMA → GemmaDialect
  ```
- Qwen: exactly today's strings (`<tool_call>\n{json}\n</tool_call>`, `<tool_response>\n…\n</tool_response>`, `<think>`, Qwen tools block from `Prompts.system`).
- Gemma (from `gemma-4-E4B-it-litert-lm/chat_template.jinja`): tool block = one `<|tool>declaration:NAME{description:<|"|>DESC<|"|>,parameters:{properties:{KEY:{description:<|"|>D<|"|>,type:<|"|>STRING<|"|>}…},required:[<|"|>K<|"|>…],type:<|"|>OBJECT<|"|>}}<tool|>` per tool (INTEGER for int params, `enum:[…]` for enums); call = `<|tool_call>call:NAME{k:<|"|>v<|"|>,n:5}<tool_call|>`; result = `<|tool_response>response:NAME{value:<|"|>TEXT<|"|>}<tool_response|>`; thinking = `<|channel>`…`<channel|>`; invented results = `<|tool_response>`…`<tool_response|>`.

- [ ] **Step 1: Failing tests:**
  - `GemmaDialectTest.parsesNativeCall` — `call:set_timer{seconds:120}` → `ToolCall("set_timer", {"seconds":"120"})`; `call:find_files{kind:<|"|>screenshot<|"|>}` → kind `screenshot`; a value containing `,` and `}` inside `<|"|>…<|"|>` parses intact.
  - `GemmaDialectTest.toleratesSlips` — JSON body `{"name":"set_timer","arguments":{"seconds":120}}` parses; missing `call:` prefix parses; garbage → null.
  - `GemmaDialectTest.filterHidesCallAndKeepsText` — stream `"Sure. <|tool_call>call:set_timer{seconds:60}<tool_call|>"` split at every index → visible `"Sure. "`, `call` body captured.
  - `GemmaDialectTest.thinkingIsHidden` — `<|channel>thought…<channel|>Paris.` → `Paris.`
  - `GemmaDialectTest.toolBlockDeclaresEveryParam` — for `ToolRegistry().spec("find_files")` the block contains `declaration:find_files{`, `kind:{`, `enum:[`, and no `required:[<|"|>query` (query is optional).
  - `QwenDialectTest.matchesTodaysPrompt` — `Prompts.system(now, tools, QwenDialect)` equals the pre-change output for the same inputs (golden string captured before refactor).
  - `PhoneBrainToolsTest.markupOfBothFamiliesIsNeutralised` — history/tool text containing `<|turn>`, `<turn|>`, `<|tool_call>`, `<tool_call|>`, `<|channel>`, `<channel|>`, `<tool|>`, `<tool_call>`, `</tool_response>` reaches the model with `‹` in place of each leading `<`.
  - `PhoneBrainToolsTest.gemmaTurnRunsATool` — a fake slot emitting the Gemma call for `device_info` with `GemmaDialect` → `ToolRequest(device_info)` and the next request's last user turn is the Gemma-wrapped result.
- [ ] **Step 2:** Capture the Qwen golden string from current code, then run; expect FAIL.
- [ ] **Step 3:** Implement; move Qwen-specific strings out of `Prompts`/`PhoneBrain` into `QwenDialect` without changing them.
- [ ] **Step 4:** Run brain tests; PASS. Full verify.
- [ ] **Step 5:** Commit `Prompt dialects for Qwen and Gemma`.

---

### Task 8: Active model, switching and the memory gate

**Files:**
- Create: `brain/llm/MemoryGate.kt`
- Modify: `brain/llm/LocalLlm.kt` (`LlmError.NotEnoughMemory(val modelName: String, val needBytes: Long, val freeBytes: Long)`), `brain/llm/ModelSlot.kt` (constructor gains `gate: suspend (File) -> LlmError?`, checked before every load; failure → `SlotState.Failed`), `brain/PhoneBrain.kt` (NotEnoughMemory → `TurnEvent.Failed(text, retryable = true, action = TurnAction.USE_DEFAULT_MODEL)`), `agent/AgentEngine.kt` (`enum class TurnAction { OPEN_PHONE_BRAIN_SETTINGS, USE_DEFAULT_MODEL }`), `ui/home/HomeViewModel.kt` + `AgentCardView.kt` (button `Use Qwen3 1.7B` → `registry.setActive(QWEN.id)` via the evicting switch), `AppGraph.kt` (wire `ModelRegistry`, `LlmModels`, `MemoryGate`, slot `modelFile = { models.readyFile(registry.active.first().id) }`, PhoneBrain `dialect = { registry.active.first().style.dialect() }`, `fun useModel(id)` = `modelSlot.evict { registry.setActive(id) }`, `DracoBrain` trace logs active id)
- Test: `brain/llm/MemoryGateTest.kt`, `brain/llm/ModelSlotTest.kt`, `brain/PhoneBrainTest.kt`, `ui/home/HomeViewModelTest.kt`

**Interfaces:**
- Consumes: Task 1 `LOAD_FACTOR`, `RESERVE_BYTES`; Tasks 5–7.
- Produces: `class MemoryGate(availBytes: () -> Long, totalBytes: () -> Long, factor: Double = LOAD_FACTOR, reserveBytes: Long = RESERVE_BYTES)` with `fun need(sizeBytes: Long): Long = (sizeBytes * factor).toLong()`, `fun check(name: String, file: File): LlmError.NotEnoughMemory?` (null when `availBytes() - reserveBytes >= need(file.length())`), `fun likelyTooBig(sizeBytes: Long): Boolean` (`need > totalBytes() * 0.5`); real `availBytes` = `ActivityManager.MemoryInfo.availMem`. `AppGraph.useModel(id: String)`.

- [ ] **Step 1: Failing tests:**
  - `MemoryGateTest.refusesWhenShort` / `allowsWhenEnough` / `likelyTooBigUsesTotal` with fake numbers.
  - `ModelSlotTest.gateRefusalFailsWithoutLoading` — gate returns NotEnoughMemory → fake LLM's `load` never called, state `Failed(NotEnoughMemory)`; next call re-checks.
  - `PhoneBrainTest.notEnoughMemoryOffersQwen` — text `Not enough free memory for Gemma 4 E4B (needs about 7.5 GB, 3.9 GB free)` (one decimal), action `USE_DEFAULT_MODEL`.
  - `ModelSlotTest.switchWhileGeneratingUnloadsFirst` — generation in flight, `evict { setActive }` → generation ends with `GenerationFailed`, unload precedes the next load, next load gets the new file.
  - `HomeViewModelTest.useDefaultModelButtonSwitchesToQwen`.
- [ ] **Step 2:** Run; expect FAIL.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Run; PASS. Full verify.
- [ ] **Step 5:** Commit `Active model, switching and memory gate`.

---

### Task 9: Settings → Phone brain as the registry

**Files:**
- Modify: `ui/home/PhoneBrainSettings.kt` (list state), `ui/home/SettingsScreen.kt` (`PhoneBrainSection` → list + Add/Edit dialogs + prompts), `AppGraph.kt` (`phoneBrainMissing` = active model not Ready and not downloading)
- Test: `ui/home/PhoneBrainSettingsTest.kt`

**Interfaces:**
- Consumes: `ModelRegistry`, `LlmModels`, `MemoryGate.likelyTooBig`, `AppGraph.useModel`, existing `freeSpaceOk`/`metered` lambdas.
- Produces: `data class ModelRowUi(val model: LlmModel, val row: ModelRow, val active: Boolean, val maybeTooBig: Boolean)`; `class PhoneBrainSettings(...)` with `val rows: StateFlow<List<ModelRowUi>>`, `val status: StateFlow<SlotState>`, `val prompt: StateFlow<PhoneBrainPrompt?>`, and `onDownload(id)`, `onConfirmDownload()`, `onCancel(id)`, `onDelete(id)`, `onUse(id)`, `onAdd(url, name, style, token): AddResult`, `onEdit(id, name, style, token: TokenChange)`, `onRemove(id)`, `onConfirmRemove()`, `onDismissPrompt()`. `PhoneBrainPrompt` = `LowSpace`, `MeteredWarning(id)`, `MaybeTooBig(id)`, `ConfirmRemove(id)`.

- [ ] **Step 1: Failing tests:** `rowsListQwenFirstThenAdded`; `exactlyOneActive`; `useSwitchesViaEvict` (fake `useModel` records id); `downloadChecksSpaceThenSizeThenMetered` (order: LowSpace → MaybeTooBig → MeteredWarning → download); `removeAsksFirstAndDeletesFile`; `qwenRowHasNoRemove`; `addInvalidShowsReason`; existing action-exception test kept.
- [ ] **Step 2:** Run; expect FAIL.
- [ ] **Step 3:** Implement. UI per spec: each row = name, size, state text, action button, `Use` radio; "Add a model" button opens a dialog with Link, Name (optional), Hugging Face token (optional, masked), Prompt style (Qwen-style / Gemma-style, preselected by `PromptStyle.guess`). Row long-press or ⋯ → Edit / Remove. Status line for the active model.
- [ ] **Step 4:** Run; PASS. Full verify.
- [ ] **Step 5:** Commit `Settings: phone brain model registry`.

---

### Task 10: Phone checks and wrap-up

**Files:** `.superpowers/sdd/phone-only/progress.md`, `TASK.md` replaced by a short current-state note (or deleted).

- [ ] **Step 1:** Tell the owner; install the debug APK over the existing one (data kept). Confirm Qwen is active and Ready with no re-download.
- [ ] **Step 2:** Qwen checks (DracoTiming/DracoBrain logs): capital of France; "set a timer for 1 minute"; "what's my battery"; "turn off wifi" → Confirm → tap **Cancel**; notes → alarm needs a card; "open my latest image".
- [ ] **Step 3:** Settings → Add a model → paste the Gemma 4 E4B link (Global/Task 1) → expect the big-model warning → Download → Use → same checks; record load, first token, PSS. If refused by the gate or it fails, the chat shows the memory card with `Use Qwen3 1.7B`, and the launcher keeps working.
- [ ] **Step 4:** Add Gemma 4 E2B by link; switch Qwen ↔ E2B ↔ E4B; remove the active added model → Qwen active.
- [ ] **Step 5:** No-model check: delete Qwen's file → a typed question shows `Download the phone brain`; "set a timer for 1 minute" still works; re-download Qwen.
- [ ] **Step 6:** Whole-branch review (Claude, read-only); fix findings; record results; tell the owner the phone is free. Commit `Phone-only models: phone checks`.
