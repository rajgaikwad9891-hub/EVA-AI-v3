package com.eva.ai.net

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToLong

sealed class ClassifiedGeminiError(
    open val httpCode: Int,
    open val modelId: String,
    open val rawMessage: String
) {
    /**
     * HTTP 429 triggered because google_search grounding has 0 quota on Free Tier.
     * Recovery: strip google_search tool and retry immediately once on the same model.
     */
    data class ZeroQuotaGrounding(
        override val modelId: String,
        val quotaId: String?,
        override val rawMessage: String
    ) : ClassifiedGeminiError(429, modelId, rawMessage)

    /**
     * HTTP 429 where quotaValue == 0 (e.g. paid-only model like gemini-4-neon on Free Tier).
     * Recovery: DO NOT retry this model; trip long circuit breaker and fail over immediately.
     */
    data class ZeroQuotaModel(
        override val modelId: String,
        val quotaId: String?,
        override val rawMessage: String
    ) : ClassifiedGeminiError(429, modelId, rawMessage)

    /**
     * HTTP 429 where daily RPD quota is exhausted for this model.
     * Recovery: trip circuit breaker for this model and route to next Free Tier model.
     */
    data class DailyQuotaExhausted(
        override val modelId: String,
        val quotaId: String?,
        val retryAfterMs: Long?,
        override val rawMessage: String
    ) : ClassifiedGeminiError(429, modelId, rawMessage)

    /**
     * HTTP 429 transient RPM or TPM spike.
     * Recovery: honor retryAfterMs (or jittered exponential backoff); trim history if isTpm == true.
     */
    data class TransientRateLimit(
        override val modelId: String,
        val isTpm: Boolean,
        val retryAfterMs: Long?,
        val quotaId: String?,
        override val rawMessage: String
    ) : ClassifiedGeminiError(429, modelId, rawMessage)

    data class ModelNotFound(
        override val modelId: String,
        override val rawMessage: String
    ) : ClassifiedGeminiError(404, modelId, rawMessage)

    data class AuthOrInvalidKey(
        override val httpCode: Int,
        override val modelId: String,
        override val rawMessage: String
    ) : ClassifiedGeminiError(httpCode, modelId, rawMessage)

    data class BadRequest(
        override val modelId: String,
        override val rawMessage: String
    ) : ClassifiedGeminiError(400, modelId, rawMessage)

    data class TransientServerOrNetwork(
        override val httpCode: Int,
        override val modelId: String,
        override val rawMessage: String
    ) : ClassifiedGeminiError(httpCode, modelId, rawMessage)

    fun isRetryable(): Boolean = when (this) {
        is ZeroQuotaGrounding,
        is TransientRateLimit,
        is TransientServerOrNetwork -> true
        is ZeroQuotaModel,
        is DailyQuotaExhausted,
        is ModelNotFound,
        is AuthOrInvalidKey,
        is BadRequest -> false
    }

    fun toUserFacingMessage(): String = when (this) {
        is ZeroQuotaGrounding ->
            "Google Search grounding is unavailable on your Free Tier key. Retried without web search."
        is ZeroQuotaModel ->
            "Model $modelId requires a paid Gemini API tier. Switch to gemini-3.5-flash-lite or gemini-4-hydrogen."
        is DailyQuotaExhausted ->
            "Daily Free Tier quota reached for $modelId. Wait for reset or add a free Groq backup key in API Configuration."
        is TransientRateLimit -> {
            val waitSec = ((retryAfterMs ?: 5_000L) / 1_000L).coerceAtLeast(1L)
            if (isTpm) {
                "Request exceeded Free Tier per-minute token limit. Wait ~${waitSec}s or start a fresh chat."
            } else {
                "Rate limit reached on Free Tier (429). Wait ~${waitSec}s or add a free Groq backup key in API Configuration."
            }
        }
        is ModelNotFound ->
            "Model $modelId is unavailable or deprecated (404). Switching to gemini-3.5-flash-lite."
        is AuthOrInvalidKey ->
            "Gemini API key was rejected ($httpCode). Check your API key in API Configuration."
        is BadRequest ->
            "Invalid Gemini request (400): ${rawMessage.take(140)}"
        is TransientServerOrNetwork ->
            "Temporary Gemini server or network issue ($httpCode). Please try again."
    }

    fun toGeminiException(): GeminiException {
        return GeminiException(
            userMessage = toUserFacingMessage(),
            retryable = isRetryable()
        )
    }
}

/**
 * Parses Gemini REST API error JSON payloads (QuotaFailure & RetryInfo details)
 * using org.json so EVA distinguishes zero-quota features/models from RPM/TPM bursts and daily RPD caps.
 */
object GeminiErrorClassifier {

    fun classify(
        httpCode: Int,
        modelId: String,
        responseBody: String?,
        retryAfterHeader: String?,
        requestHadGrounding: Boolean
    ): ClassifiedGeminiError {
        val parsed = parseErrorJson(responseBody)
        val rawMessage = parsed.message.ifBlank { responseBody?.take(300).orEmpty() }
        val retryAfterMs = parsed.retryDelayMs ?: parseRetryAfterHeaderMs(retryAfterHeader)

        return when (httpCode) {
            401, 403 -> ClassifiedGeminiError.AuthOrInvalidKey(httpCode, modelId, rawMessage)
            404 -> ClassifiedGeminiError.ModelNotFound(modelId, rawMessage)
            400 -> {
                if (rawMessage.contains("API_KEY_INVALID", ignoreCase = true) ||
                    rawMessage.contains("API key not valid", ignoreCase = true)
                ) {
                    ClassifiedGeminiError.AuthOrInvalidKey(400, modelId, rawMessage)
                } else {
                    ClassifiedGeminiError.BadRequest(modelId, rawMessage)
                }
            }
            429 -> classify429(
                modelId = modelId,
                parsed = parsed,
                retryAfterMs = retryAfterMs,
                rawMessage = rawMessage,
                requestHadGrounding = requestHadGrounding
            )
            in 500..599, -1 -> ClassifiedGeminiError.TransientServerOrNetwork(httpCode, modelId, rawMessage)
            else -> ClassifiedGeminiError.TransientServerOrNetwork(httpCode, modelId, rawMessage)
        }
    }

    private fun classify429(
        modelId: String,
        parsed: ParsedGeminiError,
        retryAfterMs: Long?,
        rawMessage: String,
        requestHadGrounding: Boolean
    ): ClassifiedGeminiError {
        val quotaIdsJoined = parsed.quotaIds.joinToString(",")
        val combinedText = "$quotaIdsJoined ${parsed.quotaMetrics.joinToString(",")} $rawMessage"
        val hasZeroLimit = parsed.quotaValues.any { it == "0" } ||
            rawMessage.contains("limit: 0", ignoreCase = true) ||
            rawMessage.contains("quota value: 0", ignoreCase = true)

        val mentionsGrounding = combinedText.contains("search", ignoreCase = true) ||
            combinedText.contains("grounding", ignoreCase = true)

        // 1. Free-Tier Google Search grounding zero-quota trap
        if (requestHadGrounding && (mentionsGrounding || hasZeroLimit)) {
            return ClassifiedGeminiError.ZeroQuotaGrounding(
                modelId = modelId,
                quotaId = parsed.quotaIds.firstOrNull(),
                rawMessage = rawMessage
            )
        }

        // 2. Paid-only model or disabled quota bucket (limit: 0)
        if (hasZeroLimit || modelId in GeminiModelRegistry.PAID_ONLY_MODELS) {
            return ClassifiedGeminiError.ZeroQuotaModel(
                modelId = modelId,
                quotaId = parsed.quotaIds.firstOrNull(),
                rawMessage = rawMessage
            )
        }

        // 3. Daily RPD exhaustion
        val isDaily = combinedText.contains("PerDay", ignoreCase = true) ||
            combinedText.contains("requests_per_day", ignoreCase = true) ||
            combinedText.contains("daily", ignoreCase = true)
        if (isDaily) {
            return ClassifiedGeminiError.DailyQuotaExhausted(
                modelId = modelId,
                quotaId = parsed.quotaIds.firstOrNull(),
                retryAfterMs = retryAfterMs,
                rawMessage = rawMessage
            )
        }

        // 4. Transient RPM or TPM burst
        val isTpm = combinedText.contains("Token", ignoreCase = true) ||
            combinedText.contains("TPM", ignoreCase = true)

        return ClassifiedGeminiError.TransientRateLimit(
            modelId = modelId,
            isTpm = isTpm,
            retryAfterMs = retryAfterMs,
            quotaId = parsed.quotaIds.firstOrNull(),
            rawMessage = rawMessage
        )
    }

    private data class ParsedGeminiError(
        val message: String = "",
        val quotaIds: List<String> = emptyList(),
        val quotaMetrics: List<String> = emptyList(),
        val quotaValues: List<String> = emptyList(),
        val retryDelayMs: Long? = null
    )

    private fun parseErrorJson(body: String?): ParsedGeminiError {
        if (body.isNullOrBlank()) return ParsedGeminiError()
        return try {
            val trimmed = body.trim()
            val root = if (trimmed.startsWith("[")) {
                JSONArray(trimmed).optJSONObject(0) ?: return ParsedGeminiError(message = trimmed)
            } else {
                JSONObject(trimmed)
            }
            val errObj = root.optJSONObject("error") ?: root
            val message = errObj.optString("message", "")
            val details = errObj.optJSONArray("details")

            val quotaIds = mutableListOf<String>()
            val quotaMetrics = mutableListOf<String>()
            val quotaValues = mutableListOf<String>()
            var retryDelayMs: Long? = null

            if (details != null) {
                for (i in 0 until details.length()) {
                    val detail = details.optJSONObject(i) ?: continue
                    val type = detail.optString("@type", "")

                    if (type.endsWith("QuotaFailure") || detail.has("violations")) {
                        val violations = detail.optJSONArray("violations")
                        if (violations != null) {
                            for (v in 0 until violations.length()) {
                                val violation = violations.optJSONObject(v) ?: continue
                                violation.optString("quotaId", "").takeIf { it.isNotBlank() }?.let(quotaIds::add)
                                violation.optString("quotaMetric", "").takeIf { it.isNotBlank() }?.let(quotaMetrics::add)
                                violation.optString("quotaValue", "").takeIf { it.isNotBlank() }?.let(quotaValues::add)
                            }
                        }
                    }

                    if (type.endsWith("RetryInfo") || detail.has("retryDelay")) {
                        val delayStr = detail.optString("retryDelay", "")
                        parseProtobufDurationMs(delayStr)?.let { retryDelayMs = it }
                    }
                }
            }

            ParsedGeminiError(
                message = message,
                quotaIds = quotaIds,
                quotaMetrics = quotaMetrics,
                quotaValues = quotaValues,
                retryDelayMs = retryDelayMs
            )
        } catch (_: Exception) {
            ParsedGeminiError(message = body.take(300))
        }
    }

    private fun parseProtobufDurationMs(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim().removeSuffix("s")
        val seconds = cleaned.toDoubleOrNull() ?: return null
        return (seconds * 1_000.0).roundToLong().coerceAtLeast(500L)
    }

    private fun parseRetryAfterHeaderMs(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        val seconds = header.trim().toLongOrNull() ?: return null
        return (seconds * 1_000L).coerceAtLeast(500L)
    }
}