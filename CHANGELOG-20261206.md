# SubX SubTitle Tool — 修复汇总 / สรุปการแก้ไข
生成时间：2026-12-06 00:2x

---

## ★ 本轮最重大修复：START 秒闪退（exit 255）

### อาการ（现象）
แตะ START แล้วโปรเซสตายภายใน ~50ms — App 无 Java FATAL、crash buffer 为空、`/data/tombstones` 无新记录，
AMS 却无限重启 Activity（pid 6879→6981→7103→7278…每 300ms 一轮，约 10 轮后回桌面）。

### 根因（root cause）
`sherpa-onnx` 的 **C++ 侧** 在 `ReadFile()` 里看到 **非 null 的 AssetManager** 时，就会走 AAssetManager 分支，
对「绝对路径」的模型文件读取必定失败，然后直接 `SHERPA_ONNX_EXIT(-1)` → `exit(255)`。
**干净退出 = 没有堆栈、没有 tombstone**，这也是此前长期误判成「MIUI 拦截」的原因。

决定性日志（`/data/local/tmp/eta/subx_full.log`）：
```
D nativeloader: Load .../base.apk!/lib/arm64-v8a/libsherpa-onnx-jni.so ... ok
W sherpa-onnx: .../csrc/file-utils.cc:ReadFile:112
W sherpa-onnx: You are using an absolute path '/storage/emulated/0/Android/data/com.subx.subtitletool/files/models/tokens.txt', but assetManager is NOT set to null.
W sherpa-onnx: file-utils.cc:ReadFile:116
W sherpa-onnx: Please set assetManager to null when you load model files from the SD card
F sherpa-onnx: Read binary file: Load '.../tokens.txt' failed
I Zygote  : Process 8610 exited cleanly (255)
```

### 修复
`app/src/main/java/com/subx/subtitletool/SenseVoiceEngine.java`，`init()` 内：

```java
// 传非 null 会让 C++ 侧的 ReadFile() 走 AAssetManager 分支，读绝对路径必定失败，
// 因此这里必须保持 null（模型文件走 SD 卡绝对路径）。
AssetManager am = null;
```
于是 `new OfflineRecognizer(am, rc)`（第 139 行）与 `new Vad(am, vc)`（第 154 行）自动传 null。
副作用：`ctx` 参数变为未使用（仅编译警告）。

---

## A. 无 GUI 注入通道（便于自动化真机验证）

### `Prefs.java`（6102 B）
新增 3 个 public 常量 + 3 个 getter：
```java
public static final String K_DEBUG_INFILE    = "debug_infile";
public static final String K_DEBUG_AUTOSTART = "debug_autostart";
public static final String K_DEBUG_MODE      = "debug_mode";

public String  debugInfile()    { return sp.getString(K_DEBUG_INFILE, ""); }
public boolean debugAutostart()  { return sp.getBoolean(K_DEBUG_AUTOSTART, false); }
public String  debugMode()      { return sp.getString(K_DEBUG_MODE, "media"); }
```

### `MainActivity.java`（21668 B）— `handleIntent()` 增加第 4 类来源
- 读取 `boolean auto = it.getBooleanExtra(EXTRA_AUTOSTART, false);`
- 在 `if (u == null) return;` **之前**插入 prefs 兜底分支：
  读 `prefs.debugInfile()`，空则 return；否则
  `uri = raw.contains("://") ? Uri.parse(raw) : Uri.fromFile(new File(raw))`，
  `mode` 为空则取 `prefs.debugMode()`，`auto = prefs.debugAutostart()`，
  日志 `INTENT prefs << <uri>`
- 末尾 autostart 判断改为 `if (auto)`

### 注入的 prefs（root，路径 `/proc/1/root/data/user/0/com.subx.subtitletool/shared_prefs/subx_prefs.xml`）
| key | value |
|---|---|
| `debug_infile` | `/storage/emulated/0/Android/data/com.subx.subtitletool/files/test.mp3` |
| `debug_mode` | `media` |
| `debug_autostart` | `false`（实验对照用） |
| `tr_backend` | `1` |
| `mlkit_fallback` | `false` |
| `qwen_endpoint` | `https://api.groq.com/openai/v1/chat/completions` |
| `qwen_model` | `qwen/qwen3.8-27b` |

写后已 `chown 15395:15395` + `chmod 660`；备份 `subx_prefs.xml.bak.1796491091` 同目录。

---

## B. 对照实验结论

| `debug_autostart` | 结果 |
|---|---|
| `true`  | 启动后进程秒死，AMS 循环重启（autostart 直接调 `startJob()`，撞上 sherpa exit） |
| `false` | **应用正常存活**，pid 常驻，`mCurrentFocus=…com.subx.subtitletool/MainActivity`，界面完整 |

界面完整时可见：`Model ready ✓`、`Media selected: test.mp3`（**prefs 兜底生效**）、`tvStage=idle`。

---

## C. 已编译产物

| md5 | 说明 |
|---|---|
| `4e520394…` | 初始包 |
| `e3bba82a…` | 含 `handleIntent` |
| `279c1c2b72d929477637c1b46ad16cd4` | 含 prefs 兜底 |
| **`ac99d5bd5cdaa3f473109467e60fc487`** | **含 sherpa `assetManager=null` 修复（当前最新）** |

均为 57089501 B；`BUILD SUCCESSFUL in 33s`（`gradle --no-daemon :app:assembleDebug`）。
已 `pm install -r -t` 安装成功，uid 保持 **15395**（`u0_a5395`）。

---

## D. 权限与其他

- `READ_MEDIA_AUDIO` / `READ_MEDIA_VIDEO` 均 `granted=true`
- `.gitignore` 已重写（2468 B）
- 交付 ZIP `subx-subtitle-tool-20261205_154702-apk.zip`（25 MB / 58 entries，md5 `96730a91025e1c28985df28757655ecd`）

---

## E. 环境坑（供后续排查）

- `BusyBox grep` **不支持 `--line-buffered`**，会让 logcat 管道直接失败
- `BusyBox find` **不支持 `-newermt`**，只能用 `-newer FILE` 或 `-mmin N`
- `awk` 字符串比较会把 5 位 pid 判错；抓应用日志改用 `grep " <pid> "` 或 `grep -iE "<keyword>"`
- `/data/data/...` 在 busybox ash 下不可见，须走 `/proc/1/root/` 前缀
- NextPlayer（`dev.anilbeesetti.nextplayer`）会以 PiP 浮窗抢占无障碍根节点

---

## F. 仍未验证（待办）

1. **修复后 APK 能否真正跑通转写** — 已 launch，尚未点 START，未见 sherpa 加载成功日志
2. `test.mp3`（57816718 B）实际时长未测；长音频压测未做
3. Groq 配额退避（`MAX_RATE_LIMIT_WAITS=8`）实战未验；Qwen 翻译段未跑过
4. `EXPORT SRT` 流程未验证
5. `Uri.fromFile()` 进 `AudioDecoder.extractor.setDataSource(ctx, uri, null)` 是否受 file:// 限制：未确认
6. `AudioDecoder.decodeStreamToWav()` 死代码未删
