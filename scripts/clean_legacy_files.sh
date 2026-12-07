#!/usr/bin/env bash
set -euo pipefail

LEGACY=(
  "app/src/main/java/com/subx/subtitletool/MainActivity.java"
  "app/src/main/java/com/subx/subtitletool/QwenSettingsActivity.java"
  "app/src/main/java/com/subx/subtitletool/Pipeline.java"
  "app/src/main/java/com/subx/subtitletool/AudioDecoder.java"
  "app/src/main/java/com/subx/subtitletool/SenseVoiceEngine.java"
  "app/src/main/java/com/subx/subtitletool/EngineHolder.java"
  "app/src/main/java/com/subx/subtitletool/Translator.java"
  "app/src/main/java/com/subx/subtitletool/QwenClient.java"
  "app/src/main/java/com/subx/subtitletool/ThaiNaturalizer.java"
  "app/src/main/java/com/subx/subtitletool/SrtFile.java"
  "app/src/main/java/com/subx/subtitletool/ModelManager.java"
  "app/src/main/java/com/subx/subtitletool/Prefs.java"
  "app/src/main/res/layout/activity_qwen.xml"
  "STATUS.md"
  "progress.md"
  "CHANGELOG-20261206.md"
)

for f in "${LEGACY[@]}"; do
  if [ -f "$f" ]; then
    rm -f "$f"
    echo "[Removed] $f"
  fi
done

echo "[Done] Legacy Java & obsolete files cleaned."
