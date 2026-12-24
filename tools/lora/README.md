# LoRA experiment for LFM3-1.7B tool calling

An experiment, not part of the app. It trains a small LoRA adapter on NovaAgent's own turn loop
so the default model (LFM3-1.7B QAD Q4_0) picks and chains tools better. Nothing here is built
into the APK, and the app loads no adapter.

## Results so far (2026-12-25, Mac, 16 multi-step cases × 2 runs, 45 single-step cases)

| Setup | Multi-step full passes | Steps right | Single-step tool + args |
|---|---|---|---|
| Base, old loop, 3 tool rounds | 2/32 | 30/68 | 38/45 (CPU) |
| Base, current loop | 15/32 | 46/68 | 38/45 |
| LoRA r16 v1, old loop, 6 rounds | 22/32 | 56/68 | 37/45 (CPU) |
| **LoRA r16 v2, current loop** | **30/32** | **64/68** | **40/45** |

v2 is trained on 1100 cases (seed 7, 4645 rows) from the current generator. It has no round-limit
hits and no extra calls, and it fixed what v1 lost (call, YouTube, Wi-Fi settings page,
`create_file`). Some training templates share the shape of eval requests, so part of the
multi-step jump comes from that; the single-step eval is the more independent check.

v2 misses:
- "Set an alarm for 6:30 am tomorrow": it writes `time="tomorrow"`, because no training alarm says
  "tomorrow" (only reminders do). Add such alarm cases, with `time` still `HH:MM`.
- navigate, forget, scheduled rules and `use_app` taps are not in the training data yet.

The adapter is not in git (it is a model file). Rebuild it with the pipeline below.

## Pipeline

Run the Rust steps from the repo root, with `cargo` and `cmake` on PATH (see `AGENTS.md`).

1. **Write the cases** (request plus gold plan). Names and places stay apart from `multistep_eval.rs`, so the eval remains held out:
   ```sh
   python3 tools/lora/gen_cases.py 1100 7 > tools/lora/data/train_cases.json
   ```
   The second argument is the seed. Besides multi-step plans, the cases include calls, settings pages, YouTube and new files, failures (nothing found, two matches, no internet), questions when a detail is missing, and light typing noise on about 25% of requests. Each step has a first search query (`search`) and a fallback (`own`). When the first query doesn't offer the tool (for example, "weather whatsapp" offers only `whatsapp`), the teacher searches again, as the model has to.
2. **Render the training rows through the real turn loop.** Use the current loop: older loops ended a turn after a notifications or WhatsApp read, and dropped those cases. A scripted teacher in `packages/nova-ffi/src/lora_data.rs` follows each plan, and each prompt is rendered from the GGUF's own template:
   ```sh
   LORA_MODEL=/path/LFM3-1.7B-QAD-Q4_0.gguf LORA_CASES=tools/lora/data/train_cases.json \
   LORA_OUT=tools/lora/data/train.jsonl \
     cargo test -p nova-ffi --features runtime-llamacpp --release lora_data -- --ignored --nocapture
   ```
3. **Get the HF weights** of `LiquidAI/LFM3-1.7B` into `tools/lora/base/`. Read the model's remote code before you trust it.
4. **Train** on Apple MPS in bf16 (r16, 1 epoch, BS 2 × ACC 8). The loss counts only the model's turn. About an hour on an M-series Mac:
   ```sh
   python3 -m venv tools/lora/venv && tools/lora/venv/bin/pip install torch transformers peft safetensors accelerate
   cd tools/lora && venv/bin/python train.py data/train.jsonl out/lora_r16 1 16
   ```
   `LORA_BASE` overrides the base weights folder (default `base`).
5. **Convert to GGUF** with llama.cpp:
   ```sh
   python3 llama.cpp/convert_lora_to_gguf.py --base tools/lora/base --outtype f16 \
     --outfile tools/lora/out/nova_lora_r16.gguf tools/lora/out/lora_r16
   ```
6. **Evaluate.** The `NOVA_LORA_PATH` hook in `runtime-llamacpp` applies the adapter and turns off the disk prompt cache:
   ```sh
   EVAL_MODEL=/path/LFM3-1.7B-QAD-Q4_0.gguf EVAL_LORA=tools/lora/out/nova_lora_r16.gguf \
     cargo test -p nova-ffi --features runtime-llamacpp --release multistep_eval -- --ignored --nocapture
   ```

Never commit `base/`, `out/`, `venv/` or `data/`. They are git-ignored, and they hold model weights or generated files.
