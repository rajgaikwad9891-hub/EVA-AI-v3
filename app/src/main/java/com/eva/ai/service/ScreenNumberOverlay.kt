package com.eva.ai.service

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/** One numbered clickable target currently shown on screen. */
data class NumberTarget(
    val index: Int,
    val bounds: Rect,
    val label: String,
    val isRisky: Boolean
)

/**
 * Draws two accessibility-owned overlays (TYPE_ACCESSIBILITY_OVERLAY — no extra overlay permission needed):
 *  1. A non-touchable full-screen number-grid showing big numbered pills over clickable elements ("Show numbers").
 *  2. A bottom confirmation card whenever a numbered tap lands on a risky button (Send, Call, Delete, Book, etc.).
 *
 * Both windows are excluded from accessibility so they never interfere with Pay Guard or node scanning.
 */
class ScreenNumberOverlay(private val ctx: Context) {
    private val wm: WindowManager = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val main = Handler(Looper.getMainLooper())
    private var gridView: NumberGridView? = null
    private var confirmView: View? = null

    val isShowingNumbers: Boolean get() = gridView != null
    val isShowingConfirm: Boolean get() = confirmView != null

    private inline fun onMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else main.post { block() }
    }

    fun showNumbers(targets: List<NumberTarget>) = onMain {
        hideNumbersNow()
        if (targets.isEmpty()) return@onMain
        val v = NumberGridView(ctx, targets).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        try {
            wm.addView(v, params)
            gridView = v
        } catch (e: Exception) {
            Log.w("ScreenNumberOverlay", "TYPE_ACCESSIBILITY_OVERLAY failed for grid, trying fallback", e)
            if (Settings.canDrawOverlays(ctx)) {
                try {
                    params.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    wm.addView(v, params)
                    gridView = v
                } catch (e2: Exception) {
                    Log.w("ScreenNumberOverlay", "TYPE_APPLICATION_OVERLAY fallback failed for grid", e2)
                    gridView = null
                }
            } else {
                gridView = null
            }
        }
    }

    fun hideNumbers() = onMain { hideNumbersNow() }

    private fun hideNumbersNow() {
        gridView?.let { v ->
            try { wm.removeView(v) } catch (_: Exception) {}
        }
        gridView = null
    }

    fun showRiskyConfirm(title: String, detail: String, onAllow: () -> Unit, onCancel: () -> Unit) = onMain {
        hideRiskyConfirmNow()
        val d = ctx.resources.displayMetrics.density
        val pad = (16 * d).toInt()
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            background = GradientDrawable().apply {
                cornerRadius = 18 * d
                setColor(0xF21A0838.toInt())
                setStroke((1.5f * d).toInt(), 0xFFFF9100.toInt())
            }
        }

        val titleView = TextView(ctx).apply {
            text = title
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFFFFCC80.toInt())
        }
        val detailView = TextView(ctx).apply {
            text = detail
            textSize = 13.5f
            setTextColor(Color.WHITE)
            setPadding(0, (6 * d).toInt(), 0, (14 * d).toInt())
        }

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }

        fun pillButton(text: String, bg: Int, fg: Int, onClick: () -> Unit): TextView = TextView(ctx).apply {
            this.text = text
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(fg)
            gravity = Gravity.CENTER
            setPadding((18 * d).toInt(), (10 * d).toInt(), (18 * d).toInt(), (10 * d).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 12 * d
                setColor(bg)
            }
            setOnClickListener { onClick() }
        }

        val cancelBtn = pillButton("Cancel", 0xFF33214E.toInt(), Color.WHITE) {
            hideRiskyConfirmNow()
            onCancel()
        }
        val allowBtn = pillButton("Allow", 0xFFFF9100.toInt(), 0xFF1A0838.toInt()) {
            hideRiskyConfirmNow()
            onAllow()
        }

        btnRow.addView(cancelBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = (10 * d).toInt()
        })
        btnRow.addView(allowBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        card.addView(titleView)
        card.addView(detailView)
        card.addView(btnRow)

        val marginH = (16 * d).toInt()
        val params = WindowManager.LayoutParams(
            ctx.resources.displayMetrics.widthPixels - marginH * 2,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (72 * d).toInt()
        }

        try {
            wm.addView(card, params)
            confirmView = card
        } catch (e: Exception) {
            Log.w("ScreenNumberOverlay", "TYPE_ACCESSIBILITY_OVERLAY failed for confirm, trying fallback", e)
            if (Settings.canDrawOverlays(ctx)) {
                try {
                    params.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    wm.addView(card, params)
                    confirmView = card
                } catch (e2: Exception) {
                    Log.w("ScreenNumberOverlay", "TYPE_APPLICATION_OVERLAY fallback failed for confirm", e2)
                    confirmView = null
                }
            } else {
                confirmView = null
            }
        }
    }

    fun hideRiskyConfirm() = onMain { hideRiskyConfirmNow() }

    private fun hideRiskyConfirmNow() {
        confirmView?.let { v ->
            try { wm.removeView(v) } catch (_: Exception) {}
        }
        confirmView = null
    }

    fun dismissAll() = onMain {
        hideNumbersNow()
        hideRiskyConfirmNow()
    }
}

private class NumberGridView(
    ctx: Context,
    private val targets: List<NumberTarget>
) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private val loc = IntArray(2)
    private val boxRect = RectF()

    private val outlineSafe = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * d
        color = 0xAA40C4FF.toInt()
    }
    private val outlineRisky = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * d
        color = 0xCCFF9100.toInt()
    }
    private val pillFillSafe = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xEB140A28.toInt()
    }
    private val pillFillRisky = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xEB3B1700.toInt()
    }
    private val pillStrokeSafe = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * d
        color = 0xFF40C4FF.toInt()
    }
    private val pillStrokeRisky = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * d
        color = 0xFFFF9100.toInt()
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13f * d
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        getLocationOnScreen(loc)
        val ox = loc[0].toFloat()
        val oy = loc[1].toFloat()
        val padH = 7f * d
        val pillH = 22f * d
        val corner = 7f * d
        val fm = textPaint.fontMetrics
        val textOffsetY = -(fm.ascent + fm.descent) / 2f

        for (t in targets) {
            val left = t.bounds.left - ox
            val top = t.bounds.top - oy
            val right = t.bounds.right - ox
            val bottom = t.bounds.bottom - oy

            // Subtle outline around the clickable target so the user sees what each number maps to.
            boxRect.set(left, top, right, bottom)
            canvas.drawRoundRect(boxRect, 6f * d, 6f * d, if (t.isRisky) outlineRisky else outlineSafe)

            val num = t.index.toString()
            val textW = textPaint.measureText(num)
            val pillW = maxOf(pillH, textW + padH * 2f)

            val px = left.coerceIn(2f * d, (width - pillW - 2f * d).coerceAtLeast(2f * d))
            val py = top.coerceIn(2f * d, (height - pillH - 2f * d).coerceAtLeast(2f * d))

            boxRect.set(px, py, px + pillW, py + pillH)
            canvas.drawRoundRect(boxRect, corner, corner, if (t.isRisky) pillFillRisky else pillFillSafe)
            canvas.drawRoundRect(boxRect, corner, corner, if (t.isRisky) pillStrokeRisky else pillStrokeSafe)
            canvas.drawText(num, px + pillW / 2f, py + pillH / 2f + textOffsetY, textPaint)
        }
    }
}
