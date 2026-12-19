# Feature 28: Hosted models (Claude and OpenAI-compatible servers)

Status: **planned** (2026-12-19). Owner decision, 2026-12-19: besides the phone model, the user may connect one hosted model: Claude (their own key) or any OpenAI-compatible server (Ollama, LM Studio, llama.cpp, vLLM, OpenRouter…). It is off by default and is a full brain: it runs the same tool loop as the phone model, under the same `nova-policy` rules. This replaces the earlier "Claude for chat only, no tools" plan.

Designs: **32 Settings** (new row "Connect local LLM") and **73 Connect local LLM**. Download them again right before building.

## Summary
In Settings → Connect local LLM the user enters a server URL, a model name and an optional API key, taps **Test**, then **Connect**. The connected model then shows in the model picker next to the downloaded phone models. When it is picked, typed chat turns go to it; tools, ask-first, taint and the voice-bubble rules work exactly as they do with the phone model.

## Chat by chat: the user decides what is shared
- **Phone model: one for all chats.** Only one phone model is loaded at a time. Picking a phone model changes it for every chat that is on the phone (as today), and puts the current chat back on the phone.
- **Hosted model: chat by chat.** Picking the hosted model changes only the current chat. Any number of chats can be hosted; the rest stay on the phone model.
- Each chat stores only `phone` or `hosted`, never which phone model.
- **New chats start on the phone model.** Nothing goes to the hosted model until the user picks it in that chat.
- **Hosted → phone:** allowed at any time; the rest of the chat stays on the phone.
- **Phone → hosted in a chat that already has messages:** a confirm sheet first: "Earlier messages in this chat, including what NovaAgent read for them, will be sent to {model}." Buttons: Cancel / Send to {model}. (Design to come from Stitch; until then reuse the existing confirm sheet, design 37.)
- **The chip shows this chat's brain**, so the user always sees where this chat goes.
- **Removing the connection** moves every hosted chat back to the phone model.

## How it works: one loop, a second engine
```
run_turn (nova-brain/src/turn.rs)  ← unchanged: tool loop, nova-policy, ask-first, taint
   └─ trait LlmEngine (turn.rs:72)
        ├─ SlotLlmEngine    (phone model through ModelSlot / LiteRT-LM)
        └─ HostedLlmEngine  (new: HTTP to the hosted model)
```
- `HostedLlmEngine` turns each `LlmRequest` into an API request and streams the reply into the same `TokenSink`.
- A tool call in the API reply (`tool_use` / `tool_calls`) is written to the sink as our own wire text, `nova_brain::tool_wire::format_call(...)`, so `ToolCallFilter` and the loop see exactly what LiteRT-LM gives them today.
- No agent SDK, no Anthropic Tool Runner, no server's own agent features: those run tools themselves and would bypass `nova-policy`.
- No HTTP server on the phone.

## Two API formats, picked from the URL
| URL host | Format | Endpoint | Key |
|---|---|---|---|
| `api.anthropic.com` | Anthropic Messages | `POST https://api.anthropic.com/v1/messages` | required, header `x-api-key` |
| anything else | OpenAI-compatible | `POST {base}/chat/completions` (base as typed, e.g. `http://192.168.1.20:11434/v1`) | optional, header `Authorization: Bearer …` |

Screen 73 has no format switch; the host decides. A trailing `/` or `/v1` on an Anthropic URL is ignored.

### Request mapping (`LlmRequest` → API)
| `LlmRequest` | Anthropic | OpenAI-compatible |
|---|---|---|
| `system` | `system` | first message `role: system` |
| `history` USER text | `user` text block | `role: user` |
| `history` MODEL text | `assistant` text block | `role: assistant` |
| `history` MODEL tool call (`parse_call_turn` matches) | `assistant` `tool_use` block | `role: assistant` with `tool_calls` |
| `history` USER with `tool` set | `user` `tool_result` block, `tool_use_id` of the call before it | `role: tool`, `tool_call_id` of the call before it |
| `user` / `user_tool` | same as the two rows above | same |
| `tools` | `{name, description, input_schema}` from `to_open_api_json` | `{type: function, function: {name, description, parameters}}` |
| `images` (file paths) | `image` block, base64, `media_type` from the extension | `image_url` with a `data:` URL |
| `max_tokens` | `max(max_tokens + thinking_tokens, 16000)` (thinking counts as output) | `max_tokens` |
| `temperature` | **not sent** (API version 2026-10-21 rejects it) | `temperature` |
| `stop` | `stop_sequences` if not empty | `stop` if not empty |
| `thinking_tokens` | `output_config.effort`: `low` when 0, else `medium`. Never send `thinking` (Opus 5.5 can't turn it off) | ignored |
| one call per step | `tool_choice: {type: auto, disable_parallel_tool_use: true}` | `parallel_tool_calls: false` |

Tool-call ids: the API's real id inside a turn; for calls replayed from older turns, make a stable id from the turn index (`call_3`). Tool arguments: JSON values become strings the way `ToolWire.callText` does (whole numbers without `.0`).

### Anthropic specifics
- Headers: `x-api-key`, `anthropic-version: 2026-10-21`, `content-type: application/json`, `anthropic-beta: server-side-fallback-2026-07-01`.
- Body adds `stream: true` and `fallbacks: "default"` (when the model declines for safety reasons, the API retries on a fallback model in the same call). Haiku 5.5 has no fallback: leave both out for `claude-haiku-*`.
- Default model on Test when the field is empty: `claude-opus-5-5`.
- **Thinking blocks must go back unchanged.** Inside one turn, keep each assistant reply's content blocks exactly as received (`thinking` with its `signature`, `text`, `tool_use`, and any block type we don't know, copied from `content_block_start`). When the next step's history has that call, send the kept blocks instead of rebuilding them. The engine is created per turn, so this state never outlives the turn. Older turns are rebuilt from text, without thinking. Within a turn, build every request with the same system, tools and history serialization (append-only), or the API rejects the kept thinking blocks; if the tools or system differ from the previous step, drop the kept blocks.
- SSE: `content_block_start`, `content_block_delta` (`text_delta` → sink; `thinking_delta`, `signature_delta`, `input_json_delta` → kept block only), `content_block_stop` (a finished `tool_use` → `format_call` text → sink), `message_delta` (`stop_reason`), `message_stop`, `error`. Ignore unknown events.
- `stop_reason: refusal` → error "The hosted model declined to answer."

### OpenAI-compatible specifics
- Body adds `stream: true`. SSE lines `data: {…}` until `data: [DONE]`.
- `choices[0].delta.content` → sink. `delta.tool_calls[i]` arrive in pieces: join `function.arguments` by index, then at `finish_reason: tool_calls` write `format_call` text to the sink.
- `delta.reasoning_content` / `delta.reasoning`: ignore. Inline `<think>…</think>` is already removed by the loop's `ThinkFilter`.
- A server that can't do tools (error mentioning tools, or HTTP 400 when `tools` is sent): fail with "This model can't use tools. Pick another model or use the phone model." Don't silently drop the tools.

## Rules
- **Off by default.** No connection saved → nothing is ever sent; the model picker shows only phone models. With a connection, only chats switched to it send anything.
- **Which turns may use it** (`nova-policy`, the only place): `may_use_hosted(source)` is true only for typed chat (`TurnSource::Brain`). The voice bubble, live voice, scheduled tasks and notification triage always use the phone model; if no phone model is ready they fail as today.
- **What is sent:** everything the turn would give the phone model (system prompt, history, tool results including notes, notifications, screen text, files), because the model needs them to act. The Settings screen says so in one line: "Chats with this model, including what NovaAgent reads for it, are sent to this server."
- **Ask-first is unchanged.** Every action still goes through `nova-policy` and the confirm card.
- **Plain `http://`** only for loopback, private and link-local addresses (reuse `page_fetch::is_blocked_host`: blocked there = private here). A public address must be `https://`; a key is never sent over `http://` to a public address. Android's cleartext setting doesn't apply (requests go through Rust/rustls), so this check in `nova-net` is the guard.
- **Errors** (as `LlmError::GenerationFailed`, never logging the key or message text): 401/403 "Hosted model: key not accepted", 404 "Hosted model: model not found on the server", 429/529 "Hosted model: busy, try again soon", connect/timeout "Hosted model: server not reachable". No automatic switch to the phone model.
- **Indicator:** in a hosted chat the header model chip shows the hosted model's name (e.g. "Claude Opus 5.5" or "qwen2.5-coder:7b").
- **Replies stay in English** (system prompt unchanged).

## Screen 73: Connect local LLM
- Fields: Server URL (placeholder `http://127.0.0.1:1234/v1`), Model name (`qwen2.5-coder:7b`), API key (optional, password field).
- **Test:** Anthropic → `GET /v1/models/{model}`; OpenAI → `GET {base}/models`, and the model id must be listed when the server returns a list. Status line: "Connected to {model}" (accent), or the error text above (destructive), or "Enter both a server URL and model name".
- **Connect:** saves the connection (URL and model in settings, key in `SecretStore`). It doesn't switch any chat. **Cancel:** goes back without saving.
- When a connection exists, the screen opens filled in (key shown as `••••last4`) with a **Remove** action.
- One connection at a time.

## Where the code goes
- **`nova-net/src/hosted_llm.rs`** (new; add path dependency `nova-types`): `HostedConfig {base_url, model, api_key}`, `stream_chat(cfg, req, on_text, on_call, cancel)`, `test_connection(cfg)`, request builders and both SSE parsers. reqwest blocking, read timeout 60 s, connect timeout 10 s; check `cancel` between SSE lines. Unit tests feed recorded SSE text and check request JSON; no network in tests.
- **`nova-ffi`:** `HostedLlmEngine` implementing `nova_brain::turn::LlmEngine` (`await_switch`/`request_reload` no-ops, `is_available`/`is_ready` true, `cancel` sets the turn's flag). `run_turn` gains `hosted: Option<FfiHostedConfig>` and `source: FfiTurnSource`; it uses `HostedLlmEngine` only when `hosted` is set and `nova_policy::may_use_hosted(source)`, else `SlotLlmEngine` as now. Export `hosted_test_connection(cfg) -> FfiHostedTest`.
- **`nova-policy`:** `pub fn may_use_hosted(source: TurnSource) -> bool`, with tests. Add `TurnSource::Task` for scheduled tasks if they have no source yet.
- **`nova-store`:** `chats` gets a `brain TEXT NOT NULL DEFAULT 'phone'` column (migration to version 2, same pattern as `tasks.rs`); `ChatRecord.brain`; `set_chat_brain(id, brain)`; removing the connection runs `UPDATE chats SET brain = 'phone'`.
- **Kotlin:**
  - `SettingsRepository`: hosted URL and model. Key in `SecretStore` under `hosted_llm_key`.
  - `PhoneBrain`: when the turn's chat is hosted, pass `FfiHostedConfig` and the turn's source to `runTurn`; the host's `options()` gives `context_tokens = 32000`, `thinking_tokens = 0` and `model_id()` the hosted model name.
  - Callers pass the source: chat (`AgentEngine`) → Brain, voice bubble → Bubble, `TaskWorker` → Task.
  - `ui/settings/SettingsScreen.kt`: the "Connect local LLM" row from design 32 (icon `dns`), between Marketplace and Notifications.
  - `ui/settings/ConnectLocalLlmScreen.kt` (new) from design 73.
  - `ui/chat/ModelPicker.kt`: one extra row for the connected model; picking it sets the current chat's brain to hosted (with the confirm sheet when the chat has messages), picking a phone model sets it back to phone.

## Not included
Image generation; more than one connection; prompt caching; Claude-only server tools (web search, code execution); hosted models in the voice bubble or scheduled tasks; PDFs sent as documents; listing models from the server in a dropdown.
