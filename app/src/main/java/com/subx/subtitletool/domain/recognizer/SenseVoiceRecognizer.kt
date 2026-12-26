package com.subx.subtitletool.domain.recognizer

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import com.subx.subtitletool.core.model.SubtitleCue
import com.subx.subtitletool.data.repository.ModelRepository

class SenseVoiceRecognizer(
    private val context: Context,
    private val modelRepository: ModelRepository
) {
    private var recognizer: OfflineRecognizer? = null
    private var vad: Vad? = null

    fun init(language: String = "auto") {
        release()
        require(modelRepository.isReady()) { "SenseVoice model files missing" }

        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)

        val vadConfig = VadModelConfig().apply {
            sileroVadModelConfig = SileroVadModelConfig().apply {
                model = "models/silero_vad.onnx"
                threshold = 0.45f
                minSilenceDuration = 0.30f
                minSpeechDuration = 0.25f
                windowSize = 512
                maxSpeechDuration = 8.0f
            }
            sampleRate = SAMPLE_RATE
            numThreads = 1
            provider = "cpu"
            debug = false
        }
        vad = Vad(assetManager = context.assets, config = vadConfig)

        val asrConfig = OfflineRecognizerConfig().apply {
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80)
            modelConfig = OfflineModelConfig().apply {
                senseVoice = OfflineSenseVoiceModelConfig().apply {
                    model = modelRepository.modelOnnxFile().absolutePath
                    this.language = language
                    useInverseTextNormalization = true
                }
                tokens = modelRepository.tokensFile().absolutePath
                numThreads = threads
                provider = "cpu"
                debug = false
            }
        }
        recognizer = OfflineRecognizer(assetManager = null, config = asrConfig)
    }

    fun feedAudio(samples: FloatArray, nextIndex: () -> Int, onCue: (SubtitleCue) -> Unit) {
        val v = vad ?: return
        val r = recognizer ?: return
        v.acceptWaveform(samples)
        drainVad(v, r, nextIndex, onCue)
    }

    fun flush(nextIndex: () -> Int, onCue: (SubtitleCue) -> Unit) {
        val v = vad ?: return
        val r = recognizer ?: return
        v.flush()
        drainVad(v, r, nextIndex, onCue)
    }

    private fun drainVad(
        v: Vad,
        r: OfflineRecognizer,
        nextIndex: () -> Int,
        onCue: (SubtitleCue) -> Unit
    ) {
        while (!v.empty()) {
            val seg = v.front()
            v.pop()
            if (seg.samples.isEmpty()) continue
            val stream = r.createStream()
            try {
                stream.acceptWaveform(seg.samples, SAMPLE_RATE)
                r.decode(stream)
                val rawText = r.getResult(stream).text.trim()
                val cleaned = cleanSenseVoiceTags(rawText)
                if (cleaned.isNotBlank()) {
                    val startMs = (seg.start * 1000L) / SAMPLE_RATE
                    val durationMs = (seg.samples.size * 1000L) / SAMPLE_RATE
                    onCue(
                        SubtitleCue(
                            index = nextIndex(),
                            startMs = startMs,
                            endMs = startMs + durationMs.coerceAtLeast(300L),
                            originalText = cleaned
                        )
                    )
                }
            } finally {
                stream.release()
            }
        }
    }

    private fun cleanSenseVoiceTags(text: String): String {
        return text.replace(Regex("<\\|[^|]+\\|>"), "").trim()
    }

    fun release() {
        runCatching { vad?.release() }
        runCatching { recognizer?.release() }
        vad = null
        recognizer = null
    }

    companion object {
        const val SAMPLE_RATE = 16_000
    }
}
