package com.eva.ai.net

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * 1) Jetpack DataStore Preferences migration & sanitization helper for SettingsStore.kt.
 * Uses androidx.datastore.preferences.core.* exclusively (no SharedPreferences).
 *
 * Pass your existing Preferences.Key instances if SettingsStore.kt already defines custom key names.
 */
object SettingsStoreQuotaMigration {
    val DEFAULT_KEY_GEMINI_MODEL: Preferences.Key<String> = stringPreferencesKey("gemini_model")
    val DEFAULT_KEY_QUOTA_TIER: Preferences.Key<String> = stringPreferencesKey("gemini_quota_tier")
    val DEFAULT_KEY_GROUNDING: Preferences.Key<Boolean> = booleanPreferencesKey("enable_google_search_grounding")

    fun quotaTierFlow(
        dataStore: DataStore<Preferences>,
        tierKey: Preferences.Key<String> = DEFAULT_KEY_QUOTA_TIER
    ): Flow<QuotaTierProfile> = dataStore.data.map { prefs ->
        parseTier(prefs[tierKey])
    }

    fun safeSelectedModelFlow(
        dataStore: DataStore<Preferences>,
        modelKey: Preferences.Key<String> = DEFAULT_KEY_GEMINI_MODEL,
        tierKey: Preferences.Key<String> = DEFAULT_KEY_QUOTA_TIER
    ): Flow<String> = dataStore.data.map { prefs ->
        val tier = parseTier(prefs[tierKey])
        GeminiModelRegistry.sanitizeModelForTier(prefs[modelKey], tier)
    }

    /**
     * Free Tier defaults Google Search grounding to OFF to prevent instant HTTP 429 (limit: 0).
     */
    fun googleSearchEnabledFlow(
        dataStore: DataStore<Preferences>,
        groundingKey: Preferences.Key<Boolean> = DEFAULT_KEY_GROUNDING,
        tierKey: Preferences.Key<String> = DEFAULT_KEY_QUOTA_TIER
    ): Flow<Boolean> = dataStore.data.map { prefs ->
        val tier = parseTier(prefs[tierKey])
        val defaultVal = (tier == QuotaTierProfile.PAID_TIER)
        prefs[groundingKey] ?: defaultVal
    }

    /**
     * Call once on app startup (e.g. from Application.onCreate or ServiceLocator init)
     * to migrate stale deprecated/paid models in DataStore to gemini-3.5-flash-lite.
     */
    suspend fun sanitizeOnStartup(
        dataStore: DataStore<Preferences>,
        modelKey: Preferences.Key<String> = DEFAULT_KEY_GEMINI_MODEL,
        tierKey: Preferences.Key<String> = DEFAULT_KEY_QUOTA_TIER,
        groundingKey: Preferences.Key<Boolean> = DEFAULT_KEY_GROUNDING
    ) {
        dataStore.edit { prefs ->
            val tier = parseTier(prefs[tierKey])
            val currentModel = prefs[modelKey]
            val safeModel = GeminiModelRegistry.sanitizeModelForTier(currentModel, tier)
            if (currentModel != safeModel) {
                prefs[modelKey] = safeModel
            }
            if (prefs[groundingKey] == null) {
                prefs[groundingKey] = (tier == QuotaTierProfile.PAID_TIER)
            }
        }
    }

    suspend fun setQuotaTier(
        dataStore: DataStore<Preferences>,
        newTier: QuotaTierProfile,
        modelKey: Preferences.Key<String> = DEFAULT_KEY_GEMINI_MODEL,
        tierKey: Preferences.Key<String> = DEFAULT_KEY_QUOTA_TIER,
        groundingKey: Preferences.Key<Boolean> = DEFAULT_KEY_GROUNDING
    ) {
        dataStore.edit { prefs ->
            prefs[tierKey] = newTier.name
            prefs[modelKey] = GeminiModelRegistry.sanitizeModelForTier(prefs[modelKey], newTier)
            if (newTier == QuotaTierProfile.FREE_TIER) {
                prefs[groundingKey] = false
            }
        }
        EvaQuotaGovernor.resetBreakers()
    }

    private fun parseTier(raw: String?): QuotaTierProfile {
        return runCatching { QuotaTierProfile.valueOf(raw ?: QuotaTierProfile.FREE_TIER.name) }
            .getOrDefault(QuotaTierProfile.FREE_TIER)
    }
}

/**
 * 2) Single-flight voice/chat turn coordinator + optional Groq backup + debounced batched memory sync.
 * Wire into AssistantViewModel.kt to prevent:
 * - Overlapping concurrent streams from Wake Word + Floating Overlay Orb + rapid taps.
 * - Per-turn secondary memory extraction calls doubling Free Tier RPM usage.
 */
class AssistantTurnCoordinator(
    private val scope: CoroutineScope,
    private val geminiClient: GeminiClient
) {
    private var activeInteractiveJob: Job? = null
    private var pendingMemoryJob: Job? = null
    private val pendingMemoryBuffer = mutableListOf<Turn>()

    companion object {
        private const val MEMORY_BATCH_TURN_THRESHOLD = 5
        private const val MEMORY_IDLE_DEBOUNCE_MS = 60_000L
    }

    fun submitTurn(
        apiKey: String,
        model: String,
        systemPrompt: String,
        turns: List<Turn>,
        grounding: Boolean,
        tier: QuotaTierProfile = QuotaTierProfile.FREE_TIER,
        caller: CallerSource = CallerSource.VOICE_ORB,
        groqBackupKey: String? = null,
        groqModel: String = GeminiModelRegistry.DEFAULT_GROQ_MODEL,
        onStatus: (String) -> Unit = {},
        onChunk: (Chunk) -> Unit,
        onComplete: (fullText: String, usedGroqBackup: Boolean) -> Unit,
        onError: (GeminiException) -> Unit,
        onMemoryExtracted: (suspend (String) -> Unit)? = null
    ) {
        // Cancel any superseded voice/chat stream before opening a new one
        activeInteractiveJob?.cancel()

        activeInteractiveJob = scope.launch {
            val fullText = StringBuilder()
            try {
                geminiClient.stream(
                    apiKey = apiKey,
                    model = model,
                    systemPrompt = systemPrompt,
                    turns = turns,
                    grounding = grounding,
                    tier = tier,
                    caller = caller,
                    priority = RequestPriority.FOREGROUND_INTERACTIVE,
                    onStatus = onStatus
                ).collect { chunk ->
                    fullText.append(chunk.text)
                    onChunk(chunk)
                }

                val answer = fullText.toString()
                onComplete(answer, false)

                val latestUser = turns.lastOrNull {
                    ContextBudgetManager.normalizeGeminiRole(it.role) == "user"
                }?.text.orEmpty()
                if (onMemoryExtracted != null && latestUser.isNotBlank() && answer.isNotBlank()) {
                    enqueueDeferredMemoryExtraction(
                        apiKey = apiKey,
                        tier = tier,
                        userText = latestUser,
                        assistantText = answer,
                        onMemoryExtracted = onMemoryExtracted
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (ge: GeminiException) {
                val backupKey = groqBackupKey?.trim().orEmpty()
                if (backupKey.isNotEmpty() && fullText.isEmpty()) {
                    onStatus("Switching to Groq backup...")
                    try {
                        val groqText = StringBuilder()
                        geminiClient.streamGroq(
                            apiKey = backupKey,
                            model = groqModel,
                            systemPrompt = systemPrompt,
                            turns = turns
                        ).collect { chunk ->
                            groqText.append(chunk.text)
                            onChunk(chunk)
                        }
                        onComplete(groqText.toString(), true)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (groqErr: GeminiException) {
                        onError(groqErr)
                    }
                } else {
                    onError(ge)
                }
            }
        }
    }

    fun cancelActiveTurn() {
        activeInteractiveJob?.cancel()
        activeInteractiveJob = null
    }

    /**
     * Never fire a second Gemini call immediately after every voice turn.
     * Batches locally and flushes at most once every 5 turns OR after 60s idle in BACKGROUND_BATCH lane.
     */
    private fun enqueueDeferredMemoryExtraction(
        apiKey: String,
        tier: QuotaTierProfile,
        userText: String,
        assistantText: String,
        onMemoryExtracted: suspend (String) -> Unit
    ) {
        pendingMemoryBuffer.add(Turn(role = "user", text = userText.take(300)))
        pendingMemoryBuffer.add(Turn(role = "model", text = assistantText.take(300)))

        pendingMemoryJob?.cancel()
        val shouldFlushSooner = pendingMemoryBuffer.size >= MEMORY_BATCH_TURN_THRESHOLD * 2
        val delayMs = if (shouldFlushSooner) 15_000L else MEMORY_IDLE_DEBOUNCE_MS

        pendingMemoryJob = scope.launch {
            delay(delayMs)
            if (!EvaQuotaGovernor.canRunBackgroundNow(tier)) return@launch

            val snapshot = pendingMemoryBuffer.toList()
            pendingMemoryBuffer.clear()
            val transcript = snapshot.joinToString("\n") { "${it.role}: ${it.text}" }

            try {
                val extracted = StringBuilder()
                geminiClient.stream(
                    apiKey = apiKey,
                    model = GeminiModelRegistry.PRIMARY_FREE_MODEL,
                    systemPrompt = "Extract at most 3 concise factual user preferences/memories as bullet points. Reply NONE if none.",
                    turns = listOf(Turn(role = "user", text = transcript)),
                    grounding = false,
                    tier = tier,
                    caller = CallerSource.MEMORY_EXTRACTION,
                    priority = RequestPriority.BACKGROUND_BATCH,
                    skipIfBackgroundBusy = true
                ).collect { chunk ->
                    extracted.append(chunk.text)
                }
                val result = extracted.toString().trim()
                if (result.isNotBlank() && !result.equals("NONE", ignoreCase = true)) {
                    onMemoryExtracted(result)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: GeminiException) {
                // Non-fatal: background memory extraction silently skips on tight Free Tier quota
            }
        }
    }
}

/**
 * 3) ScreenAgent & MorningBriefingWorker Free Tier guardrails.
 */
object BackgroundWorkerGuards {
    const val MAX_FREE_TIER_SCREEN_AGENT_STEPS = 3
    const val SCREEN_AGENT_STEP_PACING_MS = 1_200L
}