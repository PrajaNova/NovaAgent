Note: paths in this document predate the workspace layout (core/crates/X and core/crates/adapters/X are now packages/X, android/ is apps/android/).

# Layered core: swappable ports, llama.cpp in Rust, LiteRT-LM removed

Status: design, 2026-12-22. Owner decisions in this chat: approach A (ports crate + adapter crates in one workspace); do the layering, add llama.cpp and delete LiteRT-LM in the same project; `agy` writes the code, Claude plans, briefs, reviews, builds and tests on the phone (AGENTS.md). Replaces the parked decision "stay on LiteRT-LM" in `~/.claude-personal/.../runtime-benchmark-2026-12-22.md`.

Diagrams: https://claude.ai/artifact/MAwAeyNL8ZGkCPhknrJrqM

## Why
- LiteRT-LM ties the app to one runtime: it renders the chat template and parses tool calls inside the Kotlin SDK, so no other runtime can replace it without rewriting the seam.
- Memory: NovaAgent with LiteRT-LM GPU on Qwen3.5 4B holds about 5.9 GB (4.7 GB graphics). llama.cpp on the same phone and model holds about 3.3 to 3.5 GB (measured 2026-12-22, `llama-bench`, command line, short context).
- Speed is equal or better on llama.cpp OpenCL with Q4_0: prefill about 55 against 43, decode about 8.4 against 9.6 tok/s.
- One Rust runtime then serves Android, iOS, Mac, Windows and Linux (the migration plan's goal), and the owner can swap models and runtimes with one adapter.

## Goals
1. The core is layered: `nova-ports` holds only interfaces; the brain depends on ports; every swappable piece is an adapter crate; `nova-ffi` is the only place that picks adapters.
2. llama.cpp (Rust, in the core) is the only on-device runtime. Default model: Qwen3.5 4B.
3. LiteRT-LM is deleted: Kotlin engine, native tool glue, Gradle dependency, `.litertlm` catalog entries and settings that only it used.
4. A build rule fails when a layer reaches past its port.
5. Same behaviour as today for the user: same turn loop, same tool cards, same ask-first rules, same chat history.

## Non-goals
- Image input (vision) in this release. It returns later through an `mmproj` file as its own adapter feature. See "Owner decisions needed".
- Speculative decoding (MTP), NPU, Vulkan.
- iOS, Mac, Windows, Linux builds (the layout allows them; no work here).
- New UI screens. Only strings and flags the model catalog changes.

## Anti-goals (a failure even if it works)
- Any rule that decides run, ask or refuse outside `nova-policy`.
- Logic in `nova-ffi`.
- A second runtime left in the app "just in case" (LiteRT stays only in git history).
- A model that loads but whose tool calls no longer parse: tool-call accuracy must match the LiteRT build on the phone test set.

## Layers and ports

```
UI (Compose / SwiftUI)
  -> nova-ffi            composition root: picks adapters by Cargo feature, no logic
     -> nova-brain       turn loop, search_tools, prompts, model slot, memory gate
        -> nova-policy   the only run / ask / refuse rules (not swappable)
        -> nova-ports    traits only
     adapters (each its own crate, implements one port):
        runtime-llamacpp   runtime-hosted   (runtime-fake in tests)
        format-qwen        (format-gemma, format-gguf-template later)
        source-hf          store-sqlite     (tool host stays in Kotlin via the FFI)
```

Ports (all in `nova-ports`, depend only on `nova-types`):
| Port | One job |
|---|---|
| `ModelRuntime` | `load(path, LoadOptions)`, `generate(prompt, GenOptions, TokenSink)`, `cancel(gen_id)`, `unload()`, `info()` (backend, memory use, max context). Token level: prompt text in, text pieces out. |
| `ChatFormat` | `render(system, history, tools, user) -> Prompt`; `parse(raw) -> Reply { text, thinking, tool_calls }`; stop strings; one per model family. |
| `ModelSource` | list, size probe, resumable download, SHA-256 check, unpack. |
| `ToolHost` | the existing `PhoneHost`: run a tool on the device, report the result. |
| `Store` | chats, memory, notes, tasks, traces (existing `nova-store` API behind a trait). |
| `TurnListener` | events to the UI (already exists; moves to ports). |

Rules:
- `nova-brain` may depend on `nova-types`, `nova-policy`, `nova-ports` and nothing else in the workspace.
- An adapter may depend on `nova-types` and `nova-ports` and its own libraries; never on `nova-brain` or another adapter.
- `nova-ffi` is the only crate that depends on adapters. Choosing one is a `[features]` entry plus one `match` in a single `compose.rs`.
- The check is a test, `core/tests/layers.rs`, that reads `cargo metadata` and fails on any edge outside these rules.

## What moves where (from the code today)
| Today | After |
|---|---|
| `nova-brain/src/llm.rs`: `ModelEngine`, `SlotHost`, `TokenSink`; `turn.rs`: `LlmEngine`, `TurnListener`, `PhoneHost` | traits move to `nova-ports`; `nova-ffi/src/lib.rs` duplicates of the same traits are deleted |
| `nova-brain/src/llm.rs` model slot, memory gate | stay in `nova-brain` (runtime-agnostic), now calling `ModelRuntime::info()` |
| `nova-brain/src/tool_call_parser.rs`, think filter, `prompts.rs` rendering of tools | `ChatFormat` for Qwen in `format-qwen`; generic helpers stay in brain |
| `nova-net/src/hosted_llm.rs` (1,553 lines) | `runtime-hosted` crate |
| `nova-net/src/models.rs`, `hf_catalog.rs`, `resumable_fetch.rs` | `source-hf` crate (GGUF links, `.gguf` only) |
| `nova-store` | stays; `Store` trait added in ports, SQLite impl is the default adapter |
| `nova-ffi/src/lib.rs` (1,970 lines of logic) | logic moves into brain or adapters; what remains is UniFFI wiring and `compose.rs` |
| `nova-brain/src/turn.rs` (3,233 lines) | split into `turn/{loop,tools,confirm,taint,history}.rs` while the ports move; no behaviour change |
| Kotlin `host/llm/LiteRtEngine.kt`, `NativeTools.kt`, `core/LocalLlm.kt` engine glue, Gradle `litertlm` | deleted; Kotlin keeps `ToolHost`, UI and settings |
| Kotlin `LlmModel`, `BuiltInModels`, `ModelMarketplace` (`.litertlm` URLs) | GGUF entries; same registry and download UI |

## llama.cpp adapter (`runtime-llamacpp`)
- Built for `aarch64-linux-android` with the existing `cargo-ndk` setup (`scripts/build-core-android.sh`), OpenCL on for the Adreno GPU, KleidiAI on for the CPU path; CPU is the fallback when OpenCL fails to init. The Android manifest gets `<uses-native-library android:name="libOpenCL.so" android:required="false"/>`.
- Pinned llama.cpp commit: `8fc9d4a` (the one benchmarked) until the first release, then bumped on purpose.
- Binding: decided by the spike (Task 0): the `llama-cpp-2` crate if it builds with OpenCL for Android, otherwise our own thin binding to the C API in this crate. Either way only this crate sees llama.cpp types.
- One loaded model, one context, one generation at a time (same as today's slot rules). Cancel checks a flag between tokens. Memory use is reported from the model's own buffer sizes plus the KV cache, so the memory gate stays honest.
- Sampling: temperature and top-k/top-p per the existing `LlmRequest` (Qwen non-thinking: top-k 20, top-p 0.8).

## ChatFormat for Qwen 3.5
- Reference is the model's own Jinja template (in the GGUF metadata, key `tokenizer.chat_template`). `format-qwen` renders by hand to match it; golden tests render the same conversations with Python `jinja2` against that template and compare byte for byte (plain chat, system prompt, tool list, a tool call, a tool result, thinking on and off).
- `parse()` reuses today's tolerant tool-call parser and think filter so ask-first, taint and tool cards see the same `ToolCall` values as now.
- Other families (Gemma, Qwen3) are a second `ChatFormat` each, added when their GGUF is added.

## Models and downloads
- Built-ins: Qwen3.5 4B (default; file chosen by the spike: Q4_0 for speed or Q4_K_M for quality) and Qwen3 1.7B (small phones). Added models: any `.gguf` link, as the registry accepts `.litertlm` today.
- Minimum RAM for Qwen3.5 4B: 8 GB, memory estimate from the measured peak on the S22 (about 3.5 GB plus context) instead of the 6 GB LiteRT figure.
- Installed `.litertlm` files are deleted on first launch after the update, with a notice; the new model downloads on demand. The `.verified` marker and folder layout stay.

## Owner decisions needed (the answers change what gets built)
1. **Vision.** Gemma 4 E2B is the only vision model today, and it runs through LiteRT. Deleting LiteRT now drops image attachments until an `mmproj` adapter is built. Proposal: accept the loss for this release and show the existing "needs a model that can see" message.
2. **Default quantisation.** Q4_0 is fastest (decode 8.4) but lower quality; Q4_K_M is higher quality but decode was 3.2 to 5.7 tok/s on OpenCL. Proposal: Q4_0 default, after the quality check in Task 0.
3. **Rollback.** With LiteRT removed in the same branch there is no in-app fallback. Proposal: the branch merges only after the phone test passes, and the last LiteRT commit stays tagged `pre-llamacpp`.

## Risks
- llama.cpp OpenCL inside an app was not tested (only the command line was). Task 0 proves it on the S22 before anything is moved.
- Tool-call accuracy can change with a different quantisation and our own renderer. The phone test compares against the LiteRT build on a fixed prompt set.
- Large mechanical moves (turn.rs split, trait moves) can hide behaviour changes. Every task keeps `cargo test`, `cargo clippy -D warnings` and the Kotlin unit tests green, and moves code without editing its logic.
- Model files are large: tests that need a real model run on the phone only, never in CI.

## Left to the builder
Names inside each crate, the exact `LoadOptions` and `GenOptions` fields, module split of `turn.rs`, and how the Kotlin settings screen maps "CPU only" and context length onto `LoadOptions`.
