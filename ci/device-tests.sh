#!/usr/bin/env bash
# Installs VB Player and its device tests on the running emulator (or a phone over adb),
# runs them, and collects the results (test log, logcat, screenshots) into out/.
# Run from player-app/ after: ./gradlew assembleDebug assembleDebugAndroidTest
set -u
PKG=app.videobrowser.player
mkdir -p out
adb wait-for-device
# Another app not answering in time (common on a freshly started emulator) is closed quietly instead
# of Android keeping its "isn't responding" box over the screen for the rest of the run.
adb shell settings put global hide_error_dialogs 1 || true
adb install -r -t app/build/outputs/apk/debug/app-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
# The private area's "Find hidden videos" needs All files access (the user turns it on in Settings).
adb shell appops set --uid $PKG MANAGE_EXTERNAL_STORAGE allow || adb shell appops set $PKG MANAGE_EXTERNAL_STORAGE allow || true
# Two big, high-bitrate videos like a phone camera's (1080p at 60 Mbit/s, 20 s, about 150 MB each),
# for the test of adding a second video to one playing (the reported crash): the test videos
# bundled with the tests are tiny, so they never fill a player's read-ahead.
# (Not on GitHub's machines: installed here, after refreshing the package lists, which may be stale.)
command -v ffmpeg >/dev/null || { sudo apt-get update -qq && sudo apt-get install -y -qq ffmpeg >/dev/null; } || true
for n in 1 2; do
  if command -v ffmpeg >/dev/null; then
    ffmpeg -loglevel error -y -f lavfi -i "testsrc2=size=1920x1080:rate=30,noise=alls=40:allf=t+u" \
      -f lavfi -i "sine=frequency=$((300 * n)):sample_rate=48000" -t 20 \
      -c:v libx264 -preset ultrafast -b:v 60M -minrate 60M -maxrate 60M -bufsize 60M -pix_fmt yuv420p \
      -c:a aac -b:a 192k -movflags +faststart "out/vbtest-big-$n.mp4" \
      && adb push "out/vbtest-big-$n.mp4" "/sdcard/Movies/vbtest-big-$n.mp4" >/dev/null \
      && ls -la "out/vbtest-big-$n.mp4"
    rm -f "out/vbtest-big-$n.mp4"
  fi
done

adb logcat -c
adb logcat -v time > out/logcat.txt 2>&1 &
LOGCAT_PID=$!

adb shell am instrument -w -r $PKG.test/androidx.test.runner.AndroidJUnitRunner | tee out/instrument.txt

sleep 2
kill $LOGCAT_PID 2>/dev/null || true
adb pull /sdcard/Android/data/$PKG/files/test-output out/test-output || true

echo "===== Test log lines ====="
grep -E "VBPlayer|AndroidRuntime|FATAL|ANR in|ExoPlayerImplInternal|MediaCodec.*rror" out/logcat.txt | tail -150 || true
echo "===== Window in front at the end ====="
adb shell dumpsys window | grep -E "mCurrentFocus|mFocusedApp" || true
echo "===== Result ====="
grep -E "^(OK|FAILURES|Tests run)" out/instrument.txt || true
if grep -q "FAILURES!!!" out/instrument.txt || ! grep -q "^OK (" out/instrument.txt; then
  exit 1
fi
