package com.eva.ai.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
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

class GeminiException(val userMessage: String) : Exception(userMessage)

data class Turn(val role: String, val text: String, val imageBase64: String? = null)

/** One streamed piece of a model reply. */
data class Chunk(val text: String, val grounded: Boolean = false)

/**
 * Minimal Gemini REST client (Generative Language API, v1beta).
 * The key is sent in the x-goog-api-key header, never in the URL, and is never logged.
 */
class GeminiClient {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    private val base = "https://generativelanguage.googleapis.com/v1beta"
    private val json = "application/json".toMediaType()

    fun stream(
        apiKey: String,
        model: String,
        systemPrompt: String,
        turns: List<Turn>,
        grounding: Boolean
    ): Flow<Chunk> = flow {
        val body = JSONObject().apply {
            put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            put("contents", JSONArray().apply {
                turns.forEach { t ->
                    val parts = JSONArray().put(JSONObject().put("text", t.text))
                    if (t.imageBase64 != null) {
                        parts.put(JSONObject().put("inlineData", JSONObject()
                            .put("mimeType", "image/jpeg").put("data", t.imageBase64)))
                    }
                    put(JSONObject().put("role", t.role).put("parts", parts))
                }
            })
            if (grounding) put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
        }
        val req = Request.Builder()
            .url("$base/models/${model.trim()}:streamGenerateContent?alt=sse")
            .header("x-goog-api-key", apiKey)
            .post(body.toString().toRequestBody(json))
            .build()
        val call = http.newCall(req)
        currentCoroutineContext().job.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) throw GeminiException(describe(resp.code, resp.body?.string()))
                val source = resp.body?.source() ?: throw GeminiException("Empty response from Gemini.")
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
                    if (sb.isNotEmpty()) emit(Chunk(sb.toString(), grounded))
                }
            }
        } catch (e: GeminiException) {
            throw e
        } catch (e: IOException) {
            throw GeminiException("Network problem while talking to Gemini. Check your connection and try again.")
        }
    }.flowOn(Dispatchers.IO)

    /** Lightweight key + connectivity check. Returns a human-readable success message or throws. */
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

    private fun describe(code: Int, raw: String?): String {
        val detail = try {
            JSONObject(raw ?: "").optJSONObject("error")?.optString("message").orEmpty()
        } catch (e: Exception) { "" }
        return when (code) {
            400 -> "Gemini rejected the request (400). ${detail.take(160)}"
            401, 403 -> "The API key was not accepted (HTTP $code). Check it in Settings → API Configuration."
            404 -> "That model name was not found. Pick another model in Settings → API Configuration."
            429 -> "Rate or quota limit reached (429). Wait a bit or check your Gemini quota."
            in 500..599 -> "Gemini is having trouble right now (HTTP $code). Try again shortly."
            else -> "Unexpected response from Gemini (HTTP $code)."
        }
    }
}
