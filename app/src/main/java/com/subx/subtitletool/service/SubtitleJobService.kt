package com.subx.subtitletool.service

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.subx.subtitletool.R
import com.subx.subtitletool.SubXApp
import com.subx.subtitletool.core.model.JobStage
import com.subx.subtitletool.core.model.JobState
import com.subx.subtitletool.core.model.SubtitleCue
import com.subx.subtitletool.data.local.AppPrefs
import com.subx.subtitletool.data.repository.ModelRepository
import com.subx.subtitletool.domain.decoder.MediaPcmDecoder
import com.subx.subtitletool.domain.recognizer.SenseVoiceRecognizer
import com.subx.subtitletool.domain.translator.ContextAwareTranslator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SubtitleJobService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null
    private val cancelled = AtomicBoolean(false)
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelled.set(true)
                activeJob?.cancel()
                _state.value = _state.value.copy(stage = JobStage.CANCELLED, message = getString(R.string.status_cancelled))
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val uriStr = intent.getStringExtra(EXTRA_MEDIA_URI)
                if (uriStr.isNullOrBlank()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForeground(NOTIF_ID, buildNotification("Starting…", 0))
                runPipeline(Uri.parse(uriStr))
            }
        }
        return START_NOT_STICKY
    }

    private fun runPipeline(mediaUri: Uri) {
        activeJob?.cancel()
        cancelled.set(false)
        acquireWakeLock()

        activeJob = scope.launch {
            val prefs = AppPrefs(applicationContext)
            val modelRepo = ModelRepository(applicationContext)
            val decoder = MediaPcmDecoder(applicationContext)
            val recognizer = SenseVoiceRecognizer(applicationContext, modelRepo)
            val cues = mutableListOf<SubtitleCue>()
            val cueCounter = AtomicInteger(0)

            try {
                _state.value = JobState(stage = JobStage.DECODING, progress = 5, message = "Loading SenseVoice…")
                recognizer.init()

                _state.value = JobState(stage = JobStage.TRANSCRIBING, progress = 10, message = "Transcribing audio…")
                decoder.decodeTo16kMono(
                    uri = mediaUri,
                    isCancelled = { cancelled.get() },
                    onProgress = { pct ->
                        val scaled = 10 + (pct * 50) / 100
                        updateProgress(JobStage.TRANSCRIBING, scaled, "Transcribing $pct%", cues.toList())
                    },
                    onChunk = { samples ->
                        recognizer.feedAudio(samples, { cueCounter.incrementAndGet() }) { cue ->
                            cues.add(cue)
                            _state.value = _state.value.copy(cues = cues.toList())
                        }
                    }
                )

                if (!cancelled.get()) {
                    recognizer.flush({ cueCounter.incrementAndGet() }) { cue ->
                        cues.add(cue)
                        _state.value = _state.value.copy(cues = cues.toList())
                    }
                }

                if (cancelled.get()) {
                    _state.value = JobState(stage = JobStage.CANCELLED, cues = cues.toList(), message = getString(R.string.status_cancelled))
                    return@launch
                }

                val engineConfig = prefs.loadEngineConfig()
                val style = prefs.loadThaiStyle()
                val finalCues = if (engineConfig.apiKey.isNotBlank() && cues.isNotEmpty()) {
                    updateProgress(JobStage.TRANSLATING, 65, "Translating ${cues.size} cues…", cues.toList())
                    val translator = ContextAwareTranslator(engineConfig)
                    translator.translateAll(
                        cues = cues,
                        style = style,
                        isCancelled = { cancelled.get() },
                        onCueTranslated = { idx, updated ->
                            cues[idx] = updated
                            val pct = 65 + ((idx + 1) * 34) / cues.size
                            updateProgress(JobStage.TRANSLATING, pct, "Translating ${idx + 1}/${cues.size}", cues.toList())
                        }
                    )
                } else {
                    cues.toList()
                }

                if (cancelled.get()) {
                    _state.value = JobState(stage = JobStage.CANCELLED, cues = finalCues, message = getString(R.string.status_cancelled))
                } else {
                    _state.value = JobState(
                        stage = JobStage.DONE,
                        progress = 100,
                        message = getString(R.string.status_done, finalCues.size),
                        cues = finalCues
                    )
                }
            } catch (t: Throwable) {
                _state.value = JobState(
                    stage = JobStage.ERROR,
                    cues = cues.toList(),
                    message = getString(R.string.status_error, t.message ?: t.javaClass.simpleName),
                    error = t.message
                )
            } finally {
                recognizer.release()
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private fun updateProgress(stage: JobStage, pct: Int, msg: String, cues: List<SubtitleCue>) {
        _state.value = JobState(stage = stage, progress = pct.coerceIn(0, 100), message = msg, cues = cues)
        val nm = getSystemService(android.app.NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(msg, pct))
    }

    private fun buildNotification(text: String, progress: Int): Notification {
        return NotificationCompat.Builder(this, SubXApp.JOB_CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress.coerceIn(0, 100), progress <= 0)
            .build()
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SubX:JobWakeLock").apply {
            acquire(60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
    }

    override fun onDestroy() {
        cancelled.set(true)
        scope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    companion object {
        private const val NOTIF_ID = 2001
        private const val ACTION_START = "com.subx.subtitletool.ACTION_START"
        private const val ACTION_CANCEL = "com.subx.subtitletool.ACTION_CANCEL"
        private const val EXTRA_MEDIA_URI = "extra_media_uri"

        private val _state = MutableStateFlow(JobState())
        val state: StateFlow<JobState> = _state.asStateFlow()

        fun start(context: Context, mediaUri: Uri) {
            val intent = Intent(context, SubtitleJobService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_MEDIA_URI, mediaUri.toString())
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun cancel(context: Context) {
            val intent = Intent(context, SubtitleJobService::class.java).apply {
                action = ACTION_CANCEL
            }
            context.startService(intent)
        }
    }
}
