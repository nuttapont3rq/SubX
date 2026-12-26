package com.subx.subtitletool.core.model

data class SubtitleCue(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    val originalText: String,
    val translatedText: String = ""
)

enum class EngineProvider(
    val defaultEndpoint: String,
    val defaultModel: String
) {
    GROQ("https://api.groq.com/openai/v1", "llama-3.3-70b-versatile"),
    OPENROUTER("https://openrouter.ai/api/v1", "qwen/qwen-2.5-72b-instruct"),
    DASHSCOPE("https://dashscope-intl.aliyuncs.com/compatible-mode/v1", "qwen-plus"),
    CUSTOM("https://api.openai.com/v1", "gpt-4o-mini")
}

data class EngineConfig(
    val provider: EngineProvider = EngineProvider.GROQ,
    val endpoint: String = EngineProvider.GROQ.defaultEndpoint,
    val apiKey: String = "",
    val model: String = EngineProvider.GROQ.defaultModel,
    val contextWindow: Int = 6
)

enum class SrtExportMode {
    TRANSLATED_ONLY,
    BILINGUAL_ORIG_TOP,
    BILINGUAL_TH_TOP
}

enum class ThaiToneStyle {
    STANDARD,
    CASUAL,
    NATURAL_DRAMA
}

enum class JobStage {
    IDLE,
    DECODING,
    TRANSCRIBING,
    TRANSLATING,
    DONE,
    CANCELLED,
    ERROR
}

data class JobState(
    val stage: JobStage = JobStage.IDLE,
    val progress: Int = 0,
    val message: String = "",
    val cues: List<SubtitleCue> = emptyList(),
    val error: String? = null
)
