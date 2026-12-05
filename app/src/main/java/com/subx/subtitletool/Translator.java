package com.subx.subtitletool;

import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.nl.translate.TranslateLanguage;
import com.google.mlkit.nl.translate.Translation;
import com.google.mlkit.nl.translate.TranslatorOptions;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 翻译后端。三条路，UI 可切：
 *
 *   0) ML Kit on-device NMT —— 默认，离线，逐句，无语境
 *   1) Qwen（通义千问 / qwen-mt）—— 在线，**带上下文批量翻译**，泰语语境明显更好
 *   2) LibreTranslate 兼容 HTTP —— 自建回退
 *
 * Qwen 之所以泰语更好，是因为它把相邻若干行当成一段对话一起看，
 * 能正确分配「ผม/ฉัน/กู」「คุณ/เธอ」这类泰语人称，而逐句 NMT 做不到。
 *
 * 输出统一交给 {@link ThaiNaturalizer} 做风格化。
 */
public final class Translator implements AutoCloseable {

    public static final int BACKEND_MLKIT = 0;
    public static final int BACKEND_QWEN = 1;
    public static final int BACKEND_HTTP = 2;

    public interface Cb {
        void onProgress(float ratio, String note);
    }

    private com.google.mlkit.nl.translate.Translator client;
    private String srcLang = "en";
    private String tgtLang = "th";
    private String httpEndpoint = "";
    private String httpApiKey = "";
    private boolean useHttpFallback = false;
    private boolean mlkitReady = false;

    private int backend = BACKEND_MLKIT;
    private final QwenClient qwen = new QwenClient();
    /** Qwen 每次请求带多少行做上下文窗口。8–20 比较合适；太大反而延迟高。 */
    private int qwenContextLines = 12;
    /**
     * 单次请求的输入 token 预算（含系统提示与 JSON 骨架开销）。
     *
     * 实测（Groq 免费档 on_demand）：ITPM ≈ 7000~8000 输入 token / 分钟。
     * 所以预算不能贴着天花板：2400 一批，一分钟内能连发 2~3 批，
     * 而旧的 6000 一批就吃掉 75% 分钟配额，第二批发出去必被 413/429。
     */
    private int qwenInputBudget = 2400;
    /**
     * 输出预留。
     *
     * 实测（Groq 免费档 on_demand）：OTPM = 1000 输出 token / 分钟，是硬顶。
     * max_tokens 一旦写得比 OTPM 大，请求会被 429 压回，或输出被削成 2 个 token
     * （现象：返回内容只有一个 '['，finish_reason=stop）。所以必须 ≤ 1000。
     */
    private int qwenMaxOutTokens = 1000;
    /** 本 Translator 生命周期内触发过的收缩次数，UI 可显示。 */
    private int shrinkEvents = 0;
    /** 因限流而等待窗口滚动的次数，UI 可显示。 */
    private volatile int rateLimitWaits = 0;
    /** 单批最多等几次窗口（每次按服务端 retry 秒数，封顶 60s）。 */
    private static final int MAX_RATE_LIMIT_WAITS = 8;
    private volatile boolean qwenReady = false;
    private boolean allowMlkitFallback = true;

    public boolean isMlkitReady() {
        return mlkitReady;
    }

    public int backend() {
        return backend;
    }

    public QwenClient qwen() {
        return qwen;
    }

    public boolean isQwenReady() {
        return qwenReady;
    }

    public void setQwenContextLines(int n) {
        this.qwenContextLines = Math.max(1, Math.min(40, n));
    }

    /** 单次请求的输入 token 预算。超过它就切批，避免模型回「上下文超过容量限制」。 */
    public void setQwenInputBudget(int n) {
        // 下限 256：低于此值连系统提示都塞不下。上限不设死，自建网关可以放宽。
        this.qwenInputBudget = Math.max(256, Math.min(120000, n));
    }

    public int qwenInputBudget() {
        return qwenInputBudget;
    }

    /** 输出 token 预留。Groq 免费档 OTPM=1000，会被自动夹到 1000 以内。 */
    public void setQwenMaxOutTokens(int n) {
        this.qwenMaxOutTokens = Math.max(64, Math.min(16384, qwen.clampMaxTokens(n)));
    }

    public int qwenMaxOutTokens() {
        return qwenMaxOutTokens;
    }

    /** 本任务里为避开超限而收缩／拆分的次数。 */
    public int shrinkCount() {
        return shrinkEvents;
    }

    /** 本任务里因服务端限流而等待窗口滚动的次数。 */
    public int rateLimitCount() {
        return rateLimitWaits;
    }

    public void setAllowMlkitFallback(boolean b) {
        this.allowMlkitFallback = b;
    }

    public void setHttpBackend(String endpoint, String apiKey) {
        this.httpEndpoint = endpoint == null ? "" : endpoint.trim();
        this.httpApiKey = apiKey == null ? "" : apiKey.trim();
        this.useHttpFallback = !this.httpEndpoint.isEmpty();
    }

    /** 选择后端。qwenCfg 非空时同时写入 Qwen 参数。 */
    public void setBackend(int which) {
        this.backend = which;
    }

    public void configureQwen(String endpoint, String apiKey, String model, int contextLines) {
        qwen.configure(endpoint, apiKey, model);
        setQwenContextLines(contextLines);
    }

    // ---------------- 初始化 ----------------

    /**
     * 准备后端。返回 true 表示主后端可用。
     * ML Kit 模式会下载模型；Qwen 模式只做一次 ping 自检。
     */
    public boolean init(String src, String tgt, Cb cb) {
        srcLang = norm(src);
        tgtLang = norm(tgt);

        if (backend == BACKEND_QWEN) {
            if (!qwen.isConfigured()) {
                if (cb != null) cb.onProgress(0.05f, "Qwen 未配置 API key");
                return false;
            }
            try {
                if (cb != null) cb.onProgress(0.05f,
                        "测试 Qwen 连接：" + qwen.model() + " …");
                String probe = qwen.ping();
                qwenReady = true;
                if (cb != null) cb.onProgress(0.1f,
                        "Qwen 就绪 · " + qwen.model() + " · 上下文 " + qwenContextLines + " 行（探针返回 "
                                + QwenClient.truncate(probe, 40) + "）");
                return true;
            } catch (Throwable e) {
                qwenReady = false;
                if (cb != null) cb.onProgress(0.1f, "Qwen 不可用：" + shortMsg(e));
                if (!allowMlkitFallback) return false;
            }
        }

        if (backend == BACKEND_HTTP && useHttpFallback) {
            if (cb != null) cb.onProgress(0.1f, "使用自建 HTTP 翻译端点");
            return true;
        }

        // ML Kit（也作为 Qwen 失败时的回退）
        return initMlkit(srcLang, tgtLang, cb);
    }

    public boolean initMlkit(String src, String tgt, Cb cb) {
        try {
            TranslatorOptions options = new TranslatorOptions.Builder()
                    .setSourceLanguage(toMlkit(src))
                    .setTargetLanguage(toMlkit(tgt))
                    .build();
            client = Translation.getClient(options);
            if (cb != null) cb.onProgress(0.1f,
                    "下载 ML Kit 翻译模型 " + norm(src) + "->" + norm(tgt) + " …");
            Task<Void> t = client.downloadModelIfNeeded();
            Tasks.await(t, 180, TimeUnit.SECONDS);
            mlkitReady = true;
            if (cb != null) cb.onProgress(0.2f, "ML Kit 离线模型就绪");
            return true;
        } catch (Throwable e) {
            mlkitReady = false;
            if (cb != null) cb.onProgress(0.2f, "ML Kit 不可用：" + shortMsg(e));
            return false;
        }
    }

    // ---------------- 单句 ----------------

    public String translate(String text, int style) throws Exception {
        if (text == null || text.trim().isEmpty()) return "";
        String raw = translateRaw(text);
        return ThaiNaturalizer.apply(raw, style);
    }

    private String translateRaw(String text) throws Exception {
        if (backend == BACKEND_QWEN && qwenReady) {
            try {
                return qwen.isMtModel()
                        ? qwen.translateMt(text, srcName(), tgtName(), domainHint())
                        : qwen.chat(systemPrompt(), text, 0.3f);
            } catch (Throwable e) {
                if (mlkitReady) return mlkitTranslate(text);
                if (useHttpFallback) return httpTranslate(text);
                throw new IllegalStateException("Qwen 翻译失败：" + shortMsg(e));
            }
        }
        if (backend == BACKEND_HTTP && useHttpFallback) return httpTranslate(text);
        if (mlkitReady) {
            try {
                return mlkitTranslate(text);
            } catch (Throwable e) {
                if (useHttpFallback) return httpTranslate(text);
                throw new IllegalStateException("ML Kit 翻译失败：" + shortMsg(e));
            }
        }
        if (qwenReady) return qwen.chat(systemPrompt(), text, 0.3f);
        if (useHttpFallback) return httpTranslate(text);
        throw new IllegalStateException("没有任何可用翻译后端（ML Kit 未就绪，Qwen 未配置，无 HTTP 端点）");
    }

    private String mlkitTranslate(String text) throws Exception {
        Task<String> t = client.translate(text);
        return Tasks.await(t, 60, TimeUnit.SECONDS);
    }

    // ---------------- 批量（带上下文，Qwen 的核心价值） ----------------

    /**
     * 批量翻译，带上下文窗口。返回与入参等长的列表，逐条已做风格化。
     *
     * 关键点：把相邻若干行作为「一场对话」一次性送给 Qwen，
     * 让它看到前后文再决定人称与语气，这是逐句 NMT 做不到的。
     */
    public List<String> translateBatch(List<String> lines, int style, Cb cb) throws Exception {
        int n = lines.size();
        List<String> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) out.add("");

        // 相同原文只翻一次
        Map<String, String> memo = new LinkedHashMap<>();
        Map<String, List<Integer>> buckets = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            String s = lines.get(i);
            String key = s == null ? "" : s.trim();
            if (key.isEmpty()) continue;
            List<Integer> idxs = buckets.get(key);
            if (idxs == null) {
                idxs = new ArrayList<>();
                buckets.put(key, idxs);
            }
            idxs.add(i);
        }
        List<String> unique = new ArrayList<>(buckets.keySet());
        int total = unique.size();
        if (total == 0) return out;

        boolean contextual = (backend == BACKEND_QWEN && qwenReady && !qwen.isMtModel());
        int done = 0;

        if (contextual) {
            int linesCap = Math.max(1, Math.min(40, qwenContextLines));
            List<List<String>> batches = packBatches(unique, linesCap);
            if (cb != null) {
                cb.onProgress(0f, "Qwen 待翻 " + total + " 行 · token 预算 " + qwenInputBudget
                        + " · 切 " + batches.size() + " 批（带上下文）");
            }
            int batchNo = 0;
            for (List<String> slice : batches) {
                batchNo++;
                // 发送前先看剩余配额：撞 429 再退避要付一次往返代价，提前等更省。
                throttleForQuota(slice, cb);
                List<String> translated = qwenWindowWithRetry(slice, style, 0, cb);
                for (int k = 0; k < slice.size(); k++) {
                    String key = slice.get(k);
                    String val = k < translated.size() ? translated.get(k) : "";
                    memo.put(key, val);
                }
                done += slice.size();
                if (cb != null) {
                    cb.onProgress(done / (float) Math.max(1, total),
                            "Qwen 第 " + batchNo + "/" + batches.size() + " 批 · " + done + "/" + total
                                    + " 行 · 本批 " + slice.size() + " 行"
                                    + (shrinkEvents > 0 ? " · 已收缩 " + shrinkEvents + " 次" : "")
                                    + (rateLimitWaits > 0 ? " · 等配额 " + rateLimitWaits + " 次" : ""));
                }
            }
        } else {
            for (String key : unique) {
                String val;
                try {
                    val = translateRaw(key);
                } catch (Exception e) {
                    val = "";
                    if (cb != null) cb.onProgress(done / (float) Math.max(1, total),
                            "第 " + (done + 1) + " 句失败：" + shortMsg(e));
                }
                memo.put(key, val);
                done++;
                if (cb != null) {
                    cb.onProgress(done / (float) Math.max(1, total),
                            "翻译 " + done + "/" + total);
                }
            }
        }

        for (Map.Entry<String, List<Integer>> e : buckets.entrySet()) {
            String tr = memo.get(e.getKey());
            String styled = ThaiNaturalizer.apply(tr == null ? "" : tr, style);
            for (int idx : e.getValue()) out.set(idx, styled);
        }
        return out;
    }

    /** 把一个上下文窗口送给 Qwen，要求回 JSON 数组，长度与入参一致。 */
    private List<String> qwenTranslateWindow(List<String> slice, int style) throws Exception {
        JSONArray arr = new JSONArray();
        for (String s : slice) arr.put(s);

        String sys = systemPrompt() + "\n"
                + "You translate a batch of consecutive subtitle lines. "
                + "They are one continuous dialogue, so keep pronouns, names and tone consistent across lines. "
                + "Return ONLY a JSON array of strings, same length and same order as the input array. "
                + "Do not merge or split lines. Do not add explanations.";

        String user = "Target language: " + tgtName() + "\n"
                + "Register: " + stylePrompt(style) + "\n"
                + "Input JSON array:\n" + arr.toString();

        String resp = qwen.chat(sys, user, 0.3f, qwenMaxOutTokens);
        List<String> got = parseJsonArray(resp);
        if (got.size() == slice.size()) return got;

        // 长度不匹配 → 逐条兜底，保证不丢行
        return perLineFallback(slice, style);
    }

    // ---------------- 上下文超限保护（ContextGuard） ----------------

    /**
     * 发送前节流：读上一次响应回传的剩余配额（x-ratelimit-remaining-tokens），
     * 不够本批预估用量就等窗口滚动再发。
     * 这比撞 429 再退避省一次往返，也避免把输出配额浪费在被拒的请求上。
     */
    private void throttleForQuota(List<String> slice, Cb cb) {
        int need = estimateTokens(systemPrompt()) + 128;
        for (String s : slice) need += estimateTokens(s) + 8;

        int remain = qwen.lastRemainingTokens();
        if (remain < 0 || remain >= need) return;      // 无信息或够用，直接发

        double reset = qwen.lastResetTokensSec();
        int waitSec = reset > 0 ? (int) Math.ceil(reset) : 6;
        waitSec = Math.max(2, Math.min(60, waitSec));
        if (cb != null) {
            cb.onProgress(-1f, "配额剩余 " + remain + " < 本批约 " + need + " token，等 " + waitSec + "s");
        }
        try {
            Thread.sleep(waitSec * 1000L + 300L);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 按 token 预算装箱切批。批内行数不固定：短行能塞更多，长行更少。
     * 这比固定「每批 12 行」安全得多 —— 12 行 200 字长句会把请求直接顶爆。
     *
     * 实测补充：Groq 免费档 20/40/60 行批量都能等长返回（completion 218/402/606），
     * 120 行必被 OTPM=1000 截断。所以 linesCap 上限保持 40，配合 max_tokens=1000 才安全。
     */
    private List<List<String>> packBatches(List<String> unique, int linesCap) {
        List<List<String>> out = new ArrayList<>();
        int overhead = estimateTokens(systemPrompt()) + 96;
        int budget = Math.max(256, qwenInputBudget - overhead);
        List<String> cur = new ArrayList<>();
        int used = 0;
        for (String s : unique) {
            int t = estimateTokens(s) + 8;
            if (!cur.isEmpty() && (used + t > budget || cur.size() >= linesCap)) {
                out.add(cur);
                cur = new ArrayList<>();
                used = 0;
            }
            cur.add(s);
            used += t;
        }
        if (!cur.isEmpty()) out.add(cur);
        return out;
    }

    /**
     * 送一批，按错误类型走三条完全不同的路：
     *
     *   限流（429/413 + per minute） → 等窗口滚动后重发同一批。
     *        配额按分钟算，拆批只会让配额更快耗尽，必须等，不能切。
     *   上下文超限（真是输入太长） → 多行批二分拆，单行批按标点切段再拼回。
     *   其它错误 → 逐条兜底，失败留空。
     *
     * 最多递归 4 层，保证一定有结果返回，不会整批失败。
     */
    private List<String> qwenWindowWithRetry(List<String> slice, int style, int depth, Cb cb) {
        try {
            return qwenTranslateWindow(slice, style);
        } catch (Throwable e) {
            if (isRateLimited(e)) {
                return retryAfterRateLimit(slice, style, depth, e, cb);
            }
            if (!isContextOverflow(e)) {
                return perLineFallback(slice, style);
            }
            shrinkEvents++;
            if (slice.size() <= 1) {
                return translateOversizeLine(slice.get(0), style);
            }
            if (depth >= 4) return perLineFallback(slice, style);
            int mid = slice.size() / 2;
            List<String> a = qwenWindowWithRetry(new ArrayList<>(slice.subList(0, mid)), style, depth + 1, cb);
            List<String> b = qwenWindowWithRetry(new ArrayList<>(slice.subList(mid, slice.size())), style, depth + 1, cb);
            List<String> out = new ArrayList<>(a.size() + b.size());
            out.addAll(a);
            out.addAll(b);
            return out;
        }
    }

    /**
     * 服务端限流时的唯一正确解法：等。
     * 等待秒数优先级：响应体 retry-after > x-ratelimit-reset-tokens 头 > 指数退避。
     * 等完重发同一批；若期间配额恢复则一次成功，不会浪费已翻译的行。
     */
    private List<String> retryAfterRateLimit(List<String> slice, int style, int depth, Throwable first, Cb cb) {
        Throwable last = first;
        for (int attempt = 1; attempt <= MAX_RATE_LIMIT_WAITS; attempt++) {
            rateLimitWaits++;
            long waitMs = rateLimitWaitMs(last, attempt);
            if (cb != null) {
                cb.onProgress(-1f, "Qwen 限流，等 " + (waitMs / 1000) + "s 重发本批 · 第 " + attempt
                        + "/" + MAX_RATE_LIMIT_WAITS + " 次 · 本任务累计等 " + rateLimitWaits + " 次");
            }
            try {
                Thread.sleep(waitMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return perLineFallback(slice, style);
            }
            try {
                return qwenTranslateWindow(slice, style);
            } catch (Throwable e2) {
                last = e2;
                if (isRateLimited(e2)) continue;
                if (isContextOverflow(e2)) {
                    shrinkEvents++;
                    if (slice.size() <= 1) return translateOversizeLine(slice.get(0), style);
                    if (depth >= 4) return perLineFallback(slice, style);
                    int mid = slice.size() / 2;
                    List<String> a = qwenWindowWithRetry(new ArrayList<>(slice.subList(0, mid)), style, depth + 1, cb);
                    List<String> b = qwenWindowWithRetry(new ArrayList<>(slice.subList(mid, slice.size())), style, depth + 1, cb);
                    List<String> out = new ArrayList<>(a.size() + b.size());
                    out.addAll(a);
                    out.addAll(b);
                    return out;
                }
                return perLineFallback(slice, style);
            }
        }
        // 等满仍限流：退到逐条模式，能翻几条是几条，不把整任务挂死。
        return perLineFallback(slice, style);
    }

    /** 单次限流等待毫秒数，封顶 60 秒，避免长视频翻译卡到不可用。 */
    private long rateLimitWaitMs(Throwable e, int attempt) {
        if (e instanceof QwenClient.ApiException) {
            int ra = ((QwenClient.ApiException) e).retryAfterSec;
            if (ra > 0) return Math.min(60, ra) * 1000L + 300L;
        }
        double headSec = qwen.lastResetTokensSec();
        int sec;
        if (headSec > 0) {
            sec = (int) Math.ceil(headSec);
        } else {
            sec = 4 << Math.min(attempt - 1, 3);   // 4 / 8 / 16 / 32
        }
        return Math.max(2, Math.min(60, sec)) * 1000L + 300L;
    }

    /** 单行自身就超预算：切段翻完拼回一条（字幕行不能拆成多条）。 */
    private List<String> translateOversizeLine(String line, int style) {
        StringBuilder sb = new StringBuilder();
        for (String part : splitOversizeLine(line)) {
            try {
                sb.append(qwen.chat(systemPrompt(), buildSingleUser(part, style), 0.3f, qwenMaxOutTokens));
            } catch (Throwable e) {
                if (isContextOverflow(e)) {
                    for (String part2 : splitOversizeLine(part)) {
                        try {
                            sb.append(qwen.chat(systemPrompt(), buildSingleUser(part2, style), 0.3f,
                                    qwenMaxOutTokens));
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        }
        List<String> one = new ArrayList<>(1);
        one.add(sb.toString());
        return one;
    }

    /** 逐条兜底：失败就切段重试，仍失败留空，绝不让整批任务挂掉。 */
    private List<String> perLineFallback(List<String> slice, int style) {
        List<String> fb = new ArrayList<>(slice.size());
        for (String s : slice) {
            String v = "";
            try {
                v = qwen.chat(systemPrompt(), buildSingleUser(s, style), 0.3f, qwenMaxOutTokens);
            } catch (Throwable e) {
                if (isContextOverflow(e)) {
                    StringBuilder sb = new StringBuilder();
                    for (String p : splitOversizeLine(s)) {
                        try {
                            sb.append(qwen.chat(systemPrompt(), buildSingleUser(p, style), 0.3f,
                                    qwenMaxOutTokens));
                        } catch (Throwable ignored) {
                        }
                    }
                    v = sb.toString();
                }
            }
            fb.add(v);
        }
        return fb;
    }

    /** 按标点把超长行切成 ≤ 预算 1/3 的块，尽量切在句读上。 */
    private List<String> splitOversizeLine(String line) {
        List<String> out = new ArrayList<>();
        if (line == null || line.isEmpty()) {
            out.add("");
            return out;
        }
        int limit = Math.max(160, qwenInputBudget / 3);
        if (line.length() <= limit) {
            out.add(line);
            return out;
        }
        int i = 0;
        while (i < line.length()) {
            int end = Math.min(line.length(), i + limit);
            if (end < line.length()) {
                for (int j = end; j > i + Math.max(40, limit / 3); j--) {
                    char c = line.charAt(j - 1);
                    if (c == ' ' || c == '.' || c == ',' || c == '!' || c == '?' || c == ';'
                            || c == '\n' || c == '。' || c == '，' || c == '！' || c == '？'
                            || c == '、' || c == '；') {
                        end = j;
                        break;
                    }
                }
            }
            String part = line.substring(i, end).trim();
            if (!part.isEmpty()) out.add(part);
            i = end;
        }
        if (out.isEmpty()) out.add(line);
        return out;
    }

    /**
     * 估算 token 数（保守偏大）。
     * CJK / 泰文 / 韩文 / 全角按 1 字 ≈ 1 token；拉丁按 3 字符 ≈ 1 token。
     */
    static int estimateTokens(String s) {
        if (s == null) return 0;
        int dense = 0;
        int latin = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 0x2E80 && c <= 0x9FFF) || (c >= 0xAC00 && c <= 0xD7AF)
                    || (c >= 0x0E00 && c <= 0x0E7F) || (c >= 0xF900 && c <= 0xFAFF)
                    || (c >= 0xFF00 && c <= 0xFFEF)) {
                dense++;
            } else {
                latin++;
            }
        }
        return dense + (int) Math.ceil(latin / 3.0) + 2;
    }

    /**
     * 只对「真·上下文超限 / 输入过长」做收缩重试。
     *
     * 注意旧版曾匹配 "max_tokens"、"exceed"、"invalid_parameter"，
     * 这三个词恰好出现在 Groq 的限流报错里（"reduce max_tokens"、"exceed the enforced limit"），
     * 会把限流误判成超限 → 白拆批 → 配额更快耗尽。这里全部剔除。
     */
    static boolean isContextOverflow(Throwable e) {
        if (isRateLimited(e)) return false;      // 限流不是输入太长，拆批无益
        Throwable t = e;
        int depth = 0;
        while (t != null && depth++ < 6) {
            String m = t.getMessage();
            if (m != null) {
                String l = m.toLowerCase(java.util.Locale.US);
                if (l.contains("range of input length")
                        || l.contains("maximum context")
                        || l.contains("context length")
                        || l.contains("context window")
                        || l.contains("context_length_exceeded")
                        || l.contains("too many tokens")
                        || l.contains("input is too long")
                        || l.contains("input length")
                        || l.contains("length limit")) {
                    return true;
                }
            }
            t = t.getCause();
        }
        return false;
    }

    /**
     * 服务端限流判定（Groq 免费档最常见）。
     *
     * 实测报错原文：
     *   429 {"error":{"message":"Rate limit reached for model `qwen/qwen3.8-27b` …
     *        on output tokens per minute (OTPM): Limit 1000, Used 996, Requested 218.
     *        Please try again in 12.84s." ,"code":"rate_limit_exceeded"}}
     *   413 {"error":{"message":"Request too large for model `qwen/qwen3.8-27b` …
     *        on input tokens per minute (ITPM): Limit 7000, Requested 30012 …
     *        please reduce your message size and try again." ,"code":"rate_limit_exceeded"}}
     *
     * 这两种都是「每分钟配额用尽」，不是输入太长：只能等窗口滚动。
     */
    static boolean isRateLimited(Throwable e) {
        Throwable t = e;
        int depth = 0;
        while (t != null && depth++ < 6) {
            if (t instanceof QwenClient.ApiException && ((QwenClient.ApiException) t).rateLimited) {
                return true;
            }
            String m = t.getMessage();
            if (m != null) {
                String l = m.toLowerCase(java.util.Locale.US);
                if (l.contains("rate_limit_exceeded")
                        || l.contains("rate limit reached")
                        || l.contains("tokens per minute")
                        || l.contains("itpm")
                        || l.contains("otpm")
                        || l.contains("try again in")
                        || (l.contains("per minute") && l.contains("limit"))) {
                    return true;
                }
            }
            t = t.getCause();
        }
        return false;
    }

    static List<String> parseJsonArray(String s) {
        List<String> out = new ArrayList<>();
        if (s == null) return out;
        String t = s.trim();
        int a = t.indexOf('[');
        int b = t.lastIndexOf(']');
        if (a < 0 || b <= a) return out;
        String body = t.substring(a, b + 1);
        try {
            JSONArray arr = new JSONArray(body);
            for (int i = 0; i < arr.length(); i++) out.add(arr.optString(i, ""));
            return out;
        } catch (Throwable ignored) {
            // 退化：手工扫引号
        }
        int i = 0;
        while (i < body.length()) {
            int q1 = body.indexOf('"', i);
            if (q1 < 0) break;
            StringBuilder sb = new StringBuilder();
            int j = q1 + 1;
            while (j < body.length()) {
                char c = body.charAt(j);
                if (c == '\\' && j + 1 < body.length()) {
                    char nx = body.charAt(j + 1);
                    if (nx == 'n') sb.append('\n');
                    else if (nx == 't') sb.append('\t');
                    else sb.append(nx);
                    j += 2;
                    continue;
                }
                if (c == '"') break;
                sb.append(c);
                j++;
            }
            out.add(sb.toString());
            i = j + 1;
        }
        return out;
    }

    private String buildSingleUser(String text, int style) {
        return "Translate the following subtitle line into " + tgtName()
                + ". Register: " + stylePrompt(style)
                + ". Output the translation only, no quotes, no notes.\n\n" + text;
    }

    private String systemPrompt() {
        return "You are a professional subtitle translator. Source language: " + srcName()
                + ". Target language: " + tgtName() + ". "
                + "Produce natural, idiomatic subtitles that a native speaker would actually say. "
                + "Preserve meaning, slang and emotional intensity. Never censor.";
    }

    private String stylePrompt(int style) {
        switch (style) {
            case ThaiNaturalizer.STYLE_FORMAL:
                return "formal written, polite particles kept";
            case ThaiNaturalizer.STYLE_SPOKEN_18:
                return "colloquial spoken Thai, blunt, adult/explicit allowed, no polite particles";
            default:
                return "natural spoken language, casual but not vulgar";
        }
    }

    private String domainHint() {
        // 字幕场景 + 口语，给 qwen-mt 的领域提示
        return "Subtitles";
    }

    private String srcName() {
        return langName(srcLang);
    }

    private String tgtName() {
        return langName(tgtLang);
    }

    static String langName(String code) {
        if (code == null) return "English";
        switch (norm(code)) {
            case "zh": return "Chinese";
            case "ja": return "Japanese";
            case "ko": return "Korean";
            case "th": return "Thai";
            case "en": return "English";
            default: return "English";
        }
    }

    // ---------------- HTTP (LibreTranslate) ----------------

    private String httpTranslate(String text) throws Exception {
        URL url = new URL(httpEndpoint);
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(15000);
        c.setReadTimeout(60000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        if (!httpApiKey.isEmpty()) c.setRequestProperty("Authorization", "Bearer " + httpApiKey);

        String body = "{\"q\":\"" + esc(text) + "\",\"source\":\"" + srcLang + "\",\"target\":\""
                + tgtLang + "\",\"format\":\"text\"}";
        OutputStream os = c.getOutputStream();
        os.write(body.getBytes(StandardCharsets.UTF_8));
        os.flush();
        os.close();

        int code = c.getResponseCode();
        StringBuilder sb = new StringBuilder();
        BufferedReader br = new BufferedReader(new InputStreamReader(
                code >= 400 ? c.getErrorStream() : c.getInputStream(), StandardCharsets.UTF_8));
        String line;
        while ((line = br.readLine()) != null) sb.append(line);
        br.close();
        c.disconnect();
        if (code >= 400) throw new IllegalStateException("HTTP " + code + " " + sb);
        return extractTranslatedText(sb.toString());
    }

    static String extractTranslatedText(String json) {
        int i = json.indexOf("\"translatedText\"");
        if (i < 0) return json.trim();
        int colon = json.indexOf(':', i);
        int q1 = json.indexOf('"', colon + 1);
        int q2 = json.indexOf('"', q1 + 1);
        if (q1 < 0 || q2 < 0) return json.trim();
        String v = json.substring(q1 + 1, q2);
        return v.replace("\\\"", "\"").replace("\\n", "\n").replace("\\\\", "\\");
    }

    static String esc(String s) {
        StringBuilder b = new StringBuilder();
        for (char ch : s.toCharArray()) {
            switch (ch) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (ch < 0x20) b.append(String.format("\\u%04x", (int) ch));
                    else b.append(ch);
            }
        }
        return b.toString();
    }

    private static String norm(String lang) {
        if (lang == null || lang.isEmpty()) return "en";
        String l = lang.toLowerCase();
        if (l.startsWith("zh") || l.equals("yue") || l.equals("cmn")) return "zh";
        if (l.equals("ja") || l.startsWith("jp")) return "ja";
        if (l.equals("ko")) return "ko";
        if (l.equals("th")) return "th";
        if (l.startsWith("en")) return "en";
        return l;
    }

    private static String toMlkit(String lang) {
        switch (norm(lang)) {
            case "zh": return TranslateLanguage.CHINESE;
            case "ja": return TranslateLanguage.JAPANESE;
            case "ko": return TranslateLanguage.KOREAN;
            case "th": return TranslateLanguage.THAI;
            case "en": return TranslateLanguage.ENGLISH;
            default: return TranslateLanguage.ENGLISH;
        }
    }

    private static String shortMsg(Throwable e) {
        String m = e.getMessage();
        if (m == null) m = e.getClass().getSimpleName();
        return m.length() > 160 ? m.substring(0, 160) : m;
    }

    @Override
    public void close() {
        try {
            if (client != null) client.close();
        } catch (Throwable ignored) {
        }
        client = null;
    }
}
