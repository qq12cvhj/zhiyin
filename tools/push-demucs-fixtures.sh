#!/usr/bin/env bash
# Pushes the htdemucs TFLite model and its golden chunk into the demo app
# (debug builds only: `run-as` needs a debuggable package).
set -euo pipefail
cd "$(dirname "$0")/../.."
source tools/env.sh

PKG=com.qq12cvhj.demo
adb shell run-as "$PKG" mkdir -p files
for f in out/demucs/htdemucs.tflite out/golden/demucs/in.f32 out/golden/demucs/ref.f32; do
  [ -f "$f" ] || { echo "missing $f"; exit 1; }
  case "$f" in
    *in.f32)  name=demucs_in.f32 ;;
    *ref.f32) name=demucs_ref.f32 ;;
    *)        name=$(basename "$f") ;;
  esac
  if adb shell run-as "$PKG" ls "files/$name" >/dev/null 2>&1; then
    echo "already there: $name"
    continue
  fi
  echo "push $name ($(du -h "$f" | cut -f1))"
  adb push "$f" "/data/local/tmp/$name" >/dev/null
  adb shell run-as "$PKG" cp "/data/local/tmp/$name" "files/$name"
  adb shell rm -f "/data/local/tmp/$name"
done
adb shell run-as "$PKG" ls -l files | grep -E "demucs|htdemucs" || true
