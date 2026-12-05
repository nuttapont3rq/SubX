package com.subx.subtitletool;

import android.content.Context;
import android.content.res.AssetManager;

import com.k2fsa.sherpa.onnx.FeatureConfig;
import com.k2fsa.sherpa.onnx.HomophoneReplacerConfig;
import com.k2fsa.sherpa.onnx.OfflineCtcFstDecoderConfig;
import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult;
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig;
import com.k2fsa.sherpa.onnx.OfflineStream;
import com.k2fsa.sherpa.onnx.SileroVadModelConfig;
import com.k2fsa.sherpa.onnx.SpeechSegment;
import com.k2fsa.sherpa.onnx.Vad;
import com.k2fsa.sherpa.onnx.VadModelConfig;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SenseVoice-CJK（zh/en/ja/ko/yue）离线识别引擎，基于 sherpa-onnx 2.0.3。
 *
 * 两种用法：
 *
 *   1) 整段：transcribe(float[] samples, cb)
 *      旧接口，需要你已经把全部 PCM 拿在内存里。
 *
 *   2) 流式（推荐）：feed(pcm) / drain(cb) / finish(cb)
 *      边解码边喂，堆里只有当前窗口。VAD 是有状态的，跨窗口连续，
 *      所以时间戳不需要手工偏移，seg.getStart() 天然是绝对采样点。
 *
 * 速度要点（相比旧版）：
 *   - VAD 按 BATCH×512 一次喂入，不再每 512 点跨一次 JNI
 *   - ASR 侧 numThreads 由调用方给满物理核，不再自废一半
 *   - 引擎可复用（见 EngineHolder），模型 239 MB 只冷启动一次
 */
public final class SenseVoiceEngine implements AutoCloseable {

    /** Silero VAD 固定窗口 512 @16 kHz。 */
    public static final int VAD_WINDOW = 512;
    /** 一次喂给 VAD 的窗口数量。10 → 5120 样本 = 320 ms，JNI 次数降到 1/10。 */
    public static final int VAD_BATCH = 10;

    public static final class Segment {
        public final long startMs;
        public final long endMs;
        public final String text;
        public final String lang;
        public final String emotion;
        public final String event;

        Segment(long s, long e, String t, String l, String em, String ev) {
            this.startMs = s;
            this.endMs = e;
            this.text = t;
            this.lang = l;
            this.emotion = em;
            this.event = ev;
        }

        @Override
        public String toString() {
            return "[" + startMs + "-" + endMs + "] " + text;
        }
    }

    public interface Cb {
        void onProgress(float ratio, String note);
    }

    private OfflineRecognizer recognizer;
    private Vad vad;
    private boolean closed;

    /** 已在 VAD 里累积、但还不够一个 VAD_WINDOW 的尾巴。 */
    private float[] carry = new float[0];
    /** 已喂入 VAD 的样本总数（16 kHz），用于自己算进度与兜底时间戳。 */
    private long fedSamples = 0L;

    private String language = "auto";
    private int threads = 4;

    public boolean isReady() {
        return recognizer != null && vad != null && !closed;
    }

    public String language() {
        return language;
    }

    public int threads() {
        return threads;
    }

    /**
     * @param modelPath  model.int8.onnx 绝对路径
     * @param tokensPath tokens.txt 绝对路径
     * @param sileroVad  silero_vad.onnx 绝对路径
     */
    public synchronized void init(Context ctx, File modelPath, File tokensPath, File sileroVad,
                                  int numThreads, String lang) {
        // sherpa-onnx 要求：从 SD 卡 / 应用外部目录加载模型时必须把 assetManager 传 null。
        // 传非 null 会让 C++ 侧的 ReadFile() 走 AAssetManager 分支，读绝对路径必定失败，
        // 然后 SHERPA_ONNX_EXIT(-1) 直接 exit(255) —— 表现为「点 START 秒闪退、无堆栈、无 tombstone」。
        AssetManager am = null;
        if (!sileroVad.exists()) throw new IllegalStateException("缺少 silero_vad.onnx: " + sileroVad);
        this.language = (lang == null || lang.isEmpty()) ? "auto" : lang;
        this.threads = numThreads;

        OfflineModelConfig mc = new OfflineModelConfig();
        OfflineSenseVoiceModelConfig sv = new OfflineSenseVoiceModelConfig();
        sv.setModel(modelPath.getAbsolutePath());
        sv.setLanguage(this.language);
        sv.setUseInverseTextNormalization(true);
        mc.setSenseVoice(sv);
        mc.setTokens(tokensPath.getAbsolutePath());
        mc.setNumThreads(numThreads);
        mc.setDebug(false);
        mc.setProvider("cpu");

        OfflineRecognizerConfig rc = new OfflineRecognizerConfig();
        FeatureConfig fc = new FeatureConfig();
        fc.setSampleRate(16000);
        fc.setFeatureDim(80);
        fc.setDither(0f);
        rc.setFeatConfig(fc);
        rc.setModelConfig(mc);
        rc.setHr(new HomophoneReplacerConfig());
        rc.setDecodingMethod("greedy_search");
        rc.setMaxActivePaths(4);
        rc.setCtcFstDecoderConfig(new OfflineCtcFstDecoderConfig());

        recognizer = new OfflineRecognizer(am, rc);
        SileroVadModelConfig s = new SileroVadModelConfig();
        s.setModel(sileroVad.getAbsolutePath());
        s.setThreshold(0.5f);
        s.setMinSilenceDuration(0.25f);
        s.setMinSpeechDuration(0.25f);
        s.setWindowSize(VAD_WINDOW);
        s.setMaxSpeechDuration(15.0f);

        VadModelConfig vc = new VadModelConfig();
        vc.setSileroVadModelConfig(s);
        vc.setSampleRate(16000);
        vc.setNumThreads(1);
        vc.setProvider("cpu");
        vc.setDebug(false);
        vad = new Vad(am, vc);

        carry = new float[0];
        fedSamples = 0L;
        closed = false;
    }

    // ================= 流式 =================

    /**
     * 喂入一段 16 kHz 单声道。内部会缓存不足一个 VAD 窗口的尾巴。
     * 返回本次新完成的 Segment（可能为空）。
     */
    public synchronized List<Segment> feed(float[] pcm) {
        if (!isReady()) throw new IllegalStateException("引擎未初始化");
        List<Segment> out = new ArrayList<>();
        if (pcm == null || pcm.length == 0) return out;

        // 拼上上次的尾巴
        float[] buf;
        if (carry.length == 0) {
            buf = pcm;
        } else {
            buf = new float[carry.length + pcm.length];
            System.arraycopy(carry, 0, buf, 0, carry.length);
            System.arraycopy(pcm, 0, buf, carry.length, pcm.length);
            carry = new float[0];
        }

        int batch = VAD_WINDOW * VAD_BATCH;
        int pos = 0;
        while (pos + batch <= buf.length) {
            float[] win = new float[batch];
            System.arraycopy(buf, pos, win, 0, batch);
            vad.acceptWaveform(win);
            fedSamples += batch;
            pos += batch;
            drainInto(out);
        }

        // 剩余不足一批：按单个 512 窗口继续喂，减少延迟
        while (pos + VAD_WINDOW <= buf.length) {
            float[] win = new float[VAD_WINDOW];
            System.arraycopy(buf, pos, win, 0, VAD_WINDOW);
            vad.acceptWaveform(win);
            fedSamples += VAD_WINDOW;
            pos += VAD_WINDOW;
            drainInto(out);
        }

        if (pos < buf.length) {
            carry = new float[buf.length - pos];
            System.arraycopy(buf, pos, carry, 0, carry.length);
        }
        return out;
    }

    /** 音频喂完后调用，吐出 VAD 里最后一段。 */
    public synchronized List<Segment> finish() {
        List<Segment> out = new ArrayList<>();
        if (!isReady()) return out;
        if (carry.length > 0) {
            // 补零到整窗口，别丢尾巴
            int need = VAD_WINDOW - (carry.length % VAD_WINDOW);
            if (need == VAD_WINDOW) need = 0;
            float[] padded = new float[carry.length + need];
            System.arraycopy(carry, 0, padded, 0, carry.length);
            vad.acceptWaveform(padded);
            fedSamples += padded.length;
            carry = new float[0];
        }
        vad.flush();
        fedSamples += 0;
        drainInto(out);
        return out;
    }

    /** 已喂入的秒数。 */
    public long fedSeconds() {
        return fedSamples / 16000L;
    }

    private void drainInto(List<Segment> out) {
        while (!vad.empty()) {
            SpeechSegment seg = vad.front();
            if (seg != null) {
                float[] samples = seg.getSamples();
                if (samples != null && samples.length > 1600) {
                    long startMs = Math.round(seg.getStart() / 16.0);
                    long endMs = startMs + Math.round(samples.length / 16.0);
                    String[] tl = decodeOne(samples);
                    if (tl[0] != null && !tl[0].trim().isEmpty()) {
                        out.add(new Segment(startMs, endMs, tl[0].trim(), tl[1],
                                tl[2] == null ? "" : tl[2], tl[3] == null ? "" : tl[3]));
                    }
                }
            }
            vad.pop();
        }
    }

    // ================= 整段（兼容旧调用） =================

    public List<Segment> transcribe(float[] samples, Cb cb) {
        if (!isReady()) throw new IllegalStateException("引擎未初始化");
        List<Segment> out = new ArrayList<>();
        int total = samples.length;
        int chunk = 16000 * 30;   // 30 秒一批，避免一次性把整段交给 VAD 造成抖动
        int pos = 0;
        while (pos < total) {
            int n = Math.min(chunk, total - pos);
            float[] part = new float[n];
            System.arraycopy(samples, pos, part, 0, n);
            out.addAll(feed(part));
            pos += n;
            if (cb != null) {
                cb.onProgress(Math.min(0.99f, pos / (float) Math.max(1, total)),
                        "识别中 " + (pos * 100 / Math.max(1, total)) + "%（已出 " + out.size() + " 句）");
            }
        }
        out.addAll(finish());
        if (cb != null) cb.onProgress(1f, "识别完成，共 " + out.size() + " 句");
        return out;
    }

    /** 直接转写一段（不做 VAD）。返回 {text, lang, emotion, event} */
    public String[] decodeOne(float[] samples) {
        OfflineStream stream = recognizer.createStream();
        try {
            stream.acceptWaveform(samples, 16000);
            recognizer.decode(stream);
            OfflineRecognizerResult r = recognizer.getResult(stream);
            String text = r.getText() == null ? "" : r.getText();
            String lang = r.getLang() == null ? "" : r.getLang();
            return new String[]{text, lang, r.getEmotion(), r.getEvent()};
        } finally {
            stream.release();
        }
    }

    public static Map<String, Integer> langHistogram(List<Segment> segs) {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (Segment s : segs) {
            String k = (s.lang == null || s.lang.isEmpty()) ? "auto" : s.lang;
            Integer v = m.get(k);
            m.put(k, v == null ? 1 : v + 1);
        }
        return m;
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            if (recognizer != null) recognizer.release();
        } catch (Throwable ignored) {
        }
        try {
            if (vad != null) vad.release();
        } catch (Throwable ignored) {
        }
        recognizer = null;
        vad = null;
        carry = new float[0];
        fedSamples = 0L;
    }
}
