package com.eva.ai.mediapipe

import android.content.Context
import android.util.Log
import com.eva.ai.data.MemoryEntity
import com.eva.ai.device.DeviceRamGate
import com.eva.ai.device.RamTier
import com.google.mediapipe.tasks.components.containers.Embedding
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.text.textembedder.TextEmbedder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

sealed class SmartMemoryModelState {
    data object Missing : SmartMemoryModelState()
    data class Downloading(val percent: Int) : SmartMemoryModelState()
    data class Ready(val sizeMb: Long) : SmartMemoryModelState()
    data class Error(val message: String) : SmartMemoryModelState()
}

/**
 * On-device MediaPipe TextEmbedder semantic memory engine for 6 GB+ devices.
 * - Downloads universal_sentence_encoder.tflite on demand to filesDir/eva_models/ (never bundled in APK).
 * - Performs cosine-similarity semantic recall over existing List<MemoryEntity> without touching Db.kt.
 * - Falls back automatically to keyword + recency scoring if the model is not downloaded or unavailable.
 */
class SmartMemoryEngine(
    private val context: Context,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()
) {
    companion object {
        private const val TAG = "SmartMemoryEngine"
        private const val MODELS_DIR = "eva_models"
        private const val MODEL_FILE_NAME = "universal_sentence_encoder.tflite"
        const val DEFAULT_MODEL_URL =
            "https://storage.googleapis.com/mediapipe-models/text_embedder/universal_sentence_encoder/float32/latest/universal_sentence_encoder.tflite"
        private const val MIN_VALID_BYTES = 100_000L
    }

    private val modelDir: File = File(context.filesDir, MODELS_DIR)
    private val modelFile: File = File(modelDir, MODEL_FILE_NAME)
    private val embedderMutex = Mutex()
    private val downloadMutex = Mutex()

    @Volatile
    private var embedder: TextEmbedder? = null

    private val embeddingCache = ConcurrentHashMap<Long, Pair<Int, Embedding>>()

    private val _modelState = MutableStateFlow(computeDiskState())
    val modelState: StateFlow<SmartMemoryModelState> = _modelState.asStateFlow()

    fun refreshState() {
        if (_modelState.value !is SmartMemoryModelState.Downloading) {
            _modelState.value = computeDiskState()
        }
    }

    fun isModelDownloaded(): Boolean = modelFile.exists() && modelFile.length() >= MIN_VALID_BYTES

    suspend fun downloadModel(url: String = DEFAULT_MODEL_URL): Result<Unit> = downloadMutex.withLock {
        withContext(Dispatchers.IO) {
            if (DeviceRamGate.inspect(context).tier == RamTier.UNSUPPORTED) {
                val msg = "Requires 6 GB+ physical RAM."
                _modelState.value = SmartMemoryModelState.Error(msg)
                return@withContext Result.failure(IllegalStateException(msg))
            }
            try {
                if (!modelDir.exists()) modelDir.mkdirs()
                val tmpFile = File(modelDir, "$MODEL_FILE_NAME.part")
                _modelState.value = SmartMemoryModelState.Downloading(0)

                val request = Request.Builder().url(url).build()
                httpClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val err = "Download failed (HTTP ${resp.code})"
                        _modelState.value = SmartMemoryModelState.Error(err)
                        return@withContext Result.failure(IllegalStateException(err))
                    }
                    val body = resp.body ?: error("Empty response body")
                    val total = body.contentLength()
                    var downloaded = 0L
                    var lastPct = -1

                    body.byteStream().use { input ->
                        FileOutputStream(tmpFile).use { out ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                val read = input.read(buf)
                                if (read == -1) break
                                out.write(buf, 0, read)
                                downloaded += read
                                if (total > 0L) {
                                    val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        _modelState.value = SmartMemoryModelState.Downloading(pct)
                                    }
                                }
                            }
                            out.flush()
                        }
                    }
                }

                if (tmpFile.length() < MIN_VALID_BYTES) {
                    tmpFile.delete()
                    val err = "Downloaded model file is incomplete."
                    _modelState.value = SmartMemoryModelState.Error(err)
                    return@withContext Result.failure(IllegalStateException(err))
                }

                if (modelFile.exists()) modelFile.delete()
                if (!tmpFile.renameTo(modelFile)) {
                    tmpFile.copyTo(modelFile, overwrite = true)
                    tmpFile.delete()
                }
                close()
                _modelState.value = computeDiskState()
                Result.success(Unit)
            } catch (e: Exception) {
                Log.w(TAG, "Embedder download failed: ${e.message}")
                val msg = e.message ?: "Download failed"
                _modelState.value = SmartMemoryModelState.Error(msg)
                Result.failure(e)
            }
        }
    }

    suspend fun deleteModel() = withContext(Dispatchers.IO) {
        close()
        if (modelFile.exists()) modelFile.delete()
        val part = File(modelDir, "$MODEL_FILE_NAME.part")
        if (part.exists()) part.delete()
        _modelState.value = SmartMemoryModelState.Missing
    }

    /**
     * Semantic cosine-similarity search over existing Room MemoryEntity list.
     * Transparently falls back to keyword overlap + recency when model isn't downloaded.
     */
    suspend fun recall(
        query: String,
        memories: List<MemoryEntity>,
        limit: Int = 6
    ): List<String> = withContext(Dispatchers.Default) {
        if (memories.isEmpty()) return@withContext emptyList()
        val trimmedQuery = query.trim()
        if (trimmedQuery.isEmpty()) return@withContext memories.take(limit).map { it.content }

        if (DeviceRamGate.inspect(context).tier == RamTier.UNSUPPORTED || !isModelDownloaded()) {
            return@withContext keywordFallback(trimmedQuery, memories, limit)
        }

        val instance = ensureEmbedder() ?: return@withContext keywordFallback(trimmedQuery, memories, limit)

        return@withContext try {
            val queryEmb = instance.embed(trimmedQuery).embeddingResult().embeddings().firstOrNull()
                ?: return@withContext keywordFallback(trimmedQuery, memories, limit)

            val liveIds = memories.mapTo(HashSet(memories.size)) { it.id }
            embeddingCache.keys.retainAll(liveIds)

            val queryTokens = tokenize(trimmedQuery)
            val scored = memories.mapIndexed { idx, mem ->
                val text = if (mem.tags.isBlank()) mem.content else "${mem.content} (${mem.tags})"
                val contentHash = text.hashCode()
                val cached = embeddingCache[mem.id]
                val memEmb = if (cached != null && cached.first == contentHash) {
                    cached.second
                } else {
                    val computed = instance.embed(text).embeddingResult().embeddings().firstOrNull()
                    if (computed != null) {
                        embeddingCache[mem.id] = contentHash to computed
                    }
                    computed
                }

                val cosine = if (memEmb != null) {
                    TextEmbedder.cosineSimilarity(queryEmb, memEmb)
                } else {
                    0.0
                }
                val hay = text.lowercase()
                val keywordBoost = if (queryTokens.isEmpty()) 0.0 else {
                    (queryTokens.count { hay.contains(it) }.toDouble() / queryTokens.size) * 0.15
                }
                val recencyBonus = if (idx < 4) 0.04 else 0.0
                (cosine + keywordBoost + recencyBonus) to mem.content
            }.sortedByDescending { it.first }

            scored.take(limit).map { it.second }
        } catch (e: Exception) {
            Log.w(TAG, "Semantic recall failed; using keyword fallback: ${e.message}")
            keywordFallback(trimmedQuery, memories, limit)
        }
    }

    suspend fun close() {
        embedderMutex.withLock {
            runCatching { embedder?.close() }
            embedder = null
            embeddingCache.clear()
        }
    }

    private suspend fun ensureEmbedder(): TextEmbedder? = embedderMutex.withLock {
        embedder?.let { return@withLock it }
        if (!isModelDownloaded()) return@withLock null
        return@withLock try {
            val buffer: MappedByteBuffer = FileInputStream(modelFile).use { fis ->
                fis.channel.map(FileChannel.MapMode.READ_ONLY, 0L, modelFile.length())
            }
            val baseOptions = BaseOptions.builder()
                .setModelAssetBuffer(buffer)
                .build()
            val options = TextEmbedder.TextEmbedderOptions.builder()
                .setBaseOptions(baseOptions)
                .setL2Normalize(true)
                .build()
            TextEmbedder.createFromOptions(context.applicationContext, options).also {
                embedder = it
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to initialize TextEmbedder: ${e.message}")
            null
        }
    }

    private fun keywordFallback(query: String, memories: List<MemoryEntity>, limit: Int): List<String> {
        val tokens = tokenize(query)
        val scored = memories.mapIndexed { idx, m ->
            val hay = (m.content + " " + m.tags).lowercase()
            val overlap = tokens.count { hay.contains(it) }
            val recencyBonus = if (idx < 4) 1 else 0
            (overlap * 3 + recencyBonus) to m.content
        }.sortedByDescending { it.first }
        return scored.take(limit).map { it.second }
    }

    private fun tokenize(text: String): Set<String> =
        text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 3 }.toSet()

    private fun computeDiskState(): SmartMemoryModelState {
        return if (isModelDownloaded()) {
            SmartMemoryModelState.Ready((modelFile.length() / (1024L * 1024L)).coerceAtLeast(1L))
        } else {
            SmartMemoryModelState.Missing
        }
    }
}
