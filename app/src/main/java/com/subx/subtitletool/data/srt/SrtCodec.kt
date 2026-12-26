package com.subx.subtitletool.data.srt

import com.subx.subtitletool.core.model.SrtExportMode
import com.subx.subtitletool.core.model.SubtitleCue
import java.util.Locale

object SrtCodec {
    fun encode(cues: List<SubtitleCue>, mode: SrtExportMode): String {
        val sb = StringBuilder(cues.size * 96)
        cues.forEachIndexed { idx, cue ->
            sb.append(idx + 1).append('\n')
            sb.append(formatTimestamp(cue.startMs))
                .append(" --> ")
                .append(formatTimestamp(cue.endMs))
                .append('\n')
            val orig = cue.originalText.trim()
            val trans = cue.translatedText.trim()
            val body = when (mode) {
                SrtExportMode.TRANSLATED_ONLY -> trans.ifBlank { orig }
                SrtExportMode.BILINGUAL_ORIG_TOP -> if (trans.isBlank()) orig else "$orig\n$trans"
                SrtExportMode.BILINGUAL_TH_TOP -> if (trans.isBlank()) orig else "$trans\n$orig"
            }
            sb.append(body).append("\n\n")
        }
        return sb.toString()
    }

    fun formatTimestamp(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val hours = safe / 3_600_000L
        val minutes = (safe % 3_600_000L) / 60_000L
        val seconds = (safe % 60_000L) / 1_000L
        val millis = safe % 1_000L
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, minutes, seconds, millis)
    }
}
