package com.eva.ai.service

import android.Manifest
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.eva.ai.EvaApp
import com.eva.ai.MainActivity
import com.eva.ai.voice.MicArbiter
import com.eva.ai.voice.SttSupport
import com.eva.ai.voice.WakeWord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Process-wide signals between the service and the UI. */
object WakeBus {
    /** Emits when "Hey EVA" was heard while the app is in the foreground. */
    val triggers = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** True while the app's own voice screen is using the microphone, so the service pauses. */
    val appUsingMic = MutableStateFlow(false)
    val appVisible = MutableStateFlow(false)
    /** Phone control asks MainActivity to move EVA behind the app the user wants to act on. */
    val stepAside = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
}

/**
 * "Hey EVA" detection. This is NOT a hardware/low-power keyword engine: it restarts Android's
 * SpeechRecognizer in a loop and checks the transcript for the phrase. It works, but it uses more
 * battery than a dedicated engine (e.g. Porcupine), may produce a recognizer sound on some phones,
 * and Android only lets a microphone foreground service start while the app is visible.
 * When the screen is off/another app is open, detection opens a notification (full-screen intent where
 * the OS allows it) instead of forcibly launching the app, as Android 10+ forbids background activity starts.
 *
 * Language-error handling (errors 12 / 13):
 *  - EXTRA_PREFER_OFFLINE is only requested when the on-device pack is installed (checked via
 *    checkRecognitionSupport() on Android 13+; unknown on older versions, where it is tried once).
 *  - On 12/13 the service first drops offline mode, then falls back to "en-IN" (the wake phrase is English),
 *    then backs off exponentially (10 s, 20 s, 30 s cap) instead of retrying every few hundred ms.
 *  - Every recognizer instance is cancel()ed and destroy()ed on every path.
 *
 * Error 11 (ERROR_SERVER_DISCONNECTED): the recognition service process died. The dead recognizer is destroyed
 * immediately and a fresh one is created after an exponential backoff (0.4 s ... 5 s), never in a tight loop.
 *
 * Microphone sharing: every listening session holds a [MicArbiter] lease (with a 250 ms teardown gap). When the
 * app's voice screen starts ([WakeBus.appUsingMic] = true) this service drops its session right away so the
 * app does not have to wait for a recognition timeout, and it resumes shortly after the app is done.
 */
class WakeWordService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var rec: SpeechRecognizer? = null
    private var lease: MicArbiter.Lease? = null
    private var startJob: Job? = null
    private var micWatch: Job? = null
    private var running = false

    /** null = not decided yet; true = ask for offline recognition; false = default/online recognition. */
    private var offlineMode: Boolean? = null
    /** null = device default language; set to "en-IN" after the default language failed with 12/13. */
    private var wakeLang: String? = null
    private var languageFailures = 0
    private var disconnects = 0

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stopSelf(); return START_NOT_STICKY
        }
        val stop = PendingIntent.getService(this, 1, Intent(this, WakeWordService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, EvaApp.CH_WAKE)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("EVA is listening for “Hey EVA”")
            .setContentText("Microphone is active. Tap Stop to turn this off.")
            .setOngoing(true).setContentIntent(open)
            .addAction(0, "Stop", stop).build()
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(NOTIF_ID, n)
        } catch (e: Exception) { stopSelf(); return START_NOT_STICKY }
        if (!running) { running = true; watchAppMic(); listenLoop() }
        return START_STICKY
    }

    /** Yield the microphone the moment the app's voice screen wants it; resume once it is done. */
    private fun watchAppMic() {
        micWatch?.cancel()
        micWatch = scope.launch {
            WakeBus.appUsingMic.drop(1).collect { using ->
                if (!running) return@collect
                if (using) { main.removeCallbacksAndMessages(null); cleanup() }
                else scheduleNext(600)
            }
        }
    }

    /**
     * Always cancel + destroy the recognizer, THEN release the MicArbiter lease (which frees the mic after its
     * 250 ms teardown gap). Safe to call repeatedly.
     */
    private fun cleanup() {
        startJob?.cancel(); startJob = null
        val r = rec
        rec = null
        if (r != null) {
            try { r.cancel() } catch (_: Exception) {}
            try { r.destroy() } catch (_: Exception) {}
        }
        lease?.release(); lease = null
    }

    /** Releases the recognizer, waits [delayMs], then listens again. */
    private fun scheduleNext(delayMs: Long) {
        main.removeCallbacksAndMessages(null)
        main.postDelayed({ cleanup(); listenLoop() }, delayMs)
    }

    private fun listenLoop() {
        if (!running) return
        if (WakeBus.appUsingMic.value || !SpeechRecognizer.isRecognitionAvailable(this)) {
            scheduleNext(1500); return
        }
        if (offlineMode == null) {
            // Decide once whether an offline pack exists; never force offline blindly.
            scope.launch {
                val installed = SttSupport.offlineInstalled(this@WakeWordService, wakeLang)
                offlineMode = installed != false      // false only if we KNOW the pack is missing
                if (running) startRecognizer()
            }
            return
        }
        startRecognizer()
    }

    private fun startRecognizer() {
        cleanup()
        if (!running) return
        startJob = scope.launch {
            val l = MicArbiter.acquire(MicArbiter.OWNER_WAKE)   // waits while the app's VoiceScreen owns the mic
            if (!running || WakeBus.appUsingMic.value) { l.release(); scheduleNext(1_500); return@launch }
            lease = l
            beginRecognition()
        }
    }

    private fun beginRecognition() {
        val r = try { SpeechRecognizer.createSpeechRecognizer(this) } catch (e: Exception) { scheduleNext(10_000); return }
        rec = r
        r.setRecognitionListener(object : RecognitionListener {
            private fun check(b: Bundle?): Boolean {
                val t = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: return false
                if (WakeWord.matches(t)) { onWake(); return true }
                return false
            }
            override fun onPartialResults(b: Bundle?) { check(b) }
            override fun onResults(b: Bundle?) {
                languageFailures = 0            // recognition worked, so the language is fine
                disconnects = 0                 // ...and so is the recognition service
                if (!check(b)) { cleanup(); scheduleNext(400) }
            }
            override fun onError(code: Int) { handleError(code) }
            override fun onReadyForSpeech(p: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(t: Int, p: Bundle?) {}
        })
        try {
            r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                wakeLang?.let {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, it)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, it)
                }
                if (offlineMode == true) putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            })
        } catch (e: Exception) {
            scheduleNext(10_000)
        }
    }

    private fun handleError(code: Int) {
        cleanup()   // free the (possibly dead) recognizer and the mic lease right away
        when {
            code == SttSupport.ERROR_SERVER_DISCONNECTED -> {
                // Error 11: the speech service process went away. Fresh recognizer after an exponential backoff.
                val wait = SttSupport.disconnectBackoffMs(disconnects)
                disconnects++
                if (disconnects >= 4) offlineMode = null   // re-evaluate offline packs once the service is back
                scheduleNext(wait)
            }
            SttSupport.isLanguageError(code) -> {
                languageFailures++
                when {
                    offlineMode == true -> { offlineMode = false; scheduleNext(1_500) }          // 1) drop offline mode
                    wakeLang == null -> { wakeLang = "en-IN"; scheduleNext(1_500) }               // 2) English fallback
                    else -> {                                                                      // 3) exponential backoff
                        val backoff = (10_000L shl (languageFailures - 1).coerceIn(0, 2)).coerceAtMost(30_000L)
                        offlineMode = null                                                         // re-check packs later
                        scheduleNext(backoff)
                    }
                }
            }
            code == SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> scheduleNext(2_500)
            code == SpeechRecognizer.ERROR_NETWORK || code == SpeechRecognizer.ERROR_NETWORK_TIMEOUT ||
                code == SpeechRecognizer.ERROR_SERVER -> scheduleNext(5_000)
            else -> { disconnects = 0; scheduleNext(600) } // silence / no match: normal for a wake-word loop
        }
    }

    private fun onWake() {
        cleanup()
        if (WakeBus.appVisible.value) {
            WakeBus.triggers.tryEmit(Unit)
        } else {
            val i = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_OPEN_VOICE, true)
            val pi = PendingIntent.getActivity(this, 3, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val n = NotificationCompat.Builder(this, EvaApp.CH_WAKE_ALERT)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("EVA heard “Hey EVA”")
                .setContentText("Tap to start talking.")
                .setPriority(NotificationCompat.PRIORITY_HIGH).setCategory(NotificationCompat.CATEGORY_CALL)
                .setFullScreenIntent(pi, true).setContentIntent(pi).setAutoCancel(true).build()
            getSystemService(android.app.NotificationManager::class.java).notify(NOTIF_ID + 1, n)
        }
        scheduleNext(6000) // resume after the app has had time to take the mic
    }

    override fun onDestroy() {
        running = false
        main.removeCallbacksAndMessages(null)
        micWatch?.cancel()
        cleanup()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.eva.ai.STOP_WAKE"
        private const val NOTIF_ID = 4201

        fun start(ctx: Context) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, WakeWordService::class.java))
        }
        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, WakeWordService::class.java)) }
    }
}
