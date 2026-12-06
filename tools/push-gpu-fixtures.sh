#!/usr/bin/env bash
# Pushes the segment fixtures used by GpuBenchTest into the demo app's files dir.
set -euo pipefail
cd "$(dirname "$0")/../.."
source tools/env.sh

PKG=com.qq12cvhj.demo
GOLD=out/golden/ref12

for f in out/spleeter_2stems_f32.tflite out/spleeter_2stems_f16.tflite \
         "$GOLD/seg_in.f32" "$GOLD/seg_out_vocals.f32" "$GOLD/seg_out_accompaniment.f32"; do
  [ -f "$f" ] || { echo "missing $f"; exit 1; }
  name=$(basename "$f")
  echo "push $name ($(du -h "$f" | cut -f1))"
  adb push "$f" "/data/local/tmp/$name" >/dev/null
  adb shell run-as "$PKG" cp "/data/local/tmp/$name" "files/$name"
  adb shell rm -f "/data/local/tmp/$name"
done
adb shell run-as "$PKG" ls -l files
