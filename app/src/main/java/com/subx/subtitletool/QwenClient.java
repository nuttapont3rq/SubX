package com.subx.subtitletool;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * 阿里云 DashScope（通义千问 / Qwen）HTTP 客户端。
 *
 * 支持两条通路，由 model 名自动选择：
 *   1) 兼容 OpenAI 模式  POST {endpoint}/chat/completions
 *      model = qwen-plus / qwen-max / qwen-turbo / qwen-flash / qwen3-max
 *      优点：可一次送多行字幕，天然带上下文，泰语语境一致性最好。
 *
 *   2) Qwen-MT 专用翻译接口
 *      model = qwen-mt-plus / qwen-mt-turbo / qwen-mt-flash
 *      优点：计费按翻译量、延迟低；支持术语干预与领域提示。
 *
 * 端点默认：
 *   国内   https://dashscope.aliyuncs.com/...
 *   国际   https://dashscope-intl.aliyuncs.com/...
 * 两者可在 UI 里改，也支持任何 OpenAI 兼容自建网关（vLLM / one-api / new-api）。
 */
public final class QwenClient {

    public static final String DEFAULT_CHAT_ENDPOINT =
            "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions";
    public static final String DEFAULT_MT_ENDPOINT =
            "https://dashscope.aliyuncs.com/api/v1/services/aigc/text-generation/generation";
    public static final String DEFAULT_MODEL = "qwen-plus";
    /** Groq（OpenAI 兼容）端点，托管 Qwen3 系列：qwen/qwen3-32b 等。 */
    public static final String DEFAULT_GROQ_ENDPOINT =
            "https://api.groq.com/openai/v1/chat/completions";
    /** DashScope 国际站（同区域 MT 端点也走它）。 */
    public static final String DEFAULT_INTL_ENDPOINT =
            "https://dashscope-intl.aliyuncs.com/compatible-mode/v1/chat/completions";

    private String endpoint = DEFAULT_CHAT_ENDPOINT;
    private String mtEndpoint = DEFAULT_MT_ENDPOINT;
    private String apiKey = "";
    private String model = DEFAULT_MODEL;

    private int connectTimeoutMs = 20000;
    private int readTimeoutMs = 120000;

    /**
     * Groq 免费档硬顶（实测）：
     *   OTPM = 1000 输出 token / 分钟，ITPM ≈ 7000~8000 输入 token / 分钟。
     * max_tokens 只要写得比 OTPM 大，请求会被 429 压回，或输出被削成 2 个 token。
     * 所以 Groq 上必须把 max_tokens 夹到 1000 以内。
     */
    public static final int GROQ_MAX_OUT_TOKENS = 1000;
    public static final int GROQ_INPUT_TOKENS_PER_MIN = 7000;
    public static final int DEFAULT_MAX_OUT = 1000;

    /** 最近一次响应回传的限流状态，供 Translator 做发送前节流。 */
    private volatile int lastRemainingTokens = -1;
    private volatile double lastResetTokensSec = -1;
    private volatile int lastRemainingRequests = -1;
    private volatile int lastHttpCode = 0;

    public int lastRemainingTokens() {
        return lastRemainingTokens;
    }

    public double lastResetTokensSec() {
        return lastResetTokensSec;
    }

    public int lastRemainingRequests() {
        return lastRemainingRequests;
    }

    public int lastHttpCode() {
        return lastHttpCode;
    }

    /** Groq 上把 max_tokens 夹到 OTPM 硬顶以内，避免 429 或输出被压成空。 */
    public int clampMaxTokens(int requested) {
        int v = requested > 0 ? requested : DEFAULT_MAX_OUT;
        if (isGroq()) v = Math.min(v, GROQ_MAX_OUT_TOKENS);
        return Math.max(64, v);
    }

    /**
     * 带 HTTP 状态码与限流信息的 API 异常。
     * Translator 据此区分三种情况：限流（等窗口）、上下文超限（拆批）、其它（兜底）。
     */
    public static final class ApiException extends Exception {
        public final int httpCode;
        public final String body;
        public final boolean rateLimited;
        public final int retryAfterSec;

        ApiException(int httpCode, String body, int retryAfterSec) {
            super("Qwen HTTP " + httpCode + "：" + truncate(body, 400));
            this.httpCode = httpCode;
            this.body = body == null ? "" : body;
            this.rateLimited = (httpCode == 429 || httpCode == 413 || httpCode == 400)
                    && looksRateLimited(this.body);
            this.retryAfterSec = retryAfterSec;
        }

        private static boolean looksRateLimited(String b) {
            String l = b == null ? "" : b.toLowerCase(java.util.Locale.US);
            return l.contains("rate_limit_exceeded")
                    || l.contains("per minute")
                    || l.contains("tokens per minute")
                    || l.contains("try again in")
                    || l.contains("request too large")
                    || l.contains("itpm")
                    || l.contains("otpm");
        }
    }

    /** 解析 Groq 风格时长："19.68s" / "5m45.6s" / "1m12s" / "2h1m" → 秒。 */
    static double parseDuration(String s) {
        if (s == null) return -1;
        String t = s.trim().toLowerCase(java.util.Locale.US);
        double total = 0;
        int i = 0;
        while (i < t.length()) {
            int j = i;
            while (j < t.length() && (Character.isDigit(t.charAt(j)) || t.charAt(j) == '.')) j++;
            if (j == i) {
                i++;
                continue;
            }
            double num;
            try {
                num = Double.parseDouble(t.substring(i, j));
            } catch (Exception e) {
                i = j;
                continue;
            }
            if (j < t.length()) {
                char u = t.charAt(j);
                if (u == 'h') total += num * 3600;
                else if (u == 'm') total += num * 60;
                else if (u == 's') total += num;
                else if (u == 'd') total += num * 86400;
                else total += num;
                i = j + 1;
            } else {
                total += num;
                i = j;
            }
        }
        return total;
    }

    /** 退避秒数：优先 retry-after 头，其次从正文 "Please try again in 12.84s" 抽取。 */
    static int retryAfterFrom(HttpURLConnection c, String body) {
        try {
            String ra = c == null ? null : c.getHeaderField("retry-after");
            if (ra != null) {
                double d = parseDuration(ra);
                if (d > 0) return (int) Math.ceil(d) + 1;
            }
        } catch (Exception ignored) {
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("try again in\\s+([0-9]+(?:\\.[0-9]+)?)\\s*([hmds]?)",
                        java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(body == null ? "" : body);
        if (m.find()) {
            double v = Double.parseDouble(m.group(1));
            String u = m.group(2) == null ? "" : m.group(2).toLowerCase(java.util.Locale.US);
            if ("m".equals(u)) v *= 60;
            else if ("h".equals(u)) v *= 3600;
            else if ("d".equals(u)) v *= 86400;
            return (int) Math.ceil(v) + 1;
        }
        return 0;
    }

    public void configure(String endpoint, String apiKey, String model) {
        if (endpoint != null && !endpoint.trim().isEmpty()) {
            String e = endpoint.trim();
            this.endpoint = e;
            // 若用户填的是 DashScope 根路径，自动补全
            if (e.endsWith("/v1") || e.endsWith("/v1/")) {
                this.endpoint = trimSlash(e) + "/chat/completions";
            }
        }
        if (apiKey != null) this.apiKey = apiKey.trim();
        if (model != null && !model.trim().isEmpty()) this.model = model.trim();
    }

    public void setTimeouts(int connectMs, int readMs) {
        this.connectTimeoutMs = Math.max(3000, connectMs);
        this.readTimeoutMs = Math.max(10000, readMs);
    }

    public String model() {
        return model;
    }

    public String endpoint() {
        return endpoint;
    }

    public boolean isMtModel() {
        return model.startsWith("qwen-mt");
    }

    /** 是否走 Groq。它托管的 Qwen3 会先输出思考段，翻译时要显式关掉。 */
    public boolean isGroq() {
        return endpoint != null && endpoint.contains("groq.com");
    }

    /** 是否具备调用条件（有 key）。 */
    public boolean isConfigured() {
        return apiKey != null && !apiKey.isEmpty();
    }

    // ---------------- 业务方法 ----------------

    /** 兼容 OpenAI 模式：一次一条 system + 一条 user，返回纯文本。 */
    public String chat(String system, String user, float temperature) throws Exception {
        return chat(system, user, temperature, -1);
    }

    /**
     * 同上，但显式指定 max_tokens。
     * 输入顶满上下文时不给输出留额度，返回的 JSON 数组会被截断，译文就丢行。
     */
    public String chat(String system, String user, float temperature, int maxTokens) throws Exception {
        JSONObject body = new JSONObject();
        body.put("model", model);
        JSONArray messages = new JSONArray();
        if (system != null && !system.isEmpty()) {
            messages.put(new JSONObject().put("role", "system").put("content", system));
        }
        messages.put(new JSONObject().put("role", "user").put("content", user));
        body.put("messages", messages);
        body.put("temperature", (double) temperature);
        body.put("stream", false);
        if (maxTokens > 0) body.put("max_tokens", clampMaxTokens(maxTokens));
        // Groq 上的 Qwen3 默认把思考写进 message.reasoning，content 可能被挤空。
        // 翻译任务不需要思考，显式关掉，保证 content 就是译文/JSON 数组。
        // 实测：reasoning_effort=none + reasoning_format=parsed 被接受，content 干净。
        String ml = model.toLowerCase(java.util.Locale.US);
        if (isGroq() && ml.contains("qwen")) {
            body.put("reasoning_effort", "none");
            body.put("reasoning_format", "parsed");
        }

        String resp = post(endpoint, body.toString());
        JSONObject json = new JSONObject(resp);
        return extractChatContent(json);
    }

    /** Qwen-MT：单条文本，走专用翻译接口。 */
    public String translateMt(String text, String sourceLangName, String targetLangName,
                              String domainHint) throws Exception {
        JSONObject body = new JSONObject();
        body.put("model", model);
        JSONArray messages = new JSONArray();
        messages.put(new JSONObject().put("role", "user").put("content", text));
        body.put("messages", messages);

        JSONObject opts = new JSONObject();
        if (sourceLangName != null && !sourceLangName.isEmpty()) {
            opts.put("source_lang", sourceLangName);
        }
        opts.put("target_lang", targetLangName == null ? "Thai" : targetLangName);
        if (domainHint != null && !domainHint.isEmpty()) {
            JSONArray doms = new JSONArray();
            doms.put(domainHint);
            opts.put("domains", doms);
        }
        body.put("translation_options", opts);

        String resp = post(chooseMtEndpoint(), body.toString());
        JSONObject json = new JSONObject(resp);
        return extractMtContent(json);
    }

    /** 连通性 + 配额自检。返回一段模型回复文本，用于 UI 上「测试」按钮。 */
    public String ping() throws Exception {
        if (!isConfigured()) throw new IllegalStateException("API key 为空");
        if (isMtModel()) {
            return translateMt("Hello, this is a connection test.", "English", "Thai", null);
        }
        return chat("You are a connectivity probe. Reply with exactly: OK",
                "Reply with exactly: OK", 0f);
    }

    // ---------------- 内部 ----------------

    private String chooseMtEndpoint() {
        // 若用户自定义端点已是 MT 形式则沿用，否则用默认 MT 端点（同区域）
        if (endpoint.contains("/services/aigc/")) return endpoint;
        if (endpoint.contains("dashscope-intl")) {
            return "https://dashscope-intl.aliyuncs.com/api/v1/services/aigc/text-generation/generation";
        }
        return mtEndpoint;
    }

    private String post(String url, String jsonBody) throws Exception {
        if (!isConfigured()) throw new IllegalStateException("未配置 API key");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestMethod("POST");
            c.setConnectTimeout(connectTimeoutMs);
            c.setReadTimeout(readTimeoutMs);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.setRequestProperty("Authorization", "Bearer " + apiKey);
            c.setRequestProperty("Accept", "application/json");

            byte[] payload = jsonBody.getBytes(StandardCharsets.UTF_8);
            c.setFixedLengthStreamingMode(payload.length);
            OutputStream os = c.getOutputStream();
            os.write(payload);
            os.flush();
            os.close();

            int code = c.getResponseCode();
            lastHttpCode = code;
            captureRateLimitHeaders(c);

            StringBuilder sb = new StringBuilder();
            java.io.InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
            if (is != null) {
                BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                br.close();
            }

            if (code >= 400) {
                throw new ApiException(code, sb.toString(), retryAfterFrom(c, sb.toString()));
            }
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }

    /** 把限流响应头读进字段，供 Translator 发送前节流。 */
    private void captureRateLimitHeaders(HttpURLConnection c) {
        try {
            String rem = c.getHeaderField("x-ratelimit-remaining-tokens");
            if (rem != null && !rem.trim().isEmpty()) lastRemainingTokens = Integer.parseInt(rem.trim());
        } catch (Exception ignored) {
        }
        try {
            String rst = c.getHeaderField("x-ratelimit-reset-tokens");
            if (rst != null && !rst.trim().isEmpty()) lastResetTokensSec = parseDuration(rst);
        } catch (Exception ignored) {
        }
        try {
            String rr = c.getHeaderField("x-ratelimit-remaining-requests");
            if (rr != null && !rr.trim().isEmpty()) lastRemainingRequests = Integer.parseInt(rr.trim());
        } catch (Exception ignored) {
        }
    }

    /** 兼容模式：{"choices":[{"message":{"content":"..."}}]} */
    static String extractChatContent(JSONObject json) throws Exception {
        JSONArray arr = json.optJSONArray("choices");
        if (arr != null && arr.length() > 0) {
            JSONObject ch = arr.getJSONObject(0);
            JSONObject msg = ch.optJSONObject("message");
            if (msg != null) {
                String s = msg.optString("content", "");
                // 部分模型返回 content 为数组（多模态）
                if (s == null || s.isEmpty()) {
                    JSONArray parts = msg.optJSONArray("content");
                    if (parts != null) {
                        StringBuilder b = new StringBuilder();
                        for (int i = 0; i < parts.length(); i++) {
                            JSONObject p = parts.optJSONObject(i);
                            if (p != null) b.append(p.optString("text", ""));
                        }
                        s = b.toString();
                    }
                }
                return s == null ? "" : s;
            }
            String t = ch.optString("text", "");
            if (!t.isEmpty()) return t;
        }
        // 错误结构
        JSONObject err = json.optJSONObject("error");
        if (err != null) throw new IllegalStateException("Qwen 错误：" + err.optString("message", err.toString()));
        return json.toString();
    }

    /** MT 模式：{"output":{"choices":[{"message":{"content":"..."}}]}} 或 {"output":{"text":"..."}} */
    static String extractMtContent(JSONObject json) throws Exception {
        JSONObject out = json.optJSONObject("output");
        if (out != null) {
            JSONArray arr = out.optJSONArray("choices");
            if (arr != null && arr.length() > 0) {
                JSONObject ch = arr.getJSONObject(0);
                JSONObject msg = ch.optJSONObject("message");
                if (msg != null) {
                    String s = msg.optString("content", "");
                    if (s != null && !s.isEmpty()) return s;
                }
                String t = ch.optString("text", "");
                if (!t.isEmpty()) return t;
            }
            String t = out.optString("text", "");
            if (!t.isEmpty()) return t;
        }
        return extractChatContent(json);
    }

    private static String trimSlash(String s) {
        String r = s;
        while (r.endsWith("/")) r = r.substring(0, r.length() - 1);
        return r;
    }

    static String truncate(String s, int max) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').replace('\r', ' ');
        return t.length() > max ? t.substring(0, max) + "…" : t;
    }
}
