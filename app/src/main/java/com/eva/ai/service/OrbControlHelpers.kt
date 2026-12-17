package com.eva.ai.service

import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

object OrbDodgeBus {
    const val DEFAULT_DODGE_MS = 300L

    private val _dodgeUntilMs = MutableStateFlow(0L)
    val dodgeUntilMs: StateFlow<Long> = _dodgeUntilMs

    fun requestDodge(durationMs: Long = DEFAULT_DODGE_MS) {
        val target = SystemClock.elapsedRealtime() + durationMs.coerceAtLeast(150L)
        if (target > _dodgeUntilMs.value) {
            _dodgeUntilMs.value = target
        }
    }

    suspend inline fun <T> withOrbDodge(durationMs: Long = DEFAULT_DODGE_MS, block: () -> T): T {
        requestDodge(durationMs)
        delay(24L)
        return block()
    }
}

class OrbWindowController(
    private val density: Float,
    private val screenW: Int,
    private val wm: WindowManager,
    private val box: LinearLayout,
    private val orbView: View,
    private val labelView: TextView,
    private val lp: WindowManager.LayoutParams
) {
    private var currentState: OrbState = OrbState.Ready
    private var dockedRight: Boolean = lp.x + (IDLE_ORB_DP * density / 2f) >= screenW / 2f
    private var dodging: Boolean = false
    private var dodgeRestoreJob: Job? = null

    private val layoutListener = View.OnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
        val newW = right - left
        val oldW = oldRight - oldLeft
        if (newW > 0 && newW != oldW && currentState != OrbState.Ready) {
            val orbPx = (ACTIVE_ORB_DP * density).toInt()
            applyEdgeDock(orbPx, idle = false, measuredWidthPx = newW)
            safeUpdateLayout()
        }
    }

    init {
        box.addOnLayoutChangeListener(layoutListener)
    }

    fun applyState(state: OrbState, appVisible: Boolean) {
        currentState = state
        val idle = state == OrbState.Ready
        val sizePx = ((if (idle) IDLE_ORB_DP else ACTIVE_ORB_DP) * density).toInt()

        val orbLp = orbView.layoutParams
        if (orbLp != null && (orbLp.width != sizePx || orbLp.height != sizePx)) {
            orbLp.width = sizePx
            orbLp.height = sizePx
            orbView.layoutParams = orbLp
        }

        labelView.text = state.label
        labelView.visibility = if (idle) View.GONE else View.VISIBLE
        box.visibility = if (appVisible || state == OrbState.PayGuard) View.GONE else View.VISIBLE

        if (!dodging) {
            box.alpha = if (idle) IDLE_ALPHA else ACTIVE_ALPHA
        }

        applyEdgeDock(sizePx, idle)
        safeUpdateLayout()
        if (!idle) {
            box.post {
                if (currentState != OrbState.Ready && box.isAttachedToWindow) {
                    val actualW = maxOf(sizePx, box.width.takeIf { it > 0 } ?: measureBoxWidth(sizePx))
                    applyEdgeDock(sizePx, idle = false, measuredWidthPx = actualW)
                    safeUpdateLayout()
                }
            }
        }
    }

    fun onDragReleased(currentWidthPx: Int): Int {
        val width = currentWidthPx.coerceAtLeast((IDLE_ORB_DP * density).toInt())
        dockedRight = (lp.x + width / 2) >= (screenW / 2)
        val idle = currentState == OrbState.Ready
        val orbPx = ((if (idle) IDLE_ORB_DP else ACTIVE_ORB_DP) * density).toInt()
        applyEdgeDock(orbPx, idle)
        safeUpdateLayout()
        return lp.x
    }

    fun attachDodgeObserver(scope: CoroutineScope) {
        scope.launch {
            OrbDodgeBus.dodgeUntilMs.collect { untilMs ->
                val remaining = untilMs - SystemClock.elapsedRealtime()
                if (remaining <= 0L) return@collect
                enterDodge()
                dodgeRestoreJob?.cancel()
                dodgeRestoreJob = scope.launch {
                    delay(remaining)
                    exitDodge()
                }
            }
        }
    }

    private fun enterDodge() {
        if (!dodging) {
            dodging = true
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            box.alpha = DODGE_ALPHA
            safeUpdateLayout()
        }
    }

    private fun exitDodge() {
        if (dodging) {
            dodging = false
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            box.alpha = if (currentState == OrbState.Ready) IDLE_ALPHA else ACTIVE_ALPHA
            safeUpdateLayout()
        }
    }

    fun detach() {
        box.removeOnLayoutChangeListener(layoutListener)
        dodgeRestoreJob?.cancel()
        dodgeRestoreJob = null
    }

    private fun measureBoxWidth(orbSizePx: Int): Int {
        val spec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        box.measure(spec, spec)
        return maxOf(orbSizePx, box.measuredWidth)
    }

    private fun applyEdgeDock(
        orbSizePx: Int,
        idle: Boolean,
        measuredWidthPx: Int = measureBoxWidth(orbSizePx)
    ) {
        if (idle) {
            val tuckPx = (orbSizePx * IDLE_EDGE_TUCK_FRACTION).toInt()
            lp.x = if (dockedRight) (screenW - measuredWidthPx + tuckPx) else -tuckPx
        } else {
            val marginPx = (ACTIVE_EDGE_MARGIN_DP * density).toInt()
            val maxRight = (screenW - measuredWidthPx - marginPx).coerceAtLeast(0)
            lp.x = if (dockedRight) maxRight else marginPx
        }
    }

    private fun safeUpdateLayout() {
        if (box.isAttachedToWindow) {
            try { wm.updateViewLayout(box, lp) } catch (_: Exception) {}
        }
    }

    companion object {
        const val IDLE_ORB_DP = 42
        const val ACTIVE_ORB_DP = 58
        const val IDLE_ALPHA = 0.52f
        const val ACTIVE_ALPHA = 1.0f
        const val DODGE_ALPHA = 0.18f
        private const val IDLE_EDGE_TUCK_FRACTION = 0.24f
        private const val ACTIVE_EDGE_MARGIN_DP = 4
    }
}
