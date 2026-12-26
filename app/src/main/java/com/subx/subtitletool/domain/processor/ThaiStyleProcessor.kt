package com.subx.subtitletool.domain.processor

import com.subx.subtitletool.core.model.ThaiToneStyle

object ThaiStyleProcessor {
    fun styleInstruction(style: ThaiToneStyle): String {
        return when (style) {
            ThaiToneStyle.STANDARD ->
                "Translate into clear, accurate, standard Thai subtitles suitable for general audiences."
            ThaiToneStyle.CASUAL ->
                "Translate into natural, concise conversational Thai as spoken in everyday life. Avoid robotic literal translation."
            ThaiToneStyle.NATURAL_DRAMA ->
                "Translate into vivid, idiomatic Thai drama/film subtitles that preserve speaker emotion, intimacy, and natural pacing."
        }
    }

    fun postProcess(text: String): String {
        return text
            .replace(Regex("^```[a-zA-Z]*\\s*"), "")
            .replace(Regex("\\s*```$"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
