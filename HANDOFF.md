# HANDOFF — SubX SubTitle Tool

> 交给下一个人 / 下一个 Agent 直接续做。**先读第 0 节，5 分钟接上。**
> 最近更新：**2026-12-06**（含 sherpa 根因修复、Qwen 翻译跑通、导出三选一）

---

## 0. 五分钟接手

```bash
# 1) 环境（每次新 shell 必做）
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-arm64
export PATH=$JAVA_HOME/bin:/opt/gradle/gradle-8.7/bin:/opt/android-sdk/platform-tools:$PATH

# 2) 构建
cd /workspace/subx/subx-subtitle-tool
gradle --no-daemon :app:assembleDebug
#   -> app/build/outputs/apk/debug/app-debug.apk   (57089501 B)

# 3) 装到手机
pm install -r -t /data/local/tmp/eta/subx/subx-subtitle-tool/app/build/outputs/apk/debug/app-debug.apk
```

**当前状态一句话**：
端到端**已跑通** —— `test.mp3` → SenseVoice 转写 317 句 → Qwen 翻译成泰语 → 三份 SRT 落盘；
导出三选一界面已在真机验证。
唯一阻塞是 **Groq 被 Cloudflare 1010 拦截**（换出口 IP 或换端点即可，代码无需改动）。

---

## 1. 目标

把 **SubX Video Player 4.6.1** 里的「字幕转写 + 翻译」抽成**不带播放器**的独立 APK。

| 环节 | 选型 | 说明 |
|---|---|---|
| 输入 | MP4 / MP3 / M4A / AAC / WAV / SRT | SAF 选择，无需存储权限 |
| 转写 | **SenseVoice-CJK** via sherpa-onnx 2.0.3 | 离线，zh/en/ja/ko/yue，自动语种检测 |
| 翻译 | **Qwen（Groq 托管 `qwen/qwen3.8-27b`）** | 带上下文批量翻，泰语人称/语气连贯 |
| 后处理 | `ThaiNaturalizer` | 泰语口语化 / 成人向 18+ 确定性词表 |
| 输出 | 原文 SRT / 译文 SRT / 双语 SRT | 可三选一导出 |

> ⚠️ 旧版文档写的「ML Kit 翻译」已废弃。`Prefs.backend()` 恒定返回 `BACKEND_QWEN`，
> ML Kit 与自建 HTTP 端点不再参与任何决策。

---

## 2. 工程结构

```
subx-subtitle-tool/
├── app/src/main/
│   ├── AndroidManifest.xml            # 无播放器；SEND/VIEW 收音视频；localeConfig
│   ├── assets/models/silero_vad.onnx  # 628 KB，VAD（不进 git，见 scripts/fetch_deps.sh）
│   ├── java/com/subx/subtitletool/
│   │   ├── MainActivity.java          # UI 编排 + SAF + 导出三选 + Intent/prefs 注入
│   │   ├── SrtFile.java               # SRT 解析 + 三模式写出（0=原文 1=译文 2=双语）
│   │   ├── AudioDecoder.java          # MediaExtractor+MediaCodec → 16k mono float[]
│   │   ├── SenseVoiceEngine.java      # Silero VAD 分段 + OfflineRecognizer
│   │   ├── EngineHolder.java          # ASR 引擎复用 + GC 提示
│   │   ├── Pipeline.java              # 流式解码→识别→翻译，带分阶段计时
│   │   ├── Translator.java            # 三后端 + 批量上下文 + 限额退避
│   │   ├── QwenClient.java            # OpenAI 兼容 / Qwen-MT，读 x-ratelimit-*
│   │   ├── QwenSettingsActivity.java  # 端点/Key/模型/上下文行数配置
│   │   ├── Prefs.java                 # 配置存储 + debug 注入 + export_mode
│   │   ├── ModelManager.java          # 模型就位检查 / 从 assets 抽 VAD
│   │   └── ThaiNaturalizer.java       # 泰语风格化词表
│   └── res/                           # values / values-th / values-zh-rCN
├── libs/sherpa-onnx-2.0.3.aar         # 52 MB（不进 git）
├── scripts/                           # fetch_deps.sh / package_zip.sh / push_github.sh
├── CHANGELOG-20261206.md              # 本轮改动明细
└── HANDOFF.md                         # 本文件
```

---

## 3. 环境（已装好）

- Linux（chroot debian），JDK 21：`/usr/lib/jvm/java-21-openjdk-arm64`
- Gradle 8.7：`/opt/gradle/gradle-8.7`
- Android SDK + platform-tools：`/opt/android-sdk`
- **aarch64 宿主必须覆盖 aapt2**（否则 `ENOEXEC`），已在 `gradle.properties`：

```properties
android.aapt2FromMavenOverride=/workspace/subx/deps/sdk-tools-aarch64/build-tools/aapt2
```

### 3.1 工具链致命坑（已修，别重踩）

| 坑 | 现象 | 解法 |
|---|---|---|
| aapt2 架构不符 | `ENOEXEC` | 上面那行 `aapt2FromMavenOverride` |
| BusyBox grep | 不支持 `--line-buffered`，logcat 管道直接死 | 用 `grep` 不带该参数，或改用 while read |
| BusyBox find | 不支持 `-newermt` | 用 `-newer FILE` 或 `-mmin N` |
| awk 字符串比较 | 5 位 pid 判错 | 改用 `grep " <pid> "` |
| `/data/data/...` | busybox ash 下不可见 | 走 `/proc/1/root/data/data/...` |
| NextPlayer PiP | 抢占无障碍根节点 | `am force-stop dev.anilbeesetti.nextplayer` |

---

## 4. 模型与依赖

`sherpa-onnx-2.0.3.aar`（52 MB）和 `silero_vad.onnx`（628 KB）不进 git，用脚本拉：

```bash
bash scripts/fetch_deps.sh
```

SenseVoice 主模型（239 MB）放桌面侧，不打包：

```
/storage/emulated/0/Android/data/com.subx.subtitletool/files/models/
├── model.int8.onnx   239233841 B   md5 0e8e550411d3589be9f0af06f1c8fec3
├── tokens.txt            308 KB    md5 17cdd9d527315e28553153706d23c719
└── silero_vad.onnx       628 KB
```

**属主必须是应用 uid，否则读不到**：

```bash
chown 15395:15395 <files>
chmod 660 <files>
```

`15395 = u0_a5395`（应用 uid），`1078 = ext_data`（组）。

---

## 5. ★ 本轮核心修复：sherpa exit(255)

### 现象
点 START 后进程 ~50ms 内消失：无 Java FATAL、crash buffer 空、`/data/tombstones` 无新记录，
但 AMS 无限重启 Activity（每 300ms 一轮，约 10 轮后回桌面）。

### 根因
`sherpa-onnx` C++ 侧 `ReadFile()` 看到**非 null 的 AssetManager** 时走 AAssetManager 分支，
对 SD 卡**绝对路径**读取必失败，然后 `SHERPA_ONNX_EXIT(-1)` → `exit(255)`。
**干净退出 = 没有堆栈、没有 tombstone**，所以长期被误判成「MIUI 拦截」。

决定性日志：
```
D nativeloader: Load .../libsherpa-onnx-jni.so ... ok
W sherpa-onnx: You are using an absolute path '/storage/.../tokens.txt', but assetManager is NOT set to null.
W sherpa-onnx: Please set assetManager to null when you load model files from the SD card
F sherpa-onnx: Read binary file: Load '.../tokens.txt' failed
I Zygote  : Process 8610 exited cleanly (255)
```

### 修复
`SenseVoiceEngine.init()`：

```java
// 传非 null 会让 C++ 侧的 ReadFile() 走 AAssetManager 分支，读绝对路径必定失败。
AssetManager am = null;
```

于是 `new OfflineRecognizer(am, rc)` 与 `new Vad(am, vc)` 自动传 null。
副作用：`ctx` 参数变为未使用（仅编译警告）。

---

## 6. 导出三选一（本轮新增）

### 改前
`btnExport` 写死 `SubX_bilingual.srt`，只能导双语。

### 改后
点 EXPORT SRT → 弹 `AlertDialog` 三选：

| 选项 | 文件 | mode |
|---|---|---|
| ต้นฉบับ (Original) | `<base>_original.srt` | 0 |
| ไทย (Thai) | `<base>_<tgt>.srt` | 1 |
| สองภาษา (Bilingual) | `<base>_bilingual.srt` | 2 |

- 选择写进 `Prefs.export_mode`，下次默认选回该值
- `doExport()` 会**按当前 cue 重新写一份**该格式文件再拉起 SAF，保证内容与选择一致
- `SrtFile.write(cues, out, mode)` 本身已支持 0/1/2，无需改动

关键代码在 `MainActivity.java` 的 `showExportChooser()` / `doExport()` / `tgt()`。

---

## 7. 无 GUI 注入通道（自动化必备）

MIUI 会把 shell 发起的 `startActivity` 连进程一起杀掉，所以做了 prefs 注入：

| key | 作用 |
|---|---|
| `debug_infile` | 绝对路径或 URI，启动即装填 |
| `debug_autostart` | `true` → 装填完立刻 `startJob()` |
| `debug_mode` | `media` 或 `srt` |

写进 `/data/user/0/com.subx.subtitletool/shared_prefs/subx_prefs.xml`，
chown 15395:15395，chmod 660，然后用无障碍点图标启动。

`MainActivity.handleIntent()` 里兜底分支：`u == null` 时读 `prefs.debugInfile()`。

---

## 8. 翻译后端配置

```xml
<string name="qwen_endpoint">https://api.groq.com/openai/v1/chat/completions</string>
<string name="qwen_model">qwen/qwen3.8-27b</string>
<string name="qwen_ctx">12</string>        <!-- 每批上下文行数 -->
<int    name="qwen_budget" value="2400"/>  <!-- 单次输入 token 预算 -->
<int    name="qwen_maxout" value="1000"/>  <!-- max_tokens，Groq OTPM 硬顶 -->
<int    name="tr_backend" value="1"/>      <!-- 1 = Qwen -->
<string name="qwen_key">gsk_...</string>
```

### 8.1 ContextGuard 三层保护
1. 发送前节流：读 `x-ratelimit-remaining-tokens`，不够就等窗口滚动
2. 按 token 预算装箱切批（linesCap 上限 40）
3. 撞 429 退避重试，`MAX_RATE_LIMIT_WAITS = 8`，每次按服务端 retry 秒数封顶 60s

### 8.2 Groq 特化
`isGroq() && model.contains("qwen")` 时自动加：
```json
{"reasoning_effort": "none", "reasoning_format": "parsed"}
```
否则 Qwen3 的思考段会把 `content` 挤空。

---

## 9. 已验证 / 未验证

### ✅ 已验证（有证据，2026-12-06）

| 项目 | 证据 |
|---|---|
| **sherpa 修复生效** | 进程 pid 常驻 >22 分钟，无 exit(255)，无新 tombstone，`assetManager` 警告消失 |
| **转写跑通** | `tvStage` = `已处理 2073s · 已出 308 句 · 堆 55 MB` → `Done: 317 lines` |
| **翻译跑通**（03:43 那轮） | `test_original.srt` 18678 B / `test_th.srt` 26225 B / `test_bilingual.srt` 33840 B，三者不同 |
| **泰语内容真实** | `ใช่` / `ขอบมึงมาก ดิ` / `ไม่เลย ไม่ใช่แบบนั้น โว้ย` |
| **导出三选一** | dialog 三选项齐全，默认勾选 Bilingual；选 Thai → `export_mode=1` 落盘，SAF 名 `test_th.srt` |
| **内存表现** | 堆峰值 124 MB 后回落到 39 MB（流式窗口 GC 有效） |

### ⚠️ 未验证 / 阻塞

1. **Groq 被 Cloudflare 拦 1010**（当前最大阻塞）
   - 04:11 那轮 `Done: 317 lines` 但三份 SRT md5 全相同，翻译全空
   - 直连实测：`POST https://api.groq.com/openai/v1/chat/completions` → **HTTP 403 / error code: 1010**
   - key 本身有效（56 字符），是 IP/出口被标记
   - 解法：换出口 IP，或把 `qwen_endpoint` 换成其他 OpenAI 兼容服务（**代码零改动**）
2. 限流退避 `MAX_RATE_LIMIT_WAITS=8` 未压测（317 行 3 批没触发）
3. `Uri.fromFile()` 进 `AudioDecoder.extractor.setDataSource()` 的 file:// 限制未单独验证（实际跑通了）

### 测试素材
```
/storage/emulated/0/@UserScript/test.mp3                          57816718 B
/storage/emulated/0/Android/data/com.subx.subtitletool/files/test.mp3   （副本）
/storage/emulated/0/Download/subxtest/test.mp4                    316490893 B，实测 47.6 秒
```

---

## 10. 关键常量速查

| 项 | 值 |
|---|---|
| 包名 | `com.subx.subtitletool` |
| uid | `15395`（`u0_a5395`） |
| versionCode / Name | 1 / 1.0.0 |
| minSdk / targetSdk | 24 / 34 |
| `primaryCpuAbi` | `arm64-v8a` |
| APK md5（最新） | `ce3df6bef106c5d46177ed2cf1b8ce5d` |
| APK 大小 | 57089501 B |
| 设备 | POCO X7 Pro，1220×2712，MIUI |
| `dalvik.vm.heapsize` | 512m |
| `heapgrowthlimit` | 256m |

### UI id
`btnPickMedia` `btnPickSrt` `btnStart` `btnExport` `btnCancel` `btnDownloadModel`
`btnImportModel` `tvPicked` `tvStage` `tvLog` `tvModelState` `tvModelPath`
`spSource` `spTarget` `spStyle`

### 坐标（1220×2712）
START `(335,2003)` · EXPORT SRT `(736,2014)` · CANCEL `(1010,2005)`

---

## 11. sherpa-onnx 2.0.3 API 事实（javap 实测）

- `OfflineRecognizer(AssetManager, OfflineRecognizerConfig)` —— **AssetManager 必须传 null**
- `Vad(AssetManager, VadModelConfig)` —— 同上
- `OfflineRecognizer.createStream()` → `acceptWaveform(float[], int)` → `decode(stream)`
- `Vad.acceptWaveform(float[])` → `vad.isSpeechDetected()` → `vad.pop()`
- 结果取 `OfflineRecognizer.getResult(stream).getText()`

---

## 12. Git

仓库已初始化（`master` 分支，1 次历史提交），无远程。

```bash
git config user.name  "SubX Bot"
git config user.email "subx-bot@users.noreply.github.com"
```

`.gitignore` 已覆盖：Gradle 产物、APK/dex/class、IDE、签名材料、
大体积二进制（`libs/*.aar`、`*.onnx`）、媒体素材、ZIP/快照、日志、Python/Node 缓存。

**注意**：`libs/sherpa-onnx-2.0.3.aar`（52 MB）和模型被忽略，克隆后必须跑
`bash scripts/fetch_deps.sh`。

---

## 13. 后续可做

1. **换翻译端点**绕过 Groq 1010（最快见效，改 prefs 即可）
2. 限流退避压测：造 1000+ 行字幕撞 429 看退避是否稳
3. `AudioDecoder.decodeStreamToWav()` 是死代码，可删
4. `Prefs.K_MLKIT_FALLBACK` 常量保留但已无实际作用，可清理
5. 导出前加「预览前 5 行」确认框，避免选错格式
6. 长音频压测：当前最长只跑过 2073s，测一下 2 小时素材的堆表现

---

## 14. 原 APK 逆向结论（SubX 4.6.1）

- 播放器壳：`com.subxclone.player`
- 字幕转写走 sherpa-onnx + SenseVoice，模型从应用私有目录加载
- 翻译走后端 API，带上下文批处理
- 本项目剥离了播放器，只留转写 + 翻译 + 导出
