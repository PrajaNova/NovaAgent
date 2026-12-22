# Feature 36: Prompt reuse, stable system prompt, tool keywords — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

Status: **built** (2026-12-22; phone test: pending). Branch: `prompt-reuse` (from `native-tool-calling` at `ba496d9`), worktree `../NovaAgent-prompt-reuse`. Builder: `agy`. Claude reviews, builds and tests on the phone (AGENTS.md).

**Goal:** Stop re-reading the whole prompt on every model call. On the S22 the timer request ("set a timer for 2 minutes") spends 42 s of 68 s reading prompts: 725, 1203 and 1266 tokens (8.2 s, 15.6 s, 18.4 s). The third round repeats the second almost exactly, and the next turn repeats the system prompt.

**Why it's built this way:**
- **Snapshots, not trimming.** Qwen3.5 is a hybrid model, partly recurrent. Its memory can't be cut back to an earlier position (`llama_memory_seq_rm` fails for a partial range on recurrent layers). So we save a full copy of sequence 0's state (`llama_state_seq_get_data_ext`, flags 0) at chosen points. Later we restore the longest copy whose tokens start the new prompt, and read only the rest. The same scheme works for plain transformer models.
- **Deferred tool loading isn't possible.** llama.cpp supports `defer_loading` tools, but Qwen3.5's GGUF template never mentions it, so every tool would still be printed. Found tools stay in the tool list, as today. The round right after `search_tools` changes the tool list at the top of the prompt, so it is still read in full. All other rounds and turns can reuse.
- **The system prompt must stop changing between turns** (owner decision 2026-12-22). Today it holds the time (it changes every minute) and the facts picked for each question, so nothing matches across turns. Both move into a short context block at the start of the current user message.
- **Keywords per tool:** `search_tools` matches only words in a tool's name and description, so "wake me up at 7" finds nothing. A keyword table fixes that.

**Tech Stack:** Rust (`runtime-llamacpp`, `nova-brain`), the `nova_chat` C++ wrapper, llama.cpp at `8fc9d4a`.

**Spec:** This document, plus `docs/features/35-native-tool-calling.md` (the runtime it builds on).

## Global Constraints

- llama.cpp stays at `8fc9d4a`; never edit the checkout. No new Rust or Android dependencies.
- Every new C function in `nova_chat.cpp` catches all exceptions, exactly like the existing ones.
- Reuse must never change what the model is asked: the tokens the model has read are always identical to the full prompt's tokens. When anything doesn't fit (no match, restore fails, size mismatch), clear the memory and read the whole prompt, as today.
- Snapshot memory cap: **192 MiB** in total. Saved copies are dropped on `load`, `unload` and `free`.
- `nova-policy` untouched. Chat and bubble stay one path. Stored chat history keeps the raw user text: the context block is added only when building the request.
- Layer rules (`nova-layers`) still pass; `runtime-llamacpp` does not depend on `nova-brain`.
- Before review, from the repo root: `cargo fmt --check`, `cargo clippy --workspace --all-targets -- -D warnings`, `cargo test --workspace`, then:
  `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp cargo clippy -p runtime-llamacpp --features native --all-targets -- -D warnings`
  `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp NOVA_TEST_GGUF=$HOME/bench-llamacpp/models/Qwen3.5-4B-Q4_K_M.gguf cargo test -p runtime-llamacpp --features native -- --ignored --test-threads=1`
  `LLAMA_CPP_DIR=$HOME/bench-llamacpp/llama.cpp scripts/build-core-android.sh`
  Toolchain PATH: `$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$HOME/.avm/tools/android/37.2/sdk/cmake/3.22.1/bin`.
- Commit after each task on `prompt-reuse`. Never push, merge or touch `main`. `agy` never uses the phone. Never commit model files or secrets.

## Review Focus

1. **A stale snapshot after a model switch** must never be restored (wrong model, wrong state → nonsense or a crash). Test: Task 3 `cache_is_dropped_on_load_and_free`.
2. **A snapshot equal to the whole new prompt**: llama.cpp needs at least one new token to produce logits, so reuse is capped at `prompt.len() - 1`. Test: Task 2 `reuse_leaves_at_least_one_token`.
3. **A failed restore** (size mismatch, `set_data` returns 0) falls back to a full read, and the reply is still correct. Test: Task 3 `failed_restore_falls_back_to_full_prefill`.
4. **Context overflow / long chats**: the brain drops old history when the window is full, which changes the prompt's start. That must simply miss the cache, never mismatch. Test: Task 2 `different_start_is_a_miss`.
5. **The model treating the context block as the question** ("Now: Monday…" answered instead of "hi"). Checked on the phone in Task 6; the block's wording is fixed below.

---

### Task 1: Message start positions from `nova_chat`

**Files:** Modify `packages/runtime-llamacpp/shim/nova_chat.h`, `shim/nova_chat.cpp`, `src/chat.rs`.

**Interfaces:**
- C: `char * nova_turn_message_starts(const nova_turn * turn, const llama_token * tokens, size_t n_tokens, char ** err);` returns a JSON array `[{"role": "system"|"user"|"assistant"|"tool", "pos": <token index>}]` in prompt order, built from `turn->session.message_delimiters().split(tokens)` with `common_chat_role_to_string`.
- Rust: `NativeTurn::message_starts(&self, tokens: &[TokenId]) -> Result<Vec<(String, usize)>, String>`.

- [x] **Step 1: Write the failing native ignored test** `native_message_starts_find_last_user`: request = system `"S"`, user `"hi"`, one tool. Tokenize `start.prompt` with the vocab and call `message_starts` → it contains `("user", p)` with `0 < p < tokens.len()`, and the detokenized `tokens[p..]` starts with `"<|im_start|>user"`.
- [x] **Step 2: Run** the native ignored tests → the new test fails.
- [x] **Step 3: Implement.** If `split` reports byte offsets rather than token indices at `8fc9d4a`, convert to token indices and note it under "## Builder notes".
- [x] **Step 4: Run** all the checks in Global Constraints → PASS.
- [x] **Step 5: Commit** `nova_chat: message start positions`.

---

### Task 2: Snapshot cache logic (pure Rust, runs in CI)

**Files:** Create `packages/runtime-llamacpp/src/prompt_cache.rs`; modify `src/lib.rs` (`mod prompt_cache;`).

**Interfaces (Produces):**
```rust
pub(crate) struct Snapshot { pub tokens: Vec<TokenId>, pub state: Vec<u8> }
pub(crate) enum Reuse { None, Live { keep: usize }, Snapshot { index: usize, keep: usize } }
pub(crate) struct PromptCache { /* user_snaps: VecDeque<Snapshot> (max 3), end_snap: Option<Snapshot>, max_bytes: usize */ }
impl PromptCache {
    pub(crate) fn new(max_bytes: usize) -> Self;
    pub(crate) fn choose(&self, prompt: &[TokenId], live: &[TokenId]) -> Reuse;
    pub(crate) fn snapshot(&self, index: usize) -> &Snapshot;   // index as returned by choose
    pub(crate) fn has(&self, tokens: &[TokenId]) -> bool;
    pub(crate) fn insert_user(&mut self, snap: Snapshot);       // "start of the last user message" copies
    pub(crate) fn insert_end(&mut self, snap: Snapshot);        // "end of prompt" copy, only the latest is kept
    pub(crate) fn clear(&mut self);
    pub(crate) fn total_bytes(&self) -> usize;
}
```
Rules:
- `choose`:
  - `Live { keep: live.len() }` when `live` (every token currently in the model's memory) is a prefix of `prompt` and `live.len() < prompt.len()`.
  - `Snapshot { index, keep: snap.tokens.len() }` for the longest snapshot whose tokens are a prefix of `prompt` with `len < prompt.len()`.
  - When both qualify, pick the larger `keep`, preferring `Live` on a tie. Otherwise `None`.
- Inserting a snapshot whose tokens equal an existing one replaces it.
- Eviction: at most 3 user snapshots (drop the least recently chosen or inserted first). The end snapshot is a single slot. Then drop the oldest user snapshots until `total_bytes() <= max_bytes`. A single snapshot larger than `max_bytes` is not stored.

- [x] **Step 1: Write the failing tests:**
  - `live_prefix_is_reused`: live `[1,2,3]`, prompt `[1,2,3,4]` → `Live { keep: 3 }`.
  - `longest_snapshot_wins`: snapshots `[1,2]` and `[1,2,3]`, prompt `[1,2,3,9]`, live `[7]` → `Snapshot` with keep 3.
  - `reuse_leaves_at_least_one_token`: snapshot `[1,2,3]`, prompt `[1,2,3]` → `None`.
  - `different_start_is_a_miss`: snapshot `[1,2,3]`, prompt `[9,2,3,4]` → `None`.
  - `live_beats_shorter_snapshot`: live `[1,2,3,4]`, snapshot `[1,2]`, prompt `[1,2,3,4,5]` → `Live { keep: 4 }`.
  - `user_snapshots_capped_at_three`: after 4 distinct `insert_user`, `has(first)` is false.
  - `end_snapshot_keeps_latest`: `insert_end(a)` then `insert_end(b)` → `has(a)` false, `has(b)` true.
  - `byte_cap_evicts_oldest`: `max_bytes = 10`, user snapshots with 6 bytes of state each → after the second insert only the second remains.
  - `oversized_snapshot_is_not_stored`.
- [x] **Step 2: Run** `cargo test -p runtime-llamacpp` → the new tests fail.
- [x] **Step 3: Implement.**
- [x] **Step 4: Run** `cargo test -p runtime-llamacpp` and clippy → PASS.
- [x] **Step 5: Commit** `runtime-llamacpp: prompt snapshot cache logic`.

---

### Task 3: The backend reuses memory through snapshots

**Files:** Modify `packages/runtime-llamacpp/src/backend.rs`, `src/real.rs`, `src/lib.rs`.

**Interfaces:**
- Consumes: Task 1 `NativeTurn::message_starts`; Task 2 `PromptCache`.
- Produces: `Backend::prefill(&mut self, tokens: &[TokenId]) -> Result<usize, LlmError>`, returning the number of reused tokens (fake backends return 0).
- Produces: `LlamaRuntime::set_prompt_cache(&self, enabled: bool)` (default on), used by tests to compare with and without reuse.
- Produces: `format_gen_line` gains `reused` and prints `gen prompt_tokens=… reused=… prefill_ms=…`.

`RealBackend` behaviour:
- **State it keeps:**
  - `live: Vec<TokenId>` mirrors exactly what is in sequence 0's memory. `decode_chunk` appends; clear empties.
  - `cache: PromptCache` (192 MiB).
  - `cache_enabled: bool`.
- **`prefill(tokens)`:**
  1. With the cache disabled, or on `Reuse::None`: clear the memory (as today) and read everything.
  2. `Live { keep }`: read `tokens[keep..]` from `pos = keep`.
  3. `Snapshot { index, keep }`: clear the memory, then `llama_state_seq_set_data_ext(ctx, state, len, 0, 0)`. If the result is not equal to `state.len()`, log it, clear, and read everything. Otherwise set `pos = keep`, `live = tokens[..keep]`, and read `tokens[keep..]`.
  4. **Copy points:** `u` = the position of the last `"user"` entry from `message_starts(tokens)` (skip if there is none, if `u <= keep`, or if `cache.has(&tokens[..u])`). While reading, stop at `u`, save a copy (`llama_state_seq_get_size_ext` / `get_data_ext`, flags 0) with `insert_user`, then continue. After the last chunk, save the end copy with `insert_end` (skip it if `has`).
  5. Log one line per prefill: `cache hit=live|snapshot|none reused=N save_ms=… restore_ms=… bytes_total=…`.
- **`load`, `unload` and `free`** clear `cache` and `live`.

- [x] **Step 1: Write the failing tests:**
  - FakeBackend tests in `lib.rs`: `gen_line_reports_reused` (fake `prefill` returns 5 → the gen log line contains `reused=5`; use the existing `format_gen_line` test style).
  - Native ignored tests (Qwen3.5-4B, CPU) in `lib.rs`:
    - `second_identical_request_reuses_prompt`: generate the timer request twice. The second `prefill` reports `reused > 0` (expose the last reused count through a `#[cfg(test)]` accessor or by capturing the log), and both replies call `set_timer` with `seconds` 60.
    - `tool_round_reuses_previous_prompt`: request A = the timer request. Request B = A + history [assistant call `set_timer {"seconds":60}`, tool result "Timer set for 1 min"]. After A, B reports `reused >= prompt_tokens(A) / 2`, and B's reply matches a cache-disabled run in kind: no tool call, non-empty text.
    - `failed_restore_falls_back_to_full_prefill`: corrupt the stored snapshot bytes through a `#[cfg(test)]` hook. The next request reports `reused == 0` (or a live hit) and still answers correctly.
    - `cache_is_dropped_on_load_and_free`: after `unload` then `load`, the first request reports `reused == 0`.
- [x] **Step 2: Run** → the new tests fail.
- [x] **Step 3: Implement.**
- [x] **Step 4: Run** all the checks in Global Constraints, including the Android build → PASS. Record the snapshot sizes the native tests log under "## Builder notes".
- [x] **Step 5: Commit** `runtime-llamacpp: reuse model memory through prompt snapshots`.

---

### Task 4: Time moves from the system prompt to the user message (updated 2026-12-22)

**Files:** Modify `packages/nova-brain/src/prompts.rs`, `src/turn/loop_.rs` (`build_request`), `src/turn/tools.rs` (`fits_with`), and the tests that build system prompts (`turn/mod.rs` about lines 1409 and 1653).

**Interfaces:**
- Produces: `pub fn user_with_time(now_iso: &str, input: &str) -> String`.
- `prompts::system(…)` keeps its signature: it no longer writes the `Now:` line, and keeps the `facts` block after the voice line when `facts` is non-empty (owner decision 2026-12-22, replacing the earlier move of facts into the user message).

Exact text of `user_with_time` (`{when}` = `format_when(now_iso)`):
```
Now: {when}.

{input}
```

`build_request`: in both branches, the current user message (`user` when `exchange` is empty, otherwise the `LlmTurn` built from `ctx.input`) uses `user_with_time(ctx.now, ctx.input)`. Older history turns are unchanged. `fits_with` puts the same line in its estimate's `user`, so the size check stays honest.

- [x] **Step 1: Write the failing tests:**
  - `prompts.rs`: `system_has_facts_but_no_time` (`system(NOW, …, facts = "- likes tea", …)` contains `"likes tea"` and not `"Now:"`). `user_with_time_formats_line` (exact string: `"Now: {when}.\n\nhi"`).
  - `turn/mod.rs`: `request_user_message_carries_context` (the first request's `user` starts with `"Now: "`, ends with `"\n\nset a timer"`, and does not contain the facts; in a tool round, the `LlmTurn` for the user message does the same; `system` contains the facts and no `"Now:"`).
- [x] **Step 2: Run** `cargo test -p nova-brain` → the new tests fail.
- [x] **Step 3: Implement**, and update the existing tests that expected `Now:` in the system prompt.
- [x] **Step 4: Run** all the checks → PASS.
- [x] **Step 5: Commit** `nova-brain: time and facts go with the user message, system prompt stays stable`.

---

### Task 5: Keywords for `search_tools`

**Files:** Modify `packages/nova-brain/src/search_tools.rs`.

**Interfaces:** `const KEYWORDS: &[(&str, &[&str])]`: tool name → single lowercase words. In `search`, a tool's keyword tokens (run through the same `tokenize`/`stem`) count as name tokens in `score_entry`.

- Give every tool in `all_specs()` except `search_tools` an entry with 2–6 everyday words a person would say that are not already in its name or description. For example `set_alarm`: wake, morning, alarm, clock. `flashlight`: torch, light, dark. `remind`: remember, remind, later. `read_calendar`: schedule, agenda, meeting, appointment. `message`: text, sms. `phone_call`: ring, dial.

- [x] **Step 1: Write the failing tests:**
  - `every_tool_has_keywords`: each `all_specs()` name except `search_tools` appears in `KEYWORDS`, and every `KEYWORDS` name exists in `all_specs()`.
  - `everyday_words_find_tools`, each a `search(q, &all_specs(), &[])` whose hit names include the expected tool: "wake me up at 7" → `set_alarm`; "turn on the torch" → `flashlight`; "what's on my schedule today" → `read_calendar`; "text my brother" → `message`; "ring mom" → `phone_call`.
  - The existing `example_queries_rank_expected_tools_and_skills` still passes.
- [x] **Step 2: Run** `cargo test -p nova-brain search_tools` → the new tests fail.
- [x] **Step 3: Implement.**
- [x] **Step 4: Run** all the checks → PASS.
- [x] **Step 5: Commit** `search_tools: everyday keywords per tool`.

---

### Task 6: Docs, then Claude's phone test

- [x] (agy) `docs/features/README.md`: add row 36, status **built**. This file: Status → **built**, "phone test: pending". AGENTS.md → Owner decisions: add "- **Stable system prompt** (2026-12-22, `docs/features/36-prompt-reuse.md`): the time and the facts picked for a question go in a context block at the start of the current user message, not in the system prompt, so the model's memory can be reused between turns." Commit `Docs: prompt reuse`.
- [ ] (Claude) Review the branch against this plan and the Review Focus list, and run every check.
- [ ] (Claude) Phone test, after telling the owner (one agent on the phone; check that NovaAgent is in front; ✗ only on confirm cards). Through `BubbleSayReceiver`:
  - "set a timer for 2 minutes", then "hi", then "what's the time".
  - Record the `gen … reused= prefill_ms=` and `cache …` lines. Compare with the baseline (725/1203/1266 tokens; 8.2/15.6/18.4 s).
  - Expected: the third round of the timer request and the first round of "hi" reuse most of their prompt.
  - Check that the replies answer the question rather than the context block, and that app memory (`pss=` line) stays within the 192 MiB cap above the pre-change level.

## Builder notes

- **Task 4 follow-up (2026-12-22, phone finding):** With the facts block at the start of the user message, Qwen3.5 treated it as the user telling it new facts (`"hi"` got `"Understood, Mahi! I've remembered that your name is ..."`). Owner decision: only the time (`Now: ...`) goes at the start of the user message; the facts stay in the system prompt where they were before Task 4.
- **Snapshot sizes (Qwen3.5-4B-Q4_K_M, CPU, ctx=2048):**
  - 305 tokens (user boundary): `62,693,324` bytes (59.8 MiB)
  - 326 tokens (end of request A): `63,381,956` bytes (60.4 MiB)
  - 376 tokens (end of request B, tool round): `65,021,556` bytes (62.0 MiB)
  - Growth is ~32,792 bytes/token (~32 KiB/tok); the rest is fixed recurrent/SSM state.
  - Total held during tests: `126,075,280` bytes (120.2 MiB) for A (1 user + 1 end) and `127,714,880` bytes (121.8 MiB) for B (1 user + 1 end). Under the 192 MiB cap, at most 3 snapshots of this size fit (and 2 once each exceeds 64 MiB).
  - Save time on M3 Pro CPU: 3–9 ms; restore time: 2–3 ms.
  - Prefill speedups on M3 Pro CPU: identical request `2765 ms → 199 ms` (reused 305/326 tokens); tool round `3033 ms → 449 ms` (reused 326/376 tokens).
- **Task 3 `tool_round_reuses_previous_prompt`:** Hit `cache hit=snapshot reused=326` (the end of request A's prompt) rather than `live`, because the rendered history tool call in request B did not match the exact sampled token sequence from request A. Snapshot reuse still restored cleanly and matched the uncached run (`out_tokens=10`).
- **Task 1 `message_starts`:** `common_chat_msg_delimiters::split(const llama_tokens&)` in llama.cpp `8fc9d4a` already returns token indices (`span.pos`) directly, and `common_chat_session` already tokenizes its delimiters in its constructor. No byte-to-token conversion was needed.
