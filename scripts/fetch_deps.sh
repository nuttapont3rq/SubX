#!/usr/bin/env bash
# Fetch the two large binary dependencies that are NOT stored in git.
#   libs/sherpa-onnx-2.0.3.aar          (~52 MB)
#   assets/models/silero_vad.onnx       (~628 KB)
# The 239 MB SenseVoice model is downloaded at runtime by the app itself
# (or placed manually into the app's files/models directory).
set -euo pipefail
cd "$(dirname "$0")/.."
ROOT="$(pwd)"

AAR_DIR="$ROOT/libs"
ASSET_DIR="$ROOT/app/src/main/assets/models"
mkdir -p "$AAR_DIR" "$ASSET_DIR"

SHERPA_VER="2.0.3"
AAR_URLS=(
  "https://github.com/k2-fsa/sherpa-onnx/releases/download/v${SHERPA_VER}/sherpa-onnx-${SHERPA_VER}.aar"
  "https://hf-mirror.com/csukuangfj/sherpa-onnx-libs/resolve/main/android/sherpa-onnx-${SHERPA_VER}.aar"
)

VAD_URLS=(
  "https://github.com/k2-fsa/sherpa-onnx/raw/master/android/Subtitle/subtitle/assets/silero_vad.onnx"
  "https://hf-mirror.com/csukuangfj/sherpa-onnx-silero-vad/resolve/main/silero_vad.onnx"
)

fetch() {
  local out="$1"; shift
  if [ -s "$out" ]; then
    echo "[skip] $out already present ($(stat -c %s "$out") bytes)"
    return 0
  fi
  for url in "$@"; do
    echo "[get ] $url"
    if curl -fL --retry 3 --connect-timeout 20 -o "$out.part" "$url"; then
      mv -f "$out.part" "$out"
      echo "[ok  ] $out ($(stat -c %s "$out") bytes)"
      return 0
    fi
    rm -f "$out.part"
    echo "[warn] failed: $url"
  done
  echo "[fail] could not fetch $out — place it manually, then re-run." >&2
  return 1
}

fetch "$AAR_DIR/sherpa-onnx-${SHERPA_VER}.aar" "${AAR_URLS[@]}"
fetch "$ASSET_DIR/silero_vad.onnx"            "${VAD_URLS[@]}"

echo
echo "Dependencies ready. Build with:"
echo "  ./gradlew :app:assembleDebug"
