package com.eva.ai.voice

import android.os.SystemClock
import android.speech.SpeechRecognizer
import kotlinx.coroutines.delay

enum class SttSessionState {
    IDLE,
    STARTING,
    LISTENING,
    COOLDOWN,
    STOPPING
}

object VoiceSessionGuard {
    const val MIN_START_COOLDOWN_MS = 650L
    const val POST_NAV_SETTLE_MS = 950L
    const val POST_UI_SETTLE_MS = 450L

    private val lock = Any()

    @Volatile
    var state: SttSessionState = SttSessionState.IDLE
        private set

    @Volatile
    private var lastEndedMs: Long = 0L

    suspend fun awaitReadyAndBegin() {
        val waitMs = synchronized(lock) {
            val elapsed = SystemClock.elapsedRealtime() - lastEndedMs
            val rem = if (lastEndedMs == 0L) 0L else (MIN_START_COOLDOWN_MS - elapsed).coerceAtLeast(0L)
            state = if (rem > 0L) SttSessionState.COOLDOWN else SttSessionState.STARTING
            rem
        }
        if (waitMs > 0L) delay(waitMs)
        synchronized(lock) {
            state = SttSessionState.STARTING
        }
    }

    fun markListening() {
        synchronized(lock) {
            if (state == SttSessionState.STARTING || state == SttSessionState.COOLDOWN) {
                state = SttSessionState.LISTENING
            }
        }
    }

    fun markEnded() {
        synchronized(lock) {
            lastEndedMs = SystemClock.elapsedRealtime()
            if (state != SttSessionState.STOPPING) {
                state = SttSessionState.IDLE
            }
        }
    }

    fun requestStop() {
        synchronized(lock) {
            lastEndedMs = SystemClock.elapsedRealtime()
            state = SttSessionState.STOPPING
        }
    }

    fun markStopped() = requestStop()

    fun clearStop() {
        synchronized(lock) {
            if (state == SttSessionState.STOPPING) {
                state = SttSessionState.IDLE
            }
        }
    }

    fun nextRetryDelayMs(
        errorCode: Int,
        retryable: Boolean,
        quiet: Boolean,
        attemptIndex: Int,
        conversation: Boolean,
        carMode: Boolean,
        handsFree: Boolean
    ): Long? {
        if (!retryable || state == SttSessionState.STOPPING) return null

        if (quiet || errorCode == SpeechRecognizer.ERROR_NO_MATCH || errorCode == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
            if (!handsFree && !carMode) return null
            return when (attemptIndex) {
                0 -> 1_800L
                1 -> 3_200L
                else -> null
            }
        }

        if (errorCode == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || errorCode == SpeechRecognizer.ERROR_AUDIO) {
            return if (attemptIndex == 0 && (conversation || carMode || handsFree)) 1_200L else null
        }

        return null
    }

    fun postNavigationDelayMs(actionType: String): Long = when {
        actionType in LAUNCH_SETTLE_TYPES -> POST_NAV_SETTLE_MS
        actionType.startsWith("ui_") -> POST_UI_SETTLE_MS
        else -> 0L
    }

    fun shouldReopenMicAfterAction(
        actionType: String,
        spoken: Boolean,
        conversation: Boolean,
        carMode: Boolean,
        handsFree: Boolean,
        overlayEnabled: Boolean = false
    ): Boolean {
        if (!spoken) return false
        if (carMode || handsFree) return true
        if (actionType in LAUNCH_SETTLE_TYPES && !overlayEnabled) return false
        return conversation
    }

    private val LAUNCH_SETTLE_TYPES = setOf(
        "open_app", "youtube", "web_search", "open_url", "open_settings", "web", "map", "navigate"
    )
}
