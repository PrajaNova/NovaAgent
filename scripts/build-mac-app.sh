#!/usr/bin/env bash
# Builds the NovaAgent Mac app: the Flutter app (apps/flutter/nova_app) with its Swift NovaHost on the Rust core.
# Xcode's "Build Rust core" phase builds nova-ffi (scripts/build-core-flutter-apple.sh) as part of this.
# Output: apps/flutter/nova_app/build/macos/Build/Products/Release/NovaAgent.app
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT_DIR/apps/flutter/nova_app"
flutter build macos "$@"
echo "Built $ROOT_DIR/apps/flutter/nova_app/build/macos/Build/Products/Release/NovaAgent.app"
