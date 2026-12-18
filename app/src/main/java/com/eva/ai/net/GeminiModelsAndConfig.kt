package com.eva.ai.net

/**
 * Exact public domain types expected by AssistantViewModel.kt and ServiceLocator.kt.
 */
class GeminiException(
    val userMessage: String,
    val retryable: Boolean = false
) : Exception(userMessage)

data class Turn(
    val role: String,
    val text: String,
    val imageBase64: String? = null,
    val mimeType: String = "image/jpeg"
)

data class Chunk(
    val text: String,
    val grounded: Boolean = false
)

enum class QuotaTierProfile {
    FREE_TIER,
    PAID_TIER
}

enum class RequestPriority {
    FOREGROUND_INTERACTIVE,
    BACKGROUND_BATCH
}

enum class CallerSource {
    VOICE_ORB,
    CHAT,
    FLOATING_OVERLAY,
    SCREEN_AGENT,
    MEMORY_EXTRACTION,
    MORNING_BRIEFING,
    CONNECTION_TEST
}

/**
 * Single source of truth for Gemini model IDs in EVA-AI v3.8.
 * Prevents deprecated 404 models (e.g. gemini-2.5-flash) and paid-only models
 * (e.g. gemini-4-neon) from entering Free Tier requests or fallback loops.
 */
object GeminiModelRegistry {
    const val PRIMARY_FREE_MODEL = "gemini-3.5-flash-lite"
    const val FALLBACK_FREE_MODEL = "gemini-4-hydrogen"
    const val DEFAULT_GROQ_MODEL = "openai/gpt-oss-120b"

    val GROQ_FALLBACK_MODELS: List<String> = listOf(
        "openai/gpt-oss-120b",
        "openai/gpt-oss-20b"
    )

    val FREE_TIER_SAFE_CHAIN: List<String> = listOf(
        PRIMARY_FREE_MODEL,
        FALLBACK_FREE_MODEL
    )

    val PAID_ONLY_MODELS: Set<String> = setOf(
        "gemini-4-carbon",
        "gemini-4-argon"
    )

    val DEPRECATED_MODELS: Set<String> = setOf(
        "gemini-2.5-flash",
        "gemini-2.5-pro",
        "gemini-2.0-flash",
        "gemini-2.0-pro",
        "gemini-2.0-flash-thinking",
        "gemini-1.5-flash",
        "gemini-1.5-pro",
        "gemini-pro"
    )

    fun normalizeModelId(raw: String?): String {
        return raw
            ?.trim()
            ?.removePrefix("models/")
            ?.trim()
            .orEmpty()
    }

    fun sanitizeModelForTier(rawModel: String?, tier: QuotaTierProfile): String {
        val clean = normalizeModelId(rawModel)
        if (clean.isEmpty()) return PRIMARY_FREE_MODEL
        if (clean in DEPRECATED_MODELS) return PRIMARY_FREE_MODEL
        if (tier == QuotaTierProfile.FREE_TIER && clean in PAID_ONLY_MODELS) {
            return PRIMARY_FREE_MODEL
        }
        return clean
    }

    fun fallbackChainFor(selectedModel: String?, tier: QuotaTierProfile): List<String> {
        val primary = sanitizeModelForTier(selectedModel, tier)
        val candidates = LinkedHashSet<String>()
        candidates.add(primary)
        FREE_TIER_SAFE_CHAIN.forEach { candidates.add(it) }
        return candidates.toList()
    }

    fun supportsMinimalThinking(modelId: String): Boolean {
        return normalizeModelId(modelId) == PRIMARY_FREE_MODEL
    }

    fun isGemini4Series(modelId: String): Boolean {
        return normalizeModelId(modelId).startsWith("gemini-4-")
    }
}