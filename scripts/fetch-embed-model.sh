#!/usr/bin/env bash
# Ensures models/embed/bge-small-en-v1.5-q8_0.gguf exists at the repo root with the pinned SHA-256.
# Skips work when the existing file already verifies. Set EMBED_MODEL_SRC to copy a local file
# instead of downloading (offline builds).
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
FILE="bge-small-en-v1.5-q8_0.gguf"
URL="https://huggingface.co/ggml-org/bge-small-en-v1.5-Q8_0-GGUF/resolve/main/$FILE"
EXPECTED_SHA256="f046db1dc724cf4f6f0a0c5917e922823b73eb1d27b8f9a9c2797f7866974804"
DEST_DIR="$ROOT_DIR/models/embed"
DEST="$DEST_DIR/$FILE"

sha256_of() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | awk '{print $1}'
    else
        shasum -a 256 "$1" | awk '{print $1}'
    fi
}

if [[ -f "$DEST" ]] && [[ "$(sha256_of "$DEST")" == "$EXPECTED_SHA256" ]]; then
    exit 0
fi

mkdir -p "$DEST_DIR"
rm -f "$DEST"

if [[ -n "${EMBED_MODEL_SRC:-}" ]]; then
    echo "Copying $FILE from $EMBED_MODEL_SRC"
    cp "$EMBED_MODEL_SRC" "$DEST"
else
    echo "Downloading $FILE from $URL"
    curl -fL --retry 3 --retry-delay 2 -o "$DEST" "$URL"
fi

got_sha="$(sha256_of "$DEST")"
if [[ "$got_sha" != "$EXPECTED_SHA256" ]]; then
    echo "error: $FILE sha256 mismatch: got $got_sha, expected $EXPECTED_SHA256" >&2
    rm -f "$DEST"
    exit 1
fi
