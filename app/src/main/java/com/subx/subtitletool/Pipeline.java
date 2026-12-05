package com.subx.subtitletool;

import android.content.Context;
import android.net.Uri;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

/**
 * 音频 -> 识别 -> cue 列表 -> 翻译。
 *
 * 与旧版最大的不同：不再「整段解码完再识别」。
 * 现在是一条流：decodeStream 每出一窗（默认 60s）就立刻送进 VAD+ASR，
 * 该窗口的 float[] 出了 lambda 就可以被 GC 回收。
 * 25 分钟音频的堆峰值从 300–400 MB 降到 ~100 MB，OOM 消失。
 *
 * 计时打点用 tag SUBX_T，方便 logcat 直观对比与原版的差距。
 */
public final class Pipeline {

    public static final String TIMING_TAG = "SUBX_T";

    public interface Cb extends Translator.Cb {
        void stage(String stage);

        void progress(float ratio, String note);

        void log(String line);

        boolean cancelled();

        @Override
        default void onProgress(float ratio, String note) {
            progress(ratio, note);
        }
    }

    /** 分阶段耗时，供 UI 显示与问题定位。 */
    public static final class Timing {
        public long decodeMs;
        public long asrMs;
        public long translateMs;
        public long totalMs;
        public int segments;
        public int chars;

        @Override
        public String toString() {
            return "decode=" + decodeMs + "ms asr=" + asrMs + "ms translate=" + translateMs
                    + "ms total=" + totalMs + "ms segs=" + segments + " chars=" + chars;
        }

        public String ratioString() {
            long sum = Math.max(1, decodeMs + asrMs + translateMs);
            return String.format(java.util.Locale.US,
                    "decode %d%% · asr %d%% · translate %d%%",
                    decodeMs * 100 / sum, asrMs * 100 / sum, translateMs * 100 / sum);
        }
    }

    private Pipeline() {
    }

    /**
     * 流式：MP4 / MP3 -> 16k mono -> VAD+ASR -> cue 列表。
     *
     * @param windowSec 解码窗口秒数，建议 60
     */
    public static List<SrtFile.Cue> mediaToCues(Context ctx, Uri media, ModelManager mm,
                                                String senseVoiceLang, int threads,
                                                int windowSec, Cb cb, Timing timing) throws Exception {
        if (!mm.isReady()) throw new IllegalStateException("模型未就绪：" + mm.describe());
        mm.extractVadFromAssets();

        cb.stage("初始化识别引擎");
        long tInit = SystemClock.uptimeMillis();
        SenseVoiceEngine engine = EngineHolder.asr(ctx, mm, threads, senseVoiceLang);
        cb.log("引擎就绪（" + (EngineHolder.hasAsr() ? "复用" : "新建") + "）threads="
                + threads + " language=" + senseVoiceLang
                + " 耗时 " + (SystemClock.uptimeMillis() - tInit) + "ms");

        final List<SrtFile.Cue> cues = new ArrayList<>();
        final int[] seq = {0};
        final long[] asrMs = {0L};
        final long[] decodeMs = {0L};
        final long[] cuesBytes = {0L};
        final List<SenseVoiceEngine.Segment> allSegs = new ArrayList<>();

        long t0 = SystemClock.uptimeMillis();
        cb.stage("解码 + 识别（流式）");

        AudioDecoder.decodeStream(ctx, media, windowSec, (pcm, startSample) -> {
            if (cb.cancelled()) throw new InterruptedException("已取消");
            long ta = SystemClock.uptimeMillis();
            List<SenseVoiceEngine.Segment> segs = engine.feed(pcm);
            for (SenseVoiceEngine.Segment s : segs) {
                cues.add(new SrtFile.Cue(++seq[0], s.startMs, s.endMs, s.text));
                cuesBytes[0] += s.text == null ? 0 : s.text.length();
                allSegs.add(s);
            }
            asrMs[0] += SystemClock.uptimeMillis() - ta;

            long fedSec = engine.fedSeconds();
            long now = SystemClock.uptimeMillis();
            decodeMs[0] = now - t0 - asrMs[0];
            cb.progress(0.05f + 0.65f * progressOf(startSample, fedSec),
                    "已处理 " + fedSec + "s · 已出 " + cues.size() + " 句 · 堆 "
                            + heapMb() + " MB");
        });

        long t1 = SystemClock.uptimeMillis();
        List<SenseVoiceEngine.Segment> tail = engine.finish();
        for (SenseVoiceEngine.Segment s : tail) {
            cues.add(new SrtFile.Cue(++seq[0], s.startMs, s.endMs, s.text));
            cuesBytes[0] += s.text == null ? 0 : s.text.length();
            allSegs.add(s);
        }
        long t2 = SystemClock.uptimeMillis();

        timing.decodeMs = Math.max(0, decodeMs[0]);
        timing.asrMs = asrMs[0] + (t2 - t1);
        timing.segments = cues.size();
        timing.chars = (int) cuesBytes[0];

        cb.log("语种分布：" + SenseVoiceEngine.langHistogram(allSegs));
        cb.log("识别阶段完成：" + cues.size() + " 句 / " + cuesBytes[0] + " 字 · "
                + timing.asrMs + "ms（含尾段）");
        Log.i(TIMING_TAG, "decode+asr done: " + cues.size() + " cues, asr="
                + timing.asrMs + "ms, decode=" + timing.decodeMs + "ms, heap=" + heapMb() + "MB");

        EngineHolder.hintGc();
        return cues;
    }

    /** 进度估算：拿到 startSample（16k 绝对样本）与已喂秒数，用较小的那个。 */
    private static float progressOf(long startSample, long fedSec) {
        long bySample = startSample / 16000L;
        long s = Math.max(bySample, fedSec);
        // 没有总时长时给一个渐近曲线，避免进度条卡在 0
        if (s <= 0) return 0f;
        return Math.min(0.98f, 1f - (float) Math.exp(-s / 240.0));
    }

    /** 直接由 SRT 得到 cue 列表。 */
    public static List<SrtFile.Cue> srtToCues(Context ctx, Uri srt, Cb cb) throws Exception {
        cb.stage("解析 SRT");
        java.io.InputStream in = ctx.getContentResolver().openInputStream(srt);
        List<SrtFile.Cue> cues = SrtFile.parse(in);
        cb.log("读入 " + cues.size() + " 条字幕");
        return cues;
    }

    /**
     * cue 列表 -> 翻译。走 Translator.translateBatch：
     * 相同原文只翻一次，Qwen 模式下每批带上下文，泰语人称与语气更连贯。
     */
    public static void translateCues(List<SrtFile.Cue> cues, Translator tr, int style,
                                     Cb cb, Timing timing) throws Exception {
        cb.stage("翻译");
        int n = cues.size();
        if (n == 0) return;

        List<String> src = new ArrayList<>(n);
        for (SrtFile.Cue c : cues) src.add(c.text == null ? "" : c.text);

        long t0 = SystemClock.uptimeMillis();
        List<String> dst;
        try {
            dst = tr.translateBatch(src, style, (ratio, note) -> cb.progress(0.7f + 0.28f * ratio, note));
        } catch (InterruptedException e) {
            throw e;
        } catch (Throwable e) {
            cb.log("批量翻译失败，退回逐句：" + e.getMessage());
            dst = new ArrayList<>(n);
            int done = 0;
            for (String s : src) {
                if (cb.cancelled()) throw new InterruptedException("已取消");
                String v;
                try {
                    v = tr.translate(s, style);
                } catch (Exception ex) {
                    v = "";
                    cb.log("第 " + (done + 1) + " 句失败：" + ex.getMessage());
                }
                dst.add(v);
                done++;
                cb.progress(0.7f + 0.28f * (done / (float) Math.max(1, n)),
                        "翻译 " + done + "/" + n);
            }
        }
        long t1 = SystemClock.uptimeMillis();
        timing.translateMs = t1 - t0;

        int empty = 0;
        for (int i = 0; i < n; i++) {
            String v = i < dst.size() ? dst.get(i) : "";
            cues.get(i).translation = v;
            if (v == null || v.trim().isEmpty()) empty++;
        }
        cb.log("翻译完成 " + n + " 句（空译 " + empty + "）· " + timing.translateMs
                + "ms · 后端=" + backendName(tr) + " · 风格=" + styleName(style));
        Log.i(TIMING_TAG, "translate done: " + n + " cues, " + timing.translateMs + "ms");
    }

    public static String backendName(Translator tr) {
        switch (tr.backend()) {
            case Translator.BACKEND_QWEN:
                return "Qwen(" + tr.qwen().model() + ")";
            case Translator.BACKEND_HTTP:
                return "HTTP";
            default:
                return "ML Kit";
        }
    }

    public static String styleName(int style) {
        switch (style) {
            case ThaiNaturalizer.STYLE_FORMAL: return "正式书面";
            case ThaiNaturalizer.STYLE_SPOKEN_18: return "口语/成人向(18+)";
            default: return "自然口语";
        }
    }

    public static long heapMb() {
        Runtime r = Runtime.getRuntime();
        return (r.totalMemory() - r.freeMemory()) / (1024L * 1024L);
    }
}
