# Per-device model settings: research

2026-12-26 · Research only, no decisions yet. Live copy for comments: https://claude.ai/artifact/QAaBqYGE2kWvJWxzjrVsCs

## Summary

NovaAgent can offer LM Studio-style model settings with one shared settings record in the Rust core, per-device defaults, and two UI levels. Today users can set four things per model (context, CPU or GPU, temperature, thinking budget); llama.cpp offers about 25 that matter.

- **Biggest wins to add:** partial GPU layers (Mac), threads, flash attention, KV cache type (q8_0 halves cache memory), top-p, min-p, repeat penalty, and thinking on/off.
- **Copy from LM Studio:** load settings saved per model, reply settings applied per message, a memory estimate before load, and an Advanced level that hides most knobs.
- **Per device:** each host reports a device profile, the core picks defaults from it, and the user's changes stay on that device.
- **Keep safe:** the memory check covers every new setting, and tool-call steps keep their fixed sampling.

## What NovaAgent does today

The user can set four things per model today: context size, CPU or GPU, temperature and thinking tokens. Both hosts already save them per model id, but each host stores them its own way, and the Rust core decides the rest itself.

| Setting | Where the user sets it | How the core uses it | Fixed in code |
| --- | --- | --- | --- |
| Context size | Per model; default 8,192, range 1,024 to 32,768, capped at the model's trained length | `n_ctx` when the model loads | 4,096 if 0 is passed |
| CPU or GPU | Per model; CPU by default on Android | All layers or none: `n_gpu_layers` = 99 or 0 | No partial offload |
| Temperature | Per model | Sampler per reply | top_k and top_p are hard-coded per call site (1/1.0, 20/0.8, 40/0.95) |
| Thinking tokens | Per model; at most 1/8 of the context | `enable_thinking` on when above 0 | Budget only, no on/off per chat |
| Threads | Not shown | `n_threads` and `n_threads_batch` | 4 |
| Batch size | Not shown | `n_batch` | min(context, 2,048) |
| KV cache type, flash attention, mmap, mlock | Not shown | llama.cpp defaults | f16 KV cache |

Where each piece lives:

- **Rust core:** `LoadOptions` (context, cpu_only, threads) and `GenOptions` (max tokens, temperature, top_k, top_p) in `nova-ports`; the load in `runtime-llamacpp/src/real.rs`.
- **Android:** `LlmOptions` in `core/LocalLlm.kt`, saved in DataStore as `brain_context_tokens:<model id>`, `brain_cpu:<id>`, `brain_temperature:<id>`, `brain_thinking_tokens:<id>`. `MemoryGate.kt` refuses a load that will not fit in free memory.
- **Mac and iOS:** `ModelsController.swift` saves `context_tokens_<id>` and `nova.cpu.<id>` in UserDefaults; `MacSlotHost.swift` runs the same memory check.

So per-device settings already exist in a basic form: each device keeps its own values because each app keeps its own store. What is missing is a shared shape for the settings, a device-aware default, and the wider list of llama.cpp knobs.

## Every setting llama.cpp offers

llama.cpp has about 25 settings that matter to a user, in three groups: how the model loads, how the context is built, and how each reply is sampled. The field names below are checked against `include/llama.h` and `common/common.h` at the commit NovaAgent pins (8fc9d4a, 22 Dec 2026). Defaults are from the [server README](https://github.com/ggml-org/llama.cpp/blob/master/tools/server/README.md).

### Load (set once, needs a reload to change)

| Setting | llama.cpp name | What it does | Default | Affects |
| --- | --- | --- | --- | --- |
| GPU layers | `n_gpu_layers` / `-ngl` | How many layers sit on the GPU; the rest run on the CPU | auto | Speed, memory |
| Load mode | `load_mode` / `-lm` | mmap, mlock, mmap+mlock, none or direct I/O (replaces the old `use_mmap` and `use_mlock`) | auto (mmap) | Load time, RAM, paging |
| Weight repack | `use_extra_bufts` / `--repack` | Re-lays weights for fast ARM CPU kernels | on | CPU speed |
| MoE experts on CPU | `--cpu-moe`, `--n-cpu-moe N` (via `tensor_buft_overrides`) | Keeps expert weights in RAM, the rest on GPU | off | GPU memory, speed |
| Tensor overrides | `-ot PATTERN=BUFTYPE` | Places chosen tensors on a chosen device | none | Expert use only |
| GPU choice and split | `devices`, `main_gpu`, `split_mode`, `tensor_split` | Which GPU, and how to split across several | one GPU, by layer | Multi-GPU only |
| Check tensors | `check_tensors` | Scans weights for bad values on load | off | Load time |
| LoRA adapter | `--lora` | Applies an adapter over the base model | none | Quality |
| MTP head | `load_mtp` | Loads the model's built-in draft head | off | Speed (speculative) |

### Context (set at load, needs a reload to change)

| Setting | llama.cpp name | What it does | Default | Affects |
| --- | --- | --- | --- | --- |
| Context length | `n_ctx` / `-c` | Tokens the model can see at once | from model | Memory (KV grows linearly) |
| Batch size | `n_batch` / `-b` | Most prompt tokens sent per decode call | 2,048 | Prompt speed |
| Micro-batch | `n_ubatch` / `-ub` | Tokens computed at once inside a batch | 512 | Prompt speed, compute memory |
| Threads | `n_threads` / `-t` | CPU threads while writing the reply | all cores | Reply speed |
| Batch threads | `n_threads_batch` / `-tb` | CPU threads while reading the prompt | same as threads | Prompt speed |
| Flash attention | `flash_attn_type` / `-fa` | Faster, leaner attention kernel | auto | Speed, memory at long context |
| KV cache type | `type_k`, `type_v` / `-ctk`, `-ctv` | f16, q8_0, q4_0 and others; quantized V needs flash attention | f16 | Memory (q8_0 halves it), small quality loss |
| KV on GPU | `offload_kqv` / `-nkvo` | Keeps the KV cache on the GPU | on | Speed vs GPU memory |
| Ops on GPU | `op_offload` | Sends host-side ops to the GPU | on | Speed |
| RoPE base and scale | `rope_freq_base`, `rope_freq_scale`, `rope_scaling_type`, `yarn_*` | Stretches the context past what the model was trained on | from model | Quality at long context |
| Full SWA cache | `swa_full` | Full-size cache for sliding-window models (Gemma) | off | Memory up, better cache reuse |
| Parallel slots | `n_seq_max`, `kv_unified` | Several conversations in one context | 1 | Memory |
| Fit to memory | `--fit`, `--fit-target` (server only) | Lowers unset values until the model fits, with a 1 GiB margin | on | Load success |

### Reply (can change on every message)

| Setting | llama.cpp name | What it does | Default |
| --- | --- | --- | --- |
| Temperature | `--temp` | Randomness; 0 = always the likeliest token | 0.80 |
| Top-k | `--top-k` | Keep only the k likeliest tokens | 40 |
| Top-p | `--top-p` | Keep tokens up to this total probability | 0.95 |
| Min-p | `--min-p` | Drop tokens far less likely than the best | 0.05 |
| Repeat penalty | `--repeat-penalty`, `--repeat-last-n` | Penalise tokens used in the last n | 1.0 (off), 64 |
| Presence and frequency penalty | `--presence-penalty`, `--frequency-penalty` | OpenAI-style repetition penalties | 0 |
| DRY | `--dry-multiplier` and four more | Stops repeated phrases | off |
| XTC | `--xtc-probability`, `--xtc-threshold` | Sometimes skips the top choice, for creative text | off |
| Typical-p, top-n-sigma, dynamic temperature, Mirostat | `--typical-p`, `--top-nsigma`, `--dynatemp-*`, `--mirostat*` | Other samplers | off |
| Seed | `-s` | Makes replies repeatable | random |
| Max reply tokens | `-n` | Longest reply | no limit |
| Grammar or JSON schema | `--grammar`, `--json-schema` | Forces the output shape | none (NovaAgent uses it for tool calls) |
| Thinking on or off | `enable_thinking` in `common_chat_templates_inputs` | Turns the model's reasoning on in the chat template | on |
| Thinking budget | `reasoning_budget_tokens` | Most thinking tokens before the end tag is forced | -1 (no limit) |
| Reasoning format | `reasoning_format` | How thinking is split from the answer | deepseek |

### Build-time and phone-only switches

- **OpenCL on Adreno** ([OpenCL guide](https://github.com/ggml-org/llama.cpp/blob/master/docs/backend/OPENCL.md)): verified on Snapdragon 8 Gen 3 and newer. Offload all layers or none, because partial offload is much slower. Q4_0 has the fastest kernels.
- **Phone threads:** the guide says using only the big cores is often faster, and phones slow down when hot.
- **Environment variables** such as `GGML_OPENCL_OPFILTER` (NovaAgent already sets it), `GGML_OPENCL_DISABLE_FUSION` (for wrong output) and `GGML_OPENCL_ADRENO_USE_LARGE_BUFFER` (for big models that fail to load). These are for us, not for the user.
- **Speculative decoding:** a small draft model or the model's MTP head (`--spec-draft-n-max`, suggested 6–7) can speed up replies at the cost of more memory.

## What LM Studio shows the user

LM Studio splits settings into two layers that never mix: **load settings**, saved per model and applied at load, and **reply settings**, saved in named presets and applied per chat. NovaAgent can copy that split directly.

| Layer | Where the user sets it | What it holds | Saved as |
| --- | --- | --- | --- |
| Per-model load defaults | My Models, gear icon on a model | Context length, GPU offload, CPU threads, batch size, RoPE base and scale, flash attention, KV cache types, mmap, keep in memory, seed, number of MoE experts | Per model; applies wherever the model loads, CLI included ([per-model](https://lmstudio.ai/docs/app/advanced/per-model)) |
| Load at load time | The load dialog | The same settings, with "save as default" | Per model |
| Presets | Chat sidebar, Advanced Configuration | System prompt, temperature, top-k, top-p, min-p, repeat penalty, max tokens, stop strings, structured output, context overflow policy, speculative draft model | Named JSON files; load settings are not in presets ([presets](https://lmstudio.ai/docs/app/presets)) |
| Per request (SDK) | API call | Any reply setting, plus CPU threads | Not saved ([prediction config](https://lmstudio.ai/docs/typescript/api-reference/llm-prediction-config-input)) |

Details worth copying:

- **GPU offload is one slider,** from 0 to the model's layer count, with "max" and "auto". The CLI takes it as a share: `--gpu=0.0–1.0` ([CLI](https://lmstudio.ai/docs/cli)).
- **Context overflow policy** decides what happens when a chat outgrows the context: stop, cut the middle, or keep a rolling window.
- **Quantized V cache needs flash attention,** and the app says so next to the setting ([load config](https://lmstudio.ai/docs/typescript/api-reference/llm-load-model-config)).
- **Speculative decoding** is one choice: a draft model with the same vocabulary, shown only in Power User mode. Their size guide: a 1B draft for a 7B model ([speculative decoding](https://lmstudio.ai/docs/app/advanced/speculative-decoding)).
- **Three UI levels** (User, Power User, Developer) hide the advanced settings from most people.

Seen in the app but not in its docs, so marked approximate: a memory estimate before each load, model-loading guardrails (off, relaxed, balanced, strict) that refuse a load which would overrun memory, a "full GPU offload possible" hint, and a thinking on/off toggle for reasoning models.

## Phone vs Mac: which settings matter where

The same setting needs a different default on each device, so defaults should come from the device, not from one constant. The Mac has shared memory and a fast Metal GPU; a phone has less memory, throttles when hot, and on some chips (the S22's Adreno 730) its GPU gives wrong answers. Values below are proposals to test, except where marked measured.

| Setting | Android phone (S22 Ultra, 12 GB) | Mac (Apple Silicon) | iPhone | Show to user? |
| --- | --- | --- | --- | --- |
| Context length | 8,192 (measured: about 132 KB per token extra) | 32,768, up to the model's limit | 4,096–8,192 | Yes, all |
| CPU or GPU | CPU (measured: 76/78 vs 59/78 right first moves on GPU) | GPU (Metal) | GPU (Metal) | Yes, all |
| GPU layers | All or none; partial is slow on OpenCL | 0 to all, slider | All or none | Mac only, advanced |
| Threads | Big cores only, 4 (today's fixed value) | Performance cores | Performance cores | Advanced |
| Batch size | 512–2,048 | 2,048 | 512 | Advanced |
| Flash attention | Test with `llama-bench -fa 0,1` | On | On | Advanced |
| KV cache type | f16; q8_0 saves memory at 8k+ | f16; q8_0 for long contexts | q8_0 | Advanced |
| Keep model loaded | Today's setting | On | Off (iOS kills big apps) | Yes, all |
| Temperature, top-k, top-p, min-p | Shared default per model | Same | Same | Yes, all |
| Thinking on/off and budget | Off by default (measured: about 1 s per 27 tokens) | On, larger budget | Off | Yes, all |
| Speculative draft model | Too little memory for most models | Worth testing | No | Later |

Two things are true on every device:

- **The memory check stays.** `MemoryGate` (Android) and `MacSlotHost` (Mac) already refuse a load that will not fit. Every new setting that changes memory (context, KV cache type, GPU layers) must feed the same estimate, like LM Studio's guardrails.
- **Tool calls depend on a few settings.** NovaAgent uses a low temperature (default 0.1) and a grammar for tool calls, so reply settings the user changes should apply to chat text and not to the tool-calling step. That rule belongs in the core, not in each app.

## Multiple hosts: one settings shape, stored per device

The proposal: one `ModelSettings` record in the Rust core, filled in four layers, with each app storing only what the user changed. Today each host has its own keys (DataStore on Android, UserDefaults on Mac) and the core fills the gaps with fixed numbers, so a new setting means edits in three places.

How a setting gets its value, last one wins:

1. **Core default:** llama.cpp's own default.
2. **Model default:** from the built-in model list, such as LFM3's recommended sampling and maximum context.
3. **Device default:** from a `DeviceProfile` the host reports once (platform, total RAM, CPU core layout, GPU name and backend). For example, Adreno 730 means CPU by default, Apple Silicon means all layers on the GPU.
4. **User override:** what the user set for this model on this device.

What this means for the code:

- **One record, two halves.** `LoadSettings` (context, GPU layers, threads, batch, flash attention, KV type, load mode, keep loaded) needs a reload; `ReplySettings` (temperature, top-k, top-p, min-p, repeat penalty, thinking on/off and budget, max tokens) applies on the next message. The UI can then say "Reload to apply" only when needed.
- **The core resolves; the apps only store.** Each host saves the user overrides as one JSON value per model id and passes them in. The core merges the layers, clamps them to the model and device limits, and returns the final values for the UI to show.
- **Settings stay on the device.** A Mac and a phone each keep their own values for the same model; nothing syncs, which fits the private, on-device design. Export and import of a settings file could come later.
- **Same rules everywhere.** The memory check uses the resolved values on every host, so a setting that does not fit is refused the same way on the phone and the Mac.
- **Old keys move once.** The current per-model keys (`brain_context_tokens:<id>` and the others, `context_tokens_<id>`, `nova.cpu.<id>`) are read once into the new JSON value, as the legacy global keys are today.

The layering rules still hold: the record lives in `nova-types`, resolving lives in `nova-ffi` or a small new module beside it, and `runtime-llamacpp` only receives final numbers.

## Open questions for the owner

These decide the scope; each has a proposed answer to accept or change.

- [ ] **Who is this for?** Proposal: two levels, like LM Studio. Simple shows context, CPU or GPU, temperature, thinking and keep loaded; Advanced adds GPU layers, threads, batch, flash attention, KV cache type and the extra samplers.
- [ ] **Which samplers to expose?** Proposal: temperature, top-k, top-p, min-p and repeat penalty. Leave out DRY, XTC, Mirostat, typical-p and dynamic temperature, which help creative writing more than an assistant.
- [ ] **Do user sampling settings touch tool calls?** Proposal: no. Tool-call steps keep the core's fixed low temperature and grammar; the user's values apply to chat replies only.
- [ ] **Presets?** Proposal: not now. Per-model settings per device are enough; named presets ("Fast", "Careful") can come later.
- [ ] **Thinking per chat or per model?** Proposal: a per-model default plus a quick on/off in the chat, since thinking costs about 1 s per 27 tokens on the S22.
- [ ] **Allow GPU on the S22?** Proposal: keep the current rule: user's choice, with the warning that answers can be worse on some phones.
- [ ] **Auto-tune?** Proposal: later. A "test my device" button that runs a short benchmark and picks threads, batch and flash attention.
- [ ] **Speculative decoding and LoRA?** Proposal: leave out of the user settings for now; both are experiments.
- [ ] **Settings for the hosted model?** Proposal: only temperature and max tokens, since the load settings do not apply.
- [ ] **Context overflow policy?** Proposal: keep what the turn loop does today and not expose it. [PLACEHOLDER: confirm what the turn loop does when a chat outgrows the context.]

## Sources

- [llama.cpp server README](https://github.com/ggml-org/llama.cpp/blob/master/tools/server/README.md)
- [llama.cpp llama.h](https://github.com/ggml-org/llama.cpp/blob/master/include/llama.h), checked against the local copy at commit 8fc9d4a
- [llama.cpp OpenCL backend guide](https://github.com/ggml-org/llama.cpp/blob/master/docs/backend/OPENCL.md)
- [LM Studio per-model defaults](https://lmstudio.ai/docs/app/advanced/per-model), [presets](https://lmstudio.ai/docs/app/presets), [load config](https://lmstudio.ai/docs/typescript/api-reference/llm-load-model-config), [prediction config](https://lmstudio.ai/docs/typescript/api-reference/llm-prediction-config-input), [speculative decoding](https://lmstudio.ai/docs/app/advanced/speculative-decoding), [CLI](https://lmstudio.ai/docs/cli)
