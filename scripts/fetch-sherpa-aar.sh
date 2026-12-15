#!/usr/bin/env bash
set -euo pipefail

VERSION="2.0.4"
AAR_NAME="sherpa-onnx-static-link-onnxruntime-${VERSION}.aar"
URL="https://github.com/k2-fsa/sherpa-onnx/releases/download/v${VERSION}/${AAR_NAME}"
EXPECTED_SHA256="0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087"
EXPECTED_SIZE="42076452"

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEST_DIR="${ROOT_DIR}/app/libs"
DEST_FILE="${DEST_DIR}/${AAR_NAME}"

sha256_file() {
    if command -v shasum >/dev/null 2>&1; then
        shasum -a 256 "$1" | awk '{print $1}'
    elif command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | awk '{print $1}'
    else
        echo "Error: neither shasum nor sha256sum is available" >&2
        exit 1
    fi
}

file_size() {
    wc -c < "$1" | tr -d '[:space:]'
}

verify_file() {
    local target="$1"
    local actual_size
    local actual_sha256
    actual_size="$(file_size "$target")"
    actual_sha256="$(sha256_file "$target")"
    if [[ "$actual_size" != "$EXPECTED_SIZE" ]]; then
        echo "Error: size mismatch for ${AAR_NAME}: expected ${EXPECTED_SIZE}, got ${actual_size}" >&2
        return 1
    fi
    if [[ "$actual_sha256" != "$EXPECTED_SHA256" ]]; then
        echo "Error: SHA-256 mismatch for ${AAR_NAME}: expected ${EXPECTED_SHA256}, got ${actual_sha256}" >&2
        return 1
    fi
    return 0
}

mkdir -p "$DEST_DIR"

if [[ -f "$DEST_FILE" ]]; then
    if verify_file "$DEST_FILE"; then
        echo "${AAR_NAME} already present and verified (SHA-256 ${EXPECTED_SHA256})."
        exit 0
    else
        echo "Existing ${DEST_FILE} failed verification; removing and re-downloading." >&2
        rm -f "$DEST_FILE"
    fi
fi

TMP_FILE="${DEST_FILE}.tmp.$$"
trap 'rm -f "$TMP_FILE"' EXIT

echo "Downloading ${URL}..."
curl -fSL --retry 3 -o "$TMP_FILE" "$URL"

verify_file "$TMP_FILE"
mv -f "$TMP_FILE" "$DEST_FILE"
trap - EXIT

echo "Verified and installed ${DEST_FILE} (${EXPECTED_SIZE} bytes, SHA-256 ${EXPECTED_SHA256})."
