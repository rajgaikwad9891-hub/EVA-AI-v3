package com.eva.ai.mediapipe

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.eva.ai.device.DeviceRamGate
import com.eva.ai.device.RamTier
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizer
import com.google.mediapipe.tasks.vision.gesturerecognizer.GestureRecognizerResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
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
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

enum class EvaGesture {
    STOP_OR_MUTE,     // Open_Palm
    CONFIRM,          // Thumb_Up
    START_LISTENING   // Victory
}

sealed class GestureModelState {
    data object Missing : GestureModelState()
    data class Downloading(val percent: Int) : GestureModelState()
    data class Ready(val sizeMb: Long) : GestureModelState()
    data class Error(val message: String) : GestureModelState()
}

/**
 * On-device MediaPipe Hand Gesture controller for 6 GB+ devices.
 * - Downloads gesture_recognizer.task on demand to filesDir/eva_models/ (never bundled in APK).
 * - Runs front CameraX ImageAnalysis at 480x360 ONLY when explicitly enabled AND CAMERA permission is granted.
 * - Maps Open_Palm -> STOP_OR_MUTE, Thumb_Up -> CONFIRM, Victory -> START_LISTENING with 1200ms debounce.
 */
class GestureControlEngine(
    private val context: Context,
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()
) {
    companion object {
        private const val TAG = "GestureControlEngine"
        private const val MODELS_DIR = "eva_models"
        private const val MODEL_FILE_NAME = "gesture_recognizer.task"
        const val DEFAULT_MODEL_URL =
            "https://storage.googleapis.com/mediapipe-models/gesture_recognizer/gesture_recognizer/float16/latest/gesture_recognizer.task"
        private const val MIN_VALID_BYTES = 500_000L
        private const val DEBOUNCE_MS = 1_200L
        private const val MIN_GESTURE_SCORE = 0.65f
    }

    private val modelDir: File = File(context.filesDir, MODELS_DIR)
    private val modelFile: File = File(modelDir, MODEL_FILE_NAME)
    private val downloadMutex = Mutex()
    private val lastTriggerUptimeMs = AtomicLong(0L)

    @Volatile
    private var recognizer: GestureRecognizer? = null

    @Volatile
    private var cameraProvider: ProcessCameraProvider? = null

    @Volatile
    private var analyzerExecutor: ExecutorService? = null

    private val _modelState = MutableStateFlow(computeDiskState())
    val modelState: StateFlow<GestureModelState> = _modelState.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _gestures = MutableSharedFlow<EvaGesture>(extraBufferCapacity = 4)
    val gestures: SharedFlow<EvaGesture> = _gestures.asSharedFlow()

    fun refreshState() {
        if (_modelState.value !is GestureModelState.Downloading) {
            _modelState.value = computeDiskState()
        }
    }

    fun isModelDownloaded(): Boolean = modelFile.exists() && modelFile.length() >= MIN_VALID_BYTES

    fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    suspend fun downloadModel(url: String = DEFAULT_MODEL_URL): Result<Unit> = downloadMutex.withLock {
        withContext(Dispatchers.IO) {
            if (DeviceRamGate.inspect(context).tier == RamTier.UNSUPPORTED) {
                val msg = "Requires 6 GB+ physical RAM."
                _modelState.value = GestureModelState.Error(msg)
                return@withContext Result.failure(IllegalStateException(msg))
            }
            try {
                if (!modelDir.exists()) modelDir.mkdirs()
                val tmpFile = File(modelDir, "$MODEL_FILE_NAME.part")
                _modelState.value = GestureModelState.Downloading(0)

                val request = Request.Builder().url(url).build()
                httpClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val err = "Download failed (HTTP ${resp.code})"
                        _modelState.value = GestureModelState.Error(err)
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
                                        _modelState.value = GestureModelState.Downloading(pct)
                                    }
                                }
                            }
                            out.flush()
                        }
                    }
                }

                if (tmpFile.length() < MIN_VALID_BYTES) {
                    tmpFile.delete()
                    val err = "Downloaded gesture model is incomplete."
                    _modelState.value = GestureModelState.Error(err)
                    return@withContext Result.failure(IllegalStateException(err))
                }

                if (modelFile.exists()) modelFile.delete()
                if (!tmpFile.renameTo(modelFile)) {
                    tmpFile.copyTo(modelFile, overwrite = true)
                    tmpFile.delete()
                }
                _modelState.value = computeDiskState()
                Result.success(Unit)
            } catch (e: Exception) {
                Log.w(TAG, "Gesture model download failed: ${e.message}")
                val msg = e.message ?: "Download failed"
                _modelState.value = GestureModelState.Error(msg)
                Result.failure(e)
            }
        }
    }

    suspend fun deleteModel() = withContext(Dispatchers.IO) {
        stop()
        if (modelFile.exists()) modelFile.delete()
        val part = File(modelDir, "$MODEL_FILE_NAME.part")
        if (part.exists()) part.delete()
        _modelState.value = GestureModelState.Missing
    }

    /**
     * Starts front CameraX 480x360 hand gesture recognition bound to [lifecycleOwner].
     * No-op unless RAM tier >= 6 GB, CAMERA permission is granted, and model file is downloaded.
     */
    fun start(lifecycleOwner: LifecycleOwner, onError: ((String) -> Unit)? = null) {
        if (_running.value) return
        if (DeviceRamGate.inspect(context).tier == RamTier.UNSUPPORTED) {
            onError?.invoke("Hand gestures require 6 GB+ physical RAM.")
            return
        }
        if (!hasCameraPermission()) {
            onError?.invoke("Camera permission is required for hand gestures.")
            return
        }
        if (!isModelDownloaded()) {
            onError?.invoke("Download the Hand Gesture model first.")
            return
        }

        val rec = try {
            val buffer: MappedByteBuffer = FileInputStream(modelFile).use { fis ->
                fis.channel.map(FileChannel.MapMode.READ_ONLY, 0L, modelFile.length())
            }
            val baseOptions = BaseOptions.builder()
                .setModelAssetBuffer(buffer)
                .build()
            val options = GestureRecognizer.GestureRecognizerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumHands(1)
                .setMinHandDetectionConfidence(0.6f)
                .setMinHandPresenceConfidence(0.6f)
                .setMinTrackingConfidence(0.5f)
                .setResultListener { result, _ -> handleResult(result) }
                .setErrorListener { err -> Log.w(TAG, "MediaPipe gesture error: ${err.message}") }
                .build()
            GestureRecognizer.createFromOptions(context.applicationContext, options)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to initialize GestureRecognizer: ${e.message}")
            onError?.invoke("Failed to start gesture engine: ${e.message}")
            return
        }

        recognizer = rec
        val executor = Executors.newSingleThreadExecutor()
        analyzerExecutor = executor

        val providerFuture = ProcessCameraProvider.getInstance(context)
        val mainExecutor = ContextCompat.getMainExecutor(context)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                cameraProvider = provider

                val resolutionSelector = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(480, 360),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .build()

                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(resolutionSelector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()

                analysis.setAnalyzer(executor) { imageProxy ->
                    analyzeFrame(imageProxy)
                }

                provider.unbindAll()
                provider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_FRONT_CAMERA,
                    analysis
                )
                _running.value = true
            } catch (e: Exception) {
                Log.w(TAG, "CameraX bind failed: ${e.message}")
                stop()
                onError?.invoke("Could not start front camera: ${e.message}")
            }
        }, mainExecutor)
    }

    fun stop() {
        _running.value = false
        val provider = cameraProvider
        cameraProvider = null
        if (provider != null) {
            ContextCompat.getMainExecutor(context).execute {
                runCatching { provider.unbindAll() }
            }
        }
        val exec = analyzerExecutor
        analyzerExecutor = null
        runCatching { exec?.shutdownNow() }

        val rec = recognizer
        recognizer = null
        runCatching { rec?.close() }
    }

    fun close() {
        stop()
    }

    private fun analyzeFrame(imageProxy: ImageProxy) {
        val activeRec = recognizer
        if (activeRec == null || !_running.value) {
            imageProxy.close()
            return
        }
        var rawBmp: Bitmap? = null
        var rotatedBmp: Bitmap? = null
        try {
            rawBmp = imageProxy.toBitmap()
            val rot = imageProxy.imageInfo.rotationDegrees.toFloat()
            val matrix = Matrix().apply {
                if (rot != 0f) postRotate(rot)
                postScale(-1f, 1f)
            }
            rotatedBmp = Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, matrix, false)
            val mpImage = BitmapImageBuilder(rotatedBmp).build()
            activeRec.recognizeAsync(mpImage, SystemClock.uptimeMillis())
        } catch (e: Exception) {
            Log.w(TAG, "Frame analysis skipped: ${e.message}")
        } finally {
            if (rotatedBmp != null && rotatedBmp !== rawBmp) {
                runCatching { rawBmp?.recycle() }
            }
            imageProxy.close()
        }
    }

    private fun handleResult(result: GestureRecognizerResult) {
        val topCategory = result.gestures().firstOrNull()?.firstOrNull() ?: return
        if (topCategory.score() < MIN_GESTURE_SCORE) return

        val mapped = when (topCategory.categoryName()) {
            "Open_Palm" -> EvaGesture.STOP_OR_MUTE
            "Thumb_Up" -> EvaGesture.CONFIRM
            "Victory" -> EvaGesture.START_LISTENING
            else -> return
        }

        val now = SystemClock.uptimeMillis()
        val prev = lastTriggerUptimeMs.get()
        if (now - prev < DEBOUNCE_MS) return
        if (lastTriggerUptimeMs.compareAndSet(prev, now)) {
            _gestures.tryEmit(mapped)
        }
    }

    private fun computeDiskState(): GestureModelState {
        return if (isModelDownloaded()) {
            GestureModelState.Ready((modelFile.length() / (1024L * 1024L)).coerceAtLeast(1L))
        } else {
            GestureModelState.Missing
        }
    }
}
