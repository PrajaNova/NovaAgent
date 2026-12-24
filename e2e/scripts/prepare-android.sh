#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
E2E_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_DIR="$(cd "$E2E_DIR/.." && pwd)"

APP_ID="com.prajanova.agent"
APK_PATH="$REPO_DIR/apps/flutter/nova_app/build/app/outputs/flutter-apk/app-debug.apk"
FILE_NAME="gemma-4-E2B-it-gpu.litertlm"
MODEL_PATH="$E2E_DIR/models/$FILE_NAME"
EXPECTED_SHA="3128b3d7ac7f261fce24d69fb25f1c6138be9abda54f54d6693c759564121396"
REMOTE_DIR="files/voice/llm_gemma4_e2b"
TMP_REMOTE="/data/local/tmp/$FILE_NAME"

if [[ ! -f "$MODEL_PATH" ]]; then
  echo "Model file missing: $MODEL_PATH. Run: npm run fetch-model" >&2
  exit 1
fi

ACTUAL_SHA="$(shasum -a 256 "$MODEL_PATH" | awk '{print $1}')"
if [[ "$ACTUAL_SHA" != "$EXPECTED_SHA" ]]; then
  echo "Model sha256 mismatch ($ACTUAL_SHA). Run: npm run fetch-model" >&2
  exit 1
fi

if [[ ! -f "$APK_PATH" ]]; then
  echo "Debug APK missing: $APK_PATH. Build with: cd apps/flutter/nova_app && flutter build apk --debug" >&2
  exit 1
fi

if [[ -n "${ANDROID_SERIAL:-}" ]]; then
  SERIAL="$ANDROID_SERIAL"
  if [[ "$(adb -s "$SERIAL" get-state 2>/dev/null || true)" != "device" ]]; then
    echo "Device $SERIAL is not online." >&2
    exit 1
  fi
else
  DEVICES=()
  while IFS= read -r line; do
    [[ -n "$line" ]] && DEVICES+=("$line")
  done < <(adb devices | awk 'NR>1 && $2=="device" {print $1}')

  if [[ ${#DEVICES[@]} -eq 0 ]]; then
    echo "No Android device attached." >&2
    exit 1
  elif [[ ${#DEVICES[@]} -gt 1 ]]; then
    echo "Multiple Android devices attached (${DEVICES[*]}). Set ANDROID_SERIAL." >&2
    exit 1
  fi
  SERIAL="${DEVICES[0]}"
fi

echo "Using device: $SERIAL"
if [[ -z "$(adb -s "$SERIAL" shell pm path com.google.android.youtube 2>/dev/null | tr -d '\r')" ]]; then
  echo "YouTube (com.google.android.youtube) is not installed on $SERIAL." >&2
  exit 1
fi
adb -s "$SERIAL" install -r "$APK_PATH"
adb -s "$SERIAL" shell pm clear "$APP_ID"
adb -s "$SERIAL" push "$MODEL_PATH" "$TMP_REMOTE"
adb -s "$SERIAL" shell "run-as $APP_ID sh -c 'mkdir -p $REMOTE_DIR && cp $TMP_REMOTE $REMOTE_DIR/$FILE_NAME && printf %s $EXPECTED_SHA > $REMOTE_DIR/.verified'"
adb -s "$SERIAL" shell rm -f "$TMP_REMOTE"

A11Y_SVC="$APP_ID/com.prajanova.agent.platform.accessibility.NovaAccessibilityService"
CURRENT_A11Y="$(adb -s "$SERIAL" shell settings get secure enabled_accessibility_services | tr -d '\r')"
if [[ -z "$CURRENT_A11Y" || "$CURRENT_A11Y" == "null" ]]; then
  adb -s "$SERIAL" shell settings put secure enabled_accessibility_services "$A11Y_SVC"
elif [[ ":$CURRENT_A11Y:" != *":$A11Y_SVC:"* ]]; then
  adb -s "$SERIAL" shell settings put secure enabled_accessibility_services "$CURRENT_A11Y:$A11Y_SVC"
fi
adb -s "$SERIAL" shell settings put secure accessibility_enabled 1

echo "Prepared $APP_ID with $FILE_NAME"
