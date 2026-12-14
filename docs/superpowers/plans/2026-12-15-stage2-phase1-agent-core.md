# Stage 2 Phase 1: Agent Core Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking. In this project, **agy (Antigravity CLI)** implements and reviews each task; Claude coordinates.

**Goal:** Draco drives agy in Termux over ACP, through a token-protected relay. Replies stream into the chat with live progress rows, agent permission requests become Allow/Deny cards, and a brain picker chooses agy, on-device or Auto.

**Architecture:**
- A stdlib-only Python relay (`termux/draco_relay.py`):
  - started by Draco through Termux's `RUN_COMMAND` intent with a random token
  - keeps one warm `agy acp` process
  - pipes ACP NDJSON over `127.0.0.1` TCP after a token handshake
  - keeps today's `phone` MCP tools (`find_files`, `read_file_text`, `phone_shell`) for agy, because Play-store Termux agy can't fork/exec reliably
- Draco has a plain-Kotlin ACP client (`agent/acp/`) that turns ACP traffic into a `Flow<TurnEvent>`.
- A new `AgentEngine` replaces the one-shot `CommandRouter.route` for chat turns: local parser first, then the chosen brain, streaming.

**Tech Stack:** Kotlin, Compose, kotlinx.serialization, coroutines/Flow, java.net.Socket. Python 3 stdlib with `unittest` for the relay. Termux `RUN_COMMAND` intent.

**Spec:** `docs/superpowers/specs/2026-12-15-mobile-agent-stage2-design.md` (Phase 1 = §12 item 1, plus §13B decisions 2, 3, 4, 6, 7)

## Global Constraints

- Package `dev.draco.launcher`; minSdk 31; compileSdk/targetSdk 36; JDK 17; Kotlin + Compose; no DI framework (wire in `AppGraph`).
- **Token on everything:** the relay refuses any connection whose first line isn't `{"token":"<token>","agent":"<name>"}` with the right token. The token is 32 random bytes, hex-encoded. Draco generates it once, stores it in the encrypted key store, and passes it to the relay on start. "Reset agent connection" rotates it.
- Relay listens on **`127.0.0.1` only**, default port **8766**. It never binds `0.0.0.0`.
- **Calls/SMS never go out without the user's tap** (Stage 1 rule unchanged).
- **Permission policy (§13B.2):**
  - Shell/exec tools never get blanket "Always allow". "Always allow" for shell is keyed on the exact program name.
  - Commands containing `rm`, `rish`, `am`, `pm`, `settings`, `svc`, `cmd`, `dd`, `mkfs`, `reboot`, `shutdown`, `termux-sms-send`, `termux-telephony-call`, or a redirect into `/dev/` **always ask**.
  - Read-only tools (ACP kinds `read`, `search`, `think`, `fetch`, and the MCP tools `find_files`/`read_file_text`) may be always-allowed per tool.
- **Auto (§13B.4):** the relay must answer its handshake within **300 ms**, or the turn goes to on-device and the card says "agy is starting…". An explicitly picked agy waits for the relay (showing "Starting agy…") for up to **20 s**.
- **New message cancels the running turn (§13B.7):** send `session/cancel`; the old card shows "Stopped".
- **Brain switch carries the last 6 visible turns** into the new brain's first prompt (§13B.3).
- While a turn is running, a **foreground service** with notification text "Draco is working" keeps it alive (§13B.6).
- The first streamed word from warm agy should show **< 2.5 s** after send (measured in Task 8). Local commands stay **< 100 ms**.
- Don't regress Stage 1: the glass look, chat-only home bar, apps-only drawer search, and all existing tests passing.

## Review Focus

1. **Relay dies or Termux gets killed mid-turn.** The card shows "agy stopped unexpectedly" with a Retry button; it never spins forever. (Tests in Task 3 and Task 5.)
2. **Wrong or old token** (the relay was started by an older Draco install). Draco detects the refusal, restarts the relay with its current token once, then reports "Reset agent connection". (Tests in Task 1 and Task 3.)
3. **A permission request arrives while the user has moved on** (a new message, or the thread is closed). The request is answered `cancelled`, so agy never hangs waiting. (Tests in Task 2 and Task 5.)
4. **A huge or binary agent reply line, or malformed JSON from agy.** The client skips the bad line with a logged warning, the turn continues, and nothing crashes. (Test in Task 2.)
5. **Termux missing, or `allow-external-apps` off.** Auto falls back to on-device instantly. An explicitly chosen agy shows the setup checklist item to fix. (Tests in Task 3 and Task 6.)

---

## File Structure

```
termux/draco_relay.py            NEW  token handshake, agent process manager, NDJSON pipe, phone MCP (moved from agy_bridge.py), initialize cache
termux/test_draco_relay.py       NEW  unittest with a fake agent script
termux/fake_acp_agent.py         NEW  scripted ACP agent for tests
termux/setup_termux.sh           MOD  install relay, set allow-external-apps, drop old bridge
termux/agy_bridge.py             DEL  (no-auth HTTP bridge)
termux/phone-agent-SKILL.md      MOD  spoken-summary-first rule, mention Draco confirm cards
app/.../agent/acp/AcpProtocol.kt NEW  @Serializable messages + ContentBlock/SessionUpdate parsing
app/.../agent/acp/AcpTransport.kt NEW interface + SocketRelayTransport
app/.../agent/acp/AcpClient.kt   NEW  JSON-RPC client: initialize, newSession, prompt(): Flow<AcpEvent>, cancel, permission round-trip
app/.../agent/relay/RelayManager.kt NEW token store use, RUN_COMMAND start, connect/handshake, health, warm-up
app/.../agent/PermissionPolicy.kt NEW pure decision + persisted allow-list
app/.../agent/AgentEngine.kt     NEW  brain selection, local parser first, streaming TurnEvents, cancel, context carry
app/.../agent/AgentService.kt    NEW  foreground service while a turn runs
app/.../agent/cloud/TermuxAcpBackend.kt  DEL (replaced)
app/.../settings/LauncherSettings.kt / SettingsRepository.kt  MOD  Brain enum, allow-list, remove termuxAgyUrl/preferTermuxAgy
app/.../ui/home/HomeViewModel.kt, AgentCardView.kt, HomeScreen.kt, SettingsScreen.kt  MOD  streaming card, progress rows, permission card, brain chip, setup checklist
app/src/main/AndroidManifest.xml MOD  com.termux.permission.RUN_COMMAND, FOREGROUND_SERVICE(+_SPECIAL_USE), service decl, remove network_security_config cleartext
```

---

### Task 1: Token-protected relay in Termux

**Files:**
- Create: `termux/draco_relay.py`, `termux/fake_acp_agent.py`, `termux/test_draco_relay.py`
- Modify: `termux/setup_termux.sh`, `termux/phone-agent-SKILL.md`
- Delete: `termux/agy_bridge.py`

**Interfaces:**
- Produces:
  - CLI `draco_relay.py --token <hex> [--port 8766] [--agent-cmd agy="agy acp …"] [--cwd PATH]`. The default agy command and the phone MCP come from today's `agy_bridge.py` (`default_agy_cmd`, `default_cwd`, `MCP_TOOLS`, `_run_mcp_tool`, moved verbatim except `allow_all` is removed).
  - **Wire protocol:**
    - The client sends line 1 as `{"token":"…","agent":"agy"}`.
    - The relay replies `{"ok":true,"agent":"agy","warm":<bool>}` or `{"ok":false,"error":"bad token"|"unknown agent"}`, then closes on error.
    - After that it's raw NDJSON in both directions between the socket and the agent's stdio.
    - A **second client replaces the first**: the old socket is closed.
    - The relay answers a repeated `initialize` from a new client using the **cached** first `initialize` result, so the agent stays warm.
    - The agent process is restarted if it exited. The ok reply then has `warm:false`.
  - The relay serves the phone MCP on `http://127.0.0.1:<port+1>/mcp`. It requires header `Authorization: Bearer <token>` and returns 401 otherwise. Draco passes this URL and header to agy in `session/new`.
  - The relay never binds anything except `127.0.0.1`. It holds `termux-wake-lock` only while a reply is in flight or a permission request is outstanding, released ~10 s after idle (final-review I4).

- [ ] **Step 1: Write failing tests** in `termux/test_draco_relay.py` (unittest; starts the relay as a subprocess with `--agent-cmd agy="python3 fake_acp_agent.py"`):
```python
def test_bad_token_refused(self): # handshake with wrong token -> {"ok":false,"error":"bad token"} and socket closed
def test_good_token_pipes_ndjson(self): # send initialize -> receive fake agent's initialize result
def test_second_client_replaces_first(self): # first socket gets EOF after second connects
def test_initialize_cached_for_reconnect(self): # fake agent counts initialize calls; reconnect + initialize -> agent count still 1, same result
def test_agent_restart_after_exit(self): # fake agent exits on "die" request; next handshake -> warm false and works
def test_binds_loopback_only(self): # connecting via machine's non-loopback IP fails (skip if none)
def test_mcp_requires_bearer(self): # POST /mcp without header -> 401; with header tools/list -> 3 tools
```
- [ ] **Step 2: Run and see them fail.** Run `cd termux && python3 -m unittest test_draco_relay -v`. Expected: errors (module/file missing).
- [ ] **Step 3: Implement** `draco_relay.py` (threads + `select`, stdlib only) and `fake_acp_agent.py`. Update `setup_termux.sh`:
  - install the relay as `~/.local/bin/draco-relay`
  - ensure `allow-external-apps=true` in `~/.termux/termux.properties`, then run `termux-reload-settings`
  - remove the old bridge
  - update the skill so it starts every reply with a one- or two-sentence spoken summary, and so phone actions (call/SMS/alarm) go through Draco's tools when available
- [ ] **Step 4: Run tests.** Expected: all pass.
- [ ] **Step 5: Commit.** `git commit -m "Add token-protected ACP relay for Termux"`

---

### Task 2: Kotlin ACP client

**Files:**
- Create: `agent/acp/AcpProtocol.kt`, `agent/acp/AcpTransport.kt`, `agent/acp/AcpClient.kt`
- Test: `agent/acp/AcpClientTest.kt` (uses `FakeTransport`: two `Channel<String>`)

**Interfaces:**
- Produces:
  - `interface AcpTransport { suspend fun send(line: String); val incoming: Flow<String>; fun close() }`
  - `sealed interface ContentBlock`, with these variants:
    - `Text(text)`
    - `Image(mimeType, base64)`
    - `ResourceLink(uri, name, mimeType?, size?)`
    - `Resource(uri, mimeType?, text?)`
    - `Unknown(type)`
  - `sealed interface AcpEvent`, with these variants:
    - `MessageChunk(block: ContentBlock)`
    - `ThoughtChunk(text)`
    - `ToolCall(id, title, kind, status, rawInput: JsonElement?)`
    - `ToolCallUpdate(id, status, content: List<ContentBlock>)`
    - `Plan(entries: List<String>)`
    - `PermissionRequest(requestId: JsonElement, toolCall: ToolCall, options: List<PermissionOption>)`
    - `Finished(stopReason: String)`
    - `Error(message)`
  - `data class PermissionOption(val optionId: String, val name: String, val kind: String)`. The kinds are `allow_once`, `allow_always`, `reject_once` and `reject_always`.
  - `class AcpClient(transport: AcpTransport, scope: CoroutineScope)`, with these methods:
    - `suspend fun initialize(): AgentInfo`, which sends `protocolVersion 1` and `clientCapabilities {fs:{readTextFile:false,writeTextFile:false}}`
    - `suspend fun newSession(cwd: String, mcpServers: List<McpServer>): String`, which applies `thought_level=low` through `session/set_config_option` when it's offered, as today's bridge does
    - `fun prompt(sessionId: String, blocks: List<ContentBlock>): Flow<AcpEvent>`, a cold flow that ends after `Finished` or `Error`
    - `suspend fun respondPermission(requestId: JsonElement, optionId: String?)`, where null sends `{"outcome":"cancelled"}`
    - `suspend fun cancel(sessionId: String)`, which sends the `session/cancel` notification
  - Parse both spec-shaped and agy-shaped tool calls: `toolCallId`/`title`/`kind`/`rawInput`, or `name`/`args` as seen in `agy_bridge.py`. Check the shapes against https://agentclientprotocol.com and real agy output.
- [ ] **Step 1: Write failing tests:**
```kotlin
@Test fun initializeAndNewSession() // fake replies → AgentInfo name "Antigravity", sessionId "s1"; set_config_option sent when configOptions has thought_level != low
@Test fun promptStreamsChunksInOrder() // 3 agent_message_chunk texts + tool_call + tool_call_update + result{stopReason:"end_turn"} → events in order, ends with Finished("end_turn")
@Test fun imageAndResourceLinkBlocks() // image block → Image("image/png", b64); resource_link → ResourceLink(uri="file:///sdcard/Download/a.pdf", name="a.pdf")
@Test fun permissionRoundTrip() // server request id 7 → PermissionRequest emitted; respondPermission(7, "allow_once") → transport received {"id":7,"result":{"outcome":{"outcome":"selected","optionId":"allow_once"}}}
@Test fun permissionCancelled() // respondPermission(7, null) → {"outcome":{"outcome":"cancelled"}}
@Test fun cancelSendsNotification() // cancel("s1") → {"method":"session/cancel","params":{"sessionId":"s1"}} with no id
@Test fun malformedLineSkipped() // "not json" then a valid chunk → only the chunk emitted, no exception
@Test fun transportClosedMidTurn() // incoming completes before result → Error("agent connection closed")
@Test fun agyShapedToolCall() // {"toolCall":{"name":"call_mcp_tool","args":{...}}} → ToolCall(title "call_mcp_tool", kind "other")
```
- [ ] **Step 2: Run** `./gradlew :app:testDebugUnitTest --tests '*AcpClientTest'`. Expected: fail.
- [ ] **Step 3: Implement.** Use a JSON-RPC id counter and a `ConcurrentHashMap<Long, CompletableDeferred<JsonElement>>` for responses. A single reader coroutine routes each line to: responses, `session/update` (to the active prompt's channel), or server requests (`session/request_permission` becomes PermissionRequest). Unknown server requests are answered with JSON-RPC error `-32601`.
- [ ] **Step 4: Run.** Expected: PASS.
- [ ] **Step 5: Commit.** `git commit -m "Add ACP client"`

---

### Task 3: Relay manager in Draco (token, start, connect, health)

**Files:**
- Create: `agent/relay/RelayManager.kt`
- Modify: `security/ApiKeyStore.kt` (add `fun relayToken(): String`, which generates 32 bytes, hex-encodes them, and persists them; and `fun rotateRelayToken(): String`), `AppGraph.kt`, `AndroidManifest.xml` (`<uses-permission android:name="com.termux.permission.RUN_COMMAND"/>`, `<queries><package android:name="com.termux"/></queries>`)
- Test: `agent/relay/RelayManagerTest.kt` (fake `RelayStarter` + fake `SocketFactory`)

**Interfaces:**
- Produces:
  - `enum class RelayHealth { READY, STARTING, NOT_INSTALLED, EXTERNAL_APPS_OFF, NO_PERMISSION, BAD_TOKEN, DOWN }`
  - `interface RelayStarter { fun start(token: String, port: Int): StartResult }`. The real one, `TermuxRelayStarter(context)`:
    - sends `com.termux.RUN_COMMAND` to `com.termux/com.termux.app.RunCommandService`
    - uses `RUN_COMMAND_PATH = /data/data/com.termux/files/home/.local/bin/draco-relay`
    - passes `ARGUMENTS = ["--token", token, "--port", "8766"]` with `BACKGROUND = true`
    - maps a missing package to NOT_INSTALLED, and a SecurityException to NO_PERMISSION
  - `class RelayManager(tokens: () -> String, starter: RelayStarter, sockets: SocketFactory, port: Int = 8766, io: CoroutineDispatcher)`, with these methods:
    - `suspend fun connect(agent: String, timeoutMs: Long): Result<AcpTransport>`
      1. Try the handshake.
      2. On refusal or connection refused, start the relay once and retry until `timeoutMs`.
      3. `bad token` after a start → `BAD_TOKEN`.
    - `suspend fun probe(agent: String, timeoutMs: Long = 300): RelayHealth`
    - `fun warmUp(agent: String)`, which fires and forgets `start` plus `probe` on IO
    - `val health: StateFlow<RelayHealth>`
  - `class SocketRelayTransport(socket: Socket, io)` implements `AcpTransport`, reading lines on IO.
  - `AppGraph.relayManager`. `LauncherApp.onCreate` calls `relayManager.warmUp("agy")` when the brain is AGY or AUTO.
- [ ] **Step 1: Write failing tests:**
```kotlin
@Test fun connectsWhenRelayAlreadyUp() // fake socket accepts handshake ok → Result.success, starter never called
@Test fun startsRelayOnceWhenDown() // first connect refused, starter called once, then ok → success; starter.calls == 1
@Test fun badTokenAfterStartIsReported() // handshake {"ok":false,"error":"bad token"} twice → failure, health == BAD_TOKEN
@Test fun probeTimesOutFast() // fake socket never answers → probe(…, 300) returns DOWN within 300 ms virtual time
@Test fun notInstalledMapsHealth() // starter returns NotInstalled → health NOT_INSTALLED
@Test fun tokenStableAcrossCalls() // tokens() called twice → same value; rotate → different
```
- [ ] **Step 2: Run, see fail.** → **Step 3: Implement.** → **Step 4: Run, PASS.**
- [ ] **Step 5: Commit.** `git commit -m "Add relay manager with token and Termux start"`

---

### Task 4: Permission policy

**Files:**
- Create: `agent/PermissionPolicy.kt`
- Modify: `settings/SettingsRepository.kt` (`alwaysAllow: Set<String>` stored as keys like `tool:find_files` / `prog:termux-battery-status`; `addAlwaysAllow`, `removeAlwaysAllow`, `clearAlwaysAllow`)
- Test: `agent/PermissionPolicyTest.kt`

**Interfaces:**
- Produces:
  - `sealed interface PolicyDecision`, with three variants:
    - `AutoAllow(optionId: String)`
    - `Ask(allowAlwaysKey: String?)`. A null key means the "Always allow" button is hidden.
    - `AlwaysAsk`. Hides "Always allow" and shows a red "risky" badge.
  - `object PermissionPolicy`, with these functions:
    - `fun decide(req: AcpEvent.PermissionRequest, allowList: Set<String>): PolicyDecision`
    - `fun shellCommandOf(req): String?`: reads `rawInput.command`, or `args.Arguments.command` for `phone_shell` via `call_mcp_tool`, or `args.CommandLine` for `run_command`
    - `fun programOf(command: String): String?`: the first word after stripping env assignments and `sudo`
  - Rules in order:
    1. A shell command containing a risky token (Global Constraints list, matched as whole words, and inside `bash -c` strings) → `AlwaysAsk`.
    2. A shell command whose `prog:<program>` is in `allowList` → `AutoAllow(allow_once option id)`.
    3. A shell command otherwise → `Ask("prog:<program>")`.
    4. A read-only kind or tool in the list → `tool:<name>` allowed → `AutoAllow`, else `Ask("tool:<name>")`.
    5. Anything else (edit, delete, move, other) → `Ask(null)`.
- [ ] **Step 1: Write failing tests:**
```kotlin
@Test fun rmIsAlwaysAsk() // phone_shell "rm -rf ~/storage/shared/x" → AlwaysAsk
@Test fun rishIsAlwaysAsk() // "rish -c 'svc wifi disable'" → AlwaysAsk
@Test fun riskyInsideBashC() // "bash -c \"echo hi && pm uninstall x\"" → AlwaysAsk
@Test fun allowedProgramAutoAllows() // allowList {"prog:termux-battery-status"}, cmd "termux-battery-status" → AutoAllow
@Test fun allowedProgramDoesNotCoverOthers() // same list, cmd "termux-sms-send -n 1 hi" → AlwaysAsk
@Test fun unknownShellAsksWithProgramKey() // "fd -i report ~/storage/shared" → Ask("prog:fd")
@Test fun readToolAlwaysAllowable() // kind "read" title "read_file" → Ask("tool:read_file"); with it in list → AutoAllow
@Test fun editAsksWithoutAlways() // kind "edit" → Ask(null)
@Test fun envPrefixStripped() // "FOO=1 termux-torch on" → programOf == "termux-torch"
```
- [ ] **Step 2: Run, see fail.** → **Step 3: Implement** (pure; tokenise on whitespace and `;|&()` quotes). → **Step 4: Run, PASS.**
- [ ] **Step 5: Commit.** `git commit -m "Add agent permission policy"`

---

### Task 5: Agent engine with streaming turns

**Files:**
- Create: `agent/AgentEngine.kt`, `agent/AgentService.kt`
- Modify: `settings/LauncherSettings.kt` (+`enum class Brain { AUTO, AGY, ON_DEVICE }`, default AUTO. Claude is added in Phase 4. Remove `termuxAgyUrl`/`preferTermuxAgy` and map stored `TERMUX_AGY` provider → brain AGY. Remove `CloudProvider.TERMUX_AGY`.)
- Modify: `SettingsRepository.kt`, `AppGraph.kt`, `AndroidManifest.xml` (service `AgentService` with `foregroundServiceType="specialUse"` and the `FOREGROUND_SERVICE`/`FOREGROUND_SERVICE_SPECIAL_USE` permissions; remove `networkSecurityConfig` and `res/xml/network_security_config.xml`)
- Delete: `agent/cloud/TermuxAcpBackend.kt` and its test; the `bypassNano`/`termuxTimeoutMs` additions in `CommandRouter`
- Test: `agent/AgentEngineTest.kt`

**Interfaces:**
- Consumes:
  - `AcpClient`, `RelayManager`, `PermissionPolicy`
  - `LocalParser`, `CommandRouter.route` (kept for ON_DEVICE: Nano/cloud), `ToolExecutor`
- Produces:
  - `sealed interface TurnEvent`, with these variants:
    - `Status(text)`, e.g. "Thinking…", "Starting agy…", "agy is starting… using on-device"
    - `TextDelta(text)`
    - `Thought(text)`
    - `Progress(id, title, status)`
    - `Media(block: ContentBlock)` for images and files
    - `Permission(req, decision: PolicyDecision)`
    - `LocalOutcome(outcome: AgentOutcome)` for local and on-device results (existing cards)
    - `Done`
    - `Failed(message, retryable: Boolean)`
  - `class AgentEngine(...)`, with these methods:
    - `fun run(turnId: Long, input: String, brain: Brain, history: List<ChatTurn>): Flow<TurnEvent>`:
      1. `LocalParser` hit → `LocalOutcome(Actions(LOCAL))`, `Done`.
      2. Pick the effective brain. AUTO → `probe("agy",300)==READY` ? AGY : ON_DEVICE (emit the Status note).
      3. AGY → connect (20 s), keep one warm session per brain, and prompt.
         - When the brain changed since the last turn, prepend a context block: "Earlier in this chat:\n" plus the last 6 turns.
         - Map AcpEvents to TurnEvents.
         - `Permission` with `AutoAllow` is answered automatically and not shown.
      4. ON_DEVICE → existing `CommandRouter.route` → `LocalOutcome`.
    - `suspend fun answerPermission(turnId: Long, req: AcpEvent.PermissionRequest, optionId: String?, rememberKey: String?)`. A non-null `rememberKey` is added to the allow list.
    - `suspend fun cancel(turnId: Long)`. It sends `session/cancel` and answers any pending permission `cancelled`.
  - `AgentService`: a foreground service started when a turn begins and stopped when no turn is active. Its notification says "Draco is working" and has a "Stop" action that cancels.
  - Agent connection lost mid-turn → `Failed("agy stopped unexpectedly", retryable=true)`.
- [ ] **Step 1: Write failing tests** (fakes for RelayManager / transport / CommandRouter):
```kotlin
@Test fun localCommandNeverTouchesAgent() // "timer 5 min" → LocalOutcome(Actions(LOCAL)), relay.connects == 0
@Test fun autoUsesAgyWhenReady() // probe READY → TextDelta events from fake agent, Done
@Test fun autoFallsBackFastWhenNotReady() // probe DOWN → Status("agy is starting… using on-device") then LocalOutcome from router
@Test fun explicitAgyWaitsAndStreams() // brain AGY, relay starts after 2 s → Status("Starting agy…") then TextDelta…
@Test fun autoAllowedPermissionAnsweredSilently() // allowList prog:termux-battery-status → client got allow_once, no Permission event emitted
@Test fun riskyPermissionSurfaced() // rm command → Permission(decision = AlwaysAsk)
@Test fun cancelSendsSessionCancelAndCancelsPendingPermission() // cancel(turn) → transport got session/cancel and permission outcome cancelled
@Test fun connectionLostMidTurnIsRetryableFailure() // transport closes → Failed("agy stopped unexpectedly", true)
@Test fun brainSwitchCarriesLastSixTurns() // previous brain ON_DEVICE, now AGY, history 8 turns → first prompt text contains only last 6, prefixed "Earlier in this chat:"
@Test fun storedTermuxProviderMigratesToAgyBrain() // SettingsRepository with old "TERMUX_AGY" → brain AGY, cloudProvider NONE
```
- [ ] **Step 2: Run, see fail.** → **Step 3: Implement.** → **Step 4: Run, PASS** (full suite, with old Termux tests removed).
- [ ] **Step 5: Commit.** `git commit -m "Add streaming agent engine and foreground service"`

---

### Task 6: Chat UI: streaming card, progress, permission card, brain picker, setup checklist

**Files:**
- Modify: `ui/home/HomeViewModel.kt`, `ui/home/AgentCardView.kt`, `ui/home/HomeScreen.kt`, `ui/home/SettingsScreen.kt`, `MainActivity.kt`
- Test: `ui/home/HomeViewModelAgentTest.kt` (extend), `ui/home/SettingsChecklistTest.kt`

**Interfaces:**
- Consumes: `AgentEngine.run/answerPermission/cancel`, `TurnEvent`, `PolicyDecision`, `RelayManager.health`, `Brain`.
- Produces:
  - A new `AgentCard.Stream` that combines the parts from the events:
    - `text` (accumulated)
    - `thoughts` (hidden unless "show thinking" is toggled)
    - `progress` rows (title, status, newest last, collapsible)
    - `media` (placeholder chips in Phase 1, rendered in Phase 2)
    - `permission` (pending request + decision)
    - `status` line
    - `failed` (message + Retry)
  - Existing Stage 1 cards remain for `LocalOutcome`.
  - **Per-turn jobs** (`Map<Long, Job>`). This closes the open Stage 1 finding: cancelling one card never strands another turn's running request.
  - New message → `engine.cancel(previous running turn)` → that card's status becomes "Stopped".
  - **Permission card:**
    - The title is the tool title, with the command shown in monospace.
    - Buttons: **Allow once**, **Always allow `<program>`/`<tool>`** (only when `Ask(key)` has a key), and **Deny**.
    - `AlwaysAsk` shows a red "risky" tag and no Always button.
    - Closing the thread or Home → `answerPermission(…, null)`.
  - **Brain chip** at the top of the open thread: `Auto ▾ / agy / On-device`. It's saved to settings. A small dot shows relay health (green READY, amber STARTING, grey otherwise).
  - **Settings → "Agent setup"** checklist rows, each with a fix button:
    - Termux installed → Play Store / F-Droid link
    - Allow external apps → shows the one-line command to copy
    - Draco may run Termux commands → requests RUN_COMMAND
    - Relay reachable → Start relay
    - agy signed in → "Open Termux"; the relay's handshake ok reply includes `"signedIn"` if the agent reports it, otherwise "unknown"
  - Also in Settings: **Reset agent connection** (rotates the token and restarts the relay), and an **Always-allowed** list with per-item remove and Clear all.
- [ ] **Step 1: Write failing tests:**
```kotlin
@Test fun streamingAccumulatesText() // TextDelta "Hel","lo" → card.text == "Hello"
@Test fun progressRowsUpdateInPlace() // Progress(id1,"Searching","in_progress") then (id1,…,"completed") → one row, completed
@Test fun newMessageStopsRunningTurn() // turn1 streaming, submit turn2 → engine.cancel(1), card1.status "Stopped", card2 streaming
@Test fun cancelOnOneCardDoesNotStrandOther() // turn1 askCloud running, cancel turn2 → turn1 still completes (Stage 1 open finding)
@Test fun allowAlwaysRemembersKey() // Ask("prog:fd") + tap Always → answerPermission(…, allowOnceId, "prog:fd")
@Test fun alwaysAskHasNoAlwaysButton() // AlwaysAsk → card.alwaysKey == null, risky == true
@Test fun closingThreadCancelsPendingPermission() // pending permission + onHomePressed → answerPermission(…, null, null)
@Test fun failedRetryReRunsSameInput() // Failed(…, true) + onRetry(turn) → engine.run called again with same input
@Test fun brainChipPersists() // selectBrain(AGY) → settings.brain == AGY
@Test fun checklistReflectsHealth() // health NOT_INSTALLED → Termux row not-ok with store link action
```
- [ ] **Step 2: Run, see fail.** → **Step 3: Implement** with glass components (`GlassCard`, `GlassPill`, `GlassChip`). → **Step 4: Run, PASS.** Install on the phone and screenshot: brain chip, Agent setup screen, and a permission card (via a debug-only fake engine flag `-PfakeAgent`; not in release).
- [ ] **Step 5: Commit.** `git commit -m "Streaming agent chat with permission cards and brain picker"`

---

### Task 7: Remove the old bridge path and clean up

**Files:**
- Modify: `agent/CommandRouter.kt` (revert the Termux bypass/timeout additions from `810dd36`), `agent/Tools.kt` (remove `Source.TERMUX_AGY`), `AppGraph.kt` (remove `termuxHttp`, `testTermuxBridge`), `ui/home/SettingsScreen.kt` (remove the URL field and "Test bridge"), `ui/home/VoiceController.kt` (leave it as-is; replaced in Phase 3)
- Test: the existing suites

- [ ] **Step 1: `grep -rn "TERMUX_AGY\|termuxAgy\|agy_bridge\|8765" app termux`.** Expected after the change: no matches.
- [ ] **Step 2:** Run `./gradlew :app:testDebugUnitTest :app:assembleDebug` and `cd termux && python3 -m unittest -v`. Expected: all pass, no warnings.
- [ ] **Step 3: Commit.** `git commit -m "Remove unauthenticated HTTP bridge path"`

---

### Task 8: On-phone end-to-end check

**Files:** none (report only), unless fixes are needed.

- [ ] **Step 1:** Install the debug APK on the connected phone. Run `adb push termux/draco_relay.py /sdcard/Download/` and record the exact Termux commands the owner must run: `bash setup_termux.sh` from the copied folder, then `agy login`. Termux is present on the phone, and Shizuku is installed.
- [ ] **Step 2:** If the relay is set up, which the owner does by hand, measure the time from send to first `TextDelta` for "what's my battery level?" three times on a warm session. Target: < 2.5 s. Record the times and screenshots.
- [ ] **Step 3:** Write an "Owner checklist" for the steps needing the owner's hands: Termux setup, `agy login`, granting RUN_COMMAND, and trying a permission card such as "delete test.txt in Download", which must show **risky** and must not run until Allow.
- [ ] **Step 4: Commit** any fixes found: `git commit -m "Phase 1 device fixes"`.
