#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
E2E_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
MODELS_DIR="$E2E_DIR/models"

FILE_NAME="gemma-4-E2B-it-gpu.litertlm"
URL="https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/c6a1202a829ddd234650c1adaebfa7215c935c8b/$FILE_NAME"
EXPECTED_SHA="3128b3d7ac7f261fce24d69fb25f1c6138be9abda54f54d6693c759564121396"

DEST="$MODELS_DIR/$FILE_NAME"
PART="$DEST.part"

sha256_of() {
  shasum -a 256 "$1" | awk '{print $1}'
}

if [[ -f "$DEST" ]]; then
  ACTUAL_SHA="$(sha256_of "$DEST")"
  if [[ "$ACTUAL_SHA" == "$EXPECTED_SHA" ]]; then
    echo "Model cached and verified: $DEST"
    exit 0
  fi
  echo "Cached model sha256 mismatch ($ACTUAL_SHA); removing and re-downloading." >&2
  rm -f "$DEST"
fi

mkdir -p "$MODELS_DIR"
echo "Downloading $FILE_NAME..."
curl -fL -C - -o "$PART" "$URL"

ACTUAL_SHA="$(sha256_of "$PART")"
if [[ "$ACTUAL_SHA" != "$EXPECTED_SHA" ]]; then
  rm -f "$PART"
  echo "Downloaded model sha256 mismatch: expected $EXPECTED_SHA, got $ACTUAL_SHA" >&2
  exit 1
fi

mv "$PART" "$DEST"
echo "Model verified and saved: $DEST"
