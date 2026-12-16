package com.eva.ai.voice

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

sealed interface VoskModelState {
    data object Missing : VoskModelState
    data class Downloading(val percent: Int) : VoskModelState
    data object Extracting : VoskModelState
    data class Ready(val path: String) : VoskModelState
    data class Error(val message: String) : VoskModelState
}

/**
 * Downloads, validates and manages the on-device Indian-English Vosk speech model (~36 MB)
 * inside app-private storage (`filesDir/vosk-model`). Zero bundled bloat in the APK.
 */
object VoskModelManager {
    private const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip"
    private const val MODEL_DIR_NAME = "vosk-model"

    private val _state = MutableStateFlow<VoskModelState>(VoskModelState.Missing)
    val state: StateFlow<VoskModelState> get() = _state

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private fun modelDir(ctx: Context): File = File(ctx.applicationContext.filesDir, MODEL_DIR_NAME)

    private fun isValidModelDir(dir: File): Boolean =
        dir.isDirectory && (File(dir, "conf/model.conf").exists() || File(dir, "am/final.mdl").exists())

    fun readyModelPath(ctx: Context): String? {
        val dir = modelDir(ctx)
        return if (isValidModelDir(dir)) dir.absolutePath else null
    }

    fun refresh(ctx: Context) {
        if (_state.value is VoskModelState.Downloading || _state.value is VoskModelState.Extracting) return
        val path = readyModelPath(ctx)
        _state.value = if (path != null) VoskModelState.Ready(path) else VoskModelState.Missing
    }

    suspend fun downloadAndInstall(ctx: Context) = withContext(Dispatchers.IO) {
        val cur = _state.value
        if (cur is VoskModelState.Downloading || cur is VoskModelState.Extracting) return@withContext
        val appCtx = ctx.applicationContext
        val tmpZip = File(appCtx.cacheDir, "vosk_model_dl.zip")
        val tmpExtract = File(appCtx.cacheDir, "vosk_model_extract")
        val target = modelDir(appCtx)

        try {
            _state.value = VoskModelState.Downloading(0)
            val req = Request.Builder().url(MODEL_URL).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    _state.value = VoskModelState.Error("Download failed (HTTP ${resp.code}).")
                    return@withContext
                }
                val body = resp.body ?: run {
                    _state.value = VoskModelState.Error("Empty response from model server.")
                    return@withContext
                }
                val total = body.contentLength()
                var copied = 0L
                var lastPct = -1
                body.byteStream().use { input ->
                    FileOutputStream(tmpZip).use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            copied += n
                            val pct = if (total > 0L) ((copied * 100L) / total).toInt().coerceIn(0, 100) else 0
                            if (pct != lastPct) {
                                lastPct = pct
                                _state.value = VoskModelState.Downloading(pct)
                            }
                        }
                    }
                }
            }

            _state.value = VoskModelState.Extracting
            tmpExtract.deleteRecursively()
            tmpExtract.mkdirs()
            val baseCanon = tmpExtract.canonicalPath

            ZipInputStream(tmpZip.inputStream().buffered()).use { zis ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val dest = File(tmpExtract, entry.name)
                    if (!dest.canonicalPath.startsWith(baseCanon + File.separator)) {
                        zis.closeEntry()
                        continue
                    }
                    if (entry.isDirectory) {
                        dest.mkdirs()
                    } else {
                        dest.parentFile?.mkdirs()
                        FileOutputStream(dest).use { out ->
                            while (true) {
                                val n = zis.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                    zis.closeEntry()
                }
            }

            // Locate the actual model root (usually one nested folder like vosk-model-small-en-in-0.4/).
            val extractedRoot = when {
                isValidModelDir(tmpExtract) -> tmpExtract
                else -> tmpExtract.listFiles()?.firstOrNull { isValidModelDir(it) }
            } ?: run {
                _state.value = VoskModelState.Error("Downloaded archive didn't contain a valid Vosk model.")
                return@withContext
            }

            target.deleteRecursively()
            if (!extractedRoot.renameTo(target)) {
                extractedRoot.copyRecursively(target, overwrite = true)
            }

            if (isValidModelDir(target)) {
                _state.value = VoskModelState.Ready(target.absolutePath)
            } else {
                _state.value = VoskModelState.Error("Model installation verification failed.")
            }
        } catch (e: Exception) {
            _state.value = VoskModelState.Error(e.message ?: "Offline model download failed.")
        } finally {
            tmpZip.delete()
            tmpExtract.deleteRecursively()
        }
    }

    suspend fun deleteModel(ctx: Context) = withContext(Dispatchers.IO) {
        modelDir(ctx).deleteRecursively()
        _state.value = VoskModelState.Missing
    }
}
