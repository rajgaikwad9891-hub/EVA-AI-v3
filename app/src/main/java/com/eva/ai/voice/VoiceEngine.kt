package com.eva.ai.voice

import android.content.Context
import android.content.Intent
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume

sealed interface SttEvent {
    data class Partial(val text: String) : SttEvent
    data class Level(val value: Float) : SttEvent          // 0..1, drives the waveform
    data class Final(val text: String) : SttEvent
    /** [quiet] = nothing was said (errors 6/7); callers should not show an error notice for it. */
    data class Error(val code: Int, val message: String, val retryable: Boolean, val quiet: Boolean = false) : SttEvent
}

/**
 * Helpers shared by the in-app recognizer and the wake-word service.
 */
object SttSupport {
    /**
     * Whether the on-device (offline) pack for [lang] is installed.
     * true = installed, false = missing, null = unknown (Android < 13, or the check failed/timed out).
     */
    suspend fun offlineInstalled(ctx: Context, lang: String?): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) return null
        return try {
            withTimeoutOrNull(2500) { checkSupportApi33(ctx, lang ?: Locale.getDefault().toLanguageTag()) }
        } catch (e: Exception) {
            null
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private suspend fun checkSupportApi33(ctx: Context, tag: String): Boolean? {
        val rec = try { SpeechRecognizer.createSpeechRecognizer(ctx) } catch (e: Exception) { return null }
        return try {
            suspendCancellableCoroutine<Boolean?> { cont ->
                val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
                rec.checkRecognitionSupport(i, ContextCompat.getMainExecutor(ctx), object : RecognitionSupportCallback {
                    override fun onSupportResult(recognitionSupport: RecognitionSupport) {
                        val want = tag.substringBefore('-').lowercase()
                        val ok = recognitionSupport.installedOnDeviceLanguages.any { it.substringBefore('-').lowercase() == want }
                        if (cont.isActive) cont.resume(ok)
                    }
                    override fun onError(error: Int) { if (cont.isActive) cont.resume(null) }
                })
            }
        } catch (e: Exception) {
            null
        } finally {
            try { rec.cancel() } catch (_: Exception) {}
            try { rec.destroy() } catch (_: Exception) {}
        }
    }

    /**
     * Fallback chain used when a language is unavailable/unsupported (errors 12/13).
     * `null` means "no explicit language" (device default / auto detection).
     */
    fun languageChain(hint: String): List<String?> = when (hint) {
        "auto" -> listOf(null, "en-IN")
        "mr-IN", "gu-IN", "pa-IN" -> listOf(hint, "hi-IN", "en-IN")   // Indic: fall back to Hindi, then English
        "hi-IN" -> listOf("hi-IN", "en-IN")
        "en-IN" -> listOf("en-IN")
        "ru-RU", "es-ES" -> listOf(hint, "en-IN")
        else -> listOf(hint, "en-IN")
    }.distinct()

    fun isLanguageError(code: Int) =
        code == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED || code == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE

    /**
     * SpeechRecognizer.ERROR_SERVER_DISCONNECTED (API 31). Declared as a literal so the code compiles and
     * behaves the same on minSdk 26. It means the recognition service process died / unbound; the recognizer
     * instance is unusable afterwards and must be destroyed and re-created.
     */
    const val ERROR_SERVER_DISCONNECTED = 11
    const val MAX_DISCONNECT_RETRIES = 3

    /** 400 ms, 800 ms, 1.6 s, 3.2 s, capped at 5 s. [attempt] is zero-based. */
    fun disconnectBackoffMs(attempt: Int): Long = (400L shl attempt.coerceIn(0, 4)).coerceAtMost(5_000L)
}

/**
 * Speech-to-text via Android's SpeechRecognizer. Must be collected on the main thread.
 *
 * Language: in "auto" mode no fixed language is requested, so the system recognizer uses the device
 * default and, on Android 13+ recognizers that support it, language detection across the allowed list.
 *
 * Errors 12 (language not supported) and 13 (language unavailable) never reach the caller unless every
 * option is exhausted. Order tried, per language in [SttSupport.languageChain]:
 *   1. offline (only if requested AND the on-device pack is installed or unknown),
 *   2. online / default recognition (no EXTRA_PREFER_OFFLINE),
 * then the next language (mr-IN / gu-IN / pa-IN -> hi-IN -> en-IN; ru-RU / es-ES -> en-IN).
 * Error 11 (ERROR_SERVER_DISCONNECTED): the recognizer is destroyed, and the attempt is retried on a fresh instance up to
 * [SttSupport.MAX_DISCONNECT_RETRIES] times with backoff; only then is a retryable error surfaced to the caller.
 * Every attempt holds the [MicArbiter] lease; the recognizer is cancelled/destroyed before the lease is released
 * (250 ms teardown gap), whether the flow closes, errors or is cancelled.
 */
class SttEngine(private val ctx: Context) {
    val available: Boolean get() = SpeechRecognizer.isRecognitionAvailable(ctx)

    fun listen(langHint: String, preferOffline: Boolean): Flow<SttEvent> = flow {
        val chain = SttSupport.languageChain(langHint)
        var disconnects = 0
        for ((li, lang) in chain.withIndex()) {
            val lastLang = li == chain.lastIndex
            val tryOffline = preferOffline && SttSupport.offlineInstalled(ctx, lang) != false
            val modes = if (tryOffline) listOf(true, false) else listOf(false)
            for ((mi, offline) in modes.withIndex()) {
                val lastAttempt = lastLang && mi == modes.lastIndex
                while (true) {
                    var languageFailure = false
                    var disconnected = false
                    attempt(lang, offline).collect { ev ->
                        when {
                            ev is SttEvent.Error && SttSupport.isLanguageError(ev.code) && !lastAttempt -> languageFailure = true
                            // Error 11: swallow it and retry with a brand-new recognizer (see below).
                            ev is SttEvent.Error && ev.code == SttSupport.ERROR_SERVER_DISCONNECTED &&
                                disconnects < SttSupport.MAX_DISCONNECT_RETRIES -> disconnected = true
                            else -> emit(ev)
                        }
                    }
                    if (disconnected) {
                        // The attempt() flow has already destroyed the dead recognizer and released the MicArbiter
                        // lease (+250 ms gap). Back off a little more, then retry on a fresh instance.
                        delay(SttSupport.disconnectBackoffMs(disconnects))
                        disconnects++
                        continue
                    }
                    if (!languageFailure) return@flow
                    break
                }
            }
        }
    }

    private fun attempt(lang: String?, offline: Boolean): Flow<SttEvent> = callbackFlow {
        VoiceSessionGuard.awaitReadyAndBegin()
        // Only one recognizer may own the microphone at a time (VoiceScreen vs WakeWordService).
        val lease = MicArbiter.acquire(MicArbiter.OWNER_VOICE)
        var rec: SpeechRecognizer? = null
        // Destroy the recognizer FIRST, then release the lease so the 250 ms teardown gap starts after the real teardown.
        fun teardown() {
            rec?.let {
                try { it.cancel() } catch (_: Exception) {}
                try { it.destroy() } catch (_: Exception) {}
            }
            rec = null
            lease.release()
            VoiceSessionGuard.markEnded()
        }
        try {
            rec = SpeechRecognizer.createSpeechRecognizer(ctx)
            rec!!.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(p: Bundle?) { VoiceSessionGuard.markListening() }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rms: Float) { trySend(SttEvent.Level(((rms + 2f) / 12f).coerceIn(0f, 1f))) }
                override fun onBufferReceived(b: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(t: Int, p: Bundle?) {}
                override fun onPartialResults(b: Bundle?) {
                    b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let { trySend(SttEvent.Partial(it)) }
                }
                override fun onResults(b: Bundle?) {
                    val t = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                    if (t.isBlank()) trySend(errorFor(SpeechRecognizer.ERROR_NO_MATCH))
                    else trySend(SttEvent.Final(t))
                    close()
                }
                override fun onError(code: Int) { trySend(errorFor(code)); close() }
            })
            val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 4000L)
                if (offline) putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                if (lang != null) {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang)
                } else if (Build.VERSION.SDK_INT >= 33) {
                    putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
                    putStringArrayListExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_DETECTION_ALLOWED_LANGUAGES,
                        arrayListOf("en-IN", "hi-IN", "mr-IN", "pa-IN", "gu-IN", "ru-RU", "es-ES")
                    )
                }
            }
            rec!!.startListening(i)
        } catch (e: Exception) {
            trySend(errorFor(SpeechRecognizer.ERROR_CLIENT)); close()
        }
        awaitClose { teardown() }
    }

    companion object {
        fun errorFor(code: Int): SttEvent.Error = when (code) {
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                SttEvent.Error(code, "I didn't hear anything.", true, quiet = true)
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> SttEvent.Error(code, "Speech recognizer is busy.", true)
            SpeechRecognizer.ERROR_AUDIO -> SttEvent.Error(code, "Microphone problem.", true)
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> SttEvent.Error(code, "Microphone permission is needed.", false)
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER ->
                SttEvent.Error(code, "Speech service needs internet (or an offline language pack).", false)
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                SttEvent.Error(code, "Speech recognition isn't available for this language on this phone. Install the language pack in Google's speech settings.", false)
            SttSupport.ERROR_SERVER_DISCONNECTED ->
                SttEvent.Error(code, "The speech service disconnected. Please tap the mic and try again.", true)
            else -> SttEvent.Error(code, "Speech recognition error ($code).", false)
        }
    }
}

/** Text-to-speech with per-reply locale (taken from the [[LANG:xx]] tag Gemini returns). */
class TtsEngine(ctx: Context) {
    private val ready = CompletableDeferred<Boolean>()
    private val tts = TextToSpeech(ctx.applicationContext) { ready.complete(it == TextToSpeech.SUCCESS) }

    /** Returns a warning string if the requested voice is missing, otherwise null. */
    suspend fun speak(text: String, langTag: String?): String? {
        if (!ready.await()) return "Text-to-speech engine unavailable."
        var warn: String? = null
        val effectiveTag = langTag?.takeIf { it.isNotBlank() }
            ?: if (Regex("[\\u0900-\\u097F]").containsMatchIn(text)) "hi-IN" else null
        if (effectiveTag != null) {
            val loc = Locale.forLanguageTag(effectiveTag)
            val r = tts.setLanguage(loc)
            if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                warn = "No ${loc.displayLanguage} voice installed — install it in system Text-to-speech settings."
                tts.language = Locale.getDefault()
            }
        } else {
            tts.language = Locale.getDefault()
        }
        val clean = text.replace(Regex("[*_#`>]+"), "").take(3500)
        suspendCancellableCoroutine { cont ->
            val id = UUID.randomUUID().toString()
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(u: String?) {}
                override fun onDone(u: String?) { if (cont.isActive) cont.resume(Unit) }
                @Deprecated("Deprecated in Java") override fun onError(u: String?) { if (cont.isActive) cont.resume(Unit) }
                override fun onStop(u: String?, interrupted: Boolean) { if (cont.isActive) cont.resume(Unit) }
            })
            tts.speak(clean, TextToSpeech.QUEUE_FLUSH, null, id)
            cont.invokeOnCancellation { tts.stop() }
        }
        return warn
    }

    fun stop() { tts.stop() }
    fun shutdown() { tts.stop(); tts.shutdown() }
}

/** Matches "Hey EVA" in several scripts/spellings that recognizers commonly produce. */
object WakeWord {
    private val variants = listOf(
        "hey eva", "hey ava", "hey eve", "hay eva", "hey ewa", "a eva", "hey iva",
        "हे ईवा", "हे इवा", "हे एवा", "हेय ईवा", "हे ईवा", "હે ઇવા", "હે ઈવા", "хей ева", "эй ева", "hey iba",
        "ਹੇ ਈਵਾ", "oye eva"
    )
    fun matches(text: String): Boolean {
        val t = text.lowercase().replace(Regex("[^\\p{L}\\p{N} ]"), " ").replace(Regex("\\s+"), " ").trim()
        return variants.any { t.contains(it) }
    }
}
