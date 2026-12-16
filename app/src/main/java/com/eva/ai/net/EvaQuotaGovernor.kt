package com.eva.ai.net

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class RequestDiagnosticRecord(
    val timestampMs: Long,
    val caller: CallerSource,
    val priority: RequestPriority,
    val modelId: String,
    val endpointPath: String,
    val hadGrounding: Boolean,
    val toolCount: Int,
    val estimatedInputTokens: Int,
    val httpCode: Int,
    val classification: String,
    val quotaId: String?,
    val recoveryAction: String
)

data class ModelCooldownInfo(
    val modelId: String,
    val cooldownUntilMs: Long,
    val reason: String
)

/**
 * App-wide singleton coordinating ALL Gemini requests across EVA-AI:
 * VoiceScreen, ChatScreen, EvaFloatingOverlayService, ScreenAgent, Memory extraction, and MorningBriefingWorker.
 *
 * Guarantees:
 * 1. Foreground voice/chat requests always preempt background batch tasks.
 * 2. Sliding-window RPM & estimated TPM pacing prevents self-inflicted burst 429s.
 * 3. Per-model & grounding circuit breakers route around exhausted/zero-quota targets immediately.
 * 4. Exposes a 20-entry diagnostic ring buffer via diagnosticsFlow for SettingsScreens.
 */
object EvaQuotaGovernor {

    private const val WINDOW_MS = 60_000L
    private const val MAX_DIAGNOSTIC_ENTRIES = 20

    // Conservative Free Tier defaults (leave safety headroom for Google's rolling window)
    private const val FREE_MAX_RPM = 10
    private const val FREE_MIN_GAP_MS = 1_500L
    private const val FREE_MAX_ESTIMATED_TPM = 180_000
    private const val FOREGROUND_COOLDOWN_FOR_BACKGROUND_MS = 10_000L

    // Paid Tier relaxed pacing
    private const val PAID_MAX_RPM = 60
    private const val PAID_MIN_GAP_MS = 200L
    private const val PAID_MAX_ESTIMATED_TPM = 1_500_000

    private val paceMutex = Mutex()
    private val requestLog = ArrayDeque<Pair<Long, Int>>() // (timestampMs, estimatedTokens)
    private var lastRequestTimestampMs: Long = 0L

    private val activeForegroundCount = AtomicInteger(0)
    private val lastForegroundFinishedMs = AtomicLong(0L)

    // Grounding cooldown when Free Tier rejects google_search with 429 limit: 0
    private val groundingDisabledUntilMs = AtomicLong(0L)

    // Per-model circuit breaker table
    private val modelCooldowns = ConcurrentHashMap<String, ModelCooldownInfo>()

    // Ring buffer for Settings -> API Diagnostics UI
    private val diagnosticsLock = Any()
    private val diagnosticsRing = ArrayDeque<RequestDiagnosticRecord>(MAX_DIAGNOSTIC_ENTRIES)
    private val _diagnosticsFlow = MutableStateFlow<List<RequestDiagnosticRecord>>(emptyList())
    val diagnosticsFlow: StateFlow<List<RequestDiagnosticRecord>> = _diagnosticsFlow.asStateFlow()

    fun isGroundingTemporarilyDisabled(nowMs: Long = System.currentTimeMillis()): Boolean {
        return nowMs < groundingDisabledUntilMs.get()
    }

    fun tripGroundingBreaker(durationMs: Long = 6 * 60 * 60 * 1_000L) {
        groundingDisabledUntilMs.set(System.currentTimeMillis() + durationMs)
    }

    fun resetBreakers() {
        modelCooldowns.clear()
        groundingDisabledUntilMs.set(0L)
    }

    fun tripModelBreaker(modelId: String, durationMs: Long, reason: String) {
        val clean = GeminiModelRegistry.normalizeModelId(modelId)
        val until = System.currentTimeMillis() + durationMs
        modelCooldowns[clean] = ModelCooldownInfo(clean, until, reason)
    }

    fun isModelInCooldown(modelId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val clean = GeminiModelRegistry.normalizeModelId(modelId)
        val info = modelCooldowns[clean] ?: return false
        if (nowMs >= info.cooldownUntilMs) {
            modelCooldowns.remove(clean)
            return false
        }
        return true
    }

    /**
     * Filters out models whose circuit breaker is open.
     * If every model in the chain is cooling down, returns the one closest to expiry as last resort.
     */
    fun pickAvailableModels(preferredChain: List<String>): List<String> {
        val now = System.currentTimeMillis()
        val healthy = preferredChain.filter { !isModelInCooldown(it, now) }
        if (healthy.isNotEmpty()) return healthy

        val soonest = preferredChain.minByOrNull { modelId ->
            modelCooldowns[GeminiModelRegistry.normalizeModelId(modelId)]?.cooldownUntilMs ?: 0L
        }
        return listOfNotNull(soonest)
    }

    /**
     * Fast non-blocking check for WorkManager / background memory workers before spending quota.
     */
    fun canRunBackgroundNow(tier: QuotaTierProfile): Boolean {
        if (activeForegroundCount.get() > 0) return false
        val sinceFg = System.currentTimeMillis() - lastForegroundFinishedMs.get()
        if (tier == QuotaTierProfile.FREE_TIER && sinceFg < FOREGROUND_COOLDOWN_FOR_BACKGROUND_MS) {
            return false
        }
        return true
    }

    /**
     * Executes [block] under centralized priority & RPM/TPM pacing governance.
     * Returns null ONLY if [priority] == BACKGROUND_BATCH and [skipIfBusy] == true while foreground is active.
     */
    suspend fun <T> withPermit(
        priority: RequestPriority,
        tier: QuotaTierProfile,
        estimatedTokens: Int,
        skipIfBusy: Boolean = false,
        onWaitStatus: (suspend (String) -> Unit)? = null,
        block: suspend () -> T
    ): T? {
        if (priority == RequestPriority.BACKGROUND_BATCH) {
            if (skipIfBusy && !canRunBackgroundNow(tier)) {
                return null
            }
            while (!canRunBackgroundNow(tier)) {
                delay(1_000L)
            }
        } else {
            activeForegroundCount.incrementAndGet()
        }

        try {
            reservePaceSlot(tier, estimatedTokens, onWaitStatus)
            return block()
        } finally {
            if (priority == RequestPriority.FOREGROUND_INTERACTIVE) {
                activeForegroundCount.decrementAndGet()
                lastForegroundFinishedMs.set(System.currentTimeMillis())
            }
        }
    }

    private suspend fun reservePaceSlot(
        tier: QuotaTierProfile,
        estimatedTokens: Int,
        onWaitStatus: (suspend (String) -> Unit)?
    ) {
        val maxRpm = if (tier == QuotaTierProfile.FREE_TIER) FREE_MAX_RPM else PAID_MAX_RPM
        val minGapMs = if (tier == QuotaTierProfile.FREE_TIER) FREE_MIN_GAP_MS else PAID_MIN_GAP_MS
        val maxTpm = if (tier == QuotaTierProfile.FREE_TIER) FREE_MAX_ESTIMATED_TPM else PAID_MAX_ESTIMATED_TPM

        while (true) {
            val waitMs: Long = paceMutex.withLock {
                val now = System.currentTimeMillis()
                while (requestLog.isNotEmpty() && now - requestLog.first().first >= WINDOW_MS) {
                    requestLog.removeFirst()
                }

                val gapRemaining = (lastRequestTimestampMs + minGapMs) - now
                val currentRpm = requestLog.size
                val currentTpm = requestLog.sumOf { it.second }

                when {
                    gapRemaining > 0L -> gapRemaining
                    currentRpm >= maxRpm -> {
                        val oldestTs = requestLog.first().first
                        (oldestTs + WINDOW_MS - now).coerceAtLeast(500L)
                    }
                    requestLog.isNotEmpty() && (currentTpm + estimatedTokens > maxTpm) -> {
                        val oldestTs = requestLog.first().first
                        (oldestTs + WINDOW_MS - now).coerceAtLeast(1_000L)
                    }
                    else -> {
                        requestLog.addLast(now to estimatedTokens.coerceAtLeast(1))
                        lastRequestTimestampMs = now
                        0L
                    }
                }
            }

            if (waitMs <= 0L) return
            val waitSec = ((waitMs + 999L) / 1_000L).coerceAtLeast(1L)
            onWaitStatus?.invoke("Pacing Free Tier quota (${waitSec}s)...")
            delay(waitMs)
        }
    }

    fun recordDiagnostic(record: RequestDiagnosticRecord) {
        synchronized(diagnosticsLock) {
            if (diagnosticsRing.size >= MAX_DIAGNOSTIC_ENTRIES) {
                diagnosticsRing.removeFirst()
            }
            diagnosticsRing.addLast(record)
            _diagnosticsFlow.value = diagnosticsRing.toList().reversed()
        }
    }
}