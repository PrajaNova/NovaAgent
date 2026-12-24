#!/usr/bin/env bash
# Downloads and verifies the pinned sherpa-onnx Apple xcframeworks into
# apps/flutter/nova_app/apple/Sherpa/<macos|ios>/ (git-ignored).
#
# Usage: scripts/fetch-sherpa-apple.sh [macos|ios|all]   (default: $PLATFORM_NAME or all)
# Pinned values live in apps/flutter/nova_app/apple/sherpa-apple.properties.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
PROPS="$ROOT_DIR/apps/flutter/nova_app/apple/sherpa-apple.properties"
OUT="$ROOT_DIR/apps/flutter/nova_app/apple/Sherpa"

prop() {
    local key="$1"
    grep -E "^${key}=" "$PROPS" | head -1 | cut -d= -f2-
}

sha256_of() {
    shasum -a 256 "$1" | awk '{print $1}'
}

size_of() {
    stat -f%z "$1"
}

fetch_one() {
    local platform="$1"
    local file url size sha dest marker tmpdir archive

    file="$(prop "${platform}_file")"
    url="$(prop "${platform}_url")"
    size="$(prop "${platform}_size")"
    sha="$(prop "${platform}_sha256")"
    dest="$OUT/$platform"
    marker="$dest/.sha256"

    if [[ -f "$marker" && "$(cat "$marker")" == "$sha" && -d "$dest/sherpa-onnx.xcframework" ]]; then
        return 0
    fi

    echo "Fetching sherpa-onnx ${platform} ($file)..."
    mkdir -p "$OUT"
    tmpdir="$OUT/.tmp-${platform}"
    rm -rf "$tmpdir"
    mkdir -p "$tmpdir"
    archive="$tmpdir/$file"

    curl -fL --retry 3 --retry-delay 2 -o "$archive" "$url"

    local got_size got_sha
    got_size="$(size_of "$archive")"
    got_sha="$(sha256_of "$archive")"
    if [[ "$got_size" != "$size" ]]; then
        echo "error: $file size mismatch: got $got_size, expected $size" >&2
        rm -rf "$tmpdir"
        exit 1
    fi
    if [[ "$got_sha" != "$sha" ]]; then
        echo "error: $file sha256 mismatch: got $got_sha, expected $sha" >&2
        rm -rf "$tmpdir"
        exit 1
    fi

    mkdir -p "$tmpdir/unpack"
    ditto -x -k "$archive" "$tmpdir/unpack"

    local xc
    xc="$(find "$tmpdir/unpack" -maxdepth 3 -name '*.xcframework' -type d | head -1)"
    if [[ -z "$xc" ]]; then
        echo "error: no .xcframework found in $file" >&2
        rm -rf "$tmpdir"
        exit 1
    fi

    rm -rf "$dest"
    mkdir -p "$dest"
    mv "$xc" "$dest/sherpa-onnx.xcframework"
    echo "$sha" > "$marker"
    rm -rf "$tmpdir"
    echo "Installed $dest/sherpa-onnx.xcframework"
}

which="${1:-${PLATFORM_NAME:-all}}"
case "$which" in
    macos | macosx) fetch_one macos ;;
    ios | iphoneos | iphonesimulator) fetch_one ios ;;
    all) fetch_one macos; fetch_one ios ;;
    *) echo "usage: $0 [macos|ios|all]" >&2; exit 2 ;;
esac
