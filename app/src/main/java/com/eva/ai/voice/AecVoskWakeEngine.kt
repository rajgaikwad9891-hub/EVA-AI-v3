package com.eva.ai.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer

/**
 * 100% offline, zero-beep "Hey EVA" wake-word listener powered by Vosk grammar mode
 * and Android hardware Acoustic Echo Cancellation (AEC) + Noise Suppression.
 *
 * Uses [MediaRecorder.AudioSource.VOICE_COMMUNICATION] so the device's hardware AEC filters
 * out speaker/TTS audio cleanly, preventing EVA from triggering on her own voice.
 */
class AecVoskWakeEngine {
    @Volatile private var running = false
    @Volatile private var job: Job? = null
    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile var aecActive: Boolean = false
        private set

    @SuppressLint("MissingPermission")
    fun start(
        scope: CoroutineScope,
        modelPath: String,
        onWake: () -> Unit,
        onFatalError: (String) -> Unit
    ) {
        stop()
        running = true
        job = scope.launch(Dispatchers.IO) {
            var model: Model? = null
            var recognizer: Recognizer? = null
            var record: AudioRecord? = null
            var aec: AcousticEchoCanceler? = null
            var ns: NoiseSuppressor? = null
            var agc: AutomaticGainControl? = null

            try {
                try { LibVosk.setLogLevel(LogLevel.WARNINGS) } catch (_: Throwable) {}
                model = Model(modelPath)
                recognizer = Recognizer(model, SAMPLE_RATE.toFloat(), WAKE_GRAMMAR_JSON)

                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(4096)

                record = createAudioRecord(minBuf * 2) ?: run {
                    onFatalError("Could not initialize microphone for offline wake word.")
                    return@launch
                }
                audioRecord = record

                // Attach hardware audio effects on the active AudioRecord session.
                val sessionId = record.audioSessionId
                if (AcousticEchoCanceler.isAvailable()) {
                    aec = try { AcousticEchoCanceler.create(sessionId)?.apply { enabled = true } } catch (_: Exception) { null }
                }
                aecActive = aec?.enabled == true
                if (NoiseSuppressor.isAvailable()) {
                    ns = try { NoiseSuppressor.create(sessionId)?.apply { enabled = true } } catch (_: Exception) { null }
                }
                if (AutomaticGainControl.isAvailable()) {
                    agc = try { AutomaticGainControl.create(sessionId)?.apply { enabled = true } } catch (_: Exception) { null }
                }

                record.startRecording()
                val pcm = ShortArray(2048)
                var lastTriggerMs = 0L

                while (running && isActive) {
                    val read = record.read(pcm, 0, pcm.size)
                    if (read <= 0) {
                        if (read < 0) break
                        continue
                    }
                    val isFinal = recognizer.acceptWaveForm(pcm, read)
                    val heard = if (isFinal) {
                        extractField(recognizer.result, "text")
                    } else {
                        extractField(recognizer.partialResult, "partial")
                    }
                    if (heard.isNotEmpty() && WakeWord.matches(heard)) {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastTriggerMs >= DEBOUNCE_MS) {
                            lastTriggerMs = now
                            recognizer.reset()
                            onWake()
                            break
                        }
                    }
                }
            } catch (e: Throwable) {
                if (running) onFatalError(e.message ?: "Vosk wake engine error.")
            } finally {
                aecActive = false
                try { aec?.release() } catch (_: Exception) {}
                try { ns?.release() } catch (_: Exception) {}
                try { agc?.release() } catch (_: Exception) {}
                try { record?.stop() } catch (_: Exception) {}
                try { record?.release() } catch (_: Exception) {}
                if (audioRecord === record) audioRecord = null
                try { recognizer?.close() } catch (_: Exception) {}
                try { model?.close() } catch (_: Exception) {}
            }
        }
    }

    fun stop() {
        running = false
        try { audioRecord?.stop() } catch (_: Exception) {}
        job?.cancel()
        job = null
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(bufferBytes: Int): AudioRecord? {
        // VOICE_COMMUNICATION activates hardware AEC on Android; fall back to VOICE_RECOGNITION if an OEM rejects it.
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC
        )
        for (src in sources) {
            val rec = try {
                AudioRecord(
                    src,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferBytes
                )
            } catch (_: Exception) {
                null
            }
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) return rec
            try { rec?.release() } catch (_: Exception) {}
        }
        return null
    }

    private fun extractField(json: String?, key: String): String {
        if (json.isNullOrBlank()) return ""
        return try { JSONObject(json).optString(key, "").trim() } catch (_: Exception) { "" }
    }

    companion object {
        private const val SAMPLE_RATE = 16_000
        private const val DEBOUNCE_MS = 2_000L
        private const val WAKE_GRAMMAR_JSON =
            """["hey eva","ok eva","hello eva","hey ava","hey eve","hay eva","eva","[unk]"]"""
    }
}
