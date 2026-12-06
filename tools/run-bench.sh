#!/usr/bin/env bash
# Builds the app + instrumentation APK, installs both, pushes segment fixtures
# and runs one instrumentation class. Keeps the app installed (gradle's own
# connectedAndroidTest uninstalls afterwards, which wipes the pushed fixtures).
#
#   tools/run-bench.sh com.qq12cvhj.demo.GpuBenchTest
#
# The bench classes live in the :app module, so keep those sources out of the
# published library.
set -euo pipefail
cd "$(dirname "$0")/../.."
source tools/env.sh

CLASS=${1:?usage: run-bench.sh [--release] <test class>}
VARIANT=debug
if [ "${1:-}" = "--release" ]; then VARIANT=release; CLASS=$2; fi
APP=android-spleeter/app/build/outputs/apk/$VARIANT/app-$VARIANT.apk
TESTAPK=android-spleeter/app/build/outputs/apk/androidTest/$VARIANT/app-$VARIANT-androidTest.apk
PKG=com.qq12cvhj.demo
GOLD=out/golden/ref12

if [ "$VARIANT" = release ]; then
  gradle -q -p android-spleeter -PbenchRelease :app:assembleRelease :app:assembleReleaseAndroidTest
else
  gradle -q -p android-spleeter :app:assembleDebug :app:assembleDebugAndroidTest
fi

adb install -r -t "$APP" >/dev/null
adb install -r -t "$TESTAPK" >/dev/null

# release builds are not debuggable, so fixtures cannot be pushed into files/
if adb shell run-as "$PKG" true >/dev/null 2>&1; then
  adb shell run-as "$PKG" mkdir -p files
  for f in out/spleeter_2stems_f32.tflite out/spleeter_2stems_f16.tflite \
           out/spleeter_2stems_gpu_f32.tflite out/spleeter_2stems_gpu_f16.tflite \
           "$GOLD/seg_in.f32" "$GOLD/seg_out_vocals.f32" "$GOLD/seg_out_accompaniment.f32"; do
    name=$(basename "$f")
    if ! adb shell run-as "$PKG" ls "files/$name" >/dev/null 2>&1; then
      adb push "$f" "/data/local/tmp/$name" >/dev/null
      adb shell run-as "$PKG" cp "/data/local/tmp/$name" "files/$name"
      adb shell rm -f "/data/local/tmp/$name"
    fi
  done
else
  echo "(non-debuggable build: skipping fixtures)"
fi

adb logcat -c
adb shell am instrument -w -e class "$CLASS" "$PKG.test/androidx.test.runner.AndroidJUnitRunner"
echo "== logcat =="
adb logcat -d -s GpuBench MlDrift ExtractBench StftSpeed FftSpeed 2>&1 | grep -vE "^-+ beginning"
