# Feature 28: Claude as an opt-in chat brain

Status: **planned** (2026-12-19). Owner decision, 2026-12-19: Claude may be used for chat only, when the user turns it on with their own API key. The phone brain stays the default and the only brain that runs tools.

## Summary
In Settings → Phone brain the user can paste an Anthropic API key and turn on "Use Claude for chat". A chat then shows a small switch, Phone / Claude. With Claude chosen, the user's messages in that chat go to Anthropic and the reply streams back. Claude never calls phone tools.

## Behaviour
- **Off by default.** No key means no switch and nothing is ever sent.
- **What is sent:** only that chat's user and model text messages, plus a short system prompt ("You are NovaAgent's chat helper. You can't act on the phone. Reply in English."). Never sent: memories, notes, notifications, screen text, files, attachments, tool results, contacts, the device name.
- **No tools.** A turn in Claude mode does not go through `PhoneBrain`'s tool loop and offers no tools. If the user asks for a phone action, Claude says to switch back to Phone.
- **A chat that already has tool results or attachments** can be switched to Claude only for new messages: earlier tool-result turns are left out of what is sent.
- **Model:** `claude-opus-5-5` by default; Settings lets the user pick `claude-sonnet-5-5` or `claude-haiku-5-5` (cheaper).
- **Errors** show in the chat as a normal failed reply: "Claude: key not accepted", "Claude: no internet", "Claude: too many requests, try again soon", or "Claude declined to answer" (stop_reason `refusal`).
- **Indicator:** every Claude reply is labelled "Claude" so the user always knows the text left the phone.

## Where the code goes
- **Rust `nova-net`:** `claude_chat.rs` — one blocking streaming call to `POST https://api.anthropic.com/v1/messages` with reqwest (already a dependency; no SDK for Rust, so raw HTTP).
  - Headers: `x-api-key`, `anthropic-version: 2026-10-21`, `content-type: application/json`.
  - Body: `model`, `max_tokens: 16000`, `stream: true`, `system`, `messages` (role `user`/`assistant`, text only), `output_config: {effort: "low"}` (chat). No `temperature`/`top_p` (rejected), no `thinking` field (adaptive by default).
  - Parse SSE: `content_block_delta` with `delta.type == "text_delta"` → emit `delta.text`; `message_delta` → read `stop_reason`; `message_stop` → end; `error` event → typed error. Ignore unknown event types and `thinking` blocks.
  - Map HTTP 401/403 → `BadKey`, 429/529 → `Busy` (retryable), network → `Offline`, `refusal` → `Refused`. Never log the key or message text.
  - Cancellation via the same `CancelToken` style used by downloads.
  - Unit tests feed recorded SSE text to the parser (no network in tests).
- **`nova-ffi`:** expose `claude_chat(args, cancel, sink)` like the existing net calls.
- **Kotlin:**
  - Key storage: encrypt with an Android Keystore AES key and keep the ciphertext in DataStore (no new dependency). Show only "sk-ant-…last4" after saving; a Remove button.
  - A `ClaudeChat` class in `host/llm/` that turns a chat's history into the FFI request and returns `Flow<String>`.
  - The chat turn path picks `ClaudeChat` instead of `PhoneBrain` when the chat's mode is Claude; mode stored per chat in `nova-store` (`ChatRecord`, new `brain` column, default `phone`).
- **`nova-policy`:** add `fn may_send_to_cloud(source: TurnSource) -> bool` returning true only for a typed chat turn (not voice bubble, not scheduled tasks, not notification triage). The Kotlin path asks it before sending.

## Not included
Tool use through Claude, Claude in the voice bubble or scheduled tasks, image or file attachments to Claude, prompt caching, any other cloud provider.

## AGENTS.md change
"The brain runs on the phone only" becomes: "The brain runs on the phone. The only exception is feature 28: Claude for chat, off by default, with the user's own key, no tools."
