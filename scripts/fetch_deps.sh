#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LIBS_DIR="$ROOT_DIR/libs"
ASSETS_VAD_DIR="$ROOT_DIR/app/src/main/assets/models"

mkdir -p "$LIBS_DIR" "$ASSETS_VAD_DIR"

AAR_FILE="$LIBS_DIR/sherpa-onnx-2.0.3.aar"
VAD_FILE="$ASSETS_VAD_DIR/silero_vad.onnx"

if [ ! -f "$AAR_FILE" ] && ! ls "$LIBS_DIR"/*.aar >/dev/null 2>&1; then
  echo "[SubX] Downloading sherpa-onnx AAR..."
  curl -fL --retry 3 \
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.10.41/sherpa-onnx-1.10.41.aar" \
    -o "$AAR_FILE" || {
      echo "Please place your verified sherpa-onnx AAR at: $LIBS_DIR/"
      exit 1
    }
else
  echo "[SubX] Found sherpa-onnx AAR in $LIBS_DIR"
fi

if [ ! -f "$VAD_FILE" ]; then
  echo "[SubX] Downloading silero_vad.onnx..."
  curl -fL --retry 3 \
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx" \
    -o "$VAD_FILE"
else
  echo "[SubX] Found VAD model: $VAD_FILE"
fi

echo "[SubX] Dependencies are ready."
