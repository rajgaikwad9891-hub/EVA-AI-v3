package com.eva.ai.net

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ceil

data class PrunedUiNode(
    val id: String?,
    val text: String?,
    val contentDesc: String?,
    val className: String?,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val bounds: String?
)

data class BuiltGeminiPayload(
    val bodyJson: String,
    val estimatedInputTokens: Int,
    val includesGrounding: Boolean,
    val customToolCount: Int
)

/**
 * Prevents Free Tier TPM 429s and eliminates unnecessary tool/grounding bloat:
 * - Works directly with EVA's Turn(role, text, imageBase64, mimeType) model.
 * - Gates google_search against the Free Tier grounding circuit breaker.
 * - Gates Screen Agent / Accessibility function_declarations behind local intent matching.
 * - Caps system prompt, conversation history, images, and UI tree nodes to a strict token budget.
 * - Sets safe thinkingConfig (never sends thinkingBudget to Gemini 4 models).
 */
object ContextBudgetManager {

    const val DEFAULT_FREE_INPUT_TOKEN_BUDGET = 5_000
    const val TIGHT_RETRY_INPUT_TOKEN_BUDGET = 2_200
    private const val MAX_SYSTEM_PROMPT_CHARS = 3_600
    private const val MAX_FREE_HISTORY_TURNS = 10
    private const val ESTIMATED_TOKENS_PER_IMAGE = 258

    private val ACTION_INTENT_REGEX = Regex(
        pattern = "\\b(open|launch|start|close|tap|click|press|scroll|swipe|type|write|send|call|dial|text|whatsapp|message|alarm|timer|reminder|volume|brightness|wifi|wi-fi|bluetooth|flashlight|torch|settings|screen|screenshot|navigate|play|pause|skip|back|home|mute|unmute)\\b",
        option = RegexOption.IGNORE_CASE
    )

    fun estimateTokens(text: String?): Int {
        if (text.isNullOrEmpty()) return 0
        return ceil(text.length / 3.5).toInt().coerceAtLeast(1)
    }

    fun estimateTurnTokens(turn: Turn): Int {
        val textTokens = estimateTokens(turn.text) + 10
        val imgTokens = if (!turn.imageBase64.isNullOrBlank()) ESTIMATED_TOKENS_PER_IMAGE else 0
        return textTokens + imgTokens
    }

    /**
     * Normalizes EVA role labels ("user", "model", "assistant", "eva") to Gemini REST roles ("user" | "model").
     */
    fun normalizeGeminiRole(rawRole: String): String {
        return when (rawRole.trim().lowercase()) {
            "model", "assistant", "eva", "ai" -> "model"
            else -> "user"
        }
    }

    /**
     * Only attach heavy device/accessibility function schemas when the user's utterance
     * actually asks to control the phone/screen or ScreenAgent mode is explicitly active.
     */
    fun shouldAttachScreenAgentTools(
        userQuery: String,
        screenAgentExplicitlyActive: Boolean
    ): Boolean {
        if (screenAgentExplicitlyActive) return true
        return ACTION_INTENT_REGEX.containsMatchIn(userQuery)
    }

    /**
     * Prunes an Accessibility UI tree down to compact interactive/meaningful nodes,
     * cutting Screen Agent token usage by 75-90%.
     */
    fun pruneAccessibilityTreeToSummary(
        nodes: List<PrunedUiNode>,
        maxNodes: Int = 35,
        maxTextChars: Int = 72
    ): String {
        val meaningful = nodes.asSequence()
            .filter { node ->
                node.clickable || node.editable || node.scrollable ||
                    !node.text.isNullOrBlank() || !node.contentDesc.isNullOrBlank()
            }
            .take(maxNodes)
            .mapIndexed { idx, n ->
                val label = (n.text?.takeIf { it.isNotBlank() } ?: n.contentDesc.orEmpty())
                    .replace("\n", " ")
                    .trim()
                    .take(maxTextChars)
                val flags = buildString {
                    if (n.clickable) append("C")
                    if (n.editable) append("E")
                    if (n.scrollable) append("S")
                }
                val shortClass = n.className?.substringAfterLast('.') ?: "View"
                "[$idx:$shortClass|$flags] \"$label\" ${n.bounds.orEmpty()}".trim()
            }
            .joinToString("\n")

        return if (meaningful.isBlank()) "" else "Active screen elements:\n$meaningful"
    }

    fun buildStreamingPayload(
        modelId: String,
        tier: QuotaTierProfile,
        systemPrompt: String,
        turns: List<Turn>,
        allowGoogleSearch: Boolean,
        customFunctionDeclarations: JSONArray? = null,
        screenContextSummary: String? = null,
        maxInputTokens: Int = if (tier == QuotaTierProfile.FREE_TIER) DEFAULT_FREE_INPUT_TOKEN_BUDGET else 24_000,
        maxHistoryTurns: Int = if (tier == QuotaTierProfile.FREE_TIER) MAX_FREE_HISTORY_TURNS else 28
    ): BuiltGeminiPayload {
        val root = JSONObject()

        // 1. Compact system instruction + optional pruned screen summary
        val mergedSystem = buildString {
            append(systemPrompt.trim().take(MAX_SYSTEM_PROMPT_CHARS))
            if (!screenContextSummary.isNullOrBlank()) {
                append("\n\n")
                append(screenContextSummary.trim().take(2_400))
            }
        }

        if (mergedSystem.isNotBlank()) {
            root.put(
                "system_instruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", mergedSystem))
                )
            )
        }

        // 2. Tools: strictly gate google_search against breaker
        val toolsArray = JSONArray()
        var includesGrounding = false
        var customToolCount = 0

        val effectiveSearchAllowed = allowGoogleSearch &&
            !EvaQuotaGovernor.isGroundingTemporarilyDisabled()

        if (effectiveSearchAllowed) {
            toolsArray.put(JSONObject().put("google_search", JSONObject()))
            includesGrounding = true
        }

        if (customFunctionDeclarations != null && customFunctionDeclarations.length() > 0) {
            toolsArray.put(JSONObject().put("function_declarations", customFunctionDeclarations))
            customToolCount = customFunctionDeclarations.length()
        }

        if (toolsArray.length() > 0) {
            root.put("tools", toolsArray)
        }

        val toolTokens = if (toolsArray.length() > 0) estimateTokens(toolsArray.toString()) else 0
        val systemTokens = estimateTokens(mergedSystem)

        // 3. Always keep the latest turn intact; trim older history turns to fit Free Tier token budget
        val safeTurns = turns.filter { it.text.isNotBlank() || !it.imageBase64.isNullOrBlank() }
        val latestTurn = safeTurns.lastOrNull() ?: Turn(role = "user", text = "Hello")
        val priorTurns = if (safeTurns.size > 1) safeTurns.dropLast(1) else emptyList()

        val latestTurnTokens = estimateTurnTokens(latestTurn)
        val remainingForHistory = (maxInputTokens - systemTokens - toolTokens - latestTurnTokens)
            .coerceAtLeast(0)

        val selectedHistory = ArrayList<Turn>()
        var usedHistoryTokens = 0
        val recentSlice = priorTurns.takeLast((maxHistoryTurns - 1).coerceAtLeast(0))

        for (i in recentSlice.indices.reversed()) {
            val turn = recentSlice[i]
            val turnTokens = estimateTurnTokens(turn)
            if (usedHistoryTokens + turnTokens > remainingForHistory) break
            selectedHistory.add(0, turn)
            usedHistoryTokens += turnTokens
        }

        // Ensure contents begins with a "user" turn
        while (selectedHistory.isNotEmpty() && normalizeGeminiRole(selectedHistory.first().role) != "user") {
            selectedHistory.removeAt(0)
        }

        val contentsArray = JSONArray()
        for (turn in selectedHistory) {
            contentsArray.put(turnToGeminiContentJson(turn))
        }
        contentsArray.put(turnToGeminiContentJson(latestTurn))
        root.put("contents", contentsArray)

        // 4. Safe generationConfig (no deprecated sampling params on Gemini 4; no thinkingBudget on Gemini 4)
        val genConfig = JSONObject()
        val thinkingConfig = JSONObject()
        if (GeminiModelRegistry.supportsMinimalThinking(modelId)) {
            thinkingConfig.put("thinkingLevel", "MINIMAL")
            genConfig.put("thinkingConfig", thinkingConfig)
        } else if (GeminiModelRegistry.isGemini4Series(modelId)) {
            thinkingConfig.put("thinkingLevel", "LOW")
            genConfig.put("thinkingConfig", thinkingConfig)
        }
        root.put("generationConfig", genConfig)

        val bodyJson = root.toString()
        val totalEstimatedTokens = systemTokens + toolTokens + usedHistoryTokens + latestTurnTokens

        return BuiltGeminiPayload(
            bodyJson = bodyJson,
            estimatedInputTokens = totalEstimatedTokens,
            includesGrounding = includesGrounding,
            customToolCount = customToolCount
        )
    }

    private fun turnToGeminiContentJson(turn: Turn): JSONObject {
        val parts = JSONArray()
        val imgB64 = turn.imageBase64?.trim()
        if (!imgB64.isNullOrEmpty()) {
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", turn.mimeType.ifBlank { "image/jpeg" })
                        .put("data", imgB64)
                )
            )
        }
        if (turn.text.isNotBlank() || parts.length() == 0) {
            parts.put(JSONObject().put("text", turn.text))
        }
        return JSONObject()
            .put("role", normalizeGeminiRole(turn.role))
            .put("parts", parts)
    }
}