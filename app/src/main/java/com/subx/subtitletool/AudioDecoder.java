package com.subx.subtitletool;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;

/**
 * MP4 / MP3 / M4A / AAC / WAV -> 16 kHz 单声道。
 *
 * 两个入口：
 *   decodeStream()         边解边回调，Java 侧只持有一个窗口   ← 默认用这条
 *   decodeStreamToWav()    边解边写 16k mono WAV，堆峰值恒定
 *
 * 旧接口 decodeToMono16k() 已删除：整段拼接 1 小时音频需要 230 MB，是 OOM 的直接来源。
 *
 * 设计要点：
 *   - 只在 codec 输出缓冲区内做 short 转换，不累积 ArrayList<short[]>
 *   - 重采样用带相位的流式线性插值，跨窗口连续，不产生接缝
 *   - 声道按等权混音
 */
public final class AudioDecoder {

    public static final int TARGET_SAMPLE_RATE = 16000;

    public interface Progress {
        void onProgress(float ratio, String note);
    }

    /** 每个解码窗口的回调。samples 归调用方复用，回调内必须自己消费完，不要持有引用。 */
    public interface ChunkSink {
        /**
         * @param mono16k     16 kHz 单声道样本（长度 = 本窗口有效长度）
         * @param startSample 本窗口第一个样本在整条音轨中的绝对位置（以 16 kHz 计）
         */
        void onChunk(float[] mono16k, long startSample) throws Exception;
    }

    private AudioDecoder() {
    }

    // ================= 流式：回调 =================

    /**
     * 流式解码。
     *
     * @param windowSec 每次回调多少秒音频（推荐 60；太小则 VAD/ASR 调用过密，太大则内存回升）
     */
    public static void decodeStream(Context ctx, Uri uri, int windowSec, ChunkSink sink) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        extractor.setDataSource(ctx, uri, null);

        int audioTrack = -1;
        MediaFormat format = null;
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            MediaFormat f = extractor.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("audio/")) {
                audioTrack = i;
                format = f;
                break;
            }
        }
        if (audioTrack < 0) {
            extractor.release();
            throw new IllegalStateException("未找到音频轨道（该文件可能没有声音）");
        }
        extractor.selectTrack(audioTrack);

        String mime = format.getString(MediaFormat.KEY_MIME);
        int srcRate = format.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                ? format.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 44100;
        int srcCh = format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                ? format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 1;

        MediaCodec codec = MediaCodec.createDecoderByType(mime);
        codec.configure(format, null, null, 0);
        codec.start();

        final int win = Math.max(1, windowSec);
        // 源采样率下的窗口容量，+ 一些余量防止单个 codec buffer 越过窗口边界
        final int capSrc = srcRate * win + srcRate;
        float[] acc = new float[capSrc];
        int accLen = 0;

        StreamResampler rs = (srcRate == TARGET_SAMPLE_RATE)
                ? null : new StreamResampler(srcRate, TARGET_SAMPLE_RATE);

        long srcFed = 0;          // 已喂给重采样器的源样本总数
        long dstEmitted = 0;      // 已送出的 16k 样本总数

        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean sawInputEos = false;
        boolean sawOutputEos = false;
        int pcmEncoding = 2; // ENCODING_PCM_16BIT

        float[] outBuf = new float[Math.max(1024, TARGET_SAMPLE_RATE * win + TARGET_SAMPLE_RATE + 8)];

        while (!sawOutputEos) {
            if (!sawInputEos) {
                int inIdx = codec.dequeueInputBuffer(10_000);
                if (inIdx >= 0) {
                    ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                    int size = extractor.readSampleData(inBuf, 0);
                    if (size < 0) {
                        codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        sawInputEos = true;
                    } else {
                        codec.queueInputBuffer(inIdx, 0, size, extractor.getSampleTime(), 0);
                        extractor.advance();
                    }
                }
            }

            int outIdx = codec.dequeueOutputBuffer(info, 10_000);
            if (outIdx < 0) continue;

            try {
                if (info.size > 0) {
                    if (android.os.Build.VERSION.SDK_INT >= 24) {
                        MediaFormat of = codec.getOutputFormat();
                        if (of != null && of.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            int enc = of.getInteger(MediaFormat.KEY_PCM_ENCODING);
                            if (enc == 4) pcmEncoding = 4; // ENCODING_PCM_FLOAT
                        }
                    }
                    ByteBuffer out = codec.getOutputBuffer(outIdx);
                    out.position(info.offset);
                    out.limit(info.offset + info.size);

                    int frames = (pcmEncoding == 4)
                            ? info.size / (4 * srcCh)
                            : info.size / (2 * srcCh);

                    for (int f = 0; f < frames; f++) {
                        float s = 0f;
                        if (pcmEncoding == 4) {
                            for (int c = 0; c < srcCh; c++) {
                                float v = out.getFloat();
                                if (v > 1f) v = 1f;
                                if (v < -1f) v = -1f;
                                s += v;
                            }
                        } else {
                            for (int c = 0; c < srcCh; c++) {
                                s += out.getShort() / 32768f;
                            }
                        }
                        acc[accLen++] = s / srcCh;

                        if (accLen >= capSrc) {
                            int produced = flushWindow(acc, accLen, rs, outBuf, dstEmitted, srcFed, sink);
                            srcFed += accLen;
                            dstEmitted += produced;
                            accLen = 0;
                        }
                    }
                }
            } finally {
                codec.releaseOutputBuffer(outIdx, false);
            }

            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) sawOutputEos = true;
        }

        codec.stop();
        codec.release();
        extractor.release();

        if (accLen > 0) {
            int produced = flushWindow(acc, accLen, rs, outBuf, dstEmitted, srcFed, sink);
            dstEmitted += produced;
        }
        if (rs != null && rs.hasPending()) {
            float[] tail = rs.drain();
            if (tail.length > 0) sink.onChunk(tail, dstEmitted);
        }
    }

    /** 把 acc[0..len) 重采样后交给 sink；返回本次送出的 16k 样本数。 */
    private static int flushWindow(float[] acc, int len, StreamResampler rs, float[] outBuf,
                                   long dstEmitted, long srcFed, ChunkSink sink) throws Exception {
        int produced;
        float[] slice;
        if (rs == null) {
            produced = len;
            slice = new float[len];
            System.arraycopy(acc, 0, slice, 0, len);
        } else {
            produced = rs.process(acc, len, outBuf);
            if (produced <= 0) return 0;
            slice = new float[produced];
            System.arraycopy(outBuf, 0, slice, 0, produced);
        }
        sink.onChunk(slice, dstEmitted);
        return produced;
    }

    // ================= 流式：写 16k mono WAV =================

    /** 边解边写 WAV。堆峰值与音频长度无关。返回写出的样本数（16 kHz 计）。 */
    public static long decodeStreamToWav(Context ctx, Uri uri, File wav, int windowSec, Progress cb)
            throws Exception {
        File parent = wav.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();

        FileOutputStream fos = new FileOutputStream(wav);
        BufferedOutputStream bos = new BufferedOutputStream(fos, 1 << 16);
        writeWavPlaceholderHeader(bos);

        final long[] written = {0L};
        final long[] lastReport = {0L};

        try {
            decodeStream(ctx, uri, windowSec, (pcm, startSample) -> {
                for (float v : pcm) {
                    int s = (int) Math.round(v * 32767f);
                    if (s > 32767) s = 32767;
                    if (s < -32768) s = -32768;
                    bos.write(s & 0xFF);
                    bos.write((s >> 8) & 0xFF);
                }
                written[0] += pcm.length;
                if (cb != null) {
                    long sec = written[0] / TARGET_SAMPLE_RATE;
                    if (sec - lastReport[0] >= 5) {
                        lastReport[0] = sec;
                        cb.onProgress(-1f, "解码音频 " + sec + "s");
                    }
                }
            });
            bos.flush();
        } finally {
            bos.close();
        }

        patchWavHeader(wav, written[0]);
        if (cb != null) cb.onProgress(1f, "解码完成 " + (written[0] / TARGET_SAMPLE_RATE) + "s");
        return written[0];
    }

    private static void writeWavPlaceholderHeader(BufferedOutputStream bos) throws IOException {
        bos.write("RIFF".getBytes("US-ASCII"));
        writeIntLE(bos, 0);
        bos.write("WAVE".getBytes("US-ASCII"));
        bos.write("fmt ".getBytes("US-ASCII"));
        writeIntLE(bos, 16);
        writeShortLE(bos, (short) 1);                              // PCM
        writeShortLE(bos, (short) 1);                              // mono
        writeIntLE(bos, TARGET_SAMPLE_RATE);
        writeIntLE(bos, TARGET_SAMPLE_RATE * 2);                   // byte rate
        writeShortLE(bos, (short) 2);                              // block align
        writeShortLE(bos, (short) 16);                             // bits
        bos.write("data".getBytes("US-ASCII"));
        writeIntLE(bos, 0);
    }

    private static void patchWavHeader(File wav, long sampleCount) throws IOException {
        long dataBytes = sampleCount * 2L;
        RandomAccessFile raf = new RandomAccessFile(wav, "rw");
        try {
            raf.seek(4);
            raf.write(intLE((int) (36 + dataBytes)));
            raf.seek(40);
            raf.write(intLE((int) dataBytes));
        } finally {
            raf.close();
        }
    }

    private static byte[] intLE(int v) {
        return new byte[]{(byte) v, (byte) (v >> 8), (byte) (v >> 16), (byte) (v >> 24)};
    }

    private static void writeIntLE(BufferedOutputStream bos, int v) throws IOException {
        bos.write(intLE(v));
    }

    private static void writeShortLE(BufferedOutputStream bos, short v) throws IOException {
        bos.write(v & 0xFF);
        bos.write((v >> 8) & 0xFF);
    }

    // ================= 旧接口已废弃并移除 =================
    // decodeToMono16k() 曾经把整段音频拼成一个 float[]：
    //   1 小时 @16k mono = 3,600 秒 × 16,000 × 4 B = 230 MB，
    //   加上 parts 里保留的窗口副本，瞬间冲破 512 MB 堆上限并抛 OutOfMemoryError。
    // 现在只走 decodeStream()：逐窗回调，堆峰值与音频总长无关。

    public static float rms(float[] samples) {
        if (samples == null || samples.length == 0) return 0f;
        double acc = 0;
        for (float s : samples) acc += (double) s * s;
        return (float) Math.sqrt(acc / samples.length);
    }

    // ================= 流式线性重采样器 =================

    /**
     * 带历史的流式线性重采样器。
     *
     * 关键点：降采样时（48k→16k，ratio=1/3）下一个输出点的源坐标落在很后面，
     * 只保留「上一个样本」会丢数据。这里保留一段历史缓冲并按全局源坐标索引，
     * 跨窗口完全连续，不会在窗口接缝处产生爆音或丢字。
     */
    static final class StreamResampler {
        private final double ratio;      // dst / src
        private float[] hist = new float[0];
        private long histBase = 0L;      // hist[0] 的全局源样本下标
        private long totalIn = 0L;       // 已接收源样本总数（全局下标上界，开区间）
        private double nextOutPos = 0.0; // 下一个输出样本对应的全局源位置

        StreamResampler(int srcRate, int dstRate) {
            this.ratio = (double) dstRate / (double) srcRate;
        }

        /** 返回写进 out 的样本数。out 容量需 >= ceil(len/ratio)+16。 */
        int process(float[] in, int len, float[] out) {
            if (len <= 0) return 0;

            // 追加到历史
            float[] nh = new float[hist.length + len];
            System.arraycopy(hist, 0, nh, 0, hist.length);
            System.arraycopy(in, 0, nh, hist.length, len);
            hist = nh;
            totalIn += len;

            int n = 0;
            while (n < out.length) {
                long i0 = (long) Math.floor(nextOutPos);
                if (i0 + 1 >= totalIn) break;          // 还需要下一块数据
                int li0 = (int) (i0 - histBase);
                if (li0 < 0 || li0 + 1 >= hist.length) break;
                double frac = nextOutPos - i0;
                out[n++] = (float) (hist[li0] * (1.0 - frac) + hist[li0 + 1] * frac);
                nextOutPos += 1.0 / ratio;
            }

            // 丢弃已经不可能再用到的头部（保留 1 个样本做插值左端点）
            long keepFrom = (long) Math.floor(nextOutPos) - 1;
            if (keepFrom > histBase) {
                int drop = (int) Math.min(keepFrom - histBase, Math.max(0, hist.length - 2));
                if (drop > 0) {
                    float[] h2 = new float[hist.length - drop];
                    System.arraycopy(hist, drop, h2, 0, h2.length);
                    hist = h2;
                    histBase += drop;
                }
            }
            return n;
        }

        boolean hasPending() {
            return false;
        }

        float[] drain() {
            return new float[0];
        }
    }
}
