#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT_DIR"

export LLAMA_CPP_DIR="${LLAMA_CPP_DIR:-$HOME/bench-llamacpp/llama.cpp}"

TARGET="aarch64-apple-darwin"
OUT_SWIFT="apps/apple/Sources/NovaCore"
OUT_FFI="apps/apple/Sources/NovaCoreFFI/include"
OUT_LIB="apps/apple/build/lib"

cargo build --release -p nova-ffi --features runtime-llamacpp --target "$TARGET"

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

cargo run -p nova-ffi --features bindgen-cli --bin uniffi-bindgen -- \
    generate \
    --library "target/$TARGET/release/libnova_ffi.dylib" \
    --language swift \
    --out-dir "$TMP_DIR"

mkdir -p "$OUT_SWIFT" "$OUT_FFI" "$OUT_LIB"
mv "$TMP_DIR/nova_ffi.swift" "$OUT_SWIFT/nova_ffi.swift"
mv "$TMP_DIR/nova_ffiFFI.h" "$OUT_FFI/nova_ffiFFI.h"
mv "$TMP_DIR/nova_ffiFFI.modulemap" "$OUT_FFI/module.modulemap"
cp "target/$TARGET/release/libnova_ffi.a" "$OUT_LIB/libnova_ffi.a"
