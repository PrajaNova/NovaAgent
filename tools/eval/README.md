# Tool-retrieval and whole-turn evaluation

Two eval levels measure tool and skill selection so retrieval changes (such as embedding search) can be verified without guessing:

1. **Retrieval level** (`retrieval_baseline_report` in `packages/nova-brain/src/router.rs`): scores `router`, `search`, and `router+search` on recall@1, recall@3, skill recall@3, full match, chitchat false positives, and extra picks, broken down per group.
2. **Whole-turn level** (`heldout_turn_eval` in `packages/nova-ffi/src/heldout_eval.rs`): runs each request through the real `TurnBrain` loop with a GGUF model (with confirm cards always answered with deny) and scores right first tool call and fake done, per group and in total.

Baseline files:
- `baseline.json`: Phase 0 retrieval baseline on `tools/router/fresh.txt` (old 2-field format; keep as is).
- `heldout_baseline.json`: retrieval baseline on `tools/eval/heldout.txt`.

## Held-out set format (`tools/eval/heldout.txt`)

One request per line; blank lines and lines starting with `#` are ignored:

```text
group|request|tools|skill
```

- `group`: one of `single`, `lookalike`, `followup`, `multi`, `chitchat`, `typo`.
- `request`: the user's words. For `followup`, write the earlier user message, then ` >> `, then the follow-up (e.g. `remind me to call mum at 6 >> actually make it 7`). The retrieval level scores only the part after ` >> `; the whole-turn level runs both messages as two turns in one chat.
- `tools`: comma-separated model-facing tool names from `crate::tool_specs::model_specs()` (merged names: `clock`, `calendar`, `notes`, `files`, `maps`, `web`). Empty for `chitchat`.
- `skill`: the matching skill folder name from `packages/skills/`, or empty if no skill fits. A pick equal to the line's skill counts as right, not as an extra pick.

Do not copy or lightly reword lines from `tools/router/fresh.txt` or `tools/router/dataset.jsonl`, or reuse templates from `tools/router/data.py`.

## Commands

From the repo root:

### Retrieval level (held-out set)

```sh
EVAL_SET=tools/eval/heldout.txt EVAL_BASELINE_OUT=tools/eval/heldout_baseline.json cargo test -p nova-brain retrieval_baseline_report -- --ignored --nocapture
```

### Retrieval level (Phase 0 `fresh.txt` check)

```sh
EVAL_SET=tools/router/fresh.txt cargo test -p nova-brain retrieval_baseline_report -- --ignored --nocapture
```

### Embedding search (`retrieval_embed_report`)

```sh
EMBED_MODEL=/path/to/embed.gguf EVAL_SET=tools/eval/heldout.txt EMBED_GRID=1 EVAL_BASELINE_OUT=tools/eval/embed_out.json cargo test -p nova-ffi --features runtime-llamacpp --release retrieval_embed_report -- --ignored --nocapture
```

Optional env vars for `retrieval_embed_report`:
- `EMBED_GRID=1`: also print `recall@3` and `chitchat_wrong` of `embed+bm25+cut` across `w_emb` (0.5–0.8) and `t_lo` (0.30–0.45).
- `EVAL_BASELINE_OUT`: write JSON results in the same shape as `heldout_baseline.json`.

### Whole-turn level

```sh
EVAL_MODEL=/Users/dracorunner/bench-llamacpp/models/LFM3-1.7B-QAD-Q4_0.gguf EVAL_SET=tools/eval/heldout.txt EVAL_LIMIT=5 cargo test -p nova-ffi --features runtime-llamacpp --release heldout_turn_eval -- --ignored --nocapture
```

Optional env vars for `heldout_turn_eval`:
- `EMBED_MODEL`: path to an embedding GGUF model; when set, loads the embedder on `TurnBrain` before running so whole turns use embedding retrieval instead of the trained router and `MAX_TOOL_HITS`.
- `EVAL_LIMIT`: run only the first N lines of each group.
- `EVAL_CPU=1`: force CPU-only inference.
- `EVAL_CHAINED=1`: chain `single`, `lookalike`, `typo`, and `chitchat` as one chat per group, keeping each earlier user request paired with a fixed neutral reply (`"OK."`) while resetting taint and per-chat brain state (recall, exchange log, reply suggestions) before each line; confirms stay denied.
- `EVAL_OUT`: write detailed JSON results to this path.

## Rule for adding a tool or skill

In the same change that adds a tool or skill:
1. Write its description and 3 to 5 examples.
2. Add at least 10 lines for it in `tools/eval/heldout.txt` (fresh wording, no overlap with `fresh.txt` or `dataset.jsonl`).
3. Run both eval levels (retrieval and whole-turn).
4. Update the baseline files (`heldout_baseline.json`, and `baseline.json` only if needed) only if nothing else dropped.

## Merge rule

A change that drops `recall@3` by more than 1 point vs `baseline.json` does not merge.
