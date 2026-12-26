# NovaAgent tool router

Small multi-label linear classifier (one-vs-rest logistic regression) that predicts up to 3 model-facing tools from a user request before the main LLM runs. Pure Python stdlib for training (`numpy` is not needed); pure Rust with zero new dependencies for inference in `packages/nova-brain/src/router.rs`.

## Files

- `data.py`: generates synthetic single-tool (all 25 model-facing tools), 2-tool, 3-tool, typo/casual, and no-tool (chit-chat, general knowledge, hard negative) examples. Reuses `tools/lora/gen_cases.py` helpers while avoiding names and sentences from `tool_eval.rs` and `multistep_eval.rs`.
- `train.py`: trains one-vs-rest L2-regularized logistic regression over 8192 signed FNV-1a hashed features (word unigrams, word bigrams, char trigrams), quantizes weights to `int8` per label, picks a threshold on the held-out split, and writes:
  - `packages/nova-brain/src/router_weights.bin` (~205 KB, embedded via `include_bytes!`)
  - `tools/router/parity.json` (checked by Rust unit test so Python and Rust agree on features, probabilities, and picks)

## Usage

From the repo root:

```sh
python3 tools/router/data.py
python3 tools/router/train.py
```

`train.py` prints validation `full_recall@3`, `label_recall@3`, and `no_tool_fp` across thresholds.

## Evaluation switches

- Default: router adds the picked tools to the offered tools in the system prompt (does not count as a round/search/completed tool).
- `NOVA_ROUTER=found`: injects a synthetic `search_tools` call and result into the turn's exchange and makes the picked tools callable without changing the system prompt or counting as a round/search/completed tool.
- `NOVA_ROUTER=0`: disables the router.
- `NOVA_TOOL_REF=1`: in `runtime-llamacpp`, formats `search_tools` matches as `tool_reference` content parts.
