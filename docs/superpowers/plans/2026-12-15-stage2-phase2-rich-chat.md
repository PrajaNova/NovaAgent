# Stage 2 Phase 2: Rich Chat and Draco Tools for Agents Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans. Steps use checkbox (`- [ ]`) syntax. Builders here are agy (Antigravity CLI) or Claude subagents; Claude coordinates.

**Goal:**
- Agent replies render properly: markdown, inline images, and file cards with Open and Share.
- Agents can use Draco's own phone actions (alarm, timer, call, text, notes, …) through a token-protected local MCP server. Each action shows Draco's normal confirm card.

**Architecture:**
- A pure-Kotlin markdown parser, `MarkdownBlock`, with a Compose renderer.
- Media cards driven by ACP `ContentBlock.Image`, `ResourceLink` and `Resource`.
- `DracoMcpServer`: a minimal MCP streamable-HTTP server on `127.0.0.1` with a random port and a bearer token. It turns `tools/call` into a suspending request that the chat UI resolves through the existing `ToolExecutor` and its confirm cards.

**Tech Stack:** Kotlin, Compose, kotlinx.serialization, coroutines, Coil (images), AndroidX FileProvider. The server is a tiny hand-rolled HTTP/1.1 server on `java.net.ServerSocket`, with no Ktor/Netty, to keep the app small.

**Spec:** `docs/superpowers/specs/2026-12-15-mobile-agent-stage2-design.md` (§4.3, §4.5, §9, §12 item 2)

## Global Constraints

- Package `dev.draco.launcher`; minSdk 31; compileSdk/targetSdk 36; JDK 17; Kotlin + Compose; no DI framework; glass components from `ui/glass/`.
- **Calls/SMS never go out without the user's tap.** MCP tool calls for `call`, `message` and `delete_note` must go through `ToolExecutor.prepare` and Draco's Confirm card.
- The MCP server binds **127.0.0.1 only**, on a random port. It requires `Authorization: Bearer <token>`, where the token is 32 random bytes hex-encoded and fresh for each session. Missing or wrong token → 401. It runs only while an agent session is open.
- Markdown parsing is pure Kotlin, runs off the main thread for long text, and never throws on malformed input.
- Images: only `data:`/base64 ACP image blocks and `file://` paths are loaded. **No network image loading.**
- Files: "All files access" (`MANAGE_EXTERNAL_STORAGE`) is requested only the first time a file card needs it. Open and Share go through a FileProvider content URI.
- No regressions: all existing tests pass.

## Review Focus

1. Huge or malformed markdown (unclosed code fences, 10k-line replies) → renders without a crash or jank. (Task 1)
2. An agent calling `message` or `call` through MCP → a Confirm card is always shown, and nothing is sent without the tap. (Task 3)
3. An MCP request with a wrong or missing token, or arriving from a closed session → 401 or an error, never executed. (Task 2)
4. A file link to a path that doesn't exist, or to a file Draco can't read → the card shows "File not available", no crash. (Task 4)
5. A giant base64 image (> 10 MB) → it's decoded downsampled, or the card shows "Image too large", never an OOM. (Task 4)

---

### Task 1: Markdown parser + Compose renderer

**Files:**
- Create: `app/src/main/java/dev/draco/launcher/ui/chat/Markdown.kt` (parser), `ui/chat/MarkdownView.kt` (renderer)
- Test: `app/src/test/java/dev/draco/launcher/ui/chat/MarkdownTest.kt`

**Interfaces:**
- Produces:
  - `sealed interface MdBlock`, with these variants:
    - `Paragraph(spans: List<MdSpan>)`
    - `Heading(level: Int, spans)`
    - `Bullet(items: List<List<MdSpan>>)`
    - `Numbered(start: Int, items)`
    - `Code(lang: String?, text: String)`
    - `Quote(spans)`
    - `Rule`
  - `sealed interface MdSpan`, with these variants:
    - `Text(s)`
    - `Bold(children)`
    - `Italic(children)`
    - `InlineCode(s)`
    - `Link(text, url)`
  - `object Markdown { fun parse(text: String): List<MdBlock> }`
  - `@Composable fun MarkdownView(blocks: List<MdBlock>, modifier: Modifier = Modifier)`:
    - code blocks are monospace, horizontally scrollable, and have a copy button
    - links open via `Intent.ACTION_VIEW`, http/https only
- [ ] **Step 1: Failing tests**
  - `- **Percentage:** 80%` → `Bullet` with `Bold("Percentage:")` + `Text(" 80%")`
  - fenced ```` ```kotlin ```` block → `Code("kotlin", …)`
  - an unclosed fence → `Code` until the end of the input, no throw
  - `` `x` `` → `InlineCode`
  - `[a](https://x.y)` → `Link`
  - `# H` → `Heading(1)`
  - `1. a\n2. b` → `Numbered(1, 2 items)`
  - `> q` → `Quote`
  - `---` → `Rule`
  - `**unclosed` → literal text
  - a 10 000-line input parses in < 200 ms (JVM)
- [ ] **Step 2: Run, see fail.** → **Step 3: Implement** (line-based block pass, then an inline span pass; no regex backtracking hazards). → **Step 4: PASS.**
- [ ] **Step 5: Commit** `Add markdown parser and renderer`

### Task 2: Draco MCP tool server

**Files:**
- Create: `app/src/main/java/dev/draco/launcher/agent/mcp/DracoMcpServer.kt`, `agent/mcp/McpHttp.kt` (minimal HTTP/1.1 parsing)
- Test: `app/src/test/java/dev/draco/launcher/agent/mcp/DracoMcpServerTest.kt` (real sockets on 127.0.0.1)

**Interfaces:**
- Consumes: `ToolRegistry` (specs → JSON Schema; the reuse is the same as `agent/cloud/CloudTools.kt`).
- Produces:
  - `fun interface ToolCallHandler { suspend fun handle(call: ToolCall): McpToolResult }`
  - `data class McpToolResult(val text: String, val isError: Boolean = false)`
  - `class DracoMcpServer(registry: ToolRegistry, handler: ToolCallHandler, scope: CoroutineScope, io: CoroutineDispatcher)`, with:
    - `fun start(): McpEndpoint`, where `McpEndpoint(url = "http://127.0.0.1:<port>/mcp", token)`
    - `fun stop()`
  - JSON-RPC over POST `/mcp`:
    - `initialize` → protocolVersion `2025-06-18`, `capabilities.tools`, serverInfo `draco-phone-actions`
    - `notifications/initialized` → 202
    - `tools/list` → every registry tool, with name, description and inputSchema
    - `tools/call` → validate with `ToolRegistry.validate` (an invalid call returns `isError` with the reason), then `handler.handle`, which returns `content:[{type:"text",text}]` and `isError`
  - Unknown method → `-32601`.
  - Request body capped at 1 MiB (413). 401 without the exact bearer header (constant-time compare). Socket timeout 30 s for `tools/call`, which waits on the user.
- [ ] **Step 1: Failing tests:**
  - no token → 401
  - wrong token → 401
  - non-ASCII auth → 401
  - `initialize` ok
  - `tools/list` has 15 tools with the right schema types (`set_timer.seconds` integer)
  - `tools/call set_timer {seconds:"600"}` → handler called once with a `ToolCall`, result text returned
  - an invalid call (`set_alarm 25:00`) → `isError`, handler not called
  - body > 1 MiB → 413
  - after `stop()`, the connection is refused
  - binds loopback only
- [ ] **Step 2–4:** RED → implement → GREEN.
- [ ] **Step 5: Commit** `Add Draco MCP tool server`

### Task 3: Wire Draco tools into agent sessions with confirm cards

**Files:** Modify `agent/AgentEngine.kt`, `ui/home/HomeViewModel.kt`, `ui/home/AgentCardView.kt`, `termux/phone-agent-SKILL.md`; Test `AgentEngineTest`, `HomeViewModelAgentTest`

**Interfaces:**
- Engine:
  - starts one `DracoMcpServer` per warm agy session
  - passes it in `session/new` `mcpServers`, next to the relay's phone MCP, as `{type:"http", name:"draco", url, headers:[{name:"Authorization", value:"Bearer …"}]}`
  - stops it when the session drops
- `ToolCallHandler` emits `TurnEvent.ToolRequest(turnId, call, reply: CompletableDeferred<McpToolResult>)`.
- The ViewModel runs `ToolExecutor.prepare` and shows the existing Confirm / ChooseContact / NeedsPermission cards.
- On Done the ViewModel completes `reply` with the executor's result text. On Cancel it completes with "User cancelled" and `isError` true.
- Safe tools (`set_timer` etc., `needsConfirm == false`) run without a card, which matches Stage 1's local behaviour.
- The skill file tells agy to use the `draco` tools for alarms, timers, calls, texts, calendar, notes and reminders.
- [ ] Tests:
  - MCP `message` call → Confirm card, and the executor doesn't run until confirm
  - cancel → reply is `isError`
  - closing the thread completes any pending tool request with an error
  - `set_timer` runs without a card
- [ ] Commit `Expose Draco phone actions to agents via MCP`

### Task 4: Images and file cards

**Files:**
- Create: `ui/chat/MediaCards.kt`, `res/xml/file_paths.xml`
- Modify: `AndroidManifest.xml` (FileProvider `dev.draco.launcher.files`, `MANAGE_EXTERNAL_STORAGE`), `AgentCardView.kt`, `HomeViewModel.kt` (media from `TurnEvent.Media`), `app/build.gradle.kts` (Coil)
- Test: `ui/chat/MediaCardsTest.kt` (pure helpers), `HomeViewModelAgentTest`

**Interfaces:**
- `fun fileCardOf(block: ContentBlock): FileCardModel?`, where `FileCardModel(name, sizeLabel, mime, path)`; the type icon comes from the mime.
- `fun decodeImage(base64: String, maxPx: Int = 1600): ImageResult`, where `ImageResult` is `Ok(bitmap)` or `TooLarge` or `Invalid`. It decodes bounds first and samples down; inputs > 10 MB base64 → `TooLarge`.
- Image cards: tap → full-screen viewer with pinch-zoom and Share.
- File cards:
  - **Open** → `ACTION_VIEW` with a FileProvider URI
  - **Share** → `ACTION_SEND`
  - a missing file → "File not available"
  - without all-files access → a "Grant file access" button, which leads to `Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION`
- Plain file paths that the agent text mentions under `/sdcard/…` or `/storage/emulated/0/…` also become file cards (regex on the final text).
- [ ] Tests:
  - resource_link → `FileCardModel` with the right name and size label
  - a missing path → unavailable
  - 11 MB base64 → `TooLarge`
  - a small PNG → `Ok`, downsampled
  - a path in text → file card detected
- [ ] Commit `Agent images and file cards`

### Task 5: Use markdown + media in the agent card; on-phone check

**Files:** Modify `AgentCardView.kt` (Stream text → `MarkdownView`, parsed off the main thread and throttled to ≤ 10 re-parses/s while streaming; media list → MediaCards)

- [ ] Device:
  - ask agy "list the 3 newest files in Download" → file cards
  - "show me my latest screenshot" → image card
  - "set a timer for 1 minute" → it runs through the Draco MCP tool, with no card because it's safe
  - "text Mom hello" → Confirm card. **Do not tap Do it.**
  - Screenshots go in the report.
- [ ] Commit `Rich agent chat rendering`
