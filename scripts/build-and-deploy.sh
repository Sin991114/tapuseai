#!/usr/bin/env bash
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
cd "$PROJECT_DIR"

# Auto-detect common Android SDK locations if ANDROID_HOME is not set
if [ -z "${ANDROID_HOME:-}" ]; then
    if [ -d "$HOME/Library/Android/sdk" ]; then
        export ANDROID_HOME="$HOME/Library/Android/sdk"
    elif [ -d "$HOME/Android/Sdk" ]; then
        export ANDROID_HOME="$HOME/Android/Sdk"
    fi
fi

if [ -n "${ANDROID_HOME:-}" ]; then
    export PATH="$ANDROID_HOME/platform-tools:$PATH"
fi

echo "=== Running unit tests & building Debug APK ==="
./gradlew testDebugUnitTest assembleDebug

APK_PATH="$PROJECT_DIR/app/build/outputs/apk/debug/app-debug.apk"
echo "Built APK: $APK_PATH"

if command -v adb >/dev/null 2>&1 && adb devices | grep -w "device" >/dev/null 2>&1; then
    echo "=== ADB device detected! Installing directly to Android ==="
    adb install -r "$APK_PATH"
    echo "Installed! Launch TapUseAI on your Android device."
else
    echo "=== No ADB device detected ==="
    echo "Connect via USB or Wireless ADB and run:"
    echo "  adb install -r \"$APK_PATH\""
fi
