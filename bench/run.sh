#!/usr/bin/env bash
# Runs the latency bench (bench/README.md) on an Android emulator against bench/fake-server.mjs.
#   bench/run.sh <label> [clips] [fake-server flags...]
#   bench/run.sh baseline clip10s:5,clip60s:3,clip300s:2
# Needs a booted emulator (ANDROID_SERIAL picks one) and builds the Play debug app and its tests.
set -euo pipefail
cd "$(dirname "$0")/.."
LABEL=${1:?usage: bench/run.sh <label> [clips] [fake-server flags...]}
CLIPS=${2:-clip10s:5,clip60s:3,clip300s:2}
shift $(( $# < 2 ? $# : 2 ))
export JAVA_HOME="${JAVA_HOME:-$PWD/.dev/jdk-17.0.20.1+1}"
export PATH="$JAVA_HOME/bin:$PATH"
SDK="${ANDROID_HOME:-$LOCALAPPDATA/Android/Sdk}"
ADB="$SDK/platform-tools/adb.exe"; [ -e "$ADB" ] || ADB="$SDK/platform-tools/adb"
PKG=com.isaacweber.wordforword
PORT=8799
# Git Bash on Windows would turn /sdcard/... into a Windows path.
export MSYS_NO_PATHCONV=1

[ -f bench/clips/clip300s.pcm ] || powershell -NoProfile -ExecutionPolicy Bypass -File bench/make-clips.ps1
[ -n "${SKIP_BUILD:-}" ] || ./gradlew assemblePlayDebug assemblePlayDebugAndroidTest -q
"$ADB" install -r -t app/build/outputs/apk/play/debug/app-play-debug.apk >/dev/null
"$ADB" install -r -t app/build/outputs/apk/androidTest/play/debug/app-play-debug-androidTest.apk >/dev/null

# Into the app's own storage (files/bench), which only the app (and run-as on a debug build) can reach.
"$ADB" shell run-as $PKG sh -c "'mkdir -p files/bench; rm -f files/bench/results.jsonl'"
for c in clip10s clip60s clip300s; do
  "$ADB" push bench/clips/$c.pcm /data/local/tmp/$c.pcm >/dev/null
  "$ADB" shell "cat /data/local/tmp/$c.pcm | run-as $PKG sh -c 'cat > files/bench/$c.pcm'"
  "$ADB" shell rm /data/local/tmp/$c.pcm
done
# The speech detector's weights, as the app downloads them at its first dictation, so every run trims pauses alike.
"$ADB" push models/silero-vad-v6.bin /data/local/tmp/silero-vad-v6.bin >/dev/null
"$ADB" shell "cat /data/local/tmp/silero-vad-v6.bin | run-as $PKG sh -c 'cat > files/silero-vad-v6.bin'"
"$ADB" shell rm /data/local/tmp/silero-vad-v6.bin
"$ADB" reverse tcp:$PORT tcp:$PORT >/dev/null

rm -rf "bench/out/$LABEL"; mkdir -p "bench/out/$LABEL"
node bench/fake-server.mjs --port $PORT "$@" > "bench/out/$LABEL/server.log" 2>&1 &
SERVER=$!
trap 'kill $SERVER 2>/dev/null || true; "$ADB" reverse --remove tcp:$PORT >/dev/null 2>&1 || true' EXIT
sleep 1
head -1 "bench/out/$LABEL/server.log"

"$ADB" shell am instrument -w -e class com.kafkasl.phonewhisper.InstantTextBench \
  -e bench "$LABEL" -e clips "$CLIPS" -e server "http://127.0.0.1:$PORT" \
  $PKG.test/com.kafkasl.phonewhisper.TestRunner | tr -d '\r' | grep -vE "^INSTRUMENTATION_STATUS(_CODE)?: ?[^s]|^$" || true
"$ADB" exec-out run-as $PKG cat files/bench/results.jsonl > "bench/out/$LABEL/results.jsonl"
echo "$@" > "bench/out/$LABEL/server-flags.txt"
node bench/analyze.mjs "$LABEL"
