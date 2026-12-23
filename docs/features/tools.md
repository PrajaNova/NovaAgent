# Tools and the turn loop

## Built
- One turn loop (`TurnEngine`) for chat, bubble and Mac, with llama.cpp's native tool calling, on the phone model or the hosted model.
- A turn starts with `search_tools` and `get_time` (plus the tools of earlier turns still in the history); `search_tools` adds at most 2 more.
- The model sees 23 tools with short descriptions (2026-12-23, owner: "keep as small a list as possible"). Seven of them take a required `action` and stand for older tools (`merged_tools.rs`):

  | Tool | action → older tool |
  |---|---|
  | `clock` | alarm → `set_alarm`, timer → `set_timer`, reminder → `remind` |
  | `calendar` | add → `add_event`, read → `read_calendar` |
  | `notes` | save → `note`, list → `list_notes`, delete → `delete_note` |
  | `files` | find → `find_files`, read → `read_file`, open → `open_file`, create → `create_file`, delete → `delete_files` |
  | `maps` | show → `navigate`, routes → `compare_routes` |
  | `web` | search → `web_search`, read_page → `fetch_page` |
  | `phone_settings` | flashlight_on/off → `flashlight`, brightness_*/volume_*/mute → `display_sound`, turn_on/off → `toggle`, open_page → `open_settings`, info → `device_info` |

  The other 16: `read_screen`, `open_app`, `use_app`, `phone_call`, `message`, `send_email`, `media`, `forget`, `schedule_task`, `notifications`, `whatsapp`, `youtube`, `open_link`, `search_tools`, `get_time`, `skill_read`.
- The merge lives in the core. Hosts keep their older tools (`CoreHolder.spec("set_alarm")`, `MacTool`) and `nova-policy` keeps its rows: the turn builds the model's list from the host's (`merged_tools::model_specs`, only the actions the host has) and turns every call back with `to_exec` before policy, time parsing, confirm cards and `run_step`. The model only ever sees merged names, also in the history and in skills. `screen_confirm` is host-only: only the host's screen task calls it to approve a risky tap.
- Definitions: 23 tools are 2,901 tokens (`json.dumps` per tool, Qwen3.5 tokenizer), down from 4,182 for the 39 before; `cargo test -p nova-brain write_model_tool_specs -- --ignored` writes them to `target/tool-specs.json`.
- Tool rounds are capped (`MAX_TOOL_ROUNDS`, more once a skill is active); results are cut to 600 characters per 2,048 tokens of window (`files` read, `read_screen`, `web` read_page get 2,000).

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
