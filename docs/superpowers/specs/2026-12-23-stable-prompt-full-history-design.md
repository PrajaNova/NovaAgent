# A prompt that only grows: fixed tools, full reply history

Branch `feat/notification-manager`. Owner decisions 2026-12-23, after phone tests of the notifications tool.

## Why
On the S22, "what did I miss" took 34 s: round 1 (691 tokens) and round 2 (1,193 tokens) each reused **0** cached tokens (`NovaLlama: cache hit=none reused=0`). Two causes:
1. After `search_tools`, the found tool is added to the tool list, which sits at the top of the prompt, so round 2 differs from almost the first token.
2. History is rebuilt every turn: earlier tool calls and results are dropped (only "recall" puts the last WhatsApp/YouTube/notifications exchange back, for 10 minutes, on follow-ups). So the model forgets ids and results ("send 2"), and the prompt changes shape.

Claude Code and Gemini-style agents keep the prompt append-only so the cached prefix is always reused. We do the same within a 4k window.

## Owner decisions
- **One fixed system prompt** for every request: same text every round and turn (today's date, not the time, as before). It says: to use any phone feature, first call `search_tools`, which finds the tool or skill and shows how to call it.
- **Only `search_tools` and `get_time` are ever in the tool list.** A found tool's full definition (all params, allowed values) comes back inside the `search_tools` result, and the model calls it through the grammar (`callable_tools`, mode `CallableLazy`). Nothing is added to the top of the prompt.
- **Keep the whole reply history**: every past turn goes back with its tool calls and (capped) tool results, the same way every time, so the prompt only grows at the end. This replaces recall.
- When the window is full, the oldest turns fold into the summary note (as `ChatMemory` does today); their exchanges go with them.

## Approaches considered
- **A. All 39 tools in every request.** 4,769 tokens of tools: needs 8k context, ~75 s first prefill, and again whenever the top changes (date, a new fact). Rejected.
- **B. Fixed `search_tools`, found tool in the result (picked).** Round 2 reuses round 1; the measured risk is tool-call accuracy in callable mode (feature 42 Task 3b: 25–27/36 against 33/36 shown; most misses were enum values, since fixed in `82f7b1f`). Re-measured before switching on (below).

## Design
- `FOUND_TOOLS_CALL_MODE` → `CallableLazy` (after the round-2 quality gate is re-run on current code and the failures are reviewed with the owner).
- System prompt: one rule line for `search_tools`, no per-turn parts beyond what is already stable.
- **Exchange log** in the core (in memory, per chat): after each turn that ran tools, keep `(user text, reply text, exchange)` — the existing `Remembered`, generalised from one to all. When building a request, every logged exchange whose user/reply pair is still in the unsummarised history is put back right after its user message (the existing `insert_into`, applied to all). Deterministic, so turn N+1's prompt starts with exactly turn N's prompt plus N's reply.
- Tool results in the log are capped as today (`result_limit`). Suggest options, ids and read results therefore stay visible for "send 2", "reply to that", "read it again".
- `recall_tools` (offering the last tool again) goes; tools are found by `search_tools` or called again from the history via the grammar: a tool that appears in the history stays callable.
- Taint is unchanged: a turn that read user data is already marked tainted in history (`is_history_tainted`), and that already makes later actions ask.
- After an app restart the log is empty: history falls back to text only, as today.

## Measure (before and after, on the S22, same requests)
`NovaLlama` lines per round: `reused`, `prompt_tokens`, `prefill_ms`; total time for "what did I miss", "read my whatsapp notifications", "suggest something to reply", "send 2" (card → Deny). Plus the round-2 quality gate on the Mac (`runtime-llamacpp/tests/round2_quality.rs`).

## Not doing
Persisting the exchange log to disk; changing context size; changing summary rules.
