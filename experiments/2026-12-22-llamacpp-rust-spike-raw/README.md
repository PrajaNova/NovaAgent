# llama.cpp Rust Spike — Raw C API (`probe`)

Standalone Rust CLI (not a workspace member of the root `Cargo.toml`) with a thin `bindgen` binding directly to the llama.cpp C API at `~/bench-llamacpp/llama.cpp` (commit `8fc9d4a`, untouched).

Built as Stage B after Stage A (`../2026-12-22-llamacpp-rust-spike/`) confirmed `GGML_OPENCL_ADRENO_BIN_KERNELS_FETCH` does not exist in `llama-cpp-sys-2` `0.1.161`'s bundled `0.6.0-dev` ggml (which also has only 18 `get_adreno_bin_kernel` sites vs 34 in `8fc9d4a`).

## Crate setup

- Zero runtime dependencies; only build dependencies `cmake = "0.1.58"` and `bindgen = "0.72.1"`.
- [`build.rs`](build.rs) builds `~/bench-llamacpp/llama.cpp` (override with `LLAMA_CPP_DIR`) as static libraries (`BUILD_SHARED_LIBS=OFF`, `ANDROID_STL=c++_static`) and generates `bindings.rs` from `include/llama.h` using `bindgen`.
- `probe` is ~12 MB; its only `NEEDED` libraries are `libOpenCL.so`, `libdl.so`, `libm.so`, and `libc.so` (no `libc++_shared.so`).
- Verified linked symbols/strings: `ggml_backend_opencl_reg`, `clGetPlatformIDs`, `kai_*` (KleidiAI), `use_q4_0_bin_kernels`, and Adreno 7xx (`_a7`) binary kernel loaders.

## CMake flags (`arm64-v8a`, OpenCL + Adreno binary kernels + KleidiAI)

Recorded from `target/aarch64-linux-android/release/build/probe/*/out/build/CMakeCache.txt` (matching `~/bench-llamacpp/llama.cpp/build-opencl/CMakeCache.txt`, with `BUILD_SHARED_LIBS=OFF` and `LLAMA_BUILD_{COMMON,APP,TOOLS,EXAMPLES,TESTS,SERVER,MTMD}=OFF`):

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
LLAMA_OPENSSL=OFF
OpenCL_INCLUDE_DIR=/Users/dracorunner/bench-llamacpp/ocl-prefix/include
OpenCL_LIBRARY=/Users/dracorunner/bench-llamacpp/ocl-prefix/lib/libOpenCL.so
```

## Build (Android `arm64-v8a`)

```bash
export PATH="$HOME/.rustup/toolchains/stable-aarch64-apple-darwin/bin:$HOME/.cargo/bin:$HOME/.avm/tools/android/37.2/sdk/cmake/3.22.1/bin:$PATH"
export ANDROID_NDK_HOME="$HOME/.avm/tools/android/37.2/sdk/ndk/27.1.12297006"
export ANDROID_API_LEVEL=28
export OPENCL_INCLUDE_DIR="$HOME/bench-llamacpp/ocl-prefix/include"
export OPENCL_LIBRARY="$HOME/bench-llamacpp/ocl-prefix/lib/libOpenCL.so"
export LIBCLANG_PATH="/Library/Developer/CommandLineTools/usr/lib"
export CMAKE_GENERATOR=Ninja

cargo ndk -t arm64-v8a -P 28 build --release
```

Outputs:
- Binary: `target/aarch64-linux-android/release/probe`
- Adreno binary kernels (fetched by CMake):
  - `target/aarch64-linux-android/release/build/probe/f0bb2c5a8a1765e5/out/lib/libadreno-opencl-kernels.so`
  - `target/aarch64-linux-android/release/build/probe/f0bb2c5a8a1765e5/out/build/bin/libadreno-opencl-kernels.so`

## Usage

Same CLI and `SUMMARY` line as `../2026-12-22-llamacpp-rust-spike/`:

```
probe --model <path.gguf> --prompt <text> --ctx 4096 --gpu on|off --tokens 64
```

Uses: `llama_backend_init`, `llama_model_load_from_file`, `llama_init_from_model`, `llama_tokenize`, `llama_decode`, sampler chain (`top_k(20) -> top_p(0.8, 1) -> temp(0.7) -> dist(42)`), `llama_token_to_piece`, `llama_free`, `llama_model_free`, `llama_backend_free`.

Prints streamed UTF-8 token pieces followed by:

```
SUMMARY prefill_tok_s=<f> decode_tok_s=<f> backend=<GPU|CPU> peak_rss_mb=<n>
```

## Run on the phone

Push `probe` (and `libadreno-opencl-kernels.so` if not already in `/data/local/tmp/llama/`):

```bash
adb push target/aarch64-linux-android/release/probe /data/local/tmp/llama/probe
adb push target/aarch64-linux-android/release/build/probe/f0bb2c5a8a1765e5/out/lib/libadreno-opencl-kernels.so /data/local/tmp/llama/libadreno-opencl-kernels.so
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
