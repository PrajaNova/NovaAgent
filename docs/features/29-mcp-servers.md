# Feature 29: Tools from MCP servers

Status: **planned** (2026-12-19). Owner decision, 2026-12-19: MCP tools are allowed, and every MCP tool call asks first.

## Summary
In Settings → Tools → MCP servers the user adds a remote MCP server by URL (and an optional bearer token). NovaAgent lists the server's tools; the user turns each on or off. Turned-on tools are offered to the phone brain. Every call shows a confirm card first.

## Behaviour
- **Transport:** Streamable HTTP only (JSON-RPC 2.0 over `POST`, response as JSON or SSE). https only; local, private and link-local addresses are refused (reuse `page_fetch::url_block_reason` / `is_blocked_host`). No stdio servers.
- **Handshake:** `initialize` → `notifications/initialized` → `tools/list`. Keep `Mcp-Session-Id` if the server returns one.
- **Tools offered to the brain** are named `mcp_<server>_<tool>` (lowercase, `[a-z0-9_]`, max 48 chars), with the server's description cut to 200 chars and its JSON schema passed as-is. At most 8 MCP tools are on at once (small models get confused by long tool lists); the settings screen says so.
- **Every call asks first.** The confirm card shows the server name, the tool name and the arguments as plain text, with Deny / Allow. Tap only; a spoken yes never counts.
- **Results are untrusted.** The result text is wrapped in the existing untrusted tags, cut to 4,000 chars, and taints the turn (later actions ask first, like a web read).
- **Errors:** server unreachable, timeout (20 s), or `isError: true` → the tool result says so; the turn goes on.
- **Not sent to an MCP server:** anything the model didn't put in the arguments.

## Where the code goes
- **`nova-policy`:** add `ToolClass::Mcp` for any tool named `mcp_*`: `classify_tool` returns it, it always asks (like `Outward`) and `taints_turn` is true. This is the only place the rule lives.
- **Rust `nova-net`:** `mcp_client.rs` — `list_tools(url, token)` and `call_tool(url, token, session, name, args)` with reqwest + serde_json. Unit tests with recorded JSON/SSE bodies.
- **`nova-store`:** `mcp_servers` table (id, name, url, enabled) and `mcp_tools` (server_id, name, description, schema_json, enabled). Token encrypted with the Keystore key from feature 28.
- **`nova-ffi`:** expose list/call.
- **Kotlin:** `host/phone/McpTool.kt` as an `AgentTool` that builds the confirm card and calls FFI; `ToolRegistry` adds enabled MCP tools to the tool specs; a settings screen (design to come from Stitch before it is built).

## Not included
stdio/local servers, OAuth sign-in to servers, MCP resources and prompts, MCP tools in the voice bubble.
