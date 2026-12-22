# llama.cpp Rust Spike (`probe`)

Standalone Rust CLI (not a workspace member of the root `Cargo.toml`) for Task 2 Steps 1–2 of `docs/superpowers/plans/2026-12-22-layered-core-llamacpp.md`.

## Binding choice: `llama-cpp-2` (`0.1.161`)

Tried `llama-cpp-2 = "0.1.161"` first, and it **does** build for `aarch64-linux-android` with OpenCL enabled (`llama-cpp-sys-2/opencl`):

- `llama-cpp-sys-2`'s `build.rs` sets `GGML_OPENCL=ON` and forwards `OPENCL_INCLUDE_DIR` -> `OpenCL_INCLUDE_DIR` and `OPENCL_LIBRARY` -> `OpenCL_LIBRARY`.
- It forwards all `GGML_*` environment variables to CMake, so `GGML_CPU_KLEIDIAI=ON` builds and links `libkleidiai.a` (`kai_*` symbols verified in the binary).
- It leaves `-lOpenCL` linking to the top-level crate so the device ICD loader can satisfy it at runtime. [`build.rs`](build.rs) emits `rustc-link-search` (from `OPENCL_LIBRARY`'s parent, falling back to `~/bench-llamacpp/ocl-prefix/lib`) and `rustc-link-lib=dylib=OpenCL` on Android only.
- With `android-static-stdcxx`, the produced binary is ~9.4 MB and its only `NEEDED` libraries are `libOpenCL.so`, `libdl.so`, `libm.so`, and `libc.so` (no `libc++_shared.so` needed).
- OpenCL backend registration (`ggml_backend_opencl_reg`) and `clGetPlatformIDs` are present in the arm64 binary.

### Stage A check: Adreno binary kernels in `llama-cpp-sys-2` `0.1.161`

Rebuilt with `GGML_OPENCL_USE_ADRENO_BIN_KERNELS=ON` and `GGML_OPENCL_ADRENO_BIN_KERNELS_FETCH=ON` (after `cargo clean -p llama-cpp-sys-2 --target aarch64-linux-android --release`). Results from `target/aarch64-linux-android/release/build/llama-cpp-sys-2/*/out/build/CMakeCache.txt` and `build.ninja`:

- `GGML_OPENCL_USE_ADRENO_BIN_KERNELS:UNINITIALIZED=ON` — not declared as a CMake `option()` in `ggml/CMakeLists.txt`, but `ggml/src/ggml-opencl/CMakeLists.txt` checks `if (GGML_OPENCL_USE_ADRENO_BIN_KERNELS)` and adds `-DGGML_OPENCL_USE_ADRENO_BIN_KERNELS`. Confirmed via `build.ninja` and `strings target/aarch64-linux-android/release/probe` (`libadreno-opencl-kernels.so`, `ggml_opencl: loaded bin kernel library %s`), so this `probe` binary will `dlopen("libadreno-opencl-kernels.so")` from `LD_LIBRARY_PATH` at runtime.
- `GGML_OPENCL_ADRENO_BIN_KERNELS_FETCH:UNINITIALIZED=ON` — **does not exist** in the bundled `0.6.0-dev` ggml (silently ignored). **No `libadreno-opencl-kernels.so` was produced** by this build.
- The bundled `0.6.0-dev` OpenCL backend also has fewer binary-kernel call sites (18 vs 34 in `8fc9d4a`, which adds `_a7` Adreno 7xx variants and newer OpenCL kernels).

Because `GGML_OPENCL_ADRENO_BIN_KERNELS_FETCH` does not exist in the bundled ggml (and no `libadreno-opencl-kernels.so` was produced), proceed to Stage B (`../2026-12-22-llamacpp-rust-spike-raw/`), which builds directly against `~/bench-llamacpp/llama.cpp` (`8fc9d4a`).

### Caveats to check during Step 3 (phone test)

- `llama-cpp-sys-2` `0.1.161` bundles llama.cpp `0.6.0-dev`, which is **older** than `~/bench-llamacpp/llama.cpp` commit `8fc9d4a` (`1.2.0-dev`).
- Its `GGML_OPENCL` config has `GGML_OPENCL_EMBED_KERNELS=ON` and `GGML_OPENCL_USE_ADRENO_KERNELS=ON`, **without** `GGML_OPENCL_USE_ADRENO_BIN_KERNELS` / `libadreno-opencl-kernels.so` (which `build-opencl` in `~/bench-llamacpp/llama.cpp` enabled).
- `llama-cpp-2` does not disable default features on `llama-cpp-sys-2`, so `LLAMA_BUILD_COMMON=ON` and `LLAMA_OPENSSL=ON` appear in `CMakeCache.txt` (CMake logs "OpenSSL not found, HTTPS support disabled" and continues).
- On macOS, `llama-cpp-sys-2` always links Metal/Accelerate frameworks for `TargetOs::Apple`, even with `default-features = false`; passing `--gpu off` sets `n_gpu_layers = 0` and reports `backend=CPU` (though `llama.cpp` still initializes a ~54 MiB `MTL0` compute buffer).

If Step 3 shows `llama-cpp-2`'s older `0.6.0-dev` OpenCL backend is noticeably slower or missing kernels compared to `8fc9d4a`, switch `runtime-llamacpp` to a minimal C-API binding against `8fc9d4a`.

## Exact CMake flags (Android `arm64-v8a`)

Recorded from `target/aarch64-linux-android/release/build/llama-cpp-sys-2/*/out/build/CMakeCache.txt`:

```
ANDROID_ABI=arm64-v8a
ANDROID_PLATFORM=android-28
ANDROID_STL=c++_static
BUILD_SHARED_LIBS=OFF
CMAKE_BUILD_TYPE=Release
GGML_CPU_KLEIDIAI=ON
GGML_LLAMAFILE=OFF
GGML_NATIVE=OFF
GGML_OPENCL=ON
GGML_OPENCL_ADRENO_BIN_KERNELS_FETCH=ON
GGML_OPENCL_EMBED_KERNELS=ON
GGML_OPENCL_PROFILING=OFF
GGML_OPENCL_TARGET_VERSION=300
GGML_OPENCL_USE_ADRENO_BIN_KERNELS=ON
GGML_OPENCL_USE_ADRENO_KERNELS=ON
GGML_OPENMP=OFF
LLAMA_BUILD_COMMON=ON
LLAMA_OPENSSL=ON
OpenCL_INCLUDE_DIR=/Users/dracorunner/bench-llamacpp/ocl-prefix/include
OpenCL_LIBRARY=/Users/dracorunner/bench-llamacpp/ocl-prefix/lib/libOpenCL.so
```

## Build

Android NDK's CMake/Ninja are not on default `PATH`, so add `$HOME/.avm/tools/android/37.2/sdk/cmake/3.22.1/bin`.

### Android (`arm64-v8a`, OpenCL + KleidiAI)

```bash
export PATH="$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$HOME/.cargo/bin:$HOME/.avm/tools/android/37.2/sdk/cmake/3.22.1/bin:$PATH"
export ANDROID_NDK_HOME="$HOME/.avm/tools/android/37.2/sdk/ndk/27.1.12297006"
export ANDROID_API_LEVEL=28
export OPENCL_INCLUDE_DIR="$HOME/bench-llamacpp/ocl-prefix/include"
export OPENCL_LIBRARY="$HOME/bench-llamacpp/ocl-prefix/lib/libOpenCL.so"
export GGML_CPU_KLEIDIAI=ON
export GGML_OPENCL_USE_ADRENO_BIN_KERNELS=ON
export GGML_OPENCL_ADRENO_BIN_KERNELS_FETCH=ON
export CMAKE_GENERATOR=Ninja

cargo ndk -t arm64-v8a -P 28 build --release
```

Output: `target/aarch64-linux-android/release/probe`

> **Note:** `-P 28` (`--platform 28`, matching `build-opencl`) is required because `cargo-ndk` defaults to API 21, which lacks `posix_madvise` / `POSIX_MADV_RANDOM` used by `llama-mmap.cpp`. If you previously ran a build without `-P 28`, delete `target/aarch64-linux-android/release/build/llama-cpp-sys-2` so CMake reconfigures.

### macOS (CPU-only)

```bash
export PATH="$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$HOME/.cargo/bin:$HOME/.avm/tools/android/37.2/sdk/cmake/3.22.1/bin:$PATH"
export CMAKE_GENERATOR=Ninja

cargo build --release
```

Local smoke test (`Qwen3.5-4B-Q4_0.gguf`, `--ctx 4096 --gpu off --tokens 16`):

```
SUMMARY prefill_tok_s=49.89 decode_tok_s=37.80 backend=CPU peak_rss_mb=5141
```

(`peak_rss_mb` matched `/usr/bin/time -l` maximum resident set size `5391532032` bytes = 5141 MiB.)

## Usage

```
probe --model <path.gguf> --prompt <text> --ctx 4096 --gpu on|off --tokens 64
```

Streams generated token pieces to stdout (buffering split multi-byte UTF-8 sequences across token boundaries), then prints one line:

```
SUMMARY prefill_tok_s=<f> decode_tok_s=<f> backend=<GPU|CPU> peak_rss_mb=<n>
```

Sampling chain: `top_k(20) -> top_p(0.8, min_keep=1) -> temp(0.7) -> dist(42)`.
Peak RSS: `VmHWM` from `/proc/self/status` on Linux/Android; `getrusage(RUSAGE_SELF).ru_maxrss` on macOS.

## Run on the phone

```bash
adb push target/aarch64-linux-android/release/probe /data/local/tmp/llama/probe
adb shell chmod +x /data/local/tmp/llama/probe

# GPU (OpenCL)
adb shell 'cd /data/local/tmp/llama && LD_LIBRARY_PATH=.:/vendor/lib64 ./probe \
  --model Qwen3.5-4B-Q4_0.gguf --prompt "Say hello in one sentence." \
  --ctx 4096 --gpu on --tokens 64'

# CPU only
adb shell 'cd /data/local/tmp/llama && LD_LIBRARY_PATH=.:/vendor/lib64 ./probe \
  --model Qwen3.5-4B-Q4_0.gguf --prompt "Say hello in one sentence." \
  --ctx 4096 --gpu off --tokens 64'
```
