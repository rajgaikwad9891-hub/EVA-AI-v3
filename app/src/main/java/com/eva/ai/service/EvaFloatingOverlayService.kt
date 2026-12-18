package com.eva.ai.service

import android.animation.ValueAnimator
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.eva.ai.EvaApp
import com.eva.ai.MainActivity
import com.eva.ai.evaApp
import com.eva.ai.vm.VoiceState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/** Voice state and in-place orb tap requests shared with AssistantViewModel in the same process. */
object OverlayBus {
    val voice = MutableStateFlow(VoiceState.Idle)
    val orbTapRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
}

enum class OrbState(val label: String, val color: Int, val pulseMs: Long) {
    Ready("Ready", 0xFF9D4EFF.toInt(), 2600),
    Listening("Listening", 0xFF40C4FF.toInt(), 900),
    Thinking("Thinking", 0xFFFFCC80.toInt(), 1300),
    Speaking("Speaking", 0xFF69F0AE.toInt(), 700),
    PayGuard("Pay Guard", 0xFFFF5252.toInt(), 1800)
}

/**
 * A small draggable, glowing EVA orb drawn over other apps (needs "Display over other apps").
 *
 * - Shows Ready / Listening / Thinking / Speaking, and "Pay Guard" while [EvaAccessibilityService] is paused on a
 *   payment / UPI / bank screen. When the pause clears the orb goes back to the live voice state (Ready when idle).
 * - Tap = open EVA's Voice screen. Drag = move; it snaps to the nearest screen edge and remembers its place.
 * - It is hidden while EVA itself is on screen, and is excluded from accessibility (it never shows up as screen
 *   content and never emits accessibility events, so it cannot interfere with Pay Guard).
 * - It never reads the screen, never captures touches outside the orb, and never takes focus.
 */
class EvaFloatingOverlayService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wm: WindowManager? = null
    private var box: LinearLayout? = null
    private var orb: OrbView? = null
    private var label: TextView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var controller: OrbWindowController? = null
    private var started = false

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // The notification's "Hide" button also switches the Settings toggle off so the two never disagree.
            val app = applicationContext
            CoroutineScope(Dispatchers.IO).launch { app.evaApp().locator.settings.setOverlay(false) }
            stopSelf(); return START_NOT_STICKY
        }
        val stop = PendingIntent.getService(this, 3, Intent(this, EvaFloatingOverlayService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 4, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, EvaApp.CH_OVERLAY)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("EVA orb is on")
            .setContentText("Floating orb over other apps. Tap Hide to turn it off.")
            .setOngoing(true).setContentIntent(open)
            .addAction(0, "Hide", stop).build()
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                val hasMic = ContextCompat.checkSelfPermission(
                    this, android.Manifest.permission.RECORD_AUDIO
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                if (hasMic) {
                    try {
                        startForeground(
                            NOTIF_ID,
                            n,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                        )
                    } catch (_: SecurityException) {
                        startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                    }
                } else {
                    startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                }
            } else {
                startForeground(NOTIF_ID, n)
            }
        } catch (e: Exception) { stopSelf(); return START_NOT_STICKY }

        if (!Settings.canDrawOverlays(this)) { stopSelf(); return START_NOT_STICKY }
        if (!started) {
            started = true
            try { addOrb() } catch (e: Exception) { stopSelf(); return START_NOT_STICKY }
            observe()
        }
        return START_STICKY
    }

    private fun observe() {
        scope.launch {
            combine(OverlayBus.voice, EvaAccessibilityService.pausedFlow, WakeBus.appVisible) { v, paused, visible ->
                val st = when {
                    paused -> OrbState.PayGuard
                    v == VoiceState.Listening -> OrbState.Listening
                    v == VoiceState.Thinking -> OrbState.Thinking
                    v == VoiceState.Speaking -> OrbState.Speaking
                    else -> OrbState.Ready   // also what we return to as soon as isPaused clears
                }
                st to visible
            }.collect { (st, appVisible) ->
                orb?.setState(st)
                controller?.applyState(st, appVisible)
            }
        }
    }

    private fun addOrb() {
        val d = resources.displayMetrics.density
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        val o = OrbView(this)
        val tv = TextView(this).apply {
            text = OrbState.Ready.label
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding((10 * d).toInt(), (3 * d).toInt(), (10 * d).toInt(), (3 * d).toInt())
            background = GradientDrawable().apply { cornerRadius = 12 * d; setColor(0xCC1B0B33.toInt()) }
        }
        val b = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            alpha = OrbWindowController.IDLE_ALPHA
            addView(o, LinearLayout.LayoutParams((OrbWindowController.IDLE_ORB_DP * d).toInt(), (OrbWindowController.IDLE_ORB_DP * d).toInt()))
            tv.visibility = View.GONE
            addView(tv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = (-6 * d).toInt() })
            // Hidden from accessibility entirely: no events, no nodes. Pay Guard must never see or react to this window.
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt(KEY_X, screenW - (86 * d).toInt())
            y = prefs.getInt(KEY_Y, (screenH * 0.4f).toInt())
        }

        val slop = ViewConfiguration.get(this).scaledTouchSlop
        val longPressMs = ViewConfiguration.getLongPressTimeout().toLong()
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        var longPressed = false; var longPressJob: Job? = null
        b.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = params.x; startY = params.y
                    moved = false; longPressed = false
                    longPressJob?.cancel()
                    longPressJob = scope.launch {
                        delay(longPressMs)
                        if (!moved) {
                            longPressed = true
                            openVoice()
                        }
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!moved && hypot(dx, dy) > slop) {
                        moved = true
                        longPressJob?.cancel()
                    }
                    if (moved) {
                        params.x = (startX + dx).toInt().coerceIn(0, (screenW - v.width).coerceAtLeast(0))
                        params.y = (startY + dy).toInt().coerceIn(0, (screenH - v.height).coerceAtLeast(0))
                        wm?.updateViewLayout(b, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    longPressJob?.cancel()
                    if (!moved && !longPressed) {
                        v.performClick()
                        triggerOrbTap()
                    } else if (moved) {
                        params.x = controller?.onDragReleased(v.width) ?: params.x
                        prefs.edit().putInt(KEY_X, params.x).putInt(KEY_Y, params.y).apply()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    longPressJob?.cancel()
                    true
                }
                else -> false
            }
        }

        val manager = getSystemService(WINDOW_SERVICE) as WindowManager
        manager.addView(b, params)
        wm = manager; box = b; orb = o; label = tv; lp = params
        controller = OrbWindowController(d, screenW, manager, b, o, tv, params).also {
            it.attachDodgeObserver(scope)
            it.applyState(OrbState.Ready, WakeBus.appVisible.value)
        }
    }

    private fun triggerOrbTap() {
        if (OverlayBus.orbTapRequests.subscriptionCount.value > 0) {
            OverlayBus.orbTapRequests.tryEmit(Unit)
        } else {
            openVoice()
        }
    }

    private fun openVoice() {
        // Allowed from here because the app holds "Display over other apps" and this orb is visible.
        val i = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            .putExtra(MainActivity.EXTRA_OPEN_VOICE, true)
        try { startActivity(i) } catch (e: Exception) { /* blocked by the OS: the notification still opens the app */ }
    }

    override fun onDestroy() {
        controller?.detach()
        controller = null
        scope.cancel()
        box?.let { try { wm?.removeView(it) } catch (e: Exception) { } }
        box = null; orb = null; label = null; wm = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.eva.ai.STOP_OVERLAY"
        private const val NOTIF_ID = 4202
        private const val PREFS = "eva_overlay"
        private const val KEY_X = "x"
        private const val KEY_Y = "y"

        fun canDraw(ctx: Context) = Settings.canDrawOverlays(ctx)

        fun start(ctx: Context) {
            if (!canDraw(ctx)) return
            ContextCompat.startForegroundService(ctx, Intent(ctx, EvaFloatingOverlayService::class.java))
        }

        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, EvaFloatingOverlayService::class.java)) }
    }
}

/** The glowing orb: a pulsing radial glow around a shaded sphere. Colour and pulse speed follow [OrbState]. */
private class OrbView(ctx: Context) : View(ctx) {
    private var color = OrbState.Ready.color
    private var phase = 0f
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val core = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.5f * ctx.resources.displayMetrics.density }
    private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = OrbState.Ready.pulseMs
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { phase = it.animatedValue as Float; invalidate() }
    }

    fun setState(s: OrbState) {
        color = s.color
        anim.duration = s.pulseMs
        invalidate()
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); if (!anim.isStarted) anim.start() }
    override fun onDetachedFromWindow() { anim.cancel(); super.onDetachedFromWindow() }

    override fun onDraw(c: Canvas) {
        val cx = width / 2f; val cy = height / 2f
        val half = min(width, height) / 2f
        val pulse = (sin(phase * 2f * PI.toFloat()) * 0.5f + 0.5f)
        val coreR = half * 0.46f
        val glowR = half * (0.80f + 0.20f * pulse)

        glow.shader = RadialGradient(cx, cy, glowR,
            intArrayOf(ColorUtils.setAlphaComponent(color, 170), ColorUtils.setAlphaComponent(color, 0)),
            floatArrayOf(0.40f, 1f), Shader.TileMode.CLAMP)
        c.drawCircle(cx, cy, glowR, glow)

        core.shader = RadialGradient(cx - coreR * 0.3f, cy - coreR * 0.35f, coreR * 1.5f,
            intArrayOf(ColorUtils.blendARGB(color, Color.WHITE, 0.45f), color, ColorUtils.blendARGB(color, Color.BLACK, 0.45f)),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        c.drawCircle(cx, cy, coreR, core)

        ring.color = ColorUtils.setAlphaComponent(Color.WHITE, 110)
        c.drawCircle(cx, cy, coreR, ring)
    }
}
