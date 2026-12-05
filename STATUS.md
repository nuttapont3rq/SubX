# STATUS — SubX SubTitle Tool（可直接交给下一个人 / 下一个 Agent）

> 更新时间见文件 mtime。与 `/workspace/subx/subx-subtitle-tool/HANDOFF.md` 配套使用。

## 当前主目标
把 `SubX Video Player 4.6.1` 的「SenseVoice-CJK 转写 + ML Kit 泰语翻译（18+ 风格化）」做成一个没有播放器的独立 APK，并把源码交付给用户用于 GitHub 二开。

## 已经落地（可继续的部分）
| 项 | 位置 | 状态 |
|---|---|---|
| 工程骨架 | `/workspace/subx/subx-subtitle-tool/` | ✅ |
| Gradle 配置 | root + app build.gradle.kts、settings、properties | ✅ |
| AndroidManifest + UI 资源 | app/src/main/… | ✅ |
| `SrtFile.java`（SRT 解析/写出 原/译/双语） | ✅ |
| `AudioDecoder.java`（MP4/MP3 → 16k mono float[]） | ✅ |
| `SenseVoiceEngine.java`（silero-VAD + SenseVoice） | ✅ |
| `Translator.java`（ML Kit + HTTP fallback + 泰语自然化） | ✅ |
| `ThaiNaturalizer.java`（泰语口语化 / 18+ 词表） | ✅ |
| `ModelManager.java`（模型下载 / 导入 / VAD 解出） | ✅ |
| `Pipeline.java`（编排） | ✅ |
| `MainActivity.java` | ✅ |
| sherpa-onnx 2.0.3 AAR | `libs/` | ✅ |
| SenseVoice-CJK 模型 + tokens | `/workspace/subx/models/sensevoice/`（239MB int8 + 309KB tokens） | ✅ |
| silero_vad.onnx | `app/src/main/assets/models/silero_vad.onnx` | ✅ |
| 交接/备份脚本 | `HANDOFF.md`、`backup.sh`、`STATUS.md` | ✅ |
| 备份目录 | `/storage/emulated/0/Download/SubX-SubTool/`（含 snapshot_tar、HANDOFF、STATUS、latest/src） | ✅ |

## 环境（已装好）
```bash
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-arm64
export PATH=$JAVA_HOME/bin:/opt/gradle/gradle-8.7/bin:/opt/android-sdk/cmdline-tools/latest/bin:/opt/android-sdk/platform-tools:$PATH
```
- JDK 21.0.13.1（arm64，Debian trixie 无 17）
- Gradle 8.7 `/opt/gradle/gradle-8.7`
- Android SDK：`build-tools;34.0.0` + `platforms;android-34`（`/opt/android-sdk`）
- ML Kit：`com.google.mlkit:translate:17.0.3`（dl.google.com 可达）

## Build 阻塞（当前唯一未解决）
- 跑 `gradle :app:assembleDebug` 时：**AAPT2 daemon 启动失败**
- 根因已确认：
  1. chroot 中 Gradle 缓存在 `/root/.gradle/caches/transforms-4/...`，路径不可执行（Permission denied）
  2. Android SDK `build-tools/34.0.0/aapt2` 是 **x86-64 二进制**，在 arm64 上 `Exec format error`
  3. Google 官方的 `aapt2-*-linux.jar` 也是 x86-64（已实测：ELF e_machine=0x3e）
  4. Debian arm64 仓库 **没有** aapt2

## 下一步（按推荐顺序）
1. **获取原生 arm64 aapt2**：去社区（Firefox for Android NDK docker / Termux pacman `android-tools` / AUR）直接拿静态编好的 `aapt2` for aarch64；或：
2. 在 **android 宿主 shell** 用 `proot-distro` / `chroot` 启一个带 glibc 的 aarch64 发行版把 Gradle 构建开在本机跑（有现成 `proot` 时说走这条路最稳）；或：
3. 不用 Gradle：直接 `aapt` 打资源 → `javac` 编 Java → AAR 里的 classes.jar + kotlin-stdlib 一并转 dex → `zip` 打 APK → `apksigner` 签名（aapt/d8/zipalign/apksigner 也都得换 arm64 版本，工作量同上一条近似）。

任一条通，即可产出 `app-debug.apk`，接着是安桌 `install` 验证、CI 脚本（GitHub Actions）和 README/LICENSE/.gitignore 的补全。

## 已逆向确认的 SubX 4.6.1 关键结论（为何如此重建）
- 转写 = sherpa-onnx（whisper/sensevoice 走 Offline recognizer + silero VAD）
- 翻译 = ML Kit on-device NMT（`libtranslate_jni.so` 里的 JNI 符号 + `./nlp/wordlens/nmt_decoder/vocab.h` + `daryl_nmt` + `i18n_mozc`）
- UI = Flutter (`libapp.so`) + FFmpeg（libav*）+ mpv
- VAD 模型打包在 `assets/flutter_assets/assets/models/silero_vad.onnx`
