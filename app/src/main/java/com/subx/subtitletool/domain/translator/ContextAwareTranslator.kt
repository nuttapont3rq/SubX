package com.subx.subtitletool.domain.translator

import com.subx.subtitletool.core.model.EngineConfig
import com.subx.subtitletool.core.model.SubtitleCue
import com.subx.subtitletool.core.model.ThaiToneStyle
import com.subx.subtitletool.domain.processor.ThaiStyleProcessor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class ContextAwareTranslator(private val config: EngineConfig) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    fun testConnection(): Pair<Long, String> {
        require(config.apiKey.isNotBlank()) { "API key is empty" }
        val start = System.currentTimeMillis()
        val body = JSONObject().apply {
            put("model", config.model)
            put("max_tokens", 16)
            put("temperature", 0.0)
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "user").put("content", "Reply with OK"))
            })
        }
        val reply = executeChat(body)
        val elapsed = System.currentTimeMillis() - start
        return elapsed to reply.take(60)
    }

    fun translateAll(
        cues: List<SubtitleCue>,
        style: ThaiToneStyle,
        isCancelled: () -> Boolean,
        onCueTranslated: (Int, SubtitleCue) -> Unit
    ): List<SubtitleCue> {
        if (cues.isEmpty() || config.apiKey.isBlank()) return cues

        val result = cues.toMutableList()
        val batchSize = 8
        val windowSize = config.contextWindow.coerceIn(1, 12)
        val recentHistory = ArrayDeque<Pair<String, String>>(windowSize)

        var i = 0
        while (i < result.size && !isCancelled()) {
            val end = (i + batchSize).coerceAtMost(result.size)
            val batch = result.subList(i, end)

            val translations = translateBatch(batch, recentHistory.toList(), style)
            for (j in batch.indices) {
                val orig = batch[j]
                val th = ThaiStyleProcessor.postProcess(translations.getOrElse(j) { orig.originalText })
                val updated = orig.copy(translatedText = th)
                result[i + j] = updated
                onCueTranslated(i + j, updated)

                if (recentHistory.size >= windowSize) recentHistory.removeFirst()
                recentHistory.addLast(orig.originalText to th)
            }
            i = end
        }
        return result
    }

    private fun translateBatch(
        batch: List<SubtitleCue>,
        history: List<Pair<String, String>>,
        style: ThaiToneStyle
    ): List<String> {
        val sysPrompt = buildString {
            appendLine("You are a professional subtitle translator translating into Thai.")
            appendLine(ThaiStyleProcessor.styleInstruction(style))
            appendLine("Return ONLY a JSON array of translated strings matching the exact length and order of the input lines.")
        }

        val userPrompt = buildString {
            if (history.isNotEmpty()) {
                appendLine("Previous context (for pronoun & tone consistency, do NOT re-output):")
                history.forEach { (o, t) -> appendLine("- $o => $t") }
                appendLine()
            }
            appendLine("Translate these ${batch.size} subtitle lines into Thai as a JSON array:")
            val arr = JSONArray()
            batch.forEach { arr.put(it.originalText) }
            append(arr.toString())
        }

        val payload = JSONObject().apply {
            put("model", config.model)
            put("temperature", 0.3)
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", sysPrompt))
                put(JSONObject().put("role", "user").put("content", userPrompt))
            })
        }

        val raw = runCatching { executeChat(payload) }.getOrNull().orEmpty()
        return parseJsonArrayFallback(raw, batch)
    }

    private fun parseJsonArrayFallback(raw: String, batch: List<SubtitleCue>): List<String> {
        val start = raw.indexOf('[')
        val end = raw.lastIndexOf(']')
        if (start >= 0 && end > start) {
            val parsed = runCatching {
                val arr = JSONArray(raw.substring(start, end + 1))
                List(batch.size) { idx ->
                    if (idx < arr.length()) arr.optString(idx, batch[idx].originalText)
                    else batch[idx].originalText
                }
            }.getOrNull()
            if (parsed != null) return parsed
        }
        val lines = raw.lines().map { it.trim() }.filter { it.isNotBlank() }
        return List(batch.size) { idx -> lines.getOrElse(idx) { batch[idx].originalText } }
    }

    private fun executeChat(payload: JSONObject): String {
        val url = "${config.endpoint.trimEnd('/')}/chat/completions"
        val reqBody = payload.toString().toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${config.apiKey}")
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .header("User-Agent", "SubXStudio/2.0 (Android; OkHttp)")
            .post(reqBody)
            .build()

        client.newCall(request).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code}: ${bodyStr.take(180)}")
            }
            val json = JSONObject(bodyStr)
            return json.getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
                .getString("content")
                .trim()
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
