#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SRC="$ROOT/apps/flutter/nova_app/android/app/src/main/java/com/prajanova/agent"

# Doc section 5:
# - voice/ and platform/ never import ui
# - nothing imports ui except ui/ itself and app/ (MainActivity and AppGraph wire the screens)
violations=$(
  grep -rnE '(^import[[:space:]]+|[^."[:alnum:]])com\.prajanova\.agent\.ui\.|"com\.prajanova\.agent\.ui\.' "$SRC" \
    | grep -v "^$SRC/ui/" \
    | grep -v "^$SRC/app/" \
    | grep -vE '^[^:]+:[0-9]+:[[:space:]]*(\*|//|/\*)' \
    || true
)

if [[ -n "$violations" ]]; then
  echo "FAIL: forbidden imports of ui/ found:"
  echo "$violations"
  exit 1
fi

litert_violations=$(
  grep -rnE 'com\.google\.ai\.edge\.litertlm' "$ROOT/apps/flutter/nova_app/android/app/src" || true
)

if [[ -n "$litert_violations" ]]; then
  echo "FAIL: forbidden LiteRT-LM references found:"
  echo "$litert_violations"
  exit 1
fi

echo "OK: Kotlin import rules hold (only ui/ and app/ use ui/, no LiteRT-LM)."
