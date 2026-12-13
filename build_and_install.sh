#!/usr/bin/env bash
# Build & install helper for the AddDateToPhotos app
set -euo pipefail

PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$PROJECT_DIR"

echo "=== Building AddDateToPhotos ==="
./gradlew assembleDebug

APK="app/build/outputs/apk/debug/app-debug.apk"
if [[ -f "$APK" ]]; then
    echo "APK ready: $APK"
    if command -v adb &>/dev/null && adb devices | grep -q "device$"; then
        echo "Installing via adb..."
        adb install -r "$APK"
        echo "Installed. Open 'AddDateToPhotos' on the phone, pick a folder and start renaming."
    else
        echo "adb not found or no device. Copy $APK to phone manually."
    fi
else
    echo "Build failed"
    exit 1
fi