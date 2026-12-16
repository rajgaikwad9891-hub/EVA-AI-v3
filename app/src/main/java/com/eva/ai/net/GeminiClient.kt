package com.eva.ai.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class GeminiException(val userMessage: String, val retryable: Boolean = false) : Exception(userMessage)

data class Turn(val role: String, val text: String, val imageBase64: String? = null, val mimeType: String = "image/jpeg")

/** One streamed piece of a model reply. */
data class Chunk(val text: String, val grounded: Boolean = false)

/**
 * Gemini REST client (Generative Language API, v1beta) with:
 * - Automatic retry + multi-model fallback on HTTP 503 / 429 / 5xx
 * - Optional Groq OpenAI-compatible ultra-fast fallback streaming
 * Keys are sent only in HTTPS headers, never in URLs or logs.
 */
class GeminiClient {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    private val base = "https://generativelanguage.googleapis.com/v1beta"
    private val groqBase = "https://api.groq.com/openai/v1"
    private val json = "application/json".toMediaType()

    fun stream(
        apiKey: String,
        model: String,
        systemPrompt: String,
        turns: List<Turn>,
        grounding: Boolean
    ): Flow<Chunk> = flow {
        val bodyStr = JSONObject().apply {
            put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            put("contents", JSONArray().apply {
                turns.forEach { t ->
                    val parts = JSONArray().put(JSONObject().put("text", t.text))
                    if (t.imageBase64 != null) {
                        parts.put(JSONObject().put("inlineData", JSONObject()
                            .put("mimeType", t.mimeType).put("data", t.imageBase64)))
                    }
                    put(JSONObject().put("role", t.role).put("parts", parts))
                }
            })
            if (grounding) put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
        }.toString()

        val candidates = buildList {
            val primary = model.trim()
            if (primary.isNotEmpty()) add(primary)
            FALLBACK_MODELS.forEach { fb ->
                if (none { it.equals(fb, ignoreCase = true) }) add(fb)
            }
        }

        var lastError: GeminiException? = null
        for ((idx, candidate) in candidates.withIndex()) {
            // Retry primary model once on transient 503/429 before stepping down to fallback models.
            val attempts = if (idx == 0) 2 else 1
            for (attempt in 1..attempts) {
                currentCoroutineContext().ensureActive()
                val req = Request.Builder()
                    .url("$base/models/$candidate:streamGenerateContent?alt=sse")
                    .header("x-goog-api-key", apiKey)
                    .post(bodyStr.toRequestBody(json))
                    .build()
                val call = http.newCall(req)
                currentCoroutineContext().job.invokeOnCompletion { call.cancel() }
                var emitted = false
                try {
                    call.execute().use { resp ->
                        if (!resp.isSuccessful) {
                            val code = resp.code
                            val raw = resp.body?.string()
                            val transient = code == 429 || code == 404 || code in 500..599
                            val ex = GeminiException(describe(code, raw), retryable = transient)
                            if (!transient) throw ex // 400 / 401 / 403 should fail immediately
                            lastError = ex
                            if (attempt < attempts) delay(700)
                            return@use
                        }
                        val source = resp.body?.source() ?: throw GeminiException("Empty response from Gemini.", retryable = true)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val line = source.readUtf8Line() ?: break
                            if (!line.startsWith("data:")) continue
                            val payload = line.removePrefix("data:").trim()
                            if (payload.isEmpty() || payload == "[DONE]") continue
                            val cand = JSONObject(payload).optJSONArray("candidates")?.optJSONObject(0) ?: continue
                            val grounded = cand.has("groundingMetadata")
                            val parts = cand.optJSONObject("content")?.optJSONArray("parts") ?: continue
                            val sb = StringBuilder()
                            for (i in 0 until parts.length()) sb.append(parts.getJSONObject(i).optString("text"))
                            if (sb.isNotEmpty()) {
                                emitted = true
                                emit(Chunk(sb.toString(), grounded))
                            }
                        }
                        if (emitted) return@flow
                        lastError = GeminiException("Gemini returned an empty reply.", retryable = true)
                    }
                } catch (e: GeminiException) {
                    if (emitted || !e.retryable) throw e
                    lastError = e
                    if (attempt < attempts) delay(700)
                } catch (e: IOException) {
                    if (emitted) throw GeminiException("Connection dropped mid-reply. Please try again.")
                    lastError = GeminiException("Network problem while talking to Gemini. Check your connection and try again.", retryable = true)
                    if (attempt < attempts) delay(700)
                }
            }
        }
        throw lastError ?: GeminiException("Gemini is temporarily busy. Please try again shortly.", retryable = true)
    }.flowOn(Dispatchers.IO)

    /**
     * Ultra-fast Groq OpenAI-compatible fallback stream (llama-3.3-70b-versatile).
     * Automatically used when Gemini returns 503/429 and a Groq API key is saved.
     */
    fun streamGroq(
        apiKey: String,
        systemPrompt: String,
        turns: List<Turn>,
        model: String = GROQ_DEFAULT_MODEL
    ): Flow<Chunk> = flow {
        val messages = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", systemPrompt))
            turns.forEach { t ->
                val role = if (t.role == "model") "assistant" else "user"
                put(JSONObject().put("role", role).put("content", t.text))
            }
        }
        val body = JSONObject().apply {
            put("model", model)
            put("stream", true)
            put("temperature", 0.5)
            put("messages", messages)
        }
        val req = Request.Builder()
            .url("$groqBase/chat/completions")
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .post(body.toString().toRequestBody(json))
            .build()
        val call = http.newCall(req)
        currentCoroutineContext().job.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    val code = resp.code
                    val raw = resp.body?.string()
                    throw GeminiException(describeGroq(code, raw))
                }
                val source = resp.body?.source() ?: throw GeminiException("Empty response from Groq.")
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue
                    val payload = line.removePrefix("data:").trim()
                    if (payload.isEmpty() || payload == "[DONE]") continue
                    val delta = JSONObject(payload)
                        .optJSONArray("choices")?.optJSONObject(0)
                        ?.optJSONObject("delta")?.optString("content").orEmpty()
                    if (delta.isNotEmpty()) emit(Chunk(delta, grounded = false))
                }
            }
        } catch (e: GeminiException) {
            throw e
        } catch (e: IOException) {
            throw GeminiException("Network problem while talking to Groq backup. Check your connection.")
        }
    }.flowOn(Dispatchers.IO)

    /** Lightweight key + connectivity check for Gemini. */
    suspend fun test(apiKey: String, model: String): String = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("$base/models/${model.trim()}")
            .header("x-goog-api-key", apiKey)
            .get().build()
        try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw GeminiException(describe(resp.code, resp.body?.string()))
                "Connected. Key accepted and model \"${model.trim()}\" is available."
            }
        } catch (e: IOException) {
            throw GeminiException("Could not reach Google servers. Check your internet connection.")
        }
    }

    /** Lightweight key + connectivity check for Groq backup. */
    suspend fun testGroq(apiKey: String): String = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url("$groqBase/models")
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .get().build()
        try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw GeminiException(describeGroq(resp.code, resp.body?.string()))
                "Connected to Groq backup ($GROQ_DEFAULT_MODEL ready)."
            }
        } catch (e: IOException) {
            throw GeminiException("Could not reach Groq servers. Check your internet connection.")
        }
    }

    private fun describe(code: Int, raw: String?): String {
        val detail = try {
            JSONObject(raw ?: "").optJSONObject("error")?.optString("message").orEmpty()
        } catch (e: Exception) { "" }
        return when (code) {
            400 -> "Gemini rejected the request (400). ${detail.take(160)}"
            401, 403 -> "The API key was not accepted (HTTP $code). Check it in Settings → API Configuration."
            404 -> "That model name was not found. Pick another model in Settings → API Configuration."
            429 -> "Rate or quota limit reached (429). Wait a bit or add a free Groq backup key in API Configuration."
            in 500..599 -> "Gemini is busy right now (HTTP $code). Try again shortly or add a free Groq backup key."
            else -> "Unexpected response from Gemini (HTTP $code)."
        }
    }

    private fun describeGroq(code: Int, raw: String?): String {
        val detail = try {
            JSONObject(raw ?: "").optJSONObject("error")?.optString("message").orEmpty()
        } catch (e: Exception) { "" }
        return when (code) {
            401, 403 -> "Groq API key was not accepted (HTTP $code). Check it in Settings → API Configuration."
            429 -> "Groq rate limit reached (429). Please wait a few seconds."
            in 500..599 -> "Groq backup is temporarily busy (HTTP $code)."
            else -> "Groq error (HTTP $code). ${detail.take(120)}"
        }
    }

    companion object {
        val FALLBACK_MODELS = listOf("gemini-3.5-flash-lite", "gemini-2.5-flash-lite", "gemini-4-hydrogen")
        const val GROQ_DEFAULT_MODEL = "llama-3.3-70b-versatile"
    }
}
