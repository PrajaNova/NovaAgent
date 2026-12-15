#!/usr/bin/env bash
# Optional manual fetch; the Gradle build runs the equivalent fetchSherpaAar task automatically.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PROPS="${ROOT_DIR}/gradle/sherpa-aar.properties"

# Pinned values live only in gradle/sherpa-aar.properties (also read by app/build.gradle.kts).
prop() {
    local value
    value="$(grep -E "^$1=" "$PROPS" | head -n1 | cut -d= -f2-)"
    if [[ -z "$value" ]]; then
        echo "Error: missing '$1' in ${PROPS}" >&2
        exit 1
    fi
    printf '%s' "$value"
}

AAR_NAME="$(prop file)"
URL="$(prop url)"
EXPECTED_SHA256="$(prop sha256)"
EXPECTED_SIZE="$(prop size)"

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
