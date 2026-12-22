# llama.cpp from Rust: spike results (Task 2)

> Note (2026-12-22): the `experiments/` folder named in this document was deleted after the work was merged; the probe code is in git history (commits d9c34fc, 19bad62, 90e084a).

Date: 2026-12-22. Phone: Galaxy S22 Ultra (12 GB). Model: Qwen3.5-4B, context 4,096, 96 generated tokens, short prompt. Measured with the `probe` CLIs in `experiments/` over `adb shell`; "free drop" is how far the phone's MemAvailable fell during the run (includes GPU buffers).

| Binding | Backend | File | Decode tok/s | Free drop | Process RSS |
|---|---|---|---|---|---|
| `llama-cpp-2` 0.1.161 (bundled older llama.cpp) | OpenCL GPU | Q4_0 | 6.0 | 3.0 GB | 0.7 GB |
| `llama-cpp-2` | CPU | Q4_0 | 7.1 | 2.7 GB | 2.7 GB |
| `llama-cpp-2` | OpenCL GPU | Q4_K_M | 5.5 | 3.6 GB | 0.5 GB |
| **own binding at llama.cpp `8fc9d4a`** | OpenCL GPU | Q4_0 | **8.35** | 3.5 GB | 1.9 GB |
| own binding at `8fc9d4a` | CPU | Q4_0 | 6.3 | 3.2 GB | 3.4 GB |

Prefill numbers from this run are not comparable (about 30-token prompt, includes first-run kernel setup); the earlier `llama-bench` run (pp512) stays the reference: 55 to 58 tok/s on OpenCL Q4_0.

## Decisions
1. **Binding: our own thin C-API binding** (`cmake` crate + `bindgen`) against llama.cpp `8fc9d4a`. `llama-cpp-2` builds for Android with OpenCL but bundles an older ggml whose OpenCL backend lacks the Adreno binary-kernel fetch (`GGML_OPENCL_ADRENO_BIN_KERNELS_FETCH`) and decodes 28% slower.
2. **GPU needs `libadreno-opencl-kernels.so`** next to the app's native libraries (built by the same CMake run). The app must ship it in `jniLibs/arm64-v8a` and the runtime must load OpenCL from there; CPU is the fallback.
3. **Default file: Q4_0** (decode 8.35 vs 5.5 for Q4_K_M on GPU). The quality check on the 10 fixed prompts needs the chat format, so it runs in Task 10 on the phone; if Q4_0 tool calls are worse than the LiteRT build, switch the default to Q4_K_M in the catalog only.
4. **Memory: about 3.5 GB at 4,096 context** (against 5.9 GB for LiteRT-LM). Set Qwen3.5 4B `memoryBytes` to 3.9 GB (measured plus margin), keep `minTotalRamGb = 8`.
5. **Gate result: pass** (GPU decode 8.35 >= 7 tok/s, memory < 4.5 GB).

Open: OpenCL inside an app process (manifest `uses-native-library`, library path) is not proven by a command-line probe; Task 7 includes the CPU fallback test and Task 10 checks it on the phone.
