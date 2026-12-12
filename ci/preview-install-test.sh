#!/usr/bin/env bash
set -euo pipefail

standard=app.videobrowser.player
preview=app.videobrowser.player.recoverypreview420
adb install app/build/outputs/apk/preview/app-preview.apk
providers="$(adb shell dumpsys package providers)"
for package in "$standard" "$preview"; do
    adb shell pm path "$package" | grep -q '^package:'
    for authority in files vault; do
        grep -Fq "[$package.$authority]" <<< "$providers"
    done
done
adb shell am start -W -n "$preview/$standard.ui.MainActivity" > out/preview-launch.txt
grep -q '^Status: ok' out/preview-launch.txt
adb shell pidof "$preview" > /dev/null
