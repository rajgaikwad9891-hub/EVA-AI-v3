package com.eva.ai.calibration

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.eva.ai.MainActivity
import com.eva.ai.device.DeviceRamGate
import com.eva.ai.device.InstalledAppIndex
import com.eva.ai.evaApp
import com.eva.ai.service.EvaAccessibilityService
import com.eva.ai.voice.VoskModelManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.util.Locale

enum class SenseId { HAATH, AANKHEN, AWAAZ, KAAN, ROSHNI }

enum class SenseStatus { PENDING, RUNNING, PASSED, NEEDS_SETUP }

data class SenseResult(
    val id: SenseId,
    val title: String,
    val hindiTitle: String,
    val status: SenseStatus,
    val detail: String
)

fun defaultSenses(): List<SenseResult> = listOf(
    SenseResult(SenseId.HAATH, "Apps & Control", "हाथ", SenseStatus.PENDING, "Waiting to index installed apps"),
    SenseResult(SenseId.AANKHEN, "Screen Vision", "आँखें", SenseStatus.PENDING, "Waiting to check accessibility & overlay"),
    SenseResult(SenseId.AWAAZ, "Speaker & Voice", "आवाज़", SenseStatus.PENDING, "Waiting to check media output volume"),
    SenseResult(SenseId.KAAN, "Mic & Wake Word", "कान", SenseStatus.PENDING, "Waiting to verify microphone & Vosk"),
    SenseResult(SenseId.ROSHNI, "Display & Brightness", "रोशनी", SenseStatus.PENDING, "Waiting to inspect display & brightness")
)

data class CalibrationHudState(
    val running: Boolean = false,
    val cancelled: Boolean = false,
    val activeSense: SenseId? = null,
    val progressFraction: Float = 0f,
    val statusLine: String = "",
    val senses: List<SenseResult> = defaultSenses(),
    val deviceLabel: String = "",
    val completedAtMs: Long = 0L
)

object CalibrationBus {
    val state = MutableStateFlow(CalibrationHudState())
    @Volatile var cancelRequested: Boolean = false

    fun requestStop() {
        cancelRequested = true
    }
}

class FiveSenseCalibrator(private val ctx: Context) {
    private val appCtx = ctx.applicationContext

    private class HudOverlayHandle(
        val wm: WindowManager,
        val root: LinearLayout,
        val titleView: TextView,
        val detailView: TextView,
        val progressBar: ProgressBar
    )

    private class ScopedTts(context: Context) {
        private val ready = CompletableDeferred<Boolean>()
        private val tts = TextToSpeech(context.applicationContext) { status ->
            ready.complete(status == TextToSpeech.SUCCESS)
        }

        suspend fun speakAsync(text: String) {
            if (CalibrationBus.cancelRequested) return
            val ok = try {
                ready.await()
            } catch (_: Exception) {
                false
            }
            if (!ok || CalibrationBus.cancelRequested) return
            try {
                val hi = Locale.forLanguageTag("hi-IN")
                val res = tts.setLanguage(hi)
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.language = Locale.getDefault()
                }
                tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "eva_cal_${System.nanoTime()}")
            } catch (_: Exception) {
            }
        }

        fun stopAndRelease() {
            try { tts.stop() } catch (_: Exception) {}
            try { tts.shutdown() } catch (_: Exception) {}
        }
    }

    suspend fun runLiveCalibration(goToHomeScreen: Boolean) {
        if (CalibrationBus.state.value.running) return
        CalibrationBus.cancelRequested = false

        val deviceLabel = buildDeviceLabel()
        val senses = defaultSenses().toMutableList()
        val canShowOverlay = goToHomeScreen && Settings.canDrawOverlays(appCtx)
        var hudHandle: HudOverlayHandle? = null
        val narrator = ScopedTts(appCtx)

        CalibrationBus.state.value = CalibrationHudState(
            running = true,
            cancelled = false,
            activeSense = null,
            progressFraction = 0.02f,
            statusLine = "Awakening 5 senses on $deviceLabel…",
            senses = senses.toList(),
            deviceLabel = deviceLabel
        )

        try {
            if (canShowOverlay) {
                hudHandle = withContext(Dispatchers.Main) { attachOverlayHud(deviceLabel) }
                launchHomeScreen()
                if (cancellableDelay(450L)) return markCancelled(senses, deviceLabel)
            }

            // 1. HAATH — Apps & Control
            if (CalibrationBus.cancelRequested) return markCancelled(senses, deviceLabel)
            setRunningSense(senses, 0, "हाथ · Indexing installed apps…", 0.12f, hudHandle)
            narrator.speakAsync("पहली इंद्रिय, हाथ। ऐप्स स्कैन कर रही हूँ।")
            val apps = withContext(Dispatchers.IO) { InstalledAppIndex.refresh(appCtx) }
            if (cancellableDelay(1_150L)) return markCancelled(senses, deviceLabel)
            val haathOk = apps.isNotEmpty()
            val haathDetail = if (haathOk) "${apps.size} apps indexed" else "No launchable apps detected"
            finishSense(senses, 0, if (haathOk) SenseStatus.PASSED else SenseStatus.NEEDS_SETUP, haathDetail, 0.20f, hudHandle)

            // 2. AANKHEN — Screen Vision
            if (CalibrationBus.cancelRequested) return markCancelled(senses, deviceLabel)
            setRunningSense(senses, 1, "आँखें · Checking screen vision & overlay…", 0.32f, hudHandle)
            narrator.speakAsync("दूसरी इंद्रिय, आँखें। स्क्रीन विज़न जाँच रही हूँ।")
            val a11yOn = EvaAccessibilityService.instance != null
            val overlayOn = Settings.canDrawOverlays(appCtx)
            if (cancellableDelay(1_150L)) return markCancelled(senses, deviceLabel)
            val aankhenDetail = when {
                a11yOn && overlayOn -> "Accessibility & Floating Overlay ready"
                a11yOn -> "Accessibility ready · Overlay permission off"
                else -> "Enable Accessibility for screen vision"
            }
            finishSense(senses, 1, if (a11yOn) SenseStatus.PASSED else SenseStatus.NEEDS_SETUP, aankhenDetail, 0.40f, hudHandle)

            // 3. AWAAZ — Speaker & Voice
            if (CalibrationBus.cancelRequested) return markCancelled(senses, deviceLabel)
            setRunningSense(senses, 2, "आवाज़ · Checking speaker volume…", 0.52f, hudHandle)
            narrator.speakAsync("तीसरी इंद्रिय, आवाज़। स्पीकर वॉल्यूम जाँच रही हूँ।")
            val audio = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val curVol = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            val maxVol = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val volPct = ((curVol * 100f) / maxVol).toInt().coerceIn(0, 100)
            if (cancellableDelay(1_150L)) return markCancelled(senses, deviceLabel)
            val awaazDetail = if (volPct > 0) "Media volume at $volPct%" else "Media volume is muted (0%)"
            finishSense(senses, 2, if (volPct > 0) SenseStatus.PASSED else SenseStatus.NEEDS_SETUP, awaazDetail, 0.60f, hudHandle)

            // 4. KAAN — Mic & Wake Word
            if (CalibrationBus.cancelRequested) return markCancelled(senses, deviceLabel)
            setRunningSense(senses, 3, "कान · Checking microphone & wake word…", 0.72f, hudHandle)
            narrator.speakAsync("चौथी इंद्रिय, कान। माइक्रोफ़ोन जाँच रही हूँ।")
            val micGranted = ContextCompat.checkSelfPermission(
                appCtx, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            val voskReady = withContext(Dispatchers.IO) { VoskModelManager.readyModelPath(appCtx) != null }
            if (cancellableDelay(1_150L)) return markCancelled(senses, deviceLabel)
            val kaanDetail = when {
                micGranted && voskReady -> "Offline Vosk ready · Mic granted"
                micGranted -> "Online mic ready · Offline Vosk optional"
                else -> "Grant microphone permission for voice"
            }
            finishSense(senses, 3, if (micGranted) SenseStatus.PASSED else SenseStatus.NEEDS_SETUP, kaanDetail, 0.80f, hudHandle)

            // 5. ROSHNI — Display & Brightness
            if (CalibrationBus.cancelRequested) return markCancelled(senses, deviceLabel)
            setRunningSense(senses, 4, "रोशनी · Inspecting display & brightness…", 0.90f, hudHandle)
            narrator.speakAsync("पाँचवीं इंद्रिय, रोशनी। डिस्प्ले और ब्राइटनेस जाँच रही हूँ।")
            val rawBright = try {
                Settings.System.getInt(appCtx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
            } catch (_: Exception) {
                128
            }
            val brightPct = ((rawBright.coerceIn(0, 255) * 100f) / 255f).toInt().coerceIn(0, 100)
            val dm = appCtx.resources.displayMetrics
            if (cancellableDelay(1_150L)) return markCancelled(senses, deviceLabel)
            val roshniDetail = "Brightness $brightPct% · ${dm.widthPixels}×${dm.heightPixels}"
            finishSense(senses, 4, SenseStatus.PASSED, roshniDetail, 1.0f, hudHandle)

            val passedCount = senses.count { it.status == SenseStatus.PASSED }
            val completedAt = System.currentTimeMillis()
            val summary = "$passedCount/5 senses ready · $deviceLabel"

            withContext(Dispatchers.IO) {
                appCtx.evaApp().locator.settings.saveCalibration(completedAt, summary)
            }

            CalibrationBus.state.value = CalibrationHudState(
                running = false,
                cancelled = false,
                activeSense = null,
                progressFraction = 1f,
                statusLine = summary,
                senses = senses.toList(),
                deviceLabel = deviceLabel,
                completedAtMs = completedAt
            )
            updateHud(hudHandle, "EVA Calibrated", summary, 100)
            narrator.speakAsync("कैलिब्रेशन पूरा हुआ। पाँच में से $passedCount इंद्रियाँ तैयार हैं।")
            cancellableDelay(900L)
        } finally {
            narrator.stopAndRelease()
            withContext(NonCancellable + Dispatchers.Main) {
                detachOverlayHud(hudHandle)
                if (CalibrationBus.state.value.running) {
                    CalibrationBus.state.value = CalibrationBus.state.value.copy(running = false, activeSense = null)
                }
            }
            if (canShowOverlay) {
                bringAppToFront()
            }
        }
    }

    private suspend fun cancellableDelay(totalMs: Long): Boolean {
        var remaining = totalMs
        while (remaining > 0L) {
            if (CalibrationBus.cancelRequested) return true
            val step = remaining.coerceAtMost(80L)
            delay(step)
            remaining -= step
        }
        return CalibrationBus.cancelRequested
    }

    private suspend fun setRunningSense(
        senses: MutableList<SenseResult>,
        index: Int,
        statusLine: String,
        progress: Float,
        hud: HudOverlayHandle?
    ) {
        val item = senses[index]
        senses[index] = item.copy(status = SenseStatus.RUNNING, detail = statusLine)
        CalibrationBus.state.value = CalibrationBus.state.value.copy(
            running = true,
            activeSense = item.id,
            progressFraction = progress,
            statusLine = statusLine,
            senses = senses.toList()
        )
        updateHud(hud, "${item.hindiTitle} · ${item.title}", statusLine, (progress * 100).toInt())
    }

    private suspend fun finishSense(
        senses: MutableList<SenseResult>,
        index: Int,
        status: SenseStatus,
        detail: String,
        progress: Float,
        hud: HudOverlayHandle?
    ) {
        val item = senses[index]
        senses[index] = item.copy(status = status, detail = detail)
        CalibrationBus.state.value = CalibrationBus.state.value.copy(
            progressFraction = progress,
            statusLine = "${item.title}: $detail",
            senses = senses.toList()
        )
        updateHud(hud, "${item.hindiTitle} · ${item.title}", detail, (progress * 100).toInt())
    }

    private fun markCancelled(senses: List<SenseResult>, deviceLabel: String) {
        CalibrationBus.state.value = CalibrationHudState(
            running = false,
            cancelled = true,
            activeSense = null,
            progressFraction = CalibrationBus.state.value.progressFraction,
            statusLine = "Calibration stopped by user.",
            senses = senses.toList(),
            deviceLabel = deviceLabel
        )
    }

    private fun buildDeviceLabel(): String {
        val mfr = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        val name = when {
            mfr.isEmpty() -> model.ifEmpty { "Android Device" }
            model.startsWith(mfr, ignoreCase = true) -> model
            else -> "${mfr.replaceFirstChar { it.uppercaseChar() }} $model"
        }
        val ramGb = DeviceRamGate.inspect(appCtx).totalGb
        return String.format(Locale.US, "%s · %.1f GB RAM", name, ramGb)
    }

    private fun launchHomeScreen() {
        try {
            val home = Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appCtx.startActivity(home)
        } catch (_: Exception) {
        }
    }

    private fun bringAppToFront() {
        try {
            val intent = Intent(appCtx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            appCtx.startActivity(intent)
        } catch (_: Exception) {
        }
    }

    private fun attachOverlayHud(deviceLabel: String): HudOverlayHandle? {
        return try {
            val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val d = appCtx.resources.displayMetrics.density

            val bg = GradientDrawable().apply {
                setColor(Color.parseColor("#E60D1326"))
                cornerRadius = 18f * d
                setStroke((1.5f * d).toInt().coerceAtLeast(2), Color.parseColor("#38BDF8"))
            }

            val root = LinearLayout(appCtx).apply {
                orientation = LinearLayout.VERTICAL
                background = bg
                setPadding((16 * d).toInt(), (12 * d).toInt(), (16 * d).toInt(), (12 * d).toInt())
                elevation = 10f * d
            }

            val topRow = LinearLayout(appCtx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val textCol = LinearLayout(appCtx).apply {
                orientation = LinearLayout.VERTICAL
            }

            val titleView = TextView(appCtx).apply {
                text = "EVA 5-Sense Calibration"
                setTextColor(Color.WHITE)
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
            }

            val detailView = TextView(appCtx).apply {
                text = deviceLabel
                setTextColor(Color.parseColor("#CBD5E1"))
                textSize = 12f
            }

            textCol.addView(titleView)
            textCol.addView(detailView)

            val stopBtn = TextView(appCtx).apply {
                text = "Rok do"
                setTextColor(Color.WHITE)
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
                setPadding((12 * d).toInt(), (7 * d).toInt(), (12 * d).toInt(), (7 * d).toInt())
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#EF4444"))
                    cornerRadius = 12f * d
                }
                setOnClickListener { CalibrationBus.requestStop() }
            }

            topRow.addView(
                textCol,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (10 * d).toInt()
                }
            )
            topRow.addView(stopBtn)

            val progressBar = ProgressBar(appCtx, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = 5
            }

            root.addView(topRow)
            root.addView(
                progressBar,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (8 * d).toInt()).apply {
                    topMargin = (8 * d).toInt()
                }
            )

            val widthPx = (appCtx.resources.displayMetrics.widthPixels - (32 * d).toInt()).coerceAtLeast((260 * d).toInt())
            val params = WindowManager.LayoutParams(
                widthPx,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = (44 * d).toInt()
            }

            wm.addView(root, params)
            HudOverlayHandle(wm, root, titleView, detailView, progressBar)
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun updateHud(hud: HudOverlayHandle?, title: String, detail: String, progressPct: Int) {
        if (hud == null) return
        withContext(Dispatchers.Main) {
            try {
                hud.titleView.text = title
                hud.detailView.text = detail
                hud.progressBar.progress = progressPct.coerceIn(0, 100)
            } catch (_: Exception) {
            }
        }
    }

    private fun detachOverlayHud(hud: HudOverlayHandle?) {
        if (hud == null) return
        try {
            if (hud.root.isAttachedToWindow) {
                hud.wm.removeView(hud.root)
            }
        } catch (_: Exception) {
        }
    }
}
