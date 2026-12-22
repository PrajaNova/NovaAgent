# Feature 43: Reply stats in chat (tokens, tokens per second, llama.cpp time) — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

Status: **built, phone-tested** (2026-12-23; bubble and Mac app not run). Branch: `reply-stats` (from `main` at `f6effa4`), worktree `../NovaAgent-reply-stats`. Builder: `agy`. Claude reviews, builds and tests on the phone (AGENTS.md).

**Goal (owner, 2026-12-23):** Under each reply from the on-device model, the chat shows how many tokens it generated, how fast (tokens per second), and how long llama.cpp took for the whole reply. Example:

```
62 tokens · 15.1 tok/s · 12.4 s
```

**Why it's built this way:**
- **The numbers already exist.** `runtime-llamacpp` measures every generate call (`format_gen_line`: `prompt_tokens`, `reused`, `prefill_ms`, `out_tokens`, `decode_ms`). They only reach the log today. A reply can take several generate calls (rounds: `search_tools`, the tool, the answer), so the brain adds them up per turn.
- **What the three numbers mean,** summed over every round of the turn:
  - tokens = generated tokens (`out_tokens`);
  - tok/s = generated tokens ÷ decode time (generation speed, the number people compare);
  - time = prefill + decode time inside llama.cpp. Tool run time and confirm-card waits are not counted: this is the model's time.
- **The text is made in Rust** (`nova-brain`), so Android and the Mac app show the same line.
- **No Stitch screen exists for this** (owner, 2026-12-23). It's one line in the design system's small grey text (`label-sm`, on-surface-variant `#9A9A9A` via `NovaType`/`NovaColors`), directly under the reply's action row (👍 👎 ↻ share copy … 🔊), in the space where "NovaAgent can make mistakes." sits on the newest reply. If the owner later adds it in Stitch, the screen is updated to match.
- **Saved with the message,** so it's still there when an old chat is reopened. Messages saved before this feature have no stats and show no line.
- **Only for the on-device model.** Hosted replies (feature 28) show no line. The bubble is voice only and shows nothing, but bubble turns are saved in chat history like typed ones, so their stats appear when the chat is opened.

**Tech Stack:** Rust (`nova-ports`, `nova-types`, `runtime-llamacpp`, `nova-brain`, `nova-store`, `nova-ffi`), Kotlin/Compose (`PhoneBrain`, `ChatViewModel`, the chat message UI), SwiftUI (`apps/apple`, only so it compiles and shows the same line).

## Global Constraints

- No new dependencies. Use `NovaColors`, `NovaType` from `ui/theme/NovaDesign.kt`; no hard-coded colours or sizes.
- `nova-policy` is untouched. Chat and bubble stay one path (`TurnEngine`).
- Stats never change the reply text, the history sent to the model, or what is spoken.
- Old databases open fine: the new column is added by a migration, and a missing value means "no stats".
- Before review, from the repo root: `cargo fmt --check`, `cargo clippy --workspace --all-targets -- -D warnings`, `cargo test --workspace`, `scripts/check-kotlin-imports.sh` (no worse than `main`), then:
  `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp cargo clippy -p runtime-llamacpp --features native --all-targets -- -D warnings`
  `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp NOVA_TEST_GGUF=$HOME/bench-llamacpp/models/qwen35-2b-q40.gguf NOVA_GGUF=$HOME/bench-llamacpp/models/qwen35-2b-q40.gguf cargo test -p runtime-llamacpp --features native --lib -- --ignored --test-threads=1`
  `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp scripts/build-core-android.sh`
  `cd apps/android && ./gradlew :app:assembleDebug`
  `scripts/build-mac-app.sh`
  Toolchain PATH: `$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$HOME/.avm/tools/android/37.2/sdk/cmake/3.22.1/bin`.
- Commit after each task on `reply-stats`. Never push, merge or touch `main`. `agy` never uses the phone. Never commit model files, secrets, `designs/` or `target/`.

## Review Focus

1. **Summing across rounds:** a three-round timer turn reports the sum of all three rounds, not only the last. Test: Task 2 `stats_sum_all_rounds`.
2. **Division by zero:** `decode_ms == 0` or `out_tokens == 0` never prints `inf`/`NaN`. Test: Task 2 `format_handles_zero`.
3. **Hosted replies show nothing.** Test: Task 2 `hosted_turn_has_no_stats`.
4. **Old databases** migrate and old messages load with no stats. Test: Task 3 `migration_adds_stats_column`.
5. **The stats line belongs to the right message** when two turns run back to back (chat, then bubble).

---

### Task 1: The runtime reports each generate's numbers

**Files:** `packages/nova-types/src/lib.rs`, `packages/nova-ports/src/lib.rs`, `packages/runtime-llamacpp/src/lib.rs`, any `TokenSink` implementations (`nova-brain`, `nova-ffi`, `runtime-fake`, tests).

**Interfaces:**
- `nova_types::GenStats { prompt_tokens: u32, reused_tokens: u32, prefill_ms: u64, out_tokens: u32, decode_ms: u64 }` (`Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize`).
- `TokenSink::on_stats(&self, stats: GenStats) {}`: a provided method (default does nothing), so existing sinks need no change.
- `runtime-llamacpp` calls `sink.on_stats(...)` once per successful or cancelled generate, with the same numbers it logs in the `gen …` line (build both from one place).
- `runtime-hosted` and `runtime-fake` never call it. `runtime-fake` gets a way for tests to make it report stats (e.g. a field on its scripted reply).

- [ ] **Step 1: Write the failing tests:** `runtime-llamacpp` (fake backend, existing test style) `generate_reports_stats` (the sink receives one `GenStats` whose numbers match the `gen` line). Native ignored: `real_generate_reports_stats` (`out_tokens > 0`, `decode_ms > 0`).
- [ ] **Step 2: Run** → the new tests fail.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** all the checks → PASS.
- [ ] **Step 5: Commit** `runtime: each generate reports its token and time numbers`.

---

### Task 2: The brain sums a turn and sends one stats event

**Files:** `packages/nova-types/src/lib.rs` (`TurnEvent`), `packages/nova-brain/src/turn/*` (the turn loop and its sink), a new `packages/nova-brain/src/reply_stats.rs`.

**Interfaces:**
- `nova_types::ReplyStats { rounds: u32, prompt_tokens: u32, reused_tokens: u32, out_tokens: u32, prefill_ms: u64, decode_ms: u64 }` with `fn add(&mut self, g: GenStats)`, `fn total_ms(&self) -> u64` (prefill + decode), `fn tokens_per_second(&self) -> Option<f64>` (`None` when `decode_ms == 0` or `out_tokens == 0`).
- `nova_brain::reply_stats::format(stats: &ReplyStats) -> String`:
  - `"{out} tokens · {tps:.1} tok/s · {secs} s"`, where `secs` is `total_ms / 1000` with one decimal below 10 s (`"4.9 s"`) and none from 10 s up (`"38 s"`).
  - `"1 token"` when `out == 1`.
  - Without a speed: `"{out} tokens · {secs} s"`.
- `TurnEvent::Stats { stats: ReplyStats }`, sent once, just before `TurnEvent::Done`, only when at least one round reported `GenStats`. Not sent on `Failed`.

- [ ] **Step 1: Write the failing tests** (fake LLM helpers in `turn/mod.rs`, plus `reply_stats.rs`):
  - `stats_sum_all_rounds`: a three-round turn whose fake rounds report (10 out, 500 ms decode), (20, 1000), (30, 1500) → one `Stats` event with `out_tokens == 60`, `decode_ms == 3000`, `rounds == 3`, placed right before `Done`.
  - `format_examples`: (62 tokens, 4100 ms decode, 8300 ms prefill) → `"62 tokens · 15.1 tok/s · 12 s"`; (24, 1363, 237) → `"24 tokens · 17.6 tok/s · 1.6 s"`; one token → `"1 token · …"`.
  - `format_handles_zero`: (5 tokens, `decode_ms == 0`, 200 ms prefill) → `"5 tokens · 0.2 s"`, no `inf`/`NaN`.
  - `hosted_turn_has_no_stats`: a turn where the LLM reports nothing → no `Stats` event.
  - `failed_turn_has_no_stats`.
- [ ] **Step 2: Run** `cargo test -p nova-brain` → the new tests fail.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** all the checks → PASS.
- [ ] **Step 5: Commit** `brain: one stats event per reply, summed over its rounds`.

---

### Task 3: Saved with the message

**Files:** `packages/nova-store/src/chats.rs` (schema, migration, read/write), the store's message type, `packages/nova-ffi` (the FFI message type and `TurnEvent` mirror, plus `format_reply_stats(stats) -> String` exported for the apps).

**Interfaces:**
- `messages.stats TEXT` (nullable): `ReplyStats` as JSON. Added by `migrate_chats` with a version bump, following the existing migration pattern.
- The stored message type gains `stats: Option<ReplyStats>`; reads with a missing or unparsable value give `None`.
- FFI: `FfiTurnEvent::Stats { stats }`, the stored message's `stats`, and an exported `format_reply_stats`.

- [ ] **Step 1: Write the failing tests:** `migration_adds_stats_column` (a database at the previous version with one message → opens, the message has `stats == None`); `stats_round_trip` (save a reply with stats, read it back equal); `bad_stats_json_reads_as_none`.
- [ ] **Step 2: Run** → the new tests fail.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** all the checks → PASS.
- [ ] **Step 5: Commit** `store: replies keep their stats`.

---

### Task 4: Android shows the line

**Files:** `apps/android/.../core/PhoneBrain.kt` (map `FfiTurnEvent.Stats`), `core/AgentEngine.kt` / the Kotlin `TurnEvent`, `ui/chat/ChatViewModel.kt` (attach to the reply being built, save it), the chat message composable that draws the action row.

- `ChatViewModel` keeps the stats with the assistant message of the turn that produced them (by turn id, not "the last message"), and saves them with that message.
- Under the reply's action row: `Text(formatReplyStats(stats))` in `NovaType` label-sm, `NovaColors` on-surface-variant, start-aligned with the action row's first icon, with `semantics { contentDescription = "Reply took …" }` spelled out ("62 tokens, 15.1 tokens per second, 12 seconds"). No line when stats are null.
- On the newest reply, the line sits above "NovaAgent can make mistakes."
- The bubble shows nothing new.

- [ ] **Step 1: Implement**, following the existing chat UI code.
- [ ] **Step 2: Run** all the checks, including `./gradlew :app:assembleDebug` → PASS.
- [ ] **Step 3: Commit** `android: the chat shows tokens, speed and model time under each reply`.

---

### Task 5: Mac app

**Files:** `apps/apple/Sources/NovaAgentMac/Chat/ChatViewModel.swift` and its message view.

- Handle the new `.stats` event the same way as Android (attach to the reply by turn, save it), and show the same line from `formatReplyStats` under the reply in the Mac app's existing small secondary text style.

- [ ] **Step 1: Implement.**
- [ ] **Step 2: Run** `scripts/build-mac-app.sh` and all the other checks → PASS.
- [ ] **Step 3: Commit** `mac: reply stats under each reply`.

---

### Task 6: Docs, then Claude's review and phone test

- [ ] (agy) `docs/features/README.md`: add row 43, status **built**. This file: Status → **built**, "phone test: pending". Commit `Docs: reply stats`.
- [ ] (Claude) Review the branch against this plan and the Review Focus list, and run every check.
- [ ] (Claude) Phone test (silent requests at night, AGENTS.md): typed "hi" and "what is the time" in chat → a stats line under each reply whose numbers match the `gen` log lines summed per turn. Reopen the chat (force-stop and relaunch) → the lines are still there. A bubble request ("hi") → nothing on the bubble; the line appears in the chat history.

## Builder notes


### Phone test (Claude, S22, 2026-12-23 00:37)

- New chat, "hi" → `9 tokens · 12.2 tok/s · 1.0 s` (log: out 9, decode 740 ms, prefill 244 ms). "what is the time" (two rounds: `get_time`, then the answer) → `33 tokens · 15.8 tok/s · 3.3 s` (log: 13 + 20 tokens, decode 739 + 1347 ms, prefill 526 + 666 ms). Both match the `gen` lines summed per turn.
- Force-stop and relaunch, open the chat from the sidebar → both lines are still there. Screen reader text: "Reply took 9 tokens, 12.2 tokens per second, 1.0 seconds".
- On the newest reply the line sits above "NovaAgent can make mistakes.", as planned. It lines up with the first action icon, so it starts about 16 px to the right of "NovaAgent can make mistakes.".
- Not checked: the bubble. Reinstalling the APK turns NovaAgent's accessibility service off, so there was no bubble.
- Mac: `scripts/build-mac-app.sh` builds; the Mac app was not run.
