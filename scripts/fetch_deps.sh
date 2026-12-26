#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LIBS_DIR="$ROOT_DIR/libs"
ASSETS_VAD_DIR="$ROOT_DIR/app/src/main/assets/models"

mkdir -p "$LIBS_DIR" "$ASSETS_VAD_DIR"

AAR_FILE="$LIBS_DIR/sherpa-onnx.aar"
VAD_FILE="$ASSETS_VAD_DIR/silero_vad.onnx"

if ! ls "$LIBS_DIR"/*.aar >/dev/null 2>&1; then
  echo "[SubX] Downloading sherpa-onnx AAR..."
  AAR_URLS=(
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/sherpa-onnx-2.0.3.aar"
    "https://huggingface.co/csukuangfj2/sherpa-onnx-libs/resolve/main/android/aar/sherpa-onnx-1.12.29.aar"
    "https://huggingface.co/csukuangfj/sherpa-onnx-libs/resolve/main/android/aar/sherpa-onnx-1.10.44.aar"
  )
  DOWNLOADED=0
  for url in "${AAR_URLS[@]}"; do
    echo "[SubX] Trying: $url"
    if curl -fL --retry 3 --connect-timeout 20 "$url" -o "$AAR_FILE"; then
      if [ -s "$AAR_FILE" ]; then
        echo "[SubX] Downloaded AAR successfully from $url"
        DOWNLOADED=1
        break
      fi
    fi
    rm -f "$AAR_FILE"
  done
  if [ "$DOWNLOADED" -ne 1 ]; then
    echo "[SubX] ERROR: Could not download sherpa-onnx AAR from any mirror."
    exit 1
  fi
else
  echo "[SubX] Found existing sherpa-onnx AAR in $LIBS_DIR"
fi

if [ ! -s "$VAD_FILE" ]; then
  echo "[SubX] Downloading silero_vad.onnx..."
  curl -fL --retry 3 --connect-timeout 20 \
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx" \
    -o "$VAD_FILE"
else
  echo "[SubX] Found VAD model: $VAD_FILE"
fi

echo "[SubX] Dependencies are ready."
