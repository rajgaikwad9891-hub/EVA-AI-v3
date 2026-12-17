package com.eva.ai.mediapipe

import android.Manifest
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.PanTool
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.eva.ai.device.DeviceRamGate
import com.eva.ai.device.RamTier
import com.eva.ai.ui.components.glass
import com.eva.ai.ui.theme.EvaColors
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import com.google.mediapipe.tasks.genai.llminference.ProgressListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class GemmaModelSpec(
    val id: String,
    val label: String,
    val fileName: String,
    val requiredTier: RamTier,
    val minAvailBytes: Long,
    val sizeHint: String,
    val maxTokens: Int
) {
    GEMMA_1B_2B(
        id = "gemma_1b_2b",
        label = "Gemma 1B–2B",
        fileName = "gemma_1b_2b.task",
        requiredTier = RamTier.TIER_6GB,
        minAvailBytes = 1_500_000_000L,
        sizeHint = "~0.6–1.3 GB · 6 GB+ RAM",
        maxTokens = 1024
    ),
    GEMMA_4B(
        id = "gemma_4b",
        label = "Gemma 4B+",
        fileName = "gemma_4b.task",
        requiredTier = RamTier.TIER_8GB_PLUS,
        minAvailBytes = 3_200_000_000L,
        sizeHint = "~2.5–3.0 GB · 8 GB+ RAM only",
        maxTokens = 1536
    )
}

sealed class ModelDownloadState {
    data object Idle : ModelDownloadState()
    data class Downloading(
        val spec: GemmaModelSpec,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val percent: Int
    ) : ModelDownloadState()
    data class Importing(val spec: GemmaModelSpec) : ModelDownloadState()
    data class Ready(val spec: GemmaModelSpec, val sizeBytes: Long) : ModelDownloadState()
    data class Error(val message: String) : ModelDownloadState()
}

class OfflineGemmaManager(
    private val context: Context,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()
) {
    companion object {
        private const val TAG = "OfflineGemmaManager"
        private const val MODELS_DIR = "eva_models"
        private const val IDLE_UNLOAD_MS = 5 * 60 * 1_000L
        private const val MIN_VALID_TASK_BYTES = 50_000_000L
    }

    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val modelsDir: File = File(context.filesDir, MODELS_DIR)
    private val llmMutex = Mutex()
    private val downloadMutex = Mutex()

    @Volatile
    private var activeDownloadCall: Call? = null

    @Volatile
    private var loadedSpec: GemmaModelSpec? = null

    @Volatile
    private var llmInference: LlmInference? = null

    private var idleUnloadJob: Job? = null

    val ramInfo = DeviceRamGate.inspect(context)

    private val _selectedSpec = MutableStateFlow(GemmaModelSpec.GEMMA_1B_2B)
    val selectedSpec: StateFlow<GemmaModelSpec> = _selectedSpec.asStateFlow()

    private val _offlinePreferred = MutableStateFlow(false)
    val offlinePreferred: StateFlow<Boolean> = _offlinePreferred.asStateFlow()

    private val _downloadState = MutableStateFlow(computeDiskState(GemmaModelSpec.GEMMA_1B_2B))
    val downloadState: StateFlow<ModelDownloadState> = _downloadState.asStateFlow()

    fun modelFile(spec: GemmaModelSpec): File = File(modelsDir, spec.fileName)

    fun isSpecAllowed(spec: GemmaModelSpec): Boolean = when (spec.requiredTier) {
        RamTier.UNSUPPORTED -> false
        RamTier.TIER_6GB -> ramInfo.tier == RamTier.TIER_6GB || ramInfo.tier == RamTier.TIER_8GB_PLUS
        RamTier.TIER_8GB_PLUS -> ramInfo.tier == RamTier.TIER_8GB_PLUS
    }

    fun isModelDownloaded(spec: GemmaModelSpec = _selectedSpec.value): Boolean {
        val f = modelFile(spec)
        return f.exists() && f.length() >= MIN_VALID_TASK_BYTES
    }

    fun hasAnyReadyModel(): Boolean =
        GemmaModelSpec.entries.any { isSpecAllowed(it) && isModelDownloaded(it) }

    fun activeReadySpec(): GemmaModelSpec? {
        val cur = _selectedSpec.value
        if (isSpecAllowed(cur) && isModelDownloaded(cur)) return cur
        return GemmaModelSpec.entries.firstOrNull { isSpecAllowed(it) && isModelDownloaded(it) }
    }

    fun selectSpec(spec: GemmaModelSpec): Boolean {
        if (!isSpecAllowed(spec)) return false
        _selectedSpec.value = spec
        if (_downloadState.value !is ModelDownloadState.Downloading &&
            _downloadState.value !is ModelDownloadState.Importing
        ) {
            _downloadState.value = computeDiskState(spec)
        }
        return true
    }

    fun setOfflinePreferred(enabled: Boolean) {
        _offlinePreferred.value = enabled && hasAnyReadyModel()
    }

    fun refreshState() {
        if (_downloadState.value !is ModelDownloadState.Downloading &&
            _downloadState.value !is ModelDownloadState.Importing
        ) {
            _downloadState.value = computeDiskState(_selectedSpec.value)
        }
    }

    suspend fun downloadModel(
        spec: GemmaModelSpec,
        downloadUrl: String,
        bearerToken: String? = null
    ): Result<Unit> = downloadMutex.withLock {
        withContext(Dispatchers.IO) {
            if (!isSpecAllowed(spec)) {
                val msg = "${spec.label} requires 8 GB+ physical RAM."
                _downloadState.value = ModelDownloadState.Error(msg)
                return@withContext Result.failure(IllegalStateException(msg))
            }
            val cleanUrl = downloadUrl.trim()
            if (!cleanUrl.startsWith("https://")) {
                val msg = "Enter a valid https:// .task model URL."
                _downloadState.value = ModelDownloadState.Error(msg)
                return@withContext Result.failure(IllegalArgumentException(msg))
            }

            try {
                if (!modelsDir.exists()) modelsDir.mkdirs()
                val partFile = File(modelsDir, "${spec.fileName}.part")
                val targetFile = modelFile(spec)
                val existingBytes = if (partFile.exists()) partFile.length() else 0L

                val reqBuilder = Request.Builder().url(cleanUrl)
                if (existingBytes > 0L) {
                    reqBuilder.addHeader("Range", "bytes=$existingBytes-")
                }
                if (!bearerToken.isNullOrBlank()) {
                    reqBuilder.addHeader("Authorization", "Bearer ${bearerToken.trim()}")
                }

                val call = httpClient.newCall(reqBuilder.build())
                activeDownloadCall = call
                _downloadState.value = ModelDownloadState.Downloading(spec, existingBytes, -1L, 0)

                call.execute().use { resp ->
                    if (!resp.isSuccessful && resp.code != 206) {
                        val err = "Download failed (HTTP ${resp.code}). Verify the .task URL or import a local .task file."
                        _downloadState.value = ModelDownloadState.Error(err)
                        return@withContext Result.failure(IllegalStateException(err))
                    }
                    val body = resp.body ?: error("Empty download body")
                    val appendMode = (resp.code == 206 && existingBytes > 0L)
                    val startOffset = if (appendMode) existingBytes else 0L
                    val remainingLen = body.contentLength()
                    val totalBytes = if (remainingLen > 0L) startOffset + remainingLen else -1L
                    var downloaded = startOffset
                    var lastPct = -1

                    body.byteStream().use { input ->
                        FileOutputStream(partFile, appendMode).use { out ->
                            val buf = ByteArray(32 * 1024)
                            while (true) {
                                val read = input.read(buf)
                                if (read == -1) break
                                out.write(buf, 0, read)
                                downloaded += read
                                val pct = if (totalBytes > 0L) {
                                    ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                } else 0
                                if (pct != lastPct || downloaded - startOffset < 64 * 1024) {
                                    lastPct = pct
                                    _downloadState.value = ModelDownloadState.Downloading(
                                        spec = spec,
                                        downloadedBytes = downloaded,
                                        totalBytes = totalBytes,
                                        percent = pct
                                    )
                                }
                            }
                            out.flush()
                        }
                    }
                }

                if (partFile.length() < MIN_VALID_TASK_BYTES) {
                    val err = "File too small to be a valid Gemma .task bundle (${partFile.length() / (1024 * 1024)} MB)."
                    partFile.delete()
                    _downloadState.value = ModelDownloadState.Error(err)
                    return@withContext Result.failure(IllegalStateException(err))
                }

                if (loadedSpec == spec) unload()
                if (targetFile.exists()) targetFile.delete()
                if (!partFile.renameTo(targetFile)) {
                    partFile.copyTo(targetFile, overwrite = true)
                    partFile.delete()
                }
                _selectedSpec.value = spec
                _downloadState.value = ModelDownloadState.Ready(spec, targetFile.length())
                Result.success(Unit)
            } catch (e: Exception) {
                Log.w(TAG, "Gemma download interrupted/failed: ${e.message}")
                val msg = if (activeDownloadCall?.isCanceled() == true) {
                    "Download paused (resumable)."
                } else {
                    e.message ?: "Download failed"
                }
                _downloadState.value = ModelDownloadState.Error(msg)
                Result.failure(e)
            } finally {
                activeDownloadCall = null
            }
        }
    }

    fun cancelDownload() {
        runCatching { activeDownloadCall?.cancel() }
    }

    suspend fun importLocalTaskFile(uri: Uri, spec: GemmaModelSpec = _selectedSpec.value): Result<Unit> =
        downloadMutex.withLock {
            withContext(Dispatchers.IO) {
                if (!isSpecAllowed(spec)) {
                    val msg = "${spec.label} requires 8 GB+ physical RAM."
                    _downloadState.value = ModelDownloadState.Error(msg)
                    return@withContext Result.failure(IllegalStateException(msg))
                }
                try {
                    if (!modelsDir.exists()) modelsDir.mkdirs()
                    _downloadState.value = ModelDownloadState.Importing(spec)
                    val tmpFile = File(modelsDir, "${spec.fileName}.import")
                    val targetFile = modelFile(spec)

                    context.contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(tmpFile).use { out ->
                            input.copyTo(out, bufferSize = 64 * 1024)
                            out.flush()
                        }
                    } ?: error("Cannot open selected .task file.")

                    if (tmpFile.length() < MIN_VALID_TASK_BYTES) {
                        tmpFile.delete()
                        val err = "Selected file is too small to be a valid Gemma .task model."
                        _downloadState.value = ModelDownloadState.Error(err)
                        return@withContext Result.failure(IllegalStateException(err))
                    }

                    if (loadedSpec == spec) unload()
                    if (targetFile.exists()) targetFile.delete()
                    if (!tmpFile.renameTo(targetFile)) {
                        tmpFile.copyTo(targetFile, overwrite = true)
                        tmpFile.delete()
                    }
                    _selectedSpec.value = spec
                    _downloadState.value = ModelDownloadState.Ready(spec, targetFile.length())
                    Result.success(Unit)
                } catch (e: Exception) {
                    Log.w(TAG, "Local .task import failed: ${e.message}")
                    val msg = e.message ?: "Import failed"
                    _downloadState.value = ModelDownloadState.Error(msg)
                    Result.failure(e)
                }
            }
        }

    suspend fun deleteModel(spec: GemmaModelSpec = _selectedSpec.value) = withContext(Dispatchers.IO) {
        cancelDownload()
        if (loadedSpec == spec) unload()
        val f = modelFile(spec)
        if (f.exists()) f.delete()
        val part = File(modelsDir, "${spec.fileName}.part")
        if (part.exists()) part.delete()
        if (!hasAnyReadyModel()) _offlinePreferred.value = false
        _downloadState.value = computeDiskState(spec)
    }

    fun generateStream(
        prompt: String,
        spec: GemmaModelSpec? = activeReadySpec()
    ): Flow<String> = callbackFlow {
        val targetSpec = spec ?: throw IllegalStateException("No offline Gemma .task model downloaded.")
        if (!isSpecAllowed(targetSpec)) {
            throw IllegalStateException("${targetSpec.label} requires 8 GB+ physical RAM.")
        }
        if (!isModelDownloaded(targetSpec)) {
            throw IllegalStateException("${targetSpec.label} is not downloaded yet.")
        }

        val llm = withContext(Dispatchers.IO) { ensureLoaded(targetSpec) }
        val sessionOptions = LlmInferenceSession.LlmInferenceSessionOptions.builder()
            .setTopK(40)
            .setTopP(0.9f)
            .setTemperature(0.7f)
            .build()

        val session = withContext(Dispatchers.IO) {
            LlmInferenceSession.createFromOptions(llm, sessionOptions)
        }
        val closedFlag = AtomicBoolean(false)

        try {
            session.addQueryChunk(prompt)
            val future = session.generateResponseAsync(
                ProgressListener<String> { partialResult, done ->
                    if (!partialResult.isNullOrEmpty()) {
                        trySend(partialResult)
                    }
                    if (done) {
                        close()
                    }
                }
            )
            future.addListener(
                {
                    try {
                        future.get()
                    } catch (t: Throwable) {
                        if (!closedFlag.get()) {
                            close(t)
                        }
                    }
                },
                Executor { it.run() }
            )
        } catch (e: Exception) {
            if (closedFlag.compareAndSet(false, true)) {
                runCatching { session.close() }
            }
            close(e)
            return@callbackFlow
        }

        awaitClose {
            if (closedFlag.compareAndSet(false, true)) {
                runCatching { session.cancelGenerateResponseAsync() }
                runCatching { session.close() }
            }
            scheduleIdleUnload()
        }
    }

    suspend fun unload() {
        idleUnloadJob?.cancel()
        idleUnloadJob = null
        llmMutex.withLock {
            runCatching { llmInference?.close() }
            llmInference = null
            loadedSpec = null
        }
    }

    private suspend fun ensureLoaded(spec: GemmaModelSpec): LlmInference = llmMutex.withLock {
        idleUnloadJob?.cancel()
        if (llmInference != null && loadedSpec == spec) {
            return@withLock llmInference!!
        }
        runCatching { llmInference?.close() }
        llmInference = null
        loadedSpec = null

        val avail = DeviceRamGate.currentAvailableBytes(context)
        if (avail < spec.minAvailBytes) {
            val needGb = String.format(Locale.US, "%.1f", spec.minAvailBytes / 1_000_000_000.0)
            val haveGb = String.format(Locale.US, "%.1f", avail / 1_000_000_000.0)
            throw IllegalStateException(
                "Not enough free RAM to safely load ${spec.label} (need $needGb GB free, only $haveGb GB free). Close background apps and try again."
            )
        }

        val options = LlmInference.LlmInferenceOptions.builder()
            .setModelPath(modelFile(spec).absolutePath)
            .setMaxTokens(spec.maxTokens)
            .setMaxTopK(64)
            .build()

        return@withLock LlmInference.createFromOptions(context.applicationContext, options).also {
            llmInference = it
            loadedSpec = spec
            scheduleIdleUnload()
        }
    }

    private fun scheduleIdleUnload() {
        idleUnloadJob?.cancel()
        idleUnloadJob = managerScope.launch {
            delay(IDLE_UNLOAD_MS)
            unload()
        }
    }

    private fun computeDiskState(spec: GemmaModelSpec): ModelDownloadState {
        val f = modelFile(spec)
        return if (f.exists() && f.length() >= MIN_VALID_TASK_BYTES) {
            ModelDownloadState.Ready(spec, f.length())
        } else {
            ModelDownloadState.Idle
        }
    }
}

@Composable
fun OfflineAiSettingsCard(
    gemma: OfflineGemmaManager,
    smartMemory: SmartMemoryEngine,
    gestures: GestureControlEngine,
    onGestureNotice: (String) -> Unit = {}
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val selectedSpec by gemma.selectedSpec.collectAsState()
    val dlState by gemma.downloadState.collectAsState()
    val offlinePreferred by gemma.offlinePreferred.collectAsState()
    val memState by smartMemory.modelState.collectAsState()
    val gestModelState by gestures.modelState.collectAsState()
    val gestRunning by gestures.running.collectAsState()

    var customUrl by remember { mutableStateOf("") }
    var statusNote by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        gemma.refreshState()
        smartMemory.refreshState()
        gestures.refreshState()
    }

    val taskPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                val res = gemma.importLocalTaskFile(uri, selectedSpec)
                statusNote = if (res.isSuccess) "Imported ${selectedSpec.label} locally." else res.exceptionOrNull()?.message
            }
        }
    }

    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            gestures.start(lifecycleOwner) { err ->
                statusNote = err
                onGestureNotice(err)
            }
        } else {
            val msg = "Camera permission is required for hand gestures."
            statusNote = msg
            onGestureNotice(msg)
        }
    }

    val tierLabel = when (gemma.ramInfo.tier) {
        RamTier.TIER_8GB_PLUS -> "8 GB+ Tier (${gemma.ramInfo.formattedTotal()}) · All models unlocked"
        RamTier.TIER_6GB -> "6 GB Tier (${gemma.ramInfo.formattedTotal()}) · Gemma 1B–2B unlocked"
        RamTier.UNSUPPORTED -> "Unsupported RAM"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .glass(18.dp)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.AutoAwesome, null, tint = EvaColors.Cyan, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text("On-Device MediaPipe AI", color = Color.White, style = MaterialTheme.typography.titleMedium)
                Text(tierLabel, color = EvaColors.TextDim, style = MaterialTheme.typography.bodySmall)
            }
        }

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            GemmaModelSpec.entries.forEach { spec ->
                val allowed = gemma.isSpecAllowed(spec)
                FilterChip(
                    selected = selectedSpec == spec,
                    enabled = allowed,
                    onClick = { gemma.selectSpec(spec); statusNote = null },
                    label = { Text(if (allowed) spec.label else "${spec.label} (8 GB+)") },
                    leadingIcon = if (!allowed) {
                        { Icon(Icons.Rounded.Lock, null, modifier = Modifier.size(16.dp)) }
                    } else null
                )
            }
        }

        val gemmaSub = when (val st = dlState) {
            is ModelDownloadState.Ready ->
                "Ready · ${st.spec.label} (${st.sizeBytes / (1024L * 1024L)} MB)"
            is ModelDownloadState.Downloading ->
                "Downloading ${st.spec.label}… ${st.percent}% (${st.downloadedBytes / (1024L * 1024L)} MB)"
            is ModelDownloadState.Importing ->
                "Importing ${st.spec.label} .task file…"
            is ModelDownloadState.Error ->
                st.message
            ModelDownloadState.Idle ->
                "${selectedSpec.label} (${selectedSpec.sizeHint}) · Not installed"
        }
        Text(
            gemmaSub,
            color = if (dlState is ModelDownloadState.Error) Color(0xFFFFB4C8) else EvaColors.TextDim,
            style = MaterialTheme.typography.bodySmall
        )

        if (dlState is ModelDownloadState.Downloading) {
            val pct = (dlState as ModelDownloadState.Downloading).percent
            LinearProgressIndicator(
                progress = { (pct / 100f).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
                color = EvaColors.Cyan
            )
        }

        if (gemma.hasAnyReadyModel()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Memory, null, tint = EvaColors.Purple, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text("Prefer Offline Gemma", color = Color.White, style = MaterialTheme.typography.bodyMedium)
                    Text("Auto-unloads after 5 min idle · also used offline", color = EvaColors.TextDim, style = MaterialTheme.typography.bodySmall)
                }
                Switch(offlinePreferred, { gemma.setOfflinePreferred(it) })
            }
        }

        if (!gemma.isModelDownloaded(selectedSpec) && dlState !is ModelDownloadState.Downloading) {
            OutlinedTextField(
                value = customUrl,
                onValueChange = { customUrl = it },
                singleLine = true,
                label = { Text("Direct .task URL (optional)") },
                modifier = Modifier.fillMaxWidth(),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color.White,
                    focusedBorderColor = EvaColors.Cyan,
                    unfocusedBorderColor = EvaColors.Border,
                    focusedLabelColor = EvaColors.Cyan,
                    unfocusedLabelColor = EvaColors.TextDim
                )
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            when (dlState) {
                is ModelDownloadState.Downloading -> {
                    TextButton(onClick = { gemma.cancelDownload() }) {
                        Text("Pause", color = Color(0xFFFFCC80))
                    }
                }
                is ModelDownloadState.Importing -> {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = EvaColors.Cyan)
                }
                else -> {
                    if (gemma.isModelDownloaded(selectedSpec)) {
                        TextButton(onClick = { scope.launch { gemma.deleteModel(selectedSpec) } }) {
                            Icon(Icons.Rounded.DeleteOutline, null, tint = Color(0xFFFF8A80), modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Delete ${selectedSpec.label}", color = Color(0xFFFF8A80))
                        }
                    } else {
                        TextButton(
                            enabled = customUrl.trim().startsWith("https://"),
                            onClick = { scope.launch { gemma.downloadModel(selectedSpec, customUrl) } }
                        ) {
                            Icon(Icons.Rounded.Download, null, tint = EvaColors.Cyan, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Download", color = EvaColors.Cyan)
                        }
                        TextButton(onClick = { taskPicker.launch(arrayOf("*/*")) }) {
                            Icon(Icons.Rounded.FolderOpen, null, tint = Color(0xFF69F0AE), modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Import .task", color = Color(0xFF69F0AE))
                        }
                    }
                }
            }
        }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Psychology, null, tint = EvaColors.Purple, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text("Smart Memory (Semantic)", color = Color.White, style = MaterialTheme.typography.bodyMedium)
                val mSub = when (val st = memState) {
                    is SmartMemoryModelState.Ready -> "Installed (${st.sizeMb} MB) · Cosine similarity active"
                    is SmartMemoryModelState.Downloading -> "Downloading… ${st.percent}%"
                    is SmartMemoryModelState.Error -> st.message
                    SmartMemoryModelState.Missing -> "Keyword fallback active · Download ~6 MB embedder"
                }
                Text(mSub, color = EvaColors.TextDim, style = MaterialTheme.typography.bodySmall)
            }
            when (memState) {
                is SmartMemoryModelState.Ready -> TextButton(onClick = { scope.launch { smartMemory.deleteModel() } }) {
                    Text("Delete", color = Color(0xFFFF8A80))
                }
                is SmartMemoryModelState.Downloading -> CircularProgressIndicator(
                    modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = EvaColors.Cyan
                )
                else -> TextButton(onClick = { scope.launch { smartMemory.downloadModel() } }) {
                    Text("Download", color = EvaColors.Cyan)
                }
            }
        }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.PanTool, null, tint = EvaColors.Purple, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text("Hand Gestures (Front Cam)", color = Color.White, style = MaterialTheme.typography.bodyMedium)
                val gSub = when (val st = gestModelState) {
                    is GestureModelState.Ready ->
                        if (gestRunning) "Active · Palm=Stop, Thumb=Confirm, Victory=Listen"
                        else "Installed (${st.sizeMb} MB) · Toggle on to start"
                    is GestureModelState.Downloading -> "Downloading… ${st.percent}%"
                    is GestureModelState.Error -> st.message
                    GestureModelState.Missing -> "Download ~8 MB model · Palm / Thumb / Victory"
                }
                Text(gSub, color = EvaColors.TextDim, style = MaterialTheme.typography.bodySmall)
            }
            when (gestModelState) {
                is GestureModelState.Ready -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { scope.launch { gestures.deleteModel() } }) {
                            Text("Del", color = Color(0xFFFF8A80))
                        }
                        Switch(
                            checked = gestRunning,
                            onCheckedChange = { enable ->
                                statusNote = null
                                if (!enable) {
                                    gestures.stop()
                                } else if (gestures.hasCameraPermission()) {
                                    gestures.start(lifecycleOwner) { err ->
                                        statusNote = err
                                        onGestureNotice(err)
                                    }
                                } else {
                                    cameraLauncher.launch(Manifest.permission.CAMERA)
                                }
                            }
                        )
                    }
                }
                is GestureModelState.Downloading -> CircularProgressIndicator(
                    modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = EvaColors.Cyan
                )
                else -> TextButton(onClick = { scope.launch { gestures.downloadModel() } }) {
                    Text("Download", color = EvaColors.Cyan)
                }
            }
        }

        statusNote?.let {
            Text(it, color = Color(0xFFFFB4C8), style = MaterialTheme.typography.bodySmall)
        }
    }
}
