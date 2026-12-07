# SubX Studio v2.0 (Clean Architecture & Material 3)

Standalone Android Offline ASR (`SenseVoice-CJK` + `Silero VAD` via `sherpa-onnx`) and Context-Aware Subtitle Translator (`Groq` / `OpenRouter` / `Alibaba DashScope` / Custom OpenAI-Compatible API).

## Applying in Acode & Pushing to GitHub
1. Extract and copy all files/subfolders over your `SubX` repository root.
2. Delete the 12 legacy `.java` files in `app/src/main/java/com/subx/subtitletool/*.java` and `app/src/main/res/layout/activity_qwen.xml` (or run `bash scripts/clean_legacy_files.sh`).
3. Stage, commit, and push via Acode. GitHub Actions (`.github/workflows/android-ci.yml`) will build `app-debug.apk`.
