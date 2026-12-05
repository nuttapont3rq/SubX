package com.subx.subtitletool;

import android.content.Context;
import android.content.res.AssetManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 模型仓库管理 —— APK 不内置 239MB 的 SenseVoice 权重，改为首次运行时拉取 / 本地导入。
 *
 * 目录：/storage/emulated/0/Android/data/com.subx.subtitletool/files/models/
 *   model.int8.onnx   (239 MB)
 *   tokens.txt        (309 KB)
 *   silero_vad.onnx   (636 KB, 来自 assets)
 */
public final class ModelManager {

    public static final String MIRROR_HF =
            "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/";
    public static final String MIRROR_HF_ID =
            "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/";

    public static final String FILE_MODEL = "model.int8.onnx";
    public static final String FILE_TOKENS = "tokens.txt";
    public static final String FILE_VAD = "silero_vad.onnx";

    public interface Cb {
        void onProgress(float ratio, String note);
        boolean isCancelled();
    }

    private final Context ctx;
    private final File dir;

    public ModelManager(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        File ext = this.ctx.getExternalFilesDir(null);
        this.dir = new File(ext != null ? ext : this.ctx.getFilesDir(), "models");
        if (!dir.exists()) dir.mkdirs();
    }

    public File dir() {
        return dir;
    }

    public File modelFile() {
        return new File(dir, FILE_MODEL);
    }

    public File tokensFile() {
        return new File(dir, FILE_TOKENS);
    }

    public File vadFile() {
        return new File(dir, FILE_VAD);
    }

    public boolean isReady() {
        return modelFile().exists() && modelFile().length() > 100L * 1024 * 1024
                && tokensFile().exists() && tokensFile().length() > 1000;
    }

    public String describe() {
        StringBuilder sb = new StringBuilder();
        sb.append("model=").append(modelFile().exists() ? (modelFile().length() / 1024 / 1024) + "MB" : "缺失");
        sb.append(" tokens=").append(tokensFile().exists() ? (tokensFile().length() / 1024) + "KB" : "缺失");
        sb.append(" vad=").append(vadFile().exists() ? (vadFile().length() / 1024) + "KB" : "缺失");
        return sb.toString();
    }

    /** 从 assets/models 解出 silero_vad.onnx（APK 内置，636KB） */
    public boolean extractVadFromAssets() {
        File out = vadFile();
        if (out.exists() && out.length() > 100 * 1024) return true;
        try {
            AssetManager am = ctx.getAssets();
            InputStream in = am.open("models/" + FILE_VAD);
            FileOutputStream fos = new FileOutputStream(out);
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
            fos.flush();
            fos.close();
            in.close();
            return out.length() > 100 * 1024;
        } catch (Throwable e) {
            return false;
        }
    }

    /** 下载全部模型（断点续传 + 镜像切换）。 */
    public void downloadAll(boolean useMirror, Cb cb) throws Exception {
        String base = useMirror ? MIRROR_HF_ID : MIRROR_HF;
        long totalGuess = 239_233_841L + 315_894L;
        long doneBase = 0;

        downloadOne(base + FILE_TOKENS, tokensFile(), 315_894L, doneBase, totalGuess, cb);
        doneBase += tokensFile().length();
        downloadOne(base + FILE_MODEL + "?download=true", modelFile(), 239_233_841L, doneBase, totalGuess, cb);
        extractVadFromAssets();
        if (cb != null) cb.onProgress(1f, "全部就绪：" + describe());
    }

    /** 复制用户从「文件」里挑好的模型到模型目录（支持 picker 给的 content:// 流） */
    public boolean importModel(InputStream in, String targetName, Cb cb) throws Exception {
        File out = new File(dir, targetName);
        FileOutputStream fos = new FileOutputStream(out);
        byte[] buf = new byte[256 * 1024];
        int n;
        long written = 0;
        while ((n = in.read(buf)) > 0) {
            if (cb != null && cb.isCancelled()) break;
            fos.write(buf, 0, n);
            written += n;
            if (cb != null && written % (8 * 1024 * 1024) < n) {
                cb.onProgress(-1f, "导入 " + targetName + " " + (written / 1024 / 1024) + "MB");
            }
        }
        fos.flush();
        fos.close();
        in.close();
        if (cb != null) cb.onProgress(-1f, "已导入 " + targetName + " (" + (written / 1024 / 1024) + "MB)");
        return out.length() > 0;
    }

    private void downloadOne(String url, File outFile, long expectLen, long doneBase, long totalGuess, Cb cb)
            throws Exception {
        long existing = outFile.exists() ? outFile.length() : 0;
        if (existing >= expectLen) {
            if (cb != null) cb.onProgress(doneBase + existing, "已存在 " + outFile.getName());
            return;
        }

        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(60000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "SubX-SubTool/1.0");
        if (existing > 0) c.setRequestProperty("Range", "bytes=" + existing + "-");

        int code = c.getResponseCode();
        if (code >= 400) throw new IllegalStateException("HTTP " + code + " for " + url);
        boolean append = code == 206 && existing > 0;

        InputStream in = c.getInputStream();
        RandomAccessFile raf = new RandomAccessFile(outFile, "rw");
        if (append) raf.seek(existing); else raf.setLength(0);
        long written = append ? existing : 0;

        byte[] buf = new byte[256 * 1024];
        int n;
        long lastTick = 0;
        while ((n = in.read(buf)) > 0) {
            if (cb != null && cb.isCancelled()) throw new InterruptedException("已取消");
            raf.write(buf, 0, n);
            written += n;
            long now = System.currentTimeMillis();
            if (cb != null && now - lastTick > 400) {
                lastTick = now;
                cb.onProgress((doneBase + written) / (float) totalGuess,
                        outFile.getName() + " " + (written / 1024 / 1024) + "MB / "
                                + (expectLen / 1024 / 1024) + "MB");
            }
        }
        raf.close();
        in.close();
        c.disconnect();
        if (cb != null) cb.onProgress(doneBase + written, "完成 " + outFile.getName());
    }
}
