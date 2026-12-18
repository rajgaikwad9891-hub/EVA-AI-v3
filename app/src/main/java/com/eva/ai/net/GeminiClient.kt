package com.eva.ai.net

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Drop-in Gemini + Groq OkHttp SSE client for EVA-AI v3.8 (package com.eva.ai.net).
 *
 * Preserves exact public signatures used by AssistantViewModel.kt and ServiceLocator.kt:
 * - stream(apiKey, model, systemPrompt, turns, grounding): Flow<Chunk>
 * - test(apiKey, model): String
 * - streamGroq(apiKey, model, systemPrompt, turns): Flow<Chunk> (plus 3-arg default-model overload)
 * - testGroq(apiKey, model): String
 */
class GeminiClient(
    private val httpClient: OkHttpClient = defaultStreamingHttpClient()
) {
    companion object {
        private const val TAG = "EvaGeminiClient"
        private const val GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"
        private const val GROQ_CHAT_URL = "https://api.groq.com/openai/v1/chat/completions"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private const val MAX_TRANSIENT_RETRIES_PER_MODEL = 2
        private const val MIN_BACKOFF_MS = 1_500L
        private const val MAX_BACKOFF_MS = 15_000L

        private const val BREAKER_ZERO_QUOTA_MS = 6 * 60 * 60 * 1_000L // 6 hours
        private const val BREAKER_DAILY_RPD_MS = 30 * 60 * 1_000L      // 30 minutes
        private const val BREAKER_REPEATED_RPM_MS = 60_000L            // 60 seconds

        fun defaultStreamingHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            // Disable hidden OkHttp auto-retries so EvaQuotaGovernor owns all retries
            .retryOnConnectionFailure(false)
            .build()
    }

    /**
     * Exact signature compatible with existing 5-arg call sites:
     * geminiClient.stream(apiKey, model, systemPrompt, turns, grounding)
     *
     * Throws GeminiException if all retries and fallback Free Tier models fail.
     */
    fun stream(
        apiKey: String,
        model: String,
        systemPrompt: String,
        turns: List<Turn>,
        grounding: Boolean,
        tier: QuotaTierProfile = QuotaTierProfile.FREE_TIER,
        caller: CallerSource = CallerSource.VOICE_ORB,
        priority: RequestPriority = RequestPriority.FOREGROUND_INTERACTIVE,
        onStatus: ((String) -> Unit)? = null,
        screenAgentActive: Boolean = false,
        customTools: JSONArray? = null,
        screenContextSummary: String? = null,
        skipIfBackgroundBusy: Boolean = false
    ): Flow<Chunk> = flow {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            throw GeminiException(
                userMessage = "Gemini API key is missing. Add your key in API Configuration.",
                retryable = false
            )
        }

        val latestUserText = turns.lastOrNull {
            ContextBudgetManager.normalizeGeminiRole(it.role) == "user"
        }?.text.orEmpty()

        val attachTools = ContextBudgetManager.shouldAttachScreenAgentTools(
            userQuery = latestUserText,
            screenAgentExplicitlyActive = screenAgentActive
        )
        val effectiveTools = if (attachTools) customTools else null
        val effectiveScreenSummary = if (attachTools) screenContextSummary else null

        val fullChain = GeminiModelRegistry.fallbackChainFor(model, tier)
        val candidateModels = EvaQuotaGovernor.pickAvailableModels(fullChain)

        var lastSignificantError: ClassifiedGeminiError? = null
        var allowGroundingForTurn = grounding && !EvaQuotaGovernor.isGroundingTemporarilyDisabled()

        for ((modelIndex, modelId) in candidateModels.withIndex()) {
            if (modelIndex > 0) {
                onStatus?.invoke("Switching to backup model ($modelId)...")
            }

            var currentTokenBudget = if (tier == QuotaTierProfile.FREE_TIER) {
                ContextBudgetManager.DEFAULT_FREE_INPUT_TOKEN_BUDGET
            } else {
                24_000
            }
            var transientAttempt = 0
            var groundingStrippedOnce = false

            while (true) {
                currentCoroutineContext().ensureActive()

                val payload = ContextBudgetManager.buildStreamingPayload(
                    modelId = modelId,
                    tier = tier,
                    systemPrompt = systemPrompt,
                    turns = turns,
                    allowGoogleSearch = allowGroundingForTurn,
                    customFunctionDeclarations = effectiveTools,
                    screenContextSummary = effectiveScreenSummary,
                    maxInputTokens = currentTokenBudget
                )

                val endpointPath = "/v1beta/models/$modelId:streamGenerateContent?alt=sse"
                val url = "$GEMINI_BASE_URL/$modelId:streamGenerateContent?alt=sse"

                val attemptOutcome = EvaQuotaGovernor.withPermit(
                    priority = priority,
                    tier = tier,
                    estimatedTokens = payload.estimatedInputTokens,
                    skipIfBusy = skipIfBackgroundBusy,
                    onWaitStatus = { msg -> onStatus?.invoke(msg) }
                ) {
                    executeSingleGeminiSseRequest(
                        url = url,
                        apiKey = cleanKey,
                        modelId = modelId,
                        payload = payload,
                        onChunk = { chunk -> emit(chunk) }
                    )
                }

                // Background caller politely deferred while foreground voice turn is active
                if (attemptOutcome == null) {
                    throw GeminiException(
                        userMessage = "Background Gemini request deferred while voice query is active.",
                        retryable = true
                    )
                }

                when (attemptOutcome) {
                    is SingleAttemptResult.Success -> {
                        EvaQuotaGovernor.recordDiagnostic(
                            RequestDiagnosticRecord(
                                timestampMs = System.currentTimeMillis(),
                                caller = caller,
                                priority = priority,
                                modelId = modelId,
                                endpointPath = endpointPath,
                                hadGrounding = payload.includesGrounding,
                                toolCount = payload.customToolCount,
                                estimatedInputTokens = payload.estimatedInputTokens,
                                httpCode = 200,
                                classification = "OK",
                                quotaId = null,
                                recoveryAction = "STREAMED_OK"
                            )
                        )
                        return@flow
                    }

                    is SingleAttemptResult.Failure -> {
                        val err = attemptOutcome.error
                        lastSignificantError = err

                        val recoveryAction = when (err) {
                            is ClassifiedGeminiError.ZeroQuotaGrounding -> {
                                EvaQuotaGovernor.tripGroundingBreaker(BREAKER_ZERO_QUOTA_MS)
                                allowGroundingForTurn = false
                                if (!groundingStrippedOnce) {
                                    groundingStrippedOnce = true
                                    "STRIPPED_GOOGLE_SEARCH_AND_RETRY"
                                } else {
                                    "NEXT_MODEL"
                                }
                            }

                            is ClassifiedGeminiError.ZeroQuotaModel -> {
                                EvaQuotaGovernor.tripModelBreaker(modelId, BREAKER_ZERO_QUOTA_MS, "ZERO_QUOTA_MODEL")
                                "TRIPPED_BREAKER_NEXT_MODEL"
                            }

                            is ClassifiedGeminiError.ModelNotFound -> {
                                EvaQuotaGovernor.tripModelBreaker(modelId, BREAKER_ZERO_QUOTA_MS, "MODEL_404")
                                "TRIPPED_404_NEXT_MODEL"
                            }

                            is ClassifiedGeminiError.DailyQuotaExhausted -> {
                                EvaQuotaGovernor.tripModelBreaker(modelId, BREAKER_DAILY_RPD_MS, "DAILY_RPD_EXHAUSTED")
                                "TRIPPED_RPD_NEXT_MODEL"
                            }

                            is ClassifiedGeminiError.TransientRateLimit -> {
                                if (transientAttempt < MAX_TRANSIENT_RETRIES_PER_MODEL) {
                                    if (err.isTpm) {
                                        currentTokenBudget = ContextBudgetManager.TIGHT_RETRY_INPUT_TOKEN_BUDGET
                                    }
                                    "BACKOFF_RETRY_${transientAttempt + 1}"
                                } else {
                                    EvaQuotaGovernor.tripModelBreaker(modelId, BREAKER_REPEATED_RPM_MS, "REPEATED_429")
                                    "BREAKER_60S_NEXT_MODEL"
                                }
                            }

                            is ClassifiedGeminiError.TransientServerOrNetwork -> {
                                if (transientAttempt < 1) "RETRY_TRANSIENT_IO" else "NEXT_MODEL"
                            }

                            is ClassifiedGeminiError.AuthOrInvalidKey,
                            is ClassifiedGeminiError.BadRequest -> "FAIL_FAST"
                        }

                        EvaQuotaGovernor.recordDiagnostic(
                            RequestDiagnosticRecord(
                                timestampMs = System.currentTimeMillis(),
                                caller = caller,
                                priority = priority,
                                modelId = modelId,
                                endpointPath = endpointPath,
                                hadGrounding = payload.includesGrounding,
                                toolCount = payload.customToolCount,
                                estimatedInputTokens = payload.estimatedInputTokens,
                                httpCode = err.httpCode,
                                classification = err::class.simpleName ?: "Unknown",
                                quotaId = extractQuotaId(err),
                                recoveryAction = recoveryAction
                            )
                        )

                        Log.w(
                            TAG,
                            "Gemini error model=$modelId code=${err.httpCode} class=${err::class.simpleName} " +
                                "grounding=${payload.includesGrounding} tools=${payload.customToolCount} " +
                                "estTokens=${payload.estimatedInputTokens} action=$recoveryAction msg=${err.rawMessage.take(180)}"
                        )

                        when (recoveryAction) {
                            "STRIPPED_GOOGLE_SEARCH_AND_RETRY" -> {
                                onStatus?.invoke("Web search unavailable on Free Tier — retrying directly...")
                                continue
                            }

                            "FAIL_FAST" -> {
                                throw err.toGeminiException()
                            }

                            "BACKOFF_RETRY_1", "BACKOFF_RETRY_2", "RETRY_TRANSIENT_IO" -> {
                                transientAttempt++
                                val baseDelay = (err as? ClassifiedGeminiError.TransientRateLimit)?.retryAfterMs
                                    ?: (MIN_BACKOFF_MS * (1L shl (transientAttempt - 1)))
                                val jitteredDelay = addJitter(baseDelay.coerceIn(MIN_BACKOFF_MS, MAX_BACKOFF_MS))
                                val waitSec = ((jitteredDelay + 999L) / 1_000L).coerceAtLeast(1L)
                                onStatus?.invoke("Rate limit hit — cooling down (${waitSec}s)...")
                                delay(jitteredDelay)
                                continue
                            }

                            else -> break // Move immediately to next model in Free Tier chain
                        }
                    }
                }
            }
        }

        val finalError = lastSignificantError ?: ClassifiedGeminiError.TransientServerOrNetwork(
            httpCode = 429,
            modelId = model,
            rawMessage = "All configured Free Tier Gemini models are currently cooling down."
        )
        throw finalError.toGeminiException()
    }.flowOn(Dispatchers.IO)

    /**
     * Exact signature: GeminiClient.test(apiKey: String, model: String): String
     * Sends a lightweight plain-text generateContent probe (no grounding, no tools) using x-goog-api-key.
     */
    suspend fun test(apiKey: String, model: String): String = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            throw GeminiException("Enter your Gemini API key first.", retryable = false)
        }

        val safeModel = GeminiModelRegistry.sanitizeModelForTier(model, QuotaTierProfile.FREE_TIER)
        val url = "$GEMINI_BASE_URL/$safeModel:generateContent"

        val bodyObj = JSONObject().put(
            "contents",
            JSONArray().put(
                JSONObject()
                    .put("role", "user")
                    .put("parts", JSONArray().put(JSONObject().put("text", "Reply with OK.")))
            )
        )

        val request = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", cleanKey)
            .addHeader("Content-Type", "application/json")
            .post(bodyObj.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val call = httpClient.newCall(request)
        try {
            call.execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val classified = GeminiErrorClassifier.classify(
                        httpCode = response.code,
                        modelId = safeModel,
                        responseBody = rawBody,
                        retryAfterHeader = response.header("Retry-After"),
                        requestHadGrounding = false
                    )
                    EvaQuotaGovernor.recordDiagnostic(
                        RequestDiagnosticRecord(
                            timestampMs = System.currentTimeMillis(),
                            caller = CallerSource.CONNECTION_TEST,
                            priority = RequestPriority.FOREGROUND_INTERACTIVE,
                            modelId = safeModel,
                            endpointPath = "/v1beta/models/$safeModel:generateContent",
                            hadGrounding = false,
                            toolCount = 0,
                            estimatedInputTokens = 8,
                            httpCode = response.code,
                            classification = classified::class.simpleName ?: "Error",
                            quotaId = extractQuotaId(classified),
                            recoveryAction = "TEST_FAILED"
                        )
                    )
                    throw classified.toGeminiException()
                }

                // Connection test succeeded: reset any stale breakers
                EvaQuotaGovernor.resetBreakers()

                val replyText = extractFirstCandidateText(rawBody).ifBlank { "OK" }
                "Connected ($safeModel): ${replyText.take(60)}"
            }
        } catch (ce: CancellationException) {
            call.cancel()
            throw ce
        } catch (ge: GeminiException) {
            throw ge
        } catch (ioe: IOException) {
            throw GeminiException(
                userMessage = "Network error while testing Gemini: ${ioe.message ?: "Check internet connection."}",
                retryable = true
            )
        }
    }

    /**
     * Groq OpenAI-compatible SSE backup stream (3-arg overload using default Groq model).
     */
    fun streamGroq(
        apiKey: String,
        systemPrompt: String,
        turns: List<Turn>
    ): Flow<Chunk> = streamGroq(
        apiKey = apiKey,
        model = GeminiModelRegistry.DEFAULT_GROQ_MODEL,
        systemPrompt = systemPrompt,
        turns = turns
    )

    /**
     * Groq OpenAI-compatible SSE backup stream (4-arg explicit model signature).
     */
    fun streamGroq(
        apiKey: String,
        model: String,
        systemPrompt: String,
        turns: List<Turn>
    ): Flow<Chunk> = flow {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            throw GeminiException("Groq backup API key is missing.", retryable = false)
        }
        val cleanModel = model.trim().ifEmpty { GeminiModelRegistry.DEFAULT_GROQ_MODEL }
        val candidates = listOf(cleanModel) + GeminiModelRegistry.GROQ_FALLBACK_MODELS.filter { it != cleanModel }

        val messages = JSONArray()
        if (systemPrompt.isNotBlank()) {
            messages.put(
                JSONObject()
                    .put("role", "system")
                    .put("content", systemPrompt.trim().take(3_600))
            )
        }

        val recentTurns = turns.takeLast(12)
        for (turn in recentTurns) {
            val groqRole = when (ContextBudgetManager.normalizeGeminiRole(turn.role)) {
                "model" -> "assistant"
                else -> "user"
            }
            val textContent = turn.text.trim().ifEmpty {
                if (!turn.imageBase64.isNullOrBlank()) "[User attached an image]" else ""
            }
            if (textContent.isNotEmpty()) {
                messages.put(
                    JSONObject()
                        .put("role", groqRole)
                        .put("content", textContent)
                )
            }
        }

        var lastError: GeminiException? = null
        for ((idx, candidateModel) in candidates.withIndex()) {
            val bodyObj = JSONObject()
                .put("model", candidateModel)
                .put("stream", true)
                .put("messages", messages)

            val request = Request.Builder()
                .url(GROQ_CHAT_URL)
                .addHeader("Authorization", "Bearer $cleanKey")
                .addHeader("Accept", "text/event-stream")
                .addHeader("Content-Type", "application/json")
                .post(bodyObj.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()

            val call = httpClient.newCall(request)
            var emittedAny = false
            try {
                var shouldTryNext = false
                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        val code = response.code
                        val errBody = response.body?.string().orEmpty()
                        val err = parseGroqError(code, errBody)
                        if (!emittedAny && idx < candidates.lastIndex && (code == 404 || code == 429 || code == 503)) {
                            Log.w(TAG, "Groq stream model=$candidateModel returned HTTP $code; falling back to next model")
                            lastError = err
                            shouldTryNext = true
                            return@use
                        }
                        throw err
                    }

                    val body = response.body ?: throw GeminiException("Empty Groq SSE stream.", retryable = true)
                    val source = body.source()
                    while (!source.exhausted()) {
                        currentCoroutineContext().ensureActive()
                        val line = source.readUtf8Line() ?: break
                        if (!line.startsWith("data:")) continue
                        val chunkStr = line.removePrefix("data:").trim()
                        if (chunkStr.isEmpty() || chunkStr == "[DONE]") break

                        val deltaText = extractGroqDeltaText(chunkStr)
                        if (deltaText.isNotEmpty()) {
                            emittedAny = true
                            emit(Chunk(text = deltaText, grounded = false))
                        }
                    }
                }
                if (shouldTryNext) continue
                return@flow
            } catch (ce: CancellationException) {
                call.cancel()
                throw ce
            } catch (ge: GeminiException) {
                throw ge
            } catch (ioe: IOException) {
                throw GeminiException(
                    userMessage = "Groq network error: ${ioe.message ?: "Connection failed."}",
                    retryable = true
                )
            }
        }

        throw lastError ?: GeminiException("All Groq backup models failed.", retryable = true)
    }.flowOn(Dispatchers.IO)

    /**
     * Groq connection test helper (supports both testGroq(apiKey) and testGroq(apiKey, model)).
     */
    suspend fun testGroq(
        apiKey: String,
        model: String = GeminiModelRegistry.DEFAULT_GROQ_MODEL
    ): String = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            throw GeminiException("Enter your Groq API key first.", retryable = false)
        }
        val cleanModel = model.trim().ifEmpty { GeminiModelRegistry.DEFAULT_GROQ_MODEL }
        val candidates = listOf(cleanModel) + GeminiModelRegistry.GROQ_FALLBACK_MODELS.filter { it != cleanModel }

        var lastError: GeminiException? = null
        for ((idx, candidateModel) in candidates.withIndex()) {
            val bodyObj = JSONObject()
                .put("model", candidateModel)
                .put("stream", false)
                .put("max_tokens", 16)
                .put(
                    "messages",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("content", "Reply with OK.")
                    )
                )

            val request = Request.Builder()
                .url(GROQ_CHAT_URL)
                .addHeader("Authorization", "Bearer $cleanKey")
                .addHeader("Content-Type", "application/json")
                .post(bodyObj.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()

            val call = httpClient.newCall(request)
            try {
                var shouldTryNext = false
                var connectedReply: String? = null
                call.execute().use { response ->
                    val code = response.code
                    val rawBody = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        val err = parseGroqError(code, rawBody)
                        if (idx < candidates.lastIndex && (code == 404 || code == 429 || code == 503)) {
                            Log.w(TAG, "Groq test model=$candidateModel returned HTTP $code; falling back to next model")
                            lastError = err
                            shouldTryNext = true
                            return@use
                        }
                        throw err
                    }
                    val content = try {
                        JSONObject(rawBody)
                            .optJSONArray("choices")
                            ?.optJSONObject(0)
                            ?.optJSONObject("message")
                            ?.optString("content", "OK")
                            ?.trim()
                            .orEmpty()
                            .ifBlank { "OK" }
                    } catch (_: Exception) {
                        "OK"
                    }
                    connectedReply = "Connected Groq ($candidateModel): ${content.take(60)}"
                }
                if (shouldTryNext) continue
                return@withContext connectedReply ?: "Connected Groq ($candidateModel): OK"
            } catch (ce: CancellationException) {
                call.cancel()
                throw ce
            } catch (ge: GeminiException) {
                throw ge
            } catch (ioe: IOException) {
                throw GeminiException(
                    userMessage = "Network error while testing Groq: ${ioe.message ?: "Check internet connection."}",
                    retryable = true
                )
            }
        }

        throw lastError ?: GeminiException("All Groq backup models failed.", retryable = true)
    }

    private sealed class SingleAttemptResult {
        data object Success : SingleAttemptResult()
        data class Failure(val error: ClassifiedGeminiError) : SingleAttemptResult()
    }

    private suspend fun executeSingleGeminiSseRequest(
        url: String,
        apiKey: String,
        modelId: String,
        payload: BuiltGeminiPayload,
        onChunk: suspend (Chunk) -> Unit
    ): SingleAttemptResult {
        val request = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Accept", "text/event-stream")
            .addHeader("Content-Type", "application/json")
            .post(payload.bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val call = httpClient.newCall(request)
        return try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    val errorBody = response.body?.string()
                    val retryAfter = response.header("Retry-After")
                    val classified = GeminiErrorClassifier.classify(
                        httpCode = response.code,
                        modelId = modelId,
                        responseBody = errorBody,
                        retryAfterHeader = retryAfter,
                        requestHadGrounding = payload.includesGrounding
                    )
                    return SingleAttemptResult.Failure(classified)
                }

                val body = response.body ?: return SingleAttemptResult.Failure(
                    ClassifiedGeminiError.TransientServerOrNetwork(200, modelId, "Empty SSE response body")
                )

                val source = body.source()
                var anyGrounded = false

                while (!source.exhausted()) {
                    currentCoroutineContext().ensureActive()
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue
                    val jsonChunk = line.removePrefix("data:").trim()
                    if (jsonChunk.isEmpty() || jsonChunk == "[DONE]") continue

                    val parsed = parseGeminiSseChunk(jsonChunk)
                    if (parsed.grounded) anyGrounded = true
                    if (parsed.text.isNotEmpty()) {
                        onChunk(Chunk(text = parsed.text, grounded = anyGrounded))
                    }
                }

                SingleAttemptResult.Success
            }
        } catch (ce: CancellationException) {
            call.cancel()
            throw ce
        } catch (ioe: IOException) {
            SingleAttemptResult.Failure(
                ClassifiedGeminiError.TransientServerOrNetwork(
                    httpCode = -1,
                    modelId = modelId,
                    rawMessage = ioe.message ?: "Network IO error"
                )
            )
        }
    }

    private data class ParsedSseDelta(val text: String, val grounded: Boolean)

    private fun parseGeminiSseChunk(jsonChunk: String): ParsedSseDelta {
        return try {
            val root = JSONObject(jsonChunk)
            val candidates = root.optJSONArray("candidates") ?: return ParsedSseDelta("", false)
            val firstCandidate = candidates.optJSONObject(0) ?: return ParsedSseDelta("", false)

            val groundingMeta = firstCandidate.optJSONObject("groundingMetadata")
            val isGrounded = groundingMeta != null && (
                (groundingMeta.optJSONArray("groundingChunks")?.length() ?: 0) > 0 ||
                    (groundingMeta.optJSONArray("webSearchQueries")?.length() ?: 0) > 0
                )

            val content = firstCandidate.optJSONObject("content")
            val parts = content?.optJSONArray("parts") ?: return ParsedSseDelta("", isGrounded)

            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                if (part.optBoolean("thought", false)) continue
                val text = part.optString("text", "")
                if (text.isNotEmpty()) sb.append(text)
            }
            ParsedSseDelta(sb.toString(), isGrounded)
        } catch (e: Exception) {
            Log.w(TAG, "Skipping malformed Gemini SSE chunk: ${e.message}")
            ParsedSseDelta("", false)
        }
    }

    private fun extractFirstCandidateText(rawJson: String): String {
        return try {
            val root = JSONObject(rawJson)
            val parts = root.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?: return ""
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                if (p.optBoolean("thought", false)) continue
                sb.append(p.optString("text", ""))
            }
            sb.toString().trim()
        } catch (_: Exception) {
            ""
        }
    }

    private fun extractGroqDeltaText(jsonChunk: String): String {
        return try {
            JSONObject(jsonChunk)
                .optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("delta")
                ?.optString("content", "")
                .orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private fun parseGroqError(httpCode: Int, body: String): GeminiException {
        val message = try {
            JSONObject(body).optJSONObject("error")?.optString("message", "").orEmpty()
        } catch (_: Exception) {
            body.take(180)
        }.ifBlank { "HTTP $httpCode" }

        return when (httpCode) {
            401, 403 -> GeminiException("Groq API key was rejected ($httpCode).", retryable = false)
            429 -> GeminiException("Groq backup rate limit reached (429): $message", retryable = true)
            in 500..599 -> GeminiException("Groq server temporarily unavailable ($httpCode).", retryable = true)
            else -> GeminiException("Groq request failed ($httpCode): $message", retryable = false)
        }
    }

    private fun extractQuotaId(err: ClassifiedGeminiError): String? = when (err) {
        is ClassifiedGeminiError.ZeroQuotaGrounding -> err.quotaId
        is ClassifiedGeminiError.ZeroQuotaModel -> err.quotaId
        is ClassifiedGeminiError.DailyQuotaExhausted -> err.quotaId
        is ClassifiedGeminiError.TransientRateLimit -> err.quotaId
        else -> null
    }

    private fun addJitter(baseMs: Long): Long {
        val factor = Random.nextDouble(0.85, 1.25)
        return (baseMs * factor).toLong().coerceAtLeast(MIN_BACKOFF_MS)
    }
}