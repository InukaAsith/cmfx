#!/bin/bash
# app/libs/wabridge.aar: WhatsApp's bridge (ios/WABridge, whatsmeow) for Android with gomobile, arm64 (the phones
# CMFX runs on), stripped. Needs Go (go.mod's version), the Android SDK and NDK (ANDROID_HOME, ANDROID_NDK_HOME);
# the Build Android workflow has them. Without the AAR the app builds with a stand-in (app/src/wastub).
set -euo pipefail
cd "$(dirname "$0")/../ios/WABridge"
X=$(go list -m -f '{{.Version}}' golang.org/x/mobile)
command -v gomobile >/dev/null || go install "golang.org/x/mobile/cmd/gomobile@$X" "golang.org/x/mobile/cmd/gobind@$X"
export PATH="$(go env GOPATH)/bin:$PATH"
out="$(cd ../../android && pwd)/app/libs"
mkdir -p "$out"
rm -f "$out/wabridge.aar" "$out/wabridge-sources.jar"
gomobile bind -target android/arm64 -androidapi 31 -ldflags "-s -w" -trimpath -o "$out/wabridge.aar" .
rm -f "$out/wabridge-sources.jar"
du -sh "$out/wabridge.aar"
