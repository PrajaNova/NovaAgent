#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT_DIR"

if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
    DEFAULT_NDK="$HOME/.avm/tools/android/37.2/sdk/ndk/27.1.12297006"
    if [[ -d "$DEFAULT_NDK" ]]; then
        export ANDROID_NDK_HOME="$DEFAULT_NDK"
    fi
fi

# cargo-ndk reads Cargo.toml from the current folder (repo root); it ignores --manifest-path.
cargo ndk \
    -t arm64-v8a \
    -P "${ANDROID_API_LEVEL:-28}" \
    -o apps/flutter/nova_app/android/app/src/main/jniLibs \
    build --release -p nova-ffi --features runtime-llamacpp

ADRENO_SO="$(ls -t target/aarch64-linux-android/release/build/runtime-llamacpp/*/out/libadreno-opencl-kernels.so target/aarch64-linux-android/release/build/runtime-llamacpp-*/out/libadreno-opencl-kernels.so 2>/dev/null | head -n 1 || true)"
if [[ -n "$ADRENO_SO" && -f "$ADRENO_SO" ]]; then
    mkdir -p apps/flutter/nova_app/android/app/src/main/jniLibs/arm64-v8a
    cp "$ADRENO_SO" apps/flutter/nova_app/android/app/src/main/jniLibs/arm64-v8a/libadreno-opencl-kernels.so
fi
