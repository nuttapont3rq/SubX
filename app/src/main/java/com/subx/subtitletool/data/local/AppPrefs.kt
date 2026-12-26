package com.subx.subtitletool.data.local

import android.content.Context
import com.subx.subtitletool.core.model.EngineConfig
import com.subx.subtitletool.core.model.EngineProvider
import com.subx.subtitletool.core.model.SrtExportMode
import com.subx.subtitletool.core.model.ThaiToneStyle

class AppPrefs(context: Context) {
    private val sp = context.getSharedPreferences("subx_prefs", Context.MODE_PRIVATE)

    fun loadEngineConfig(): EngineConfig {
        val providerName = sp.getString(KEY_PROVIDER, EngineProvider.GROQ.name) ?: EngineProvider.GROQ.name
        val provider = runCatching { EngineProvider.valueOf(providerName) }.getOrDefault(EngineProvider.GROQ)
        return EngineConfig(
            provider = provider,
            endpoint = sp.getString(KEY_ENDPOINT, provider.defaultEndpoint).orEmpty().ifBlank { provider.defaultEndpoint },
            apiKey = sp.getString(KEY_API_KEY, "").orEmpty(),
            model = sp.getString(KEY_MODEL, provider.defaultModel).orEmpty().ifBlank { provider.defaultModel },
            contextWindow = sp.getInt(KEY_CONTEXT_WINDOW, 6).coerceIn(1, 20)
        )
    }

    fun saveEngineConfig(config: EngineConfig) {
        sp.edit()
            .putString(KEY_PROVIDER, config.provider.name)
            .putString(KEY_ENDPOINT, config.endpoint.trim().trimEnd('/'))
            .putString(KEY_API_KEY, config.apiKey.trim())
            .putString(KEY_MODEL, config.model.trim())
            .putInt(KEY_CONTEXT_WINDOW, config.contextWindow.coerceIn(1, 20))
            .apply()
    }

    fun loadSrtMode(): SrtExportMode {
        val raw = sp.getString(KEY_SRT_MODE, SrtExportMode.BILINGUAL_ORIG_TOP.name)
        return runCatching { SrtExportMode.valueOf(raw ?: "") }.getOrDefault(SrtExportMode.BILINGUAL_ORIG_TOP)
    }

    fun saveSrtMode(mode: SrtExportMode) {
        sp.edit().putString(KEY_SRT_MODE, mode.name).apply()
    }

    fun loadThaiStyle(): ThaiToneStyle {
        val raw = sp.getString(KEY_THAI_STYLE, ThaiToneStyle.CASUAL.name)
        return runCatching { ThaiToneStyle.valueOf(raw ?: "") }.getOrDefault(ThaiToneStyle.CASUAL)
    }

    fun saveThaiStyle(style: ThaiToneStyle) {
        sp.edit().putString(KEY_THAI_STYLE, style.name).apply()
    }

    companion object {
        private const val KEY_PROVIDER = "engine_provider"
        private const val KEY_ENDPOINT = "engine_endpoint"
        private const val KEY_API_KEY = "engine_api_key"
        private const val KEY_MODEL = "engine_model"
        private const val KEY_CONTEXT_WINDOW = "engine_context_window"
        private const val KEY_SRT_MODE = "srt_export_mode"
        private const val KEY_THAI_STYLE = "thai_tone_style"
    }
}
