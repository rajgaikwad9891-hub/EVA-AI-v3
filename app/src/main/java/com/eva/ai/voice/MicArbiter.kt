package com.eva.ai.voice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-wide microphone lock shared by [SttEngine] (VoiceScreen) and WakeWordService.
 *
 * Android's SpeechRecognizer backends (Google app) tolerate exactly one live client per process; starting a
 * second recognizer while the first is still being torn down is what produces errors 8 (busy), 5 and 11
 * (server disconnected). Everyone who wants the mic therefore takes this lock first.
 *
 * The lock is NOT released the moment a holder calls [Lease.release]; it is released [TEARDOWN_GAP_MS]
 * later, so the recognizer service has time to actually free the audio source before the next owner starts.
 *
 * Usage: acquire -> create recognizer -> ... -> cancel()/destroy() recognizer -> lease.release().
 * (Always destroy the recognizer BEFORE releasing, so the gap is counted from the real teardown.)
 */
object MicArbiter {
    const val TEARDOWN_GAP_MS = 250L
    const val OWNER_VOICE = "voice"
    const val OWNER_WAKE = "wake"

    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Who currently holds (or is still tearing down) the microphone; for diagnostics only. */
    @Volatile var currentOwner: String? = null
        private set

    class Lease internal constructor(val owner: String) {
        private val released = AtomicBoolean(false)
        /** Idempotent and non-blocking; the underlying lock frees after [TEARDOWN_GAP_MS]. */
        fun release() {
            if (released.compareAndSet(false, true)) unlockAfterGap()
        }
    }

    /** Suspends (cancellably) until the microphone is free. */
    suspend fun acquire(owner: String): Lease {
        mutex.lock()
        currentOwner = owner
        return Lease(owner)
    }

    /** Convenience for suspend code that owns the mic for the duration of [block]. */
    suspend fun <T> withMic(owner: String, block: suspend () -> T): T {
        val lease = acquire(owner)
        try {
            return block()
        } finally {
            lease.release()
        }
    }

    private fun unlockAfterGap() {
        scope.launch {
            delay(TEARDOWN_GAP_MS)
            currentOwner = null
            mutex.unlock()
        }
    }
}
