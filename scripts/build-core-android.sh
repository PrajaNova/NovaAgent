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

# cargo-ndk reads Cargo.toml from the current folder; it ignores --manifest-path.
cd core
cargo ndk \
    -t arm64-v8a \
    -o ../android/app/src/main/jniLibs \
    build --release -p nova-ffi
