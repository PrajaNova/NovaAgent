# Tools and the turn loop

## Built
- One turn loop (`TurnEngine`) for chat, bubble and Mac, with llama.cpp's native tool calling, on the phone model or the hosted model.
- A turn starts with 6 core tools (`search_tools`, `get_time`, `skill_read`, `open_app`, `set_alarm`, `set_timer`); `search_tools` adds at most 2 more.
- Tool rounds are capped (`MAX_TOOL_ROUNDS`, more once a skill is active); results are cut to 600 characters per 2,048 tokens of window (`read_file`, `read_screen`, `fetch_page` get 2,000).

## To build

### 1. End with an answer at the round limit
At the limit the turn now ends with the fixed `TOO_MANY_STEPS` text. Run one last round with tools off instead, so the model answers from what it has read. Test: a turn that reaches the limit gives an answer based on the tool results.

### 2. Tools from MCP servers (later)
Owner decision 2026-12-19: allowed, and every call asks first and taints the turn.
- Settings: add a server by https URL and optional token; list its tools; turn each on or off (at most 8 on).
- Streamable HTTP only; local and private addresses refused, as in `fetch_page`.
- Tools named `mcp_<server>_<tool>`; `ToolClass::Mcp` in `nova-policy` always asks and taints. Results are wrapped as untrusted and cut to 4,000 characters.
- Not included: stdio servers, OAuth, MCP resources and prompts, MCP in the bubble.

## Not doing
Checking numbers and names in replies against tool results; tool groups with entry tools (replaced by `search_tools`).
