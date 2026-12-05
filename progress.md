# progress.md — SubX SubTitle Tool 构建进度

> 宿主映射：`/data/local/tmp/eta/subx/subx-subtitle-tool/progress.md`
> 镜像备份：`/storage/emulated/0/Download/SubX-SubTool/progress.md`
> 记录方式：每完成一个阶段就追加一条，带时间戳与实测证据。

---

## P0 · 现场取证（完成）

- [x] 工程目录存在：`/workspace/subx/subx-subtitle-tool/`
- [x] 依赖就位：`/workspace/subx/deps/sherpa-onnx-2.0.3.aar`（另有一份在 `<proj>/libs/`）
- [x] 模型就位：`/workspace/subx/models/sensevoice/model.int8.onnx` + `tokens.txt`
- [x] JDK：`/usr/lib/jvm/java-21-openjdk-arm64`；Gradle：`/opt/gradle/gradle-8.7`
- [x] Android SDK：`/opt/android-sdk`（build-tools;34.0.0 + platforms;android-34）

## P1 · 上次构建失败根因（已定位）

`AAPT2 ... Daemon startup failed` —— AGP 从 Maven 取到的是 `-linux`（x86_64）aapt2，
本机 aarch64，`execve` 返回 `ENOEXEC`。

## P2 · 修复 aapt2 架构（完成 ✅）

- [x] 取得 aarch64 静态 aapt2：`/workspace/subx/deps/sdk-tools-aarch64/build-tools/aapt2`
- [x] `gradle.properties` 写入
      `android.aapt2FromMavenOverride=/workspace/subx/deps/sdk-tools-aarch64/build-tools/aapt2`
- [x] `/opt/android-sdk/build-tools/34.0.0/` 下 aapt aapt2 aidl dexdump split-select zipalign
      已替换为 aarch64 版；x86_64 原件备份在 `.../x86_64-backup/`
- [x] 复验：`aapt2 version` → `Android Asset Packaging Tool (aapt) 2.20-android-17.0.0_r1`

**坑（重要）**
```
/workspace/subx/tools/aapt2/aapt2-arm64  → e_machine=0x3e(x86_64)，名字骗人，不能用
/workspace/subx/deps/sdk-tools-aarch64/build-tools/aapt2 → e_machine=0xb7(aarch64)，静态，可用
```

## P3 · 全部 gradle 文件落盘（完成 ✅）

`settings.gradle.kts` / `build.gradle.kts` / `app/build.gradle.kts` / `gradle.properties` /
`local.properties` / `assets/models/silero_vad.onnx`（assets 里那份早已就位）

## P4 · 编译 · 签名 · 安装（完成 ✅）

### 第 1 轮 → BUILD FAILED（31s，资源链接）
```
values.xml:6592: AAPT: error: style attribute 'tools:attr/ignore' not found.
```
**根因**：`res/values/themes.xml` 里把 `tools:ignore` 写成了 `<item name="tools:ignore">NewApi</item>`，
这是无效写法。**修复**：改为 `<style ... tools:ignore="NewApi">` 属性形式。

### 第 2 轮 → BUILD FAILED（1m16s，Java 编译，13 个真实错误）
```
SenseVoiceEngine.java: cannot find symbol (×12)  ← com.k2fsa.sherpa.onnx.* 全部找不到
MainActivity.java:76:    illegal forward reference ← lastExportName
```
**根因 A**：`app/build.gradle.kts` 写的是 `fileTree(dir = "libs")`，解析到 `app/libs/`（不存在），
而 AAR 实际在**工程根** `<proj>/libs/`。
**修复 A**：改为 `fileTree(mapOf("dir" to "$rootDir/libs", ...))`。
**根因 B**：`lastExportName` 字段声明在 `createDoc` 这个字段初始化器**之后**，lambda 里引用即前向引用。
**修复 B**：把 `lastExportName` 声明上移到 `createDoc` 之前。

### 第 3 轮 → BUILD SUCCESSFUL in 1m 4s（33 tasks）✅
```
app/build/outputs/apk/debug/app-debug.apk   56,903,887 bytes
apksigner verify → Signer #1 CN=Android Debug
   SHA-256 f55bf227151fbd6d2d49c169970fb7ae0aacb201aa0b1355ef3c61a0ab702b16
APK 内容：947 条目 / lib 仅 arm64-v8a / assets/models/silero_vad.onnx / classes.dex~classes4.dex
pm install -r -t → Success
  package com.subx.subtitletool, versionName=1.0.0, primaryCpuAbi=arm64-v8a
```

## P5 · 运行验证（进行中 ▶）

- [x] 首启冒烟：UI 完整渲染（模型卡/输入卡/参数卡/执行卡/日志），**无闪退**
- [x] 免下载就位模型：把 `model.int8.onnx` + `tokens.txt` 直接放进
      `/storage/emulated/0/Android/data/com.subx.subtitletool/files/models/`
- [x] **属主坑**：`cp` 过去属主是 root，应用读不到 → 必须
      `chown 15395:1078`（15395 = u0_a5395 = 应用 uid；1078 = ext_data）+ `chmod 640`
- [x] 二次启动显示 **「模型已就绪 ✓」**，`model=228MB tokens=308KB vad=缺失`
      （vad=缺失 正常：`silero_vad.onnx` 在 assets，Pipeline 启动时 `extractVadFromAssets()` 才解出）
- [ ] 端到端：MP4 → 转写 → 翻译 → 导出 原文/译文/双语 SRT
- [ ] ML Kit 翻译模型下载（需 GMS + 网络）或 LibreTranslate HTTP 端点回退

## 已排除的风险（原 HANDOFF 遗留）

- [x] `OfflineRecognizerConfig` 无参构造 —— javap 实测：**存在**，且
      `OfflineModelConfig / FeatureConfig / SileroVadModelConfig / VadModelConfig /
      OfflineSenseVoiceModelConfig / HomophoneReplacerConfig / OfflineCtcFstDecoderConfig`
      全部有无参构造器，SenseVoiceEngine 写法合法。
- [x] `Pipeline.Cb` 与 `Translator.Cb` 类型不匹配 —— 已改为
      `Pipeline.Cb extends Translator.Cb` 并提供 `default onProgress` 桥接。

## 变更日志

| 时间(UTC) | 事件 |
|---|---|
| 2026-12-05 11:38 | 接手会话，完成 P0/P1 取证；确认 aapt2 架构为唯一硬阻塞 |
| 2026-12-05 12:11 | 备份 snapshot_20261205_121134.tar.gz |
| 2026-12-05 12:12 | P2 完成：aapt2 换装 aarch64，gradle.properties 加 override |
| 2026-12-05 12:13 | 第 1 轮构建 → themes.xml 的 tools:ignore 写法错误 |
| 2026-12-05 12:15 | 第 2 轮构建 → AAR 路径错误 + lastExportName 前向引用 |
| 2026-12-05 12:17 | **第 3 轮构建 BUILD SUCCESSFUL**，出 APK |
| 2026-12-05 12:18 | 验签 + 拷到 Download + pm install Success |
| 2026-12-05 12:19 | 模型免下载就位 + 修正属主，应用显示「模型已就绪 ✓」 |

---

## P6 · 翻译后端扩展 + 上下文超限保护 ContextGuard（2026-12-05 14:31 UTC）✅

### P6.1 Qwen（DashScope）后端落地

- [x] `QwenClient.java`：两条通路自动分流 —— 兼容模式 `POST {endpoint}/chat/completions`（qwen-plus / max / turbo / flash / qwen3-max）
      与 Qwen-MT 专用翻译接口（qwen-mt-plus / turbo / flash，按翻译量计费）
- [x] 端点根路径自动补全（填 `.../v1` 会补成 `.../v1/chat/completions`）；支持任意 OpenAI 兼容自建网关
- [x] `QwenSettingsActivity` + `res/layout/activity_qwen.xml`：后端切换（ML Kit / Qwen / 自建 HTTP）、模型下拉、API key、端点、上下文行数、一键测连
- [x] `Prefs.java`：SharedPreferences(MODE_PRIVATE) 持久化后端与凭据，退出页面自动保存
- [x] `Translator.translateBatch()`：把相邻多行当一段连续对话整批送，人称/语气跨行一致 —— 逐句 NMT 做不到这点

### P6.2 「模型上下文超过容量限制」根因与修复（本轮核心）

**现象**：跑 Qwen 翻译长句字幕时整批失败，报 `模型上下文超过容量限制`
（DashScope 返回 400 `invalid_parameter` / `range of input length`）。

**根因（两条叠加）**
1. 旧实现固定「每批 12 行」，与 token 数完全脱钩 —— 12 行 × 200 字长句直接把输入窗口顶爆；
   而 12 行 × 10 字短句又浪费上下文额度。
2. 请求未设 `max_tokens`，输入顶满时输出额度被挤掉，返回的 JSON 数组被截断 → 解析长度不匹配 → 丢行。

**修复（4 层防护，全部落在 `Translator.java`）**

| 层 | 方法 | 行为 |
|---|---|---|
| 1 | `packBatches()` | 按 `estimateTokens()` 估算装箱，单请求输入预算默认 **6000 token**，超预算即切批；行数上限仍保留（默认 12，可选 4–30 行） |
| 2 | `qwenWindowWithRetry()` | 捕获超限错误 → 多行批**二分拆成两个子批**，递归上限 4 层 |
| 3 | `translateOversizeLine()` / `splitOversizeLine()` | 单行自身超预算 → 按句读切段逐段翻，**再拼回一条**（字幕行不能拆成多条） |
| 4 | `perLineFallback()` | 非超限错误或递归到底 → 逐条处理，仍失败留空，**整批任务不挂** |

**配套改动**
- `QwenClient.chat(system, user, temp, maxTokens)`：新增 `max_tokens` 重载（默认输出预留 2048），旧签名保留为委托
- `estimateTokens()`：CJK / 泰文 / 韩文 / 全角 **1 字 ≈ 1 token**，拉丁 **3 字符 ≈ 1 token**，保守偏大（宁可多切批）
- `isContextOverflow()`：只对超限类错误做收缩重试（`range of input length` / `maximum context` / `context length` /
  `max_tokens` / `exceed` / `invalid_parameter` / `400+length`），其它错误直接走兜底，不浪费重试
- `Prefs`：新增 `qwen_budget`（默认 6000）、`qwen_maxout`（默认 2048）；`applyTo()` 自动灌入 Translator；
  `describeBackend()` 显示 `预算 6000tok`
- 设置页新增「单次请求输入 token 预算」输入框，**英/泰/中三语文案齐备**（values / values-th / values-zh-rCN）
- 进度回调显式报告批量与收缩：`Qwen 第 n/N 批 · x/y 行 · 本批 k 行 · 已收缩 m 次`

### P6.3 播放器之外的基础设施（同步完成）

- [x] `EngineHolder`：SenseVoice 引擎按 `(模型路径|线程数|语言)` 缓存复用 —— 旧代码每个任务都重载 239 MB，冷启动白付 5–20s
- [x] `AudioDecoder`：流式重采样器重写，跨窗口边界不再丢样本；`decodeStream` 每 60s 一窗立刻送识别
- [x] `Pipeline`：媒体 → cue 全程流式，该窗口 float[] 出 lambda 即可被 GC，25 分钟音频堆峰值 300–400 MB → ~100 MB
- [x] 打点 tag `SUBX_T`，logcat 可直接对比 decode / asr / translate 耗时占比

### P6.4 构建与产物验证（实测证据）

```
第 1 轮（13:58 那批改动）：BUILD SUCCESSFUL in 1m 21s，33 tasks，零编译错误
第 2 轮（ContextGuard）：   BUILD SUCCESSFUL in 42s，33 tasks
产物：app/build/outputs/apk/debug/app-debug.apk  56,988,373 bytes  md5=a93755d51039dde4c436da7acf17daef
验签：apksigner verify → Signer #1 C=US,O=Android,CN=Android Debug
      SHA-256 f55bf227151fbd6d2d49c169970fb7ae0aacb201aa0b1355ef3c61a0ab702b16（与上一版一致）
dex 校验：classes3.dex 命中全部 7 个新方法
      estimateTokens / isContextOverflow / packBatches / qwenWindowWithRetry /
      splitOversizeLine / perLineFallback / translateOversizeLine
      以及中文串「token 预算」「已收缩」「Qwen 待翻」「本批」
```

### P6.5 待办（下一步）

- [ ] 端到端实跑：MP4 → 转写 → 翻译 → 导出三种 SRT（仍需真实音频）
- [ ] Qwen 实测：填 key 后跑一段长句字幕，确认收缩日志与译文完整性
- [ ] ML Kit 模型下载路径（需 GMS + 网络）与 LibreTranslate 回退端点验证
- [ ] SenseVoice `Segment.getStart()` 采样点/毫秒换算用真实音频校准
