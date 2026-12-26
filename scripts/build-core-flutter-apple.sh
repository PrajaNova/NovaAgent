#!/usr/bin/env bash
# Builds the Rust core (nova-ffi with llama.cpp on Metal) for the Flutter app's Apple runners and writes the UniFFI
# Swift bindings next to it:
#   apps/flutter/nova_app/apple/NovaCore/nova_ffi.swift
#   apps/flutter/nova_app/apple/NovaCore/include/{nova_ffiFFI.h,module.modulemap}
#   apps/flutter/nova_app/apple/NovaCore/lib/<macosx|iphoneos|iphonesimulator>/libnova_ffi.a
#
# Usage: scripts/build-core-flutter-apple.sh [macos|ios|ios-sim|all]   (default: macos)
# Xcode's "Build Rust core" phase runs it with no argument; it then builds for $PLATFORM_NAME.
# Needs a llama.cpp checkout (LLAMA_CPP_DIR, default ~/bench-llamacpp/llama.cpp), cargo and cmake.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
OUT="$ROOT_DIR/apps/flutter/nova_app/apple/NovaCore"

# Xcode runs build phases with a bare PATH and its own SDK settings: look for the tools ourselves and give cargo a
# clean environment, so a build from Xcode and one from the terminal share cargo's cache.
find_tool() {
    local name="$1"
    shift
    if command -v "$name" >/dev/null 2>&1; then
        dirname "$(command -v "$name")"
        return
    fi
    local dir
    for dir in "$@"; do
        if [[ -x "$dir/$name" ]]; then
            echo "$dir"
            return
        fi
    done
}

# shellcheck disable=SC2206
CARGO_DIRS=($HOME/.rustup/toolchains/stable-*/bin "$HOME/.cargo/bin" /opt/homebrew/bin /usr/local/bin)
# shellcheck disable=SC2206
CMAKE_DIRS=(/opt/homebrew/bin /usr/local/bin /Applications/CMake.app/Contents/bin
    ${ANDROID_HOME:-$HOME/Library/Android/sdk}/cmake/*/bin $HOME/.avm/tools/android/*/sdk/cmake/*/bin)
CARGO_BIN="$(find_tool cargo "${CARGO_DIRS[@]}")"
CMAKE_BIN="$(find_tool cmake "${CMAKE_DIRS[@]}")"
if [[ -z "$CARGO_BIN" ]]; then
    echo "error: cargo not found (install rustup)" >&2
    exit 1
fi
if [[ -z "$CMAKE_BIN" ]]; then
    echo "error: cmake not found (brew install cmake)" >&2
    exit 1
fi
# The stable toolchain's own bin first, so rustc and the added iOS targets match cargo.
RUST_BIN="$(ls -d "$HOME"/.rustup/toolchains/stable-*/bin 2>/dev/null | head -1 || true)"
CLEAN_PATH="${RUST_BIN:+$RUST_BIN:}$CARGO_BIN:$CMAKE_BIN:/usr/bin:/bin:/usr/sbin:/sbin"
LLAMA="${LLAMA_CPP_DIR:-$HOME/bench-llamacpp/llama.cpp}"

run_cargo() {
    (cd "$ROOT_DIR" && env -i HOME="$HOME" PATH="$CLEAN_PATH" USER="${USER:-}" TMPDIR="${TMPDIR:-/tmp}" \
        LLAMA_CPP_DIR="$LLAMA" MACOSX_DEPLOYMENT_TARGET=14.0 IPHONEOS_DEPLOYMENT_TARGET=15.0 \
        DEVELOPER_DIR="$(xcode-select -p)" \
        cargo "$@")
}

build_one() {
    local platform="$1" target
    case "$platform" in
        macosx) target=aarch64-apple-darwin ;;
        iphoneos) target=aarch64-apple-ios ;;
        iphonesimulator) target=aarch64-apple-ios-sim ;;
        *) echo "error: unknown platform $platform" >&2; exit 1 ;;
    esac
    echo "Building nova-ffi for $target"
    # The macOS dylib is only for uniffi-bindgen (library mode); the apps link the static library.
    run_cargo build --release -p nova-ffi --features runtime-llamacpp --target "$target"
    mkdir -p "$OUT/lib/$platform"
    local src="$ROOT_DIR/target/$target/release/libnova_ffi.a"
    if ! cmp -s "$src" "$OUT/lib/$platform/libnova_ffi.a"; then
        cp "$src" "$OUT/lib/$platform/libnova_ffi.a"
    fi
}

generate_bindings() {
    local lib="$ROOT_DIR/target/aarch64-apple-darwin/release/libnova_ffi.dylib"
    if [[ ! -f "$lib" ]]; then
        run_cargo build --release -p nova-ffi --features runtime-llamacpp --target aarch64-apple-darwin
    fi
    local tmp
    tmp="$(mktemp -d)"
    run_cargo run -q -p nova-ffi --features bindgen-cli --bin uniffi-bindgen -- \
        generate --library "$lib" --language swift --out-dir "$tmp"
    mkdir -p "$OUT/include"
    # Only rewrite files that changed, so Xcode doesn't recompile the bindings every build.
    copy_if_changed "$tmp/nova_ffi.swift" "$OUT/nova_ffi.swift"
    copy_if_changed "$tmp/nova_ffiFFI.h" "$OUT/include/nova_ffiFFI.h"
    copy_if_changed "$tmp/nova_ffiFFI.modulemap" "$OUT/include/module.modulemap"
    rm -rf "$tmp"
}

copy_if_changed() {
    if ! cmp -s "$1" "$2"; then
        cp "$1" "$2"
    fi
}

which="${1:-}"
if [[ -z "$which" ]]; then
    which="${PLATFORM_NAME:-macosx}"
fi
case "$which" in
    macos | macosx) build_one macosx; "$ROOT_DIR/scripts/fetch-sherpa-apple.sh" macos ;;
    ios | iphoneos) build_one iphoneos; "$ROOT_DIR/scripts/fetch-sherpa-apple.sh" ios ;;
    ios-sim | iphonesimulator) build_one iphonesimulator; "$ROOT_DIR/scripts/fetch-sherpa-apple.sh" ios ;;
    all) build_one macosx; build_one iphoneos; build_one iphonesimulator; "$ROOT_DIR/scripts/fetch-sherpa-apple.sh" all ;;
    *) echo "usage: $0 [macos|ios|ios-sim|all]" >&2; exit 2 ;;
esac
generate_bindings

# In Xcode: put the skills into the app bundle (MacTools.loadSkills reads Resources/skills).
if [[ -n "${TARGET_BUILD_DIR:-}" && -n "${UNLOCALIZED_RESOURCES_FOLDER_PATH:-}" ]]; then
    dest="$TARGET_BUILD_DIR/$UNLOCALIZED_RESOURCES_FOLDER_PATH/skills"
    mkdir -p "$dest"
    rsync -a --delete "$ROOT_DIR/packages/skills/" "$dest/"
fi

# In Xcode: put the embedding model into the app bundle (NovaEngine reads Resources/embed).
if [[ -n "${TARGET_BUILD_DIR:-}" && -n "${UNLOCALIZED_RESOURCES_FOLDER_PATH:-}" ]]; then
    "$ROOT_DIR/scripts/fetch-embed-model.sh"
    embed_dest="$TARGET_BUILD_DIR/$UNLOCALIZED_RESOURCES_FOLDER_PATH/embed"
    mkdir -p "$embed_dest"
    copy_if_changed "$ROOT_DIR/models/embed/bge-small-en-v1.5-q8_0.gguf" "$embed_dest/bge-small-en-v1.5-q8_0.gguf"
fi

# In Xcode: embed and sign sherpa-onnx into the app bundle's Frameworks folder.
if [[ -n "${TARGET_BUILD_DIR:-}" && -n "${FRAMEWORKS_FOLDER_PATH:-}" ]]; then
    fw_dest="$TARGET_BUILD_DIR/$FRAMEWORKS_FOLDER_PATH"
    mkdir -p "$fw_dest"
    SHERPA_DIR="$ROOT_DIR/apps/flutter/nova_app/apple/Sherpa"
    case "${PLATFORM_NAME:-macosx}" in
        macosx)
            src="$SHERPA_DIR/macos/sherpa-onnx.xcframework/macos-arm64_x86_64/libsherpa-onnx-c-api.dylib"
            dst="$fw_dest/libsherpa-onnx-c-api.dylib"
            if [[ -f "$src" ]] && ! cmp -s "$src" "$dst"; then
                cp "$src" "$dst"
                if [[ "${CODE_SIGNING_ALLOWED:-YES}" == "YES" ]]; then
                    codesign --force --sign "${EXPANDED_CODE_SIGN_IDENTITY:--}" --timestamp=none "$dst"
                fi
            fi
            ;;
        iphoneos)
            src="$SHERPA_DIR/ios/sherpa-onnx.xcframework/ios-arm64/SherpaOnnxC.framework"
            dst="$fw_dest/SherpaOnnxC.framework"
            if [[ -d "$src" ]]; then
                rsync -a --delete "$src/" "$dst/"
                if [[ "${CODE_SIGNING_ALLOWED:-YES}" == "YES" ]]; then
                    codesign --force --sign "${EXPANDED_CODE_SIGN_IDENTITY:--}" --timestamp=none "$dst"
                fi
            fi
            ;;
        iphonesimulator)
            src="$SHERPA_DIR/ios/sherpa-onnx.xcframework/ios-arm64_x86_64-simulator/SherpaOnnxC.framework"
            dst="$fw_dest/SherpaOnnxC.framework"
            if [[ -d "$src" ]]; then
                rsync -a --delete "$src/" "$dst/"
                if [[ "${CODE_SIGNING_ALLOWED:-YES}" == "YES" ]]; then
                    codesign --force --sign "${EXPANDED_CODE_SIGN_IDENTITY:--}" --timestamp=none "$dst"
                fi
            fi
            ;;
    esac
fi
