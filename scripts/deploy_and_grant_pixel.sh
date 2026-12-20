#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
cd "$PROJECT_ROOT"

case "${1:-}" in
  ""|--check|--grant) ;;
  *) echo "Usage: $0 [--check | --grant]" >&2; exit 2 ;;
esac

APP_ID="com.personal.pixelagent"
APK_PATH="$PROJECT_ROOT/app/build/outputs/apk/debug/app-debug.apk"
LISTENER_COMPONENT="$APP_ID/$APP_ID.gatekeeper.GatekeeperNotificationListener"
A11Y_COMPONENT="$APP_ID/$APP_ID.context.ActiveScreenContextService"

# 1. Resolve valid JDK 17 & Android SDK paths on macOS
if [[ -z "${JAVA_HOME:-}" || ! -x "${JAVA_HOME}/bin/java" ]]; then
  if [[ -d "/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home" ]]; then
    export JAVA_HOME="/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home"
  else
    FOUND_JDK="$(find /opt/homebrew/Cellar/openjdk@17 -maxdepth 4 -name "Home" 2>/dev/null | head -n 1 || true)"
    if [[ -n "$FOUND_JDK" ]]; then
      export JAVA_HOME="$FOUND_JDK"
    fi
  fi
fi

if [[ -z "${ANDROID_HOME:-}" || ! -d "${ANDROID_HOME}" ]]; then
  if [[ -d "/opt/homebrew/share/android-commandlinetools" ]]; then
    export ANDROID_HOME="/opt/homebrew/share/android-commandlinetools"
  elif [[ -d "$HOME/Library/Android/sdk" ]]; then
    export ANDROID_HOME="$HOME/Library/Android/sdk"
  fi
fi

ADB_BIN="${ANDROID_HOME:-}/platform-tools/adb"
if [[ ! -x "$ADB_BIN" ]]; then
  ADB_BIN="$(command -v adb || true)"
fi
if [[ -z "$ADB_BIN" || ! -x "$ADB_BIN" ]]; then
  echo "Error: 'adb' not found. Ensure Android platform-tools is installed." >&2
  exit 1
fi

echo "==> Building Joan debug APK..."
env -u OPENAI_API_KEY ./gradlew testDebugUnitTest assembleDebug
python3 scripts/check_native_pages.py "$APK_PATH"

echo "==> Checking connected Pixel device..."
TARGET_SERIAL="${ANDROID_SERIAL:-}"
if [[ -z "$TARGET_SERIAL" ]]; then
  TARGET_SERIAL="$("$ADB_BIN" devices | awk 'NR>1 && $2=="device" {print $1}')"
fi
if [[ -z "$TARGET_SERIAL" || "$TARGET_SERIAL" == *$'\n'* ]]; then
  echo "Connect one authorized Pixel or set ANDROID_SERIAL to select it." >&2
  exit 1
fi
ADB=("$ADB_BIN" -s "$TARGET_SERIAL")
"${ADB[@]}" get-state | grep -qx device
echo "   Using device: $TARGET_SERIAL"

installed="$("${ADB[@]}" shell pm list packages "$APP_ID" | tr -d '\r')"
if grep -Fqx "package:$APP_ID" <<< "$installed"; then
  umask 077
  backup="$(mktemp -d "$PROJECT_ROOT/app/build/previous-joan.XXXXXX")"
  base="$("${ADB[@]}" shell pm path "$APP_ID" | tr -d '\r' | sed -n 's/^package:\(.*\/base.apk\)$/\1/p')"
  [[ -n "$base" ]]
  "${ADB[@]}" pull "$base" "$backup/base.apk"
  tools="${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK}/build-tools/34.0.0"
  fingerprint() {
    "$tools/apksigner" verify --print-certs "$1" | awk '/certificate SHA-256 digest:/ {print $NF}'
  }
  version() {
    "$tools/aapt" dump badging "$1" | sed -n "s/^package: .*versionCode='\([0-9][0-9]*\)'.*/\1/p"
  }
  previous_signer="$(fingerprint "$backup/base.apk")"
  target_signer="$(fingerprint "$APK_PATH")"
  previous_version="$(version "$backup/base.apk")"
  target_version="$(version "$APK_PATH")"
  if [[ -z "$previous_signer" || "$previous_signer" != "$target_signer" ||
        -z "$previous_version" || -z "$target_version" || "$previous_version" -gt "$target_version" ]]; then
    echo "Signing identity or version mismatch. Leaving the installed app untouched." >&2
    exit 1
  fi
  echo "Previous APK saved at $backup/base.apk. This copy does not contain application data."
fi

if [[ "${1:-}" == "--check" ]]; then
  echo "Preflight passed. No device changes made."
  exit 0
fi

echo "==> Installing $APK_PATH..."
"${ADB[@]}" install -r "$APK_PATH"

# Existing installs retain their grants. Never silently add permissions on upgrade.
if [[ "${1:-}" == "--grant" ]]; then
  echo "==> Granting runtime permissions (Mic, Notifications, Contacts, SMS, Call Log, Calendar)..."
  RUNTIME_PERMS=(
    "android.permission.POST_NOTIFICATIONS"
    "android.permission.RECORD_AUDIO"
    "android.permission.READ_CONTACTS"
    "android.permission.READ_SMS"
    "android.permission.READ_CALL_LOG"
    "android.permission.READ_CALENDAR"
  )
  for perm in "${RUNTIME_PERMS[@]}"; do
    "${ADB[@]}" shell pm grant "$APP_ID" "$perm" || echo "   Warning: could not auto-grant $perm"
  done

  echo "==> Enabling Notification Listener..."
  "${ADB[@]}" shell cmd notification allow_listener "$LISTENER_COMPONENT" || true

  echo "==> Enabling passive 3rd-party chat thread observer (AccessibilityService)..."
  EXISTING_A11Y="$("${ADB[@]}" shell settings get secure enabled_accessibility_services | tr -d '\r')"
  if [[ "$EXISTING_A11Y" == "null" || -z "$EXISTING_A11Y" ]]; then
    NEW_A11Y="$A11Y_COMPONENT"
  elif [[ "$EXISTING_A11Y" == *"$A11Y_COMPONENT"* ]]; then
    NEW_A11Y="$EXISTING_A11Y"
  else
    NEW_A11Y="${EXISTING_A11Y}:${A11Y_COMPONENT}"
  fi
  "${ADB[@]}" shell settings put secure enabled_accessibility_services "$NEW_A11Y" || true
  "${ADB[@]}" shell settings put secure accessibility_enabled 1 || true
fi

echo "==> Launching Joan..."
"${ADB[@]}" shell am start -n "$APP_ID/.ui.MainActivity" >/dev/null

echo "Pair using a fresh invitation from the Jetson. Confirm the app shows joan.ciclops.io."
