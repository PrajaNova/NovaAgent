#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT_DIR"

"$ROOT_DIR/scripts/build-core-apple.sh"

swift build -c release --package-path apps/apple

APP_DIR="$ROOT_DIR/apps/apple/build/NovaAgent.app"
CONTENTS="$APP_DIR/Contents"
MACOS="$CONTENTS/MacOS"
RESOURCES="$CONTENTS/Resources"

rm -rf "$APP_DIR"
mkdir -p "$MACOS" "$RESOURCES"

cp "$ROOT_DIR/apps/apple/.build/release/NovaAgentMac" "$MACOS/NovaAgent"
chmod +x "$MACOS/NovaAgent"
cp "$ROOT_DIR/apps/apple/Resources/Info.plist" "$CONTENTS/Info.plist"

if [[ -d "$ROOT_DIR/packages/skills" ]]; then
    mkdir -p "$RESOURCES/skills"
    cp -R "$ROOT_DIR/packages/skills/." "$RESOURCES/skills/"
fi

LOGO="$ROOT_DIR/designs/logo.jpg"
if [[ -f "$LOGO" ]]; then
    ICONSET_TMP="$(mktemp -d)"
    ICONSET="$ICONSET_TMP/AppIcon.iconset"
    mkdir -p "$ICONSET"
    for SIZE in 16 32 128 256 512; do
        sips -z "$SIZE" "$SIZE" "$LOGO" --out "$ICONSET/icon_${SIZE}x${SIZE}.png" >/dev/null
        DOUBLE=$((SIZE * 2))
        sips -z "$DOUBLE" "$DOUBLE" "$LOGO" --out "$ICONSET/icon_${SIZE}x${SIZE}@2x.png" >/dev/null
    done
    iconutil -c icns "$ICONSET" -o "$RESOURCES/AppIcon.icns"
    rm -rf "$ICONSET_TMP"
fi

codesign --force --deep -s - "$APP_DIR"
echo "Built $APP_DIR"
