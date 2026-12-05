package com.subx.subtitletool;

import android.content.Context;

import java.io.File;

/**
 * 进程内单例持有器。
 *
 * 为什么需要：SenseVoice 的 model.int8.onnx 是 239 MB。
 * 旧代码每次任务都 new 一个 SenseVoiceEngine，等于每次都重新 mmap + 初始化 ONNX Runtime，
 * 冷启动 5–20 秒白付。这里按 (模型路径 + 线程数 + 语言) 做键缓存，参数不变就复用。
 */
public final class EngineHolder {

    private static volatile SenseVoiceEngine asr;
    private static volatile String asrKey = "";

    private EngineHolder() {
    }

    /**
     * 取得一个已初始化的引擎。参数与上次一致时直接复用，不重新加载模型。
     */
    public static SenseVoiceEngine asr(Context ctx, ModelManager mm, int threads, String language) {
        String key = mm.modelFile().getAbsolutePath() + "|" + threads + "|" + language;
        SenseVoiceEngine cur = asr;
        if (cur != null && cur.isReady() && key.equals(asrKey)) {
            return cur;
        }
        synchronized (EngineHolder.class) {
            cur = asr;
            if (cur != null && cur.isReady() && key.equals(asrKey)) {
                return cur;
            }
            // 参数变了：旧引擎必须释放，否则两份 239 MB 同时驻留
            if (cur != null) {
                try {
                    cur.close();
                } catch (Throwable ignored) {
                }
                asr = null;
            }
            mm.extractVadFromAssets();
            SenseVoiceEngine fresh = new SenseVoiceEngine();
            fresh.init(ctx, mm.modelFile(), mm.tokensFile(), mm.vadFile(), threads, language);
            asr = fresh;
            asrKey = key;
            return fresh;
        }
    }

    public static boolean hasAsr() {
        SenseVoiceEngine cur = asr;
        return cur != null && cur.isReady();
    }

    /** 内存告急时主动放掉模型。 */
    public static void release() {
        synchronized (EngineHolder.class) {
            SenseVoiceEngine cur = asr;
            asr = null;
            asrKey = "";
            if (cur != null) {
                try {
                    cur.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 每次任务结束后清掉 VAD 的 carry/计数，让下一次从零开始。 */
    public static void resetState() {
        SenseVoiceEngine cur = asr;
        if (cur != null) cur.finish();
    }

    /** 建议线程数：满物理核留 1 个给解码与 UI。 */
    public static int suggestThreads() {
        int cores = Runtime.getRuntime().availableProcessors();
        return Math.max(2, cores - 1);
    }

    /** 让 GC 有机会回收；在长任务的关键节点调用。 */
    public static void hintGc() {
        System.gc();
        System.runFinalization();
    }

    static String describe() {
        SenseVoiceEngine cur = asr;
        if (cur == null) return "未加载";
        return "已加载 threads=" + cur.threads() + " lang=" + cur.language()
                + " 已喂=" + cur.fedSeconds() + "s";
    }
}
