# Brief for agy: one AgentRuntime in Rust (after bugs A and B pass on the phone)

Owner decision, 2026-12-20: the target is one `AgentRuntime` in Rust that both faces (the chat screen and the voice bubble, later the Swift app) talk to, and that alone talks to the chat database and the model:

```
Main app UI  ─┐                         ┌─ Shared chat DB (SQLite, per chat)
              ├─▶ AgentRuntime (Rust) ──┤
Voice bubble ─┘   loop + queue          └─ One LLM (LiteRT-LM / cloud)
```

One step of its loop: user + state (prompt, RAM, network) → route and compact → model → tool validator (schema, ask-first) → native action (Kotlin / Swift) → trim and store → next step.

## Today

The inner loop is Rust (`nova-brain::turn`), the ask-first rules are Rust (`nova-policy`), storage is Rust (`nova-store`). Everything around one turn is Kotlin, so the Swift app would have to copy it:

| Job | Kotlin today | Lines |
|---|---|---|
| Turn list, cancel, retry, one job per turn | `ChatViewModel`, `AgentEngine` | 654, 276 |
| Waiting for a card answer (confirm, pick contact, permission) | `ToolCardQueue` | 458 |
| Saving messages and replies | `ChatPersistence` (UI layer writes `ChatsStore`) | 125 |
| Learning facts, summary of older turns | `ChatMemory` (the summary lives only in memory, so it is lost on restart and shared across chats) | 186 |

## Goal

The Rust `AgentRuntime` (in `nova-brain`, exported by `nova-ffi`) owns a turn from submit to stored reply:

- `submit(chat_id, text, source, attachment?) -> turn_id`. It saves the user message, queues the turn (one model turn at a time; later ones wait in order), runs the loop and saves the reply.
- Events to a listener the UI implements: text delta, status, card shown (`Confirm`, `ChooseContact`, `NeedsPermission`, with a card id), card closed, done, failed.
- `answer(turn_id, card_id, answer)` for approve, deny or a picked contact. `cancel(turn_id)`. The timeout for an unanswered card lives here, not in Kotlin.
- History, facts and the summary of older turns are read from and written to `nova-store`, per chat. The summary is stored, so it survives a restart.
- Native actions stay host code: `PhoneHost.run_step` (Kotlin today, Swift later). The model engine stays `LlmEngine`.

Kotlin keeps only: drawing the thread from runtime events (`ChatThread`, `ReplyMarkdown`, the card views), voice (`VoiceController`, `HomeVoiceHost` reads the text deltas), the bubble, and the tools' `prepare`/`run`. `ChatViewModel` becomes a thin adapter: UI actions go to the runtime, runtime events go into UI state. `ToolCardQueue`, `ChatPersistence` and `ChatMemory` are deleted.

## Where each part lives (owner's reference layout, mapped to this repo)

Keep the existing crates, one job each (`docs/migration/rust-core.md` section 4). Do not merge them into one crate.

| Reference layout | This repo |
|---|---|
| `core/src/lib.rs` (UniFFI entry points: send, cancel, subscribe) | `nova-ffi` exports `AgentRuntime` with `submit`, `answer`, `cancel` and an event listener |
| `runtime.rs` (one runtime: queue, lock, events) | **new** `nova-brain/src/runtime.rs` |
| `agent.rs` (loop, local or cloud, compaction) | `nova-brain/src/turn.rs` (loop), `nova-policy::may_use_hosted` (local or cloud), **new** compaction in `nova-brain` (step 2) |
| `db.rs` (sessions, messages, summaries, memory) | `nova-store` (`chats.rs`, `memory.rs`); add the per-chat summary in step 2 |
| `tools.rs` (schemas, filtering, JSON checks) | `nova-brain` (`tool_specs.rs`, `tool_registry.rs`, `tool_call_parser.rs`), ask-first rules in `nova-policy` |
| `traits.rs` (`LlmProvider`, `PlatformAction`) | `nova-ffi` foreign traits `ModelEngine` / `SlotHost` and `PhoneHost` |
| `providers/local.rs` | the Kotlin `LiteRtEngine` behind `ModelEngine` (already) |
| `providers/openai_compat.rs`, `anthropic.rs` | `nova-net/src/hosted_llm.rs` (`ApiFormat::OpenAi`, `ApiFormat::Anthropic`), already there |
| `android/.../AgentHost.kt` (app-wide owner of runtime and engine) | `AppGraph` holds the one runtime and model slot; chat screen and bubble never reach SQLite or the engine directly |
| `ChatScreen.kt` (listens to events) | `ChatViewModel` + `ChatThread` as the thin adapter (step 4) |
| `VoiceBubbleService.kt` | `BubbleController` + `ui/bubble/BubbleOverlay`, hosted by `NovaAccessibilityService` (no separate service) |
| `platform/Actions.kt` | `host/phone/*` tools and `platform/*` (unchanged) |
| `ios/` tree | Phase 7 of `rust-core.md`, not part of this brief; Apple allows no overlay, so voice there is a sheet or an App Intent |
| `Justfile` (build Rust and bindings) | `scripts/build-core-android.sh`, run by Gradle (unchanged) |

## Steps (each one ships: phone-tested by Claude, then the next starts)

1. **Store.** The runtime saves the user message and the final reply (the same rows `ChatPersistence` writes today). Delete the writes in `ChatPersistence`; keep `load`, `search` and `delete` for the UI until step 4.
2. **Compact.** Port `ChatMemory` (fact learning, the older-turns summary) to Rust. The summary is stored per chat in `nova-store`, with a migration test. Delete `ChatMemory.kt`.
3. **Cards and queue.** The runtime holds the card wait, the answer, the timeout, cancel and the queue. Delete `ToolCardQueue.kt` and the turn-job bookkeeping in `ChatViewModel` and `AgentEngine`.
4. **Thin adapter.** `ChatViewModel` only maps events to UI state. `load`, `search` and `delete` call the runtime. Update `docs/migration/rust-core.md` (sections 2 and 9) to say where each job now lives.

## Rules

- `AGENTS.md` rules hold: every run, ask or refuse rule in `nova-policy`; no new dependencies beyond section 8 of `docs/migration/rust-core.md`; `cargo fmt`, `cargo clippy -D warnings`, `cargo test` and `./gradlew :app:testDebugUnitTest :app:assembleDebug` pass before review.
- No behaviour change visible to the user in any step, except that the summary now survives a restart.
- Move the Kotlin tests that cover moved logic to Rust; delete a Kotlin test only when its code is deleted.
- Each step is its own commit (or a few), and Claude reviews and phone-tests it before the next step starts.

## Done when (Claude checks on the S22 after each step)

1. Typed and bubble turns still show, speak and save the same way; a restart shows the same chat.
2. A long chat (more than the summary threshold) still answers about an early turn after the app is closed and reopened (after step 2).
3. A confirm card answered by tap, by the bubble's ✗, and left to time out each end the turn with the right code-written reply (after step 3).
4. Two requests sent fast run one after the other, both saved in order (after step 3).
