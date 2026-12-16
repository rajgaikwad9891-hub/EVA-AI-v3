package com.eva.ai.net

import com.eva.ai.data.DEFAULT_LOCAL_ENDPOINT
import com.eva.ai.data.DEFAULT_LOCAL_MODEL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class LocalLlmException(val userMessage: String) : Exception(userMessage)

/**
 * Client for a local model server. Two protocols are supported and chosen automatically:
 *  1. Ollama native chat  - POST {endpoint}/api/chat (newline-delimited JSON stream)
 *  2. OpenAI-compatible   - POST {endpoint}/v1/chat/completions (SSE stream), which is what llama.cpp's
 *     `llama-server` exposes. Used when the server answers 404 for /api/chat.
 *
 * The default endpoint http://127.0.0.1:11434 is the phone itself (e.g. Ollama or llama.cpp running in Termux).
 * No API key is needed and nothing leaves the device unless you point the endpoint at another machine.
 */
class LocalLlmClient {
    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        // Small phones can take a long time to produce the first token of a local model.
        .readTimeout(180, TimeUnit.SECONDS)
        .build()
    private val json = "application/json".toMediaType()

    private fun baseUrl(endpoint: String): String {
        var e = endpoint.trim().trimEnd('/')
        if (e.isEmpty()) e = DEFAULT_LOCAL_ENDPOINT
        if (!e.contains("://")) e = "http://$e"
        return e
    }

    fun stream(endpoint: String, model: String, systemPrompt: String, turns: List<Turn>): Flow<Chunk> = flow {
        val base = baseUrl(endpoint)
        if (base.toHttpUrlOrNull() == null) throw LocalLlmException("The Local LLM endpoint \"$endpoint\" isn't a valid address. Example: $DEFAULT_LOCAL_ENDPOINT")
        val name = model.trim().ifEmpty { DEFAULT_LOCAL_MODEL }
        val job = currentCoroutineContext().job

        fun post(url: String, body: JSONObject): Response {
            val call = http.newCall(Request.Builder().url(url).post(body.toString().toRequestBody(json)).build())
            job.invokeOnCompletion { call.cancel() }
            return call.execute()
        }

        try {
            var ollama = true
            var resp = post("$base/api/chat", ollamaBody(name, systemPrompt, turns))
            if (resp.code == 404 || resp.code == 405) {
                val raw = resp.use { it.body?.string() }.orEmpty()
                // Ollama also uses 404 when the *model* is missing; only fall back when the route itself is missing.
                if (raw.contains("model", ignoreCase = true)) throw LocalLlmException(describe(404, raw, name))
                ollama = false
                resp = post("$base/v1/chat/completions", openAiBody(name, systemPrompt, turns))
            }
            resp.use { r ->
                if (!r.isSuccessful) throw LocalLlmException(describe(r.code, r.body?.string(), name))
                val source = r.body?.source() ?: throw LocalLlmException("The local LLM sent an empty response.")
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = source.readUtf8Line() ?: break
                    val text = (if (ollama) parseOllamaLine(line) else parseOpenAiLine(line)) ?: continue
                    if (text.isNotEmpty()) emit(Chunk(text))
                }
            }
        } catch (e: LocalLlmException) {
            throw e
        } catch (e: IOException) {
            throw LocalLlmException(
                "Couldn't reach the local LLM at $base. Start Ollama (ollama serve) or llama.cpp's llama-server " +
                    "(for example in Termux), then check Settings → API Configuration → Local LLM."
            )
        } catch (e: org.json.JSONException) {
            throw LocalLlmException("The local LLM sent a reply EVA couldn't read. Is the endpoint an Ollama or llama.cpp server?")
        }
    }.flowOn(Dispatchers.IO)

    private fun parseOllamaLine(line: String): String? {
        if (line.isBlank()) return null
        val o = JSONObject(line)
        o.optString("error").takeIf { it.isNotEmpty() }?.let { throw LocalLlmException("The local LLM reported: ${it.take(160)}") }
        return o.optJSONObject("message")?.optString("content")
    }

    private fun parseOpenAiLine(line: String): String? {
        if (!line.startsWith("data:")) return null
        val payload = line.removePrefix("data:").trim()
        if (payload.isEmpty() || payload == "[DONE]") return null
        val delta = JSONObject(payload).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta") ?: return null
        return delta.optString("content").takeIf { it != "null" }
    }

    private fun ollamaBody(model: String, system: String, turns: List<Turn>) = JSONObject().apply {
        put("model", model)
        put("stream", true)
        put("messages", JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", system))
            turns.forEach { t ->
                val m = JSONObject().put("role", if (t.role == "model") "assistant" else "user").put("content", t.text)
                if (t.imageBase64 != null) m.put("images", JSONArray().put(t.imageBase64))
                put(m)
            }
        })
    }

    private fun openAiBody(model: String, system: String, turns: List<Turn>) = JSONObject().apply {
        put("model", model)
        put("stream", true)
        put("messages", JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", system))
            turns.forEach { t ->
                val role = if (t.role == "model") "assistant" else "user"
                if (t.imageBase64 != null) {
                    val parts = JSONArray()
                        .put(JSONObject().put("type", "text").put("text", t.text))
                        .put(JSONObject().put("type", "image_url").put("image_url",
                            JSONObject().put("url", "data:image/jpeg;base64,${t.imageBase64}")))
                    put(JSONObject().put("role", role).put("content", parts))
                } else put(JSONObject().put("role", role).put("content", t.text))
            }
        })
    }

    /** Connectivity + model check. Returns a human-readable success message or throws [LocalLlmException]. */
    suspend fun test(endpoint: String, model: String): String = withContext(Dispatchers.IO) {
        val base = baseUrl(endpoint)
        if (base.toHttpUrlOrNull() == null) throw LocalLlmException("That isn't a valid address. Example: $DEFAULT_LOCAL_ENDPOINT")
        val name = model.trim().ifEmpty { DEFAULT_LOCAL_MODEL }
        try {
            http.newCall(Request.Builder().url("$base/api/tags").get().build()).execute().use { r ->
                if (r.isSuccessful) {
                    val models = JSONObject(r.body?.string().orEmpty()).optJSONArray("models") ?: JSONArray()
                    val names = (0 until models.length()).map { models.getJSONObject(it).optString("name") }
                    val found = names.any { it == name || it.substringBefore(":") == name }
                    return@withContext if (found) "Connected to Ollama. Model \"$name\" is available."
                    else "Connected to Ollama, but model \"$name\" isn't installed. Run: ollama pull $name" +
                        (if (names.isNotEmpty()) " (installed: ${names.take(5).joinToString()})" else "")
                }
            }
            http.newCall(Request.Builder().url("$base/v1/models").get().build()).execute().use { r ->
                if (r.isSuccessful) return@withContext "Connected to an OpenAI-compatible server (llama.cpp). It will use whichever model it has loaded."
                throw LocalLlmException(describe(r.code, r.body?.string(), name))
            }
        } catch (e: IOException) {
            throw LocalLlmException("Couldn't reach $base. Is Ollama / llama-server running?")
        } catch (e: org.json.JSONException) {
            throw LocalLlmException("Reached $base, but it didn't look like an Ollama or llama.cpp server.")
        }
    }

    private fun describe(code: Int, raw: String?, model: String): String {
        val detail: String = try {
            val o = JSONObject(raw ?: "")
            o.optJSONObject("error")?.optString("message") ?: o.optString("error")
        } catch (e: Exception) {
            ""
        }
        return when (code) {
            404 -> "The local LLM doesn't have a model named \"$model\". Pull/load it first (e.g. ollama pull $model) or change the model in Settings."
            400 -> "The local LLM rejected the request (400). ${detail.take(160)}"
            in 500..599 -> "The local LLM hit an error (HTTP $code). ${detail.take(160)}".trim()
            else -> "Unexpected response from the local LLM (HTTP $code)."
        }
    }
}
