package com.subx.subtitletool;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 轻量配置存储。目前只放翻译后端与 Qwen 凭据。
 *
 * 注意：API key 存在应用私有 SharedPreferences（MODE_PRIVATE），
 * 不在 allowBackup 的默认备份白名单之外额外暴露，也不写进日志。
 */
public final class Prefs {

    private static final String FILE = "subx_prefs";

    private static final String K_BACKEND = "tr_backend";
    private static final String K_QWEN_ENDPOINT = "qwen_endpoint";
    private static final String K_QWEN_KEY = "qwen_key";
    private static final String K_QWEN_MODEL = "qwen_model";
    private static final String K_QWEN_CTX = "qwen_ctx";
    private static final String K_QWEN_BUDGET = "qwen_budget";
    private static final String K_QWEN_MAXOUT = "qwen_maxout";
    private static final String K_HTTP_ENDPOINT = "http_endpoint";
    private static final String K_HTTP_KEY = "http_key";
    private static final String K_MLKIT_FALLBACK = "mlkit_fallback";

    /**
     * 无 GUI 调试通道：由 root 直接改写 subx_prefs.xml 注入输入文件，
     * 之后用任意方式（无障碍点击图标 / launcher）启动应用即可自动装填并可选自动开工。
     * 绕过 MIUI 对 shell 发起 startActivity 的拦截。
     */
    public static final String K_DEBUG_INFILE = "debug_infile";
    /** "true" → 装填完成后立刻 startJob() */
    public static final String K_DEBUG_AUTOSTART = "debug_autostart";
    /** "media" | "srt" */
    public static final String K_DEBUG_MODE = "debug_mode";
    /** 导出格式：0=原文 1=译文 2=双语 */
    private static final String K_EXPORT_MODE = "export_mode";


    private final SharedPreferences sp;

    public Prefs(Context ctx) {
        sp = ctx.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    /** 单次请求输入 token 预算默认值（Groq 托管 Qwen3 的实测安全线：ITPM 7000，留出输出余量）。 */
    public static final int DEFAULT_INPUT_BUDGET = 2400;

    /**
     * 运行时只保留一条链路：SenseVoice 离线转写 + Qwen 上下文翻译。
     * ML Kit 与自建 HTTP 不再参与任何决策，这里恒定返回 Qwen。
     */
    public int backend() {
        return Translator.BACKEND_QWEN;
    }

    public void setBackend(int v) {
        sp.edit().putInt(K_BACKEND, v).apply();
    }

    public String qwenEndpoint() {
        return sp.getString(K_QWEN_ENDPOINT, QwenClient.DEFAULT_CHAT_ENDPOINT);
    }

    public String qwenKey() {
        return sp.getString(K_QWEN_KEY, "");
    }

    public String qwenModel() {
        return sp.getString(K_QWEN_MODEL, QwenClient.DEFAULT_MODEL);
    }

    public int qwenContextLines() {
        return sp.getInt(K_QWEN_CTX, 12);
    }

    /** 单次请求输入 token 预算；超出自动切批，再超就拆分重试。 */
    public int qwenInputBudget() {
        return sp.getInt(K_QWEN_BUDGET, 2400);
    }

    public void setQwenInputBudget(int n) {
        sp.edit().putInt(K_QWEN_BUDGET, Math.max(256, Math.min(120000, n))).apply();
    }

    /** 输出额度预留。 */
    public int qwenMaxOutTokens() {
        return sp.getInt(K_QWEN_MAXOUT, 1000);
    }

    public void setQwenMaxOutTokens(int n) {
        sp.edit().putInt(K_QWEN_MAXOUT, Math.max(256, Math.min(8192, n))).apply();
    }

    /**
     * ML Kit 回退已关闭。单链路：Qwen 失败就按限流退避重试，不再静默切到端上模型。
     */
    public boolean mlkitFallback() {
        return false;
    }

    public void saveQwen(String endpoint, String key, String model, int ctxLines) {
        sp.edit()
                .putString(K_QWEN_ENDPOINT, endpoint == null ? "" : endpoint.trim())
                .putString(K_QWEN_KEY, key == null ? "" : key.trim())
                .putString(K_QWEN_MODEL, model == null ? QwenClient.DEFAULT_MODEL : model.trim())
                .putInt(K_QWEN_CTX, ctxLines)
                .apply();
    }

    public void setQwenKey(String key) {
        sp.edit().putString(K_QWEN_KEY, key == null ? "" : key.trim()).apply();
    }

    public void setQwenModel(String model) {
        sp.edit().putString(K_QWEN_MODEL, model).apply();
    }

    public void setQwenEndpoint(String endpoint) {
        sp.edit().putString(K_QWEN_ENDPOINT, endpoint).apply();
    }

    public void setQwenContextLines(int n) {
        sp.edit().putInt(K_QWEN_CTX, n).apply();
    }

    public void setMlkitFallback(boolean b) {
        sp.edit().putBoolean(K_MLKIT_FALLBACK, b).apply();
    }

    public String debugInfile() { return sp.getString(K_DEBUG_INFILE, ""); }

    /** 导出格式：0=原文 1=译文 2=双语。默认双语。 */
    public int exportMode() { return sp.getInt(K_EXPORT_MODE, 2); }

    public void setExportMode(int v) { sp.edit().putInt(K_EXPORT_MODE, v).apply(); }

    public boolean debugAutostart() { return sp.getBoolean(K_DEBUG_AUTOSTART, false); }

    public String debugMode() { return sp.getString(K_DEBUG_MODE, "media"); }

    public String httpEndpoint() {
        return sp.getString(K_HTTP_ENDPOINT, "");
    }

    public String httpKey() {
        return sp.getString(K_HTTP_KEY, "");
    }

    public void saveHttp(String endpoint, String key) {
        sp.edit()
                .putString(K_HTTP_ENDPOINT, endpoint == null ? "" : endpoint.trim())
                .putString(K_HTTP_KEY, key == null ? "" : key.trim())
                .apply();
    }

    /** 把当前配置灌进一个 Translator。 */
    public void applyTo(Translator tr) {
        tr.setBackend(backend());
        tr.configureQwen(qwenEndpoint(), qwenKey(), qwenModel(), qwenContextLines());
        tr.setQwenInputBudget(qwenInputBudget());
        tr.setQwenMaxOutTokens(qwenMaxOutTokens());
        tr.setAllowMlkitFallback(mlkitFallback());
        tr.setHttpBackend(httpEndpoint(), httpKey());
    }

    public String describeBackend() {
        switch (backend()) {
            case Translator.BACKEND_QWEN:
                return "Qwen · " + qwenModel() + " · ctx " + qwenContextLines()
                        + " · 预算 " + qwenInputBudget() + "tok";
            case Translator.BACKEND_HTTP:
                return "HTTP · " + (httpEndpoint().isEmpty() ? "(未设置)" : httpEndpoint());
            default:
                return "ML Kit (on-device)";
        }
    }
}
