#!/usr/bin/env bash
# Cold start of Word for Word's screen (bench/README.md): builds the Play release build (shrunk, as
# shipped; signed here with the debug key), installs it, and opens the app from a stopped process
# with `am start -S -W` several times. Prints each TotalTime (Android's own launch time: process
# start to first frame drawn) and the median.
#   bench/cold-start.sh <label> [runs]
set -euo pipefail
cd "$(dirname "$0")/.."
LABEL=${1:?usage: bench/cold-start.sh <label> [runs]}
RUNS=${2:-15}
export JAVA_HOME="${JAVA_HOME:-$PWD/.dev/jdk-17.0.20.1+1}"
export PATH="$JAVA_HOME/bin:$PATH"
export MSYS_NO_PATHCONV=1
SDK="${ANDROID_HOME:-$LOCALAPPDATA/Android/Sdk}"
ADB="$SDK/platform-tools/adb.exe"; [ -e "$ADB" ] || ADB="$SDK/platform-tools/adb"
BT=$(ls -d "$SDK/build-tools/"* | tail -1)
PKG=com.isaacweber.wordforword
ACT=$PKG/com.kafkasl.phonewhisper.MainActivity
# Windows tools (apksigner.bat) need a Windows path to the key.
KS="$HOME/.android/debug.keystore"; command -v cygpath >/dev/null && KS=$(cygpath -m "$KS")

[ -n "${SKIP_BUILD:-}" ] || ./gradlew assemblePlayRelease -q
mkdir -p "bench/out/$LABEL"
APK="bench/out/$LABEL/play-release.apk"
TMP="bench/out/$LABEL/aligned.apk"
"$BT/zipalign" -f -p 4 app/build/outputs/apk/play/release/app-play-release*.apk "$TMP"
"$BT/apksigner.bat" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android --out "$APK" "$TMP" 2>/dev/null \
  || "$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android --out "$APK" "$TMP"
rm -f "$TMP" "$APK.idsig"
echo "APK size: $(stat -c %s "$APK") bytes"
# A fresh install each time, so both builds start from the same compiled state (no leftover profile).
"$ADB" uninstall $PKG >/dev/null 2>&1 || true
"$ADB" install "$APK" >/dev/null
# Recording permission, so the first-run walkthrough doesn't open a permission dialog over the screen.
"$ADB" shell pm grant $PKG android.permission.RECORD_AUDIO
"$ADB" shell pm grant $PKG android.permission.POST_NOTIFICATIONS 2>/dev/null || true

times=()
for i in $(seq 1 $((RUNS + 3))); do
  t=$("$ADB" shell am start -S -W -n $ACT | tr -d '\r' | awk -F': ' '/TotalTime/ {print $2}')
  sleep 2
  # The first three warm up the disk cache and the emulator; they aren't counted.
  if [ "$i" -gt 3 ]; then times+=("$t"); fi
done
"$ADB" shell am force-stop $PKG
printf '%s\n' "${times[@]}" > "bench/out/$LABEL/cold-start.txt"
sorted=$(printf '%s\n' "${times[@]}" | sort -n)
median=$(echo "$sorted" | awk '{a[NR]=$1} END {print (NR%2 ? a[(NR+1)/2] : (a[NR/2]+a[NR/2+1])/2)}')
echo "Cold start ($LABEL, $RUNS runs): median ${median} ms; all: $(echo $sorted | tr '\n' ' ')"
