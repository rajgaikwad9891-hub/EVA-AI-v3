package com.eva.ai.service

import android.Manifest
import android.app.NotificationManager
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
import com.eva.ai.voice.AecVoskWakeEngine
import com.eva.ai.voice.MicArbiter
import com.eva.ai.voice.SttSupport
import com.eva.ai.voice.VoskModelManager
import com.eva.ai.voice.VoskModelState
import com.eva.ai.voice.WakeWord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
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
 * "Hey EVA" background wake-word service.
 *
 * Dual-engine design:
 *  1. **Primary (Preferred): Offline Vosk + Hardware AEC ([AecVoskWakeEngine])** — used automatically whenever
 *     the offline Vosk model is installed via Settings. Runs 100% offline with zero recognizer beeps, zero
 *     Error 11/12/13 disconnects, and hardware Acoustic Echo Cancellation.
 *  2. **Automatic Fallback: Android [SpeechRecognizer] loop** — used seamlessly if the user hasn't downloaded
 *     the offline Vosk model yet, so "Hey EVA" works immediately without crashing.
 */
class WakeWordService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val voskEngine = AecVoskWakeEngine()

    private var rec: SpeechRecognizer? = null
    private var lease: MicArbiter.Lease? = null
    private var startJob: Job? = null
    private var micWatch: Job? = null
    private var modelWatch: Job? = null
    private var running = false
    private var voskFailedOnce = false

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
        VoskModelManager.refresh(this)
        val hasVosk = VoskModelManager.readyModelPath(this) != null
        val n = buildNotification(usingVosk = hasVosk)
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(NOTIF_ID, n)
        } catch (e: Exception) { stopSelf(); return START_NOT_STICKY }
        if (!running) {
            running = true
            voskFailedOnce = false
            watchAppMic()
            watchModelState()
            listenLoop()
        }
        return START_STICKY
    }

    private fun buildNotification(usingVosk: Boolean) = NotificationCompat.Builder(this, EvaApp.CH_WAKE)
        .setSmallIcon(android.R.drawable.ic_btn_speak_now)
        .setContentTitle("EVA is listening for “Hey EVA”")
        .setContentText(
            if (usingVosk) "Offline Vosk + Echo Cancellation active. Tap Stop to turn off."
            else "Microphone is active. Tap Stop to turn this off."
        )
        .setOngoing(true)
        .setContentIntent(PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        .addAction(0, "Stop", PendingIntent.getService(this, 1, Intent(this, WakeWordService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE))
        .build()

    private fun updateNotification(usingVosk: Boolean) {
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(usingVosk))
        } catch (_: Exception) {}
    }

    /** Yield the microphone the moment the app's voice screen wants it; resume once it is done. */
    private fun shouldPauseMic(): Boolean = WakeBus.appUsingMic.value || EvaAccessibilityService.pausedFlow.value

    private fun watchAppMic() {
        micWatch?.cancel()
        micWatch = scope.launch {
            combine(WakeBus.appUsingMic, EvaAccessibilityService.pausedFlow) { using, payGuard -> using || payGuard }
                .distinctUntilChanged()
                .drop(1)
                .collect { pause ->
                    if (!running) return@collect
                    if (pause) { main.removeCallbacksAndMessages(null); cleanup() }
                    else scheduleNext(600)
                }
        }
    }

    /** Automatically upgrade to offline Vosk + AEC the moment the model finishes downloading in Settings. */
    private fun watchModelState() {
        modelWatch?.cancel()
        modelWatch = scope.launch {
            VoskModelManager.state.drop(1).collect { st ->
                if (!running) return@collect
                if (st is VoskModelState.Ready) {
                    voskFailedOnce = false
                    updateNotification(usingVosk = true)
                    if (!WakeBus.appUsingMic.value) scheduleNext(300)
                } else if (st is VoskModelState.Missing) {
                    updateNotification(usingVosk = false)
                    if (!WakeBus.appUsingMic.value) scheduleNext(300)
                }
            }
        }
    }

    /**
     * Always stop Vosk / cancel + destroy SpeechRecognizer, THEN release the MicArbiter lease (which frees the mic
     * after its 250 ms teardown gap). Safe to call repeatedly.
     */
    private fun cleanup() {
        startJob?.cancel(); startJob = null
        voskEngine.stop()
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
        if (shouldPauseMic()) {
            scheduleNext(1500); return
        }

        // Primary path: 100% offline Vosk + Hardware AEC when the model is installed.
        val voskPath = if (!voskFailedOnce) VoskModelManager.readyModelPath(this) else null
        if (voskPath != null) {
            startVosk(voskPath)
            return
        }

        // Fallback path: Android SpeechRecognizer loop.
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            scheduleNext(1500); return
        }
        if (offlineMode == null) {
            scope.launch {
                val installed = SttSupport.offlineInstalled(this@WakeWordService, wakeLang)
                offlineMode = installed != false
                if (running) startRecognizer()
            }
            return
        }
        startRecognizer()
    }

    private fun startVosk(modelPath: String) {
        cleanup()
        if (!running) return
        startJob = scope.launch {
            val l = MicArbiter.acquire(MicArbiter.OWNER_WAKE)
            if (!running || shouldPauseMic()) { l.release(); scheduleNext(1_500); return@launch }
            lease = l
            updateNotification(usingVosk = true)
            voskEngine.start(
                scope = scope,
                modelPath = modelPath,
                onWake = { main.post { onWake() } },
                onFatalError = {
                    // Gracefully fall back to Android SpeechRecognizer if Vosk fails to initialize.
                    main.post {
                        voskFailedOnce = true
                        updateNotification(usingVosk = false)
                        cleanup()
                        scheduleNext(1_500)
                    }
                }
            )
        }
    }

    private fun startRecognizer() {
        cleanup()
        if (!running) return
        startJob = scope.launch {
            val l = MicArbiter.acquire(MicArbiter.OWNER_WAKE)
            if (!running || shouldPauseMic()) { l.release(); scheduleNext(1_500); return@launch }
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
                languageFailures = 0
                disconnects = 0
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
        cleanup()
        when {
            code == SttSupport.ERROR_SERVER_DISCONNECTED -> {
                val wait = SttSupport.disconnectBackoffMs(disconnects)
                disconnects++
                if (disconnects >= 4) offlineMode = null
                scheduleNext(wait)
            }
            SttSupport.isLanguageError(code) -> {
                languageFailures++
                when {
                    offlineMode == true -> { offlineMode = false; scheduleNext(1_500) }
                    wakeLang == null -> { wakeLang = "en-IN"; scheduleNext(1_500) }
                    else -> {
                        val backoff = (10_000L shl (languageFailures - 1).coerceIn(0, 2)).coerceAtMost(30_000L)
                        offlineMode = null
                        scheduleNext(backoff)
                    }
                }
            }
            code == SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> scheduleNext(2_500)
            code == SpeechRecognizer.ERROR_NETWORK || code == SpeechRecognizer.ERROR_NETWORK_TIMEOUT ||
                code == SpeechRecognizer.ERROR_SERVER -> scheduleNext(5_000)
            else -> { disconnects = 0; scheduleNext(600) }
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
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID + 1, n)
        }
        scheduleNext(6000)
    }

    override fun onDestroy() {
        running = false
        main.removeCallbacksAndMessages(null)
        micWatch?.cancel()
        modelWatch?.cancel()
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
