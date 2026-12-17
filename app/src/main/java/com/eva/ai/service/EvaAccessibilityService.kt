package com.eva.ai.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.widget.Toast
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

data class A11yResult(val ok: Boolean, val message: String)

/** Structured snapshot of the live screen used by the multi-step [com.eva.ai.device.ScreenAgent]. */
data class ScreenSnapshot(
    val packageName: String,
    val targets: List<NumberTarget>,
    val visibleText: String
)

/**
 * Optional phone-control helper (enable it in Settings → Accessibility → EVA AI).
 *
 * What it does, only on the user's request: scroll, swipe left/right, Back/Home/Recents, tap a button by its label,
 * show a numbered overlay over clickable elements ("show numbers" / "tap 5"), capture a structured screen snapshot
 * for the multi-step Screen Agent, type into a text box, read the visible text, and finish a WhatsApp message.
 *
 * SAFETY: on every window change (and, throttled, on content changes) the current screen is checked. If it looks
 * like a payment / UPI / net-banking / card / PIN screen, the service enters a "paused" state: scrolling, swiping,
 * tapping, typing, reading, number-grid, screen-agent and WhatsApp helper all refuse to run, and the pause lifts
 * automatically once the user leaves that screen. Back / Home / Recents stay available so the user can always get out.
 * Password fields are never read or typed into, ads and payment buttons are never tapped, and risky buttons (Send,
 * Call, Delete, Book, etc.) pause on a confirmation card until the user taps Allow or says "yes".
 */
class EvaAccessibilityService : AccessibilityService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile private var pauseReason: String? = null
    private var lastWindowClass: String? = null
    private var lastCheck = 0L

    private var overlay: ScreenNumberOverlay? = null
    @Volatile private var numberedTargets: List<NumberTarget> = emptyList()
    @Volatile private var pendingRiskyTarget: NumberTarget? = null
    @Volatile private var lastNumbersShownMs: Long = 0L
    @Volatile private var numberedPackage: String = ""

    val isPaused: Boolean get() = pauseReason != null
    val hasPendingRisky: Boolean get() = pendingRiskyTarget != null
    val hasNumbersShown: Boolean get() = numberedTargets.isNotEmpty()

    private fun overlayController(): ScreenNumberOverlay =
        overlay ?: ScreenNumberOverlay(this).also { overlay = it }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        pausedState.value = false
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        clearOverlaysInternal()
        overlay = null
        if (instance === this) { instance = null; pausedState.value = false }
        scope.cancel()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        e ?: return
        val isWindowChange = e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        val now = SystemClock.elapsedRealtime()
        if (isWindowChange) {
            val newCls = e.className?.toString()
            val pkg = e.packageName?.toString().orEmpty()
            lastWindowClass = newCls
            // Clear stale number badges / risky prompt ONLY when switching to a genuinely different app
            // (ignore EVA itself, SystemUI, transient popups/toasts, and Chrome's immediate layout churn).
            val hasOverlay = numberedTargets.isNotEmpty() || pendingRiskyTarget != null
            if (hasOverlay && pkg.isNotEmpty() && pkg !in SELF_PACKAGES && pkg != SYSTEM_UI_PACKAGE) {
                val sameApp = numberedPackage.isNotEmpty() && pkg == numberedPackage
                val inGrace = sameApp && (now - lastNumbersShownMs) < NUMBERS_GRACE_MS
                val isTransient = sameApp && (newCls.isNullOrBlank() || TRANSIENT_WINDOW_HINTS.any { newCls.contains(it, ignoreCase = true) })
                if (!sameApp || (!inGrace && !isTransient)) {
                    if (!sameApp) clearOverlaysInternal()
                }
            }
        } else if (e.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            return
        }
        // Window changes are always checked; content churn is throttled.
        if (!isWindowChange && now - lastCheck < 500) return
        lastCheck = now
        evaluateSafety(e.packageName?.toString())
    }

    private fun clearOverlaysInternal() {
        numberedTargets = emptyList()
        pendingRiskyTarget = null
        lastNumbersShownMs = 0L
        numberedPackage = ""
        overlay?.dismissAll()
    }

    // ------------------------------------------------------------------ safety

    private fun evaluateSafety(pkg: String?) {
        val root = rootInActiveWindow
        // Judge the window that is really in front (root), not the package that raised the event: another window of
        // ours (e.g. the floating orb) must never be able to clear Pay Guard while a bank screen is open.
        val reason = if (root == null) null else sensitiveReason(root, root.packageName?.toString() ?: pkg, lastWindowClass)
        val was = pauseReason
        pauseReason = reason
        pausedState.value = reason != null
        if (reason != null) {
            clearOverlaysInternal()
        }
    }

    private fun sensitiveReason(root: AccessibilityNodeInfo, pkgRaw: String?, windowClass: String?): String? {
        val pkg = pkgRaw.orEmpty().lowercase()
        // EVA's own screens (chat/settings text) and Termux output must never trigger Pay Guard on themselves.
        if (pkg in SELF_PACKAGES) return null
        if (pkg in PAYMENT_PACKAGES || BANK_HINTS.any { pkg.contains(it) }) return "a payment or banking app"
        val cls = windowClass.orEmpty().lowercase()
        if (CLASS_HINTS.any { cls.contains(it) }) return "a payment screen"

        val messaging = pkg in MESSAGING_PACKAGES
        val text = StringBuilder()
        var seen = 0
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        while (queue.isNotEmpty() && seen < MAX_NODES) {
            val n = queue.removeFirst(); seen++
            if (n.isPassword) return "a password / PIN field"
            if (!messaging) {
                n.text?.let { text.append(it).append(' ') }
                n.contentDescription?.let { text.append(it).append(' ') }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        if (!messaging) {
            val t = text.toString().lowercase()
            if (STRONG_PHRASES.any { t.contains(it) } || STRONG_REGEX.any { it.containsMatchIn(t) }) return "a payment or bank screen"
        }
        return null
    }

    private fun blocked(): A11yResult? = pauseReason?.let {
        A11yResult(
            false,
            "I paused screen control because this looks like $it. I won't tap, scroll or read here. " +
                "Finish it yourself, then ask me again once you're on another screen."
        )
    }

    /** Re-checks the window that is in front right now, for actions that may run just after an app switch. */
    private fun blockedNow(): A11yResult? {
        if (rootInActiveWindow != null) evaluateSafety(null)
        return blocked()
    }

    // ------------------------------------------------------------------ getting EVA out of the way

    private val isEvaInFront: Boolean get() = rootInActiveWindow?.packageName?.toString() == packageName

    /**
     * "Hey EVA" and the floating orb both put EVA on top. Before acting on the app underneath, ask MainActivity to
     * move EVA to the back and wait for the other window. Returns false if EVA is still in front after ~2 s.
     */
    suspend fun leaveEva(): Boolean = withContext(Dispatchers.Main) {
        if (!isEvaInFront) return@withContext true
        WakeBus.stepAside.tryEmit(Unit)
        val left = withTimeoutOrNull(2_000L) {
            while (rootInActiveWindow == null || isEvaInFront) delay(100)
            true
        } == true
        if (left) delay(400)   // let the transition finish so gestures and focus land in the other app
        left
    }

    // ------------------------------------------------------------------ global actions (allowed even when paused)

    fun back(): A11yResult {
        clearOverlaysInternal()
        return global(GLOBAL_ACTION_BACK, "Went back.")
    }

    fun home(): A11yResult {
        clearOverlaysInternal()
        return global(GLOBAL_ACTION_HOME, "Went to the home screen.")
    }

    fun recents(): A11yResult {
        clearOverlaysInternal()
        return global(GLOBAL_ACTION_RECENTS, "Opened recent apps.")
    }

    private fun global(action: Int, ok: String) =
        if (performGlobalAction(action)) A11yResult(true, ok) else A11yResult(false, "Android didn't allow that action.")

    // ------------------------------------------------------------------ number-grid overlay & screen agent snapshot

    private fun collectNumberTargets(root: AccessibilityNodeInfo): List<NumberTarget> {
        val metrics = resources.displayMetrics
        val screenW = metrics.widthPixels
        val screenH = metrics.heightPixels
        val minSize = (16 * metrics.density).toInt()
        val dedupeDist = (26 * metrics.density).toInt()

        val raw = ArrayList<Triple<Rect, String, Boolean>>()
        var seen = 0
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        while (queue.isNotEmpty() && seen < MAX_NODES) {
            val n = queue.removeFirst(); seen++
            if (n.isPassword || !n.isVisibleToUser) continue
            val clickable = n.isEnabled && (n.isClickable || AccessibilityAction.ACTION_CLICK in n.actionList)
            if (clickable) {
                val r = Rect()
                n.getBoundsInScreen(r)
                val validBounds = r.width() >= minSize && r.height() >= minSize &&
                    r.right > 0 && r.bottom > 0 && r.left < screenW && r.top < screenH &&
                    !(r.width() >= (screenW * 0.92f).toInt() && r.height() >= (screenH * 0.85f).toInt())
                if (validBounds) {
                    val label = extractNodeLabel(n)
                    val lower = label.lowercase()
                    val viewId = n.viewIdResourceName.orEmpty().lowercase()
                    val isAd = AD_HINTS.any { lower.contains(it) || viewId.contains(it) }
                    val isPay = PAY_BUTTON.containsMatchIn(lower)
                    if (!isAd && !isPay) {
                        val duplicate = raw.any { (prev, _, _) ->
                            abs(prev.centerX() - r.centerX()) < dedupeDist &&
                                abs(prev.centerY() - r.centerY()) < dedupeDist
                        }
                        if (!duplicate) {
                            val risky = RISKY_BUTTON.containsMatchIn(lower)
                            raw.add(Triple(r, label, risky))
                        }
                    }
                }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }

        val rowBand = (36 * metrics.density).toInt().coerceAtLeast(1)
        return raw.sortedWith(compareBy<Triple<Rect, String, Boolean>> { it.first.top / rowBand }.thenBy { it.first.left })
            .take(MAX_NUMBER_TARGETS)
            .mapIndexed { idx, (rect, label, risky) -> NumberTarget(idx + 1, rect, label, risky) }
    }

    /** Captures live interactive elements + safe visible text for [com.eva.ai.device.ScreenAgent] without showing badges. */
    suspend fun captureScreenSnapshot(): ScreenSnapshot? = withContext(Dispatchers.Main) {
        if (blockedNow() != null) return@withContext null
        val root = rootInActiveWindow ?: return@withContext null
        val pkg = root.packageName?.toString().orEmpty()
        val targets = collectNumberTargets(root)
        val out = LinkedHashSet<String>()
        var seen = 0
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        while (queue.isNotEmpty() && seen < MAX_NODES) {
            val n = queue.removeFirst(); seen++
            if (n.isPassword) continue
            if (n.isVisibleToUser) {
                (n.text ?: n.contentDescription)?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        numberedTargets = targets
        ScreenSnapshot(pkg, targets, out.joinToString(" | ").take(700))
    }

    suspend fun showNumbers(): A11yResult = withContext(Dispatchers.Main) {
        blockedNow()?.let { return@withContext it }
        val root = rootInActiveWindow ?: return@withContext A11yResult(false, "I can't see the current screen.")
        val sorted = collectNumberTargets(root)
        if (sorted.isEmpty()) {
            clearOverlaysInternal()
            return@withContext A11yResult(false, "I didn't find clickable buttons on this screen.")
        }
        pendingRiskyTarget = null
        numberedTargets = sorted
        numberedPackage = root.packageName?.toString().orEmpty()
        lastNumbersShownMs = SystemClock.elapsedRealtime()
        overlayController().showNumbers(sorted)
        A11yResult(true, "Showing ${sorted.size} numbers. Say \"tap\" and a number.")
    }

    suspend fun hideNumbers(): A11yResult = withContext(Dispatchers.Main) {
        val had = numberedTargets.isNotEmpty() || pendingRiskyTarget != null
        clearOverlaysInternal()
        if (had) A11yResult(true, "Cleared the numbers.")
        else A11yResult(true, "Numbers are already hidden.")
    }

    suspend fun tapNumber(number: Int, confirmed: Boolean = false): A11yResult = withContext(Dispatchers.Main) {
        blockedNow()?.let { clearOverlaysInternal(); return@withContext it }
        val list = numberedTargets
        if (list.isEmpty()) {
            return@withContext A11yResult(false, "No numbers are shown right now. Say \"show numbers\" first.")
        }
        val target = list.firstOrNull { it.index == number }
            ?: return@withContext A11yResult(false, "I only see numbers 1 to ${list.size}.")

        if (PAY_BUTTON.containsMatchIn(target.label.lowercase())) {
            clearOverlaysInternal()
            return@withContext A11yResult(false, "I won't tap payment or transfer buttons. Please do that yourself.")
        }

        if (target.isRisky && !confirmed) {
            pendingRiskyTarget = target
            val desc = target.label.ifBlank { "button #$number" }.take(60)
            overlayController().showRiskyConfirm(
                title = "Confirm risky action",
                detail = "Number $number is \"$desc\". Tap Allow or say \"yes\" to continue, or \"cancel\" to stop.",
                onAllow = {
                    scope.launch {
                        val res = tapNumber(number, confirmed = true)
                        Toast.makeText(this@EvaAccessibilityService, res.message, Toast.LENGTH_SHORT).show()
                    }
                },
                onCancel = {
                    pendingRiskyTarget = null
                }
            )
            return@withContext A11yResult(
                true,
                "Number $number looks like a risky action (\"$desc\"). Tap Allow on the card or say \"yes\" to confirm, or \"cancel\" to stop."
            )
        }

        clearOverlaysInternal()
        val clicked = performClickAtTarget(target)
        val pretty = target.label.take(40).ifBlank { "number $number" }
        if (clicked) A11yResult(true, "Tapped $pretty.")
        else A11yResult(false, "Couldn't tap number $number. Try \"show numbers\" again.")
    }

    /** Confirms a pending risky numbered tap by voice ("yes" / "haan"). Returns null if nothing was pending. */
    suspend fun confirmPendingRisky(): A11yResult? = withContext(Dispatchers.Main) {
        val target = pendingRiskyTarget ?: return@withContext null
        pendingRiskyTarget = null
        overlayController().hideRiskyConfirm()
        blockedNow()?.let { clearOverlaysInternal(); return@withContext it }
        clearOverlaysInternal()
        val clicked = performClickAtTarget(target)
        val pretty = target.label.take(40).ifBlank { "number ${target.index}" }
        if (clicked) A11yResult(true, "Confirmed and tapped $pretty.")
        else A11yResult(false, "Couldn't tap $pretty.")
    }

    /** Cancels a pending risky numbered tap by voice ("cancel" / "nahi"). */
    fun cancelPendingRisky(): Boolean {
        if (pendingRiskyTarget == null) return false
        pendingRiskyTarget = null
        overlay?.hideRiskyConfirm()
        return true
    }

    private suspend fun performClickAtTarget(target: NumberTarget): Boolean = OrbDodgeBus.withOrbDodge {
        val root = rootInActiveWindow
        if (root != null) {
            val match = findNodeMatchingBounds(root, target.bounds)
            if (match != null && !match.isPassword && clickNodeOrAncestor(match)) return@withOrbDodge true
        }
        dispatchTapGesture(target.bounds.centerX().toFloat(), target.bounds.centerY().toFloat())
    }

    private fun findNodeMatchingBounds(root: AccessibilityNodeInfo, target: Rect): AccessibilityNodeInfo? {
        val r = Rect()
        var seen = 0
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        while (queue.isNotEmpty() && seen < MAX_NODES) {
            val n = queue.removeFirst(); seen++
            if (n.isPassword || !n.isVisibleToUser) continue
            if (n.isClickable && n.isEnabled) {
                n.getBoundsInScreen(r)
                if (abs(r.centerX() - target.centerX()) <= 20 && abs(r.centerY() - target.centerY()) <= 20) {
                    return n
                }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        return null
    }

    private suspend fun dispatchTapGesture(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, TAP_MS))
            .build()
        val finished = CompletableDeferred<Boolean>()
        val accepted = dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) { finished.complete(true) }
            override fun onCancelled(g: GestureDescription?) { finished.complete(false) }
        }, null)
        return accepted && withTimeoutOrNull(1_500L) { finished.await() } == true
    }

    private fun extractNodeLabel(node: AccessibilityNodeInfo): String =
        ChromeCardMatcher.extractDeepLabel(
            node = node,
            isBrowser = ChromeCardMatcher.isBrowserPackage(rootInActiveWindow?.packageName?.toString())
        )

    // ------------------------------------------------------------------ screen interaction (paused on sensitive screens)

    /**
     * Human-like vertical scroll: tries native scrollable container first, then falls back to a
     * real finger swipe (works in Reels, Shorts, WebViews, home screen, and custom views).
     */
    suspend fun scroll(down: Boolean, amount: String = "normal"): A11yResult = withContext(Dispatchers.Main) {
        blockedNow()?.let { return@withContext it }
        clearOverlaysInternal()
        val root = rootInActiveWindow ?: return@withContext A11yResult(false, "I can't see the current screen.")
        val isBrowser = ChromeCardMatcher.isBrowserPackage(root.packageName?.toString())
        if (!isBrowser && amount == "normal") {
            val target = findScrollable(root)
            if (target != null) {
                val actions = target.actionList
                val vertical = AccessibilityAction.ACTION_SCROLL_DOWN in actions || AccessibilityAction.ACTION_SCROLL_UP in actions
                val id = when {
                    vertical && down -> AccessibilityAction.ACTION_SCROLL_DOWN.id
                    vertical -> AccessibilityAction.ACTION_SCROLL_UP.id
                    down -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    else -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                }
                if (target.performAction(id)) return@withContext A11yResult(true, if (down) "Scrolled down." else "Scrolled up.")
            }
        }
        val m = resources.displayMetrics
        val stroke = ChromeCardMatcher.scrollStroke(m.widthPixels.toFloat(), m.heightPixels.toFloat(), down, amount)
        var anyOk = false
        OrbDodgeBus.withOrbDodge {
            repeat(stroke.repeats) { idx ->
                val path = Path().apply { moveTo(stroke.fromX, stroke.fromY); lineTo(stroke.toX, stroke.toY) }
                val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0L, stroke.durationMs)).build()
                val done = CompletableDeferred<Boolean>()
                val ok = dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gd: GestureDescription?) { done.complete(true) }
                    override fun onCancelled(gd: GestureDescription?) { done.complete(false) }
                }, null)
                if (ok && withTimeoutOrNull(2_000L) { done.await() } == true) anyOk = true
                if (idx + 1 < stroke.repeats) delay(140L)
            }
        }
        if (anyOk) A11yResult(true, if (amount == "top") "Scrolled to the top." else if (down) "Scrolled down." else "Scrolled up.")
        else A11yResult(false, "Android didn't run the scroll gesture.")
    }

    suspend fun swipe(left: Boolean): A11yResult = swipe(if (left) "left" else "right")

    /**
     * Human-like 4-way finger swipe across the screen:
     *  - "left":  finger moves right-to-left (next page / carousel)
     *  - "right": finger moves left-to-right (previous page)
     *  - "up":    finger moves bottom-to-top (scroll down / next Reel or Short)
     *  - "down":  finger moves top-to-bottom (scroll up / pull to refresh)
     */
    suspend fun swipe(direction: String): A11yResult = withContext(Dispatchers.Main) {
        if (rootInActiveWindow == null) return@withContext A11yResult(false, "I can't see the current screen.")
        blockedNow()?.let { return@withContext it }
        clearOverlaysInternal()
        val metrics = resources.displayMetrics
        val w = metrics.widthPixels.toFloat()
        val h = metrics.heightPixels.toFloat()
        val dir = direction.lowercase().trim()
        val (fromX, fromY, toX, toY) = when (dir) {
            "left" -> listOf(w * 0.82f, h * 0.50f, w * 0.18f, h * 0.50f)
            "right" -> listOf(w * 0.18f, h * 0.50f, w * 0.82f, h * 0.50f)
            "up" -> listOf(w * 0.50f, h * 0.75f, w * 0.50f, h * 0.30f)
            "down" -> listOf(w * 0.50f, h * 0.30f, w * 0.50f, h * 0.75f)
            else -> return@withContext A11yResult(false, "Swipe which direction: left, right, up, or down?")
        }
        val path = Path().apply { moveTo(fromX, fromY); lineTo(toX, toY) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, SWIPE_MS))
            .build()
        val finished = CompletableDeferred<Boolean>()
        val accepted = dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) { finished.complete(true) }
            override fun onCancelled(g: GestureDescription?) { finished.complete(false) }
        }, null)
        if (accepted && withTimeoutOrNull(2_000L) { finished.await() } == true)
            A11yResult(true, "Swiped $dir.")
        else A11yResult(false, "Android didn't run the swipe. Try turning EVA's accessibility access off and on again.")
    }

    /** Human touch-and-hold (650 ms) on a numbered badge element. */
    suspend fun longPressNumber(number: Int): A11yResult = withContext(Dispatchers.Main) {
        blockedNow()?.let { clearOverlaysInternal(); return@withContext it }
        val target = numberedTargets.firstOrNull { it.index == number }
            ?: return@withContext A11yResult(false, "No badge #$number found. Say \"show numbers\" first.")
        val b = target.bounds
        clearOverlaysInternal()
        val path = Path().apply { moveTo(b.centerX().toFloat(), b.centerY().toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 650L))
            .build()
        val finished = CompletableDeferred<Boolean>()
        val accepted = dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) { finished.complete(true) }
            override fun onCancelled(g: GestureDescription?) { finished.complete(false) }
        }, null)
        if (accepted && withTimeoutOrNull(2_000L) { finished.await() } == true)
            A11yResult(true, "Long pressed #${target.index}.")
        else A11yResult(false, "Couldn't long press #$number.")
    }

    fun openNotificationsShade(): A11yResult {
        val ok = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        return A11yResult(ok, if (ok) "Opened notifications." else "Could not open notifications.")
    }

    fun openQuickSettings(): A11yResult {
        val ok = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
        return A11yResult(ok, if (ok) "Opened quick settings." else "Could not open quick settings.")
    }

    /** Puts [text] into the focused (or only) text box, replacing its contents. Never presses Send. */
    fun typeText(text: String): A11yResult {
        val root = rootInActiveWindow ?: return A11yResult(false, "I can't see the current screen.")
        blockedNow()?.let { return it }
        if (text.isBlank()) return A11yResult(false, "Tell me what to type.")
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
        val target = focused ?: editableNodes(root).let { boxes ->
            if (boxes.size > 1) return A11yResult(false, "There's more than one text box here. Tap the one you want, then ask again.")
            boxes.firstOrNull()
        } ?: return A11yResult(false, "I couldn't find a text box on this screen. Open the chat or search box first.")
        if (target.isPassword) return A11yResult(false, "I won't type into password or PIN fields.")
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        return if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
            A11yResult(true, "Typed it. It isn't sent yet; say \"press send\" to send.")
        else A11yResult(false, "That text box didn't accept the text.")
    }

    suspend fun tap(label: String): A11yResult = withContext(Dispatchers.Main) {
        blockedNow()?.let { return@withContext it }
        val l = label.trim()
        if (l.isEmpty()) return@withContext A11yResult(false, "Tell me what to tap.")
        if (PAY_BUTTON.containsMatchIn(l.lowercase())) return@withContext A11yResult(false, "I won't tap payment or transfer buttons. Please do that yourself.")
        val root = rootInActiveWindow ?: return@withContext A11yResult(false, "I can't see the current screen.")
        if (l.equals("send", true)) {
            OrbDodgeBus.requestDodge()
            val sent = clickSend(root, root.packageName?.toString().orEmpty()) ||
                root.findAccessibilityNodeInfosByText(l).orEmpty().any { it.text?.toString().equals(l, true) && clickNodeOrAncestor(it) }
            return@withContext if (sent) A11yResult(true, "Pressed Send.") else A11yResult(false, "I couldn't find a Send button on this screen.")
        }
        if (OrbDodgeBus.withOrbDodge { clickByLabel(root, l) }) return@withContext A11yResult(true, "Tapped \"$l\".")

        val targets = collectNumberTargets(root)
        ChromeCardMatcher.findBestTarget(l, targets)?.let { best ->
            if (best.target.isRisky) {
                numberedTargets = targets
                return@withContext tapNumber(best.target.index)
            }
            if (performClickAtTarget(best.target)) return@withContext A11yResult(true, "Tapped \"${best.target.label.take(40)}\".")
        }
        if (ChromeCardMatcher.hasUnlabeledCards(targets, root.packageName?.toString()) || targets.isNotEmpty()) {
            pendingRiskyTarget = null
            numberedTargets = targets
            numberedPackage = root.packageName?.toString().orEmpty()
            lastNumbersShownMs = SystemClock.elapsedRealtime()
            overlayController().showNumbers(targets)
            return@withContext A11yResult(false, "I couldn't match \"$l\" directly, so I numbered ${targets.size} items on screen. Say \"tap\" and the number.")
        }
        A11yResult(false, "I couldn't find \"$l\" on this screen.")
    }

    /** Taps the first match among [labels]; used as a fallback for answering / declining calls. */
    fun clickAny(labels: List<String>): Boolean {
        if (isPaused) return false
        val root = rootInActiveWindow ?: return false
        return labels.any { clickByLabel(root, it) }
    }

    fun readScreen(): A11yResult {
        blockedNow()?.let { return it }
        val root = rootInActiveWindow ?: return A11yResult(false, "I can't see the current screen.")
        val out = LinkedHashSet<String>()
        var seen = 0
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        while (queue.isNotEmpty() && seen < MAX_NODES) {
            val n = queue.removeFirst(); seen++
            if (n.isPassword) continue
            if (n.isVisibleToUser) {
                (n.text ?: n.contentDescription)?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { out.add(it) }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        if (out.isEmpty()) return A11yResult(false, "I couldn't find readable text on this screen.")
        val joined = out.joinToString(". ")
        return A11yResult(true, "On screen: " + if (joined.length > MAX_READ_CHARS) joined.take(MAX_READ_CHARS) + "…" else joined)
    }

    /**
     * Finishes a WhatsApp send that DeviceActions already launched.
     *  - [contactName] == null: the chat is already open with the text pre-filled (wa.me link) -> press Send.
     *  - otherwise: WhatsApp's share screen is showing -> pick the contact, then press Send.
     * Gives up after ~20 s and says so honestly; aborts the moment a payment screen appears.
     */
    suspend fun completeWhatsAppSend(pkg: String, contactName: String?): A11yResult = withContext(Dispatchers.Main) {
        withTimeoutOrNull(WHATSAPP_TIMEOUT_MS) {
            var contactPicked = contactName == null
            var sendClicks = 0
            var scrolls = 0
            while (true) {
                delay(700)
                blocked()?.let { return@withTimeoutOrNull it }
                val root = rootInActiveWindow ?: continue
                if (root.packageName?.toString() != pkg) continue

                if (!contactPicked) {
                    if (clickByLabel(root, contactName!!, exactFirst = true)) { contactPicked = true; delay(600) }
                    else if (scrolls < 6) { scrolls++; findScrollable(root)?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }
                    continue
                }
                if (clickSend(root, pkg)) {
                    sendClicks++
                    delay(1_300)
                    val again = rootInActiveWindow
                    val stillThere = again != null && again.packageName?.toString() == pkg && hasSendButton(again, pkg)
                    // Some WhatsApp versions show a second "Send" after the share screen; press it once more, no further.
                    if (!stillThere || sendClicks >= 2) {
                        return@withTimeoutOrNull A11yResult(true, "I pressed Send in WhatsApp. Check the chat to confirm it went through.")
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            A11yResult(false, "")
        } ?: A11yResult(false, "I couldn't finish in WhatsApp (screen didn't match what I expected). The message may be waiting there — please press Send yourself.")
    }

    // ------------------------------------------------------------------ node helpers

    private fun findScrollable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var fallback: AccessibilityNodeInfo? = null
        var seen = 0
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        while (queue.isNotEmpty() && seen < MAX_NODES) {
            val n = queue.removeFirst(); seen++
            if (n.isScrollable) {
                val a = n.actionList
                if (AccessibilityAction.ACTION_SCROLL_DOWN in a || AccessibilityAction.ACTION_SCROLL_UP in a) return n
                if (fallback == null) fallback = n
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        return fallback
    }

    private fun editableNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val found = ArrayList<AccessibilityNodeInfo>()
        var seen = 0
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        while (queue.isNotEmpty() && seen < MAX_NODES) {
            val n = queue.removeFirst(); seen++
            if (n.isEditable && n.isEnabled && n.isVisibleToUser && !n.isPassword) found.add(n)
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        return found
    }

    private fun clickByLabel(root: AccessibilityNodeInfo, label: String, exactFirst: Boolean = true): Boolean {
        val hits = root.findAccessibilityNodeInfosByText(label).orEmpty().filter { !it.isPassword }
        if (hits.isEmpty()) return false
        val pick = (if (exactFirst) hits.firstOrNull {
            it.text?.toString().equals(label, true) || it.contentDescription?.toString().equals(label, true)
        } else null) ?: hits.first()
        return clickNodeOrAncestor(pick)
    }

    private fun clickNodeOrAncestor(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        var hops = 0
        while (n != null && hops < 6) {
            if (n.isClickable && n.isEnabled) return n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            n = n.parent; hops++
        }
        return false
    }

    private fun sendNodes(root: AccessibilityNodeInfo, pkg: String): List<AccessibilityNodeInfo> {
        val byId = root.findAccessibilityNodeInfosByViewId("$pkg:id/send").orEmpty()
        if (byId.isNotEmpty()) return byId
        val found = ArrayList<AccessibilityNodeInfo>()
        var seen = 0
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        while (queue.isNotEmpty() && seen < MAX_NODES) {
            val n = queue.removeFirst(); seen++
            if (n.contentDescription?.toString().equals("Send", true)) found.add(n)
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        return found
    }

    private fun hasSendButton(root: AccessibilityNodeInfo, pkg: String) = sendNodes(root, pkg).isNotEmpty()
    private fun clickSend(root: AccessibilityNodeInfo, pkg: String) = sendNodes(root, pkg).any { clickNodeOrAncestor(it) }

    companion object {
        @Volatile var instance: EvaAccessibilityService? = null
            private set
        val isRunning: Boolean get() = instance != null

        private val pausedState = MutableStateFlow(false)
        /** Observable mirror of [isPaused]: true while Pay Guard has paused screen control, false once it clears. */
        val pausedFlow: StateFlow<Boolean> get() = pausedState

        private val SELF_PACKAGES = setOf("com.eva.ai", "com.termux")

        private const val MAX_NODES = 600
        private const val MAX_NUMBER_TARGETS = 40
        private const val MAX_READ_CHARS = 1_800
        private const val WHATSAPP_TIMEOUT_MS = 20_000L
        private const val SWIPE_MS = 250L
        private const val TAP_MS = 60L
        private const val NUMBERS_GRACE_MS = 1_500L
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private val TRANSIENT_WINDOW_HINTS = listOf("Toast", "FrameLayout", "PopupWindow", "SystemUI", "Dialog", "LinearLayout")

        private val PAYMENT_PACKAGES = setOf(
            "com.google.android.apps.nbu.paisa.user", "com.phonepe.app", "net.one97.paytm", "in.org.npci.upiapp",
            "com.freecharge.android", "com.mobikwik_new", "com.dreamplug.androidapp", "com.csam.icici.bank.imobile",
            "com.snapwork.hdfc", "com.sbi.upi", "com.sbi.SBIFreedomPlus", "com.axis.mobile", "com.msf.kbank.mobile"
        )
        private val BANK_HINTS = listOf("bank", "upi", "netbanking", "paisa", "payments")
        private val CLASS_HINTS = listOf("payment", "upi", "checkout", "netbanking", "bhim")
        private val MESSAGING_PACKAGES = setOf(
            "com.whatsapp", "com.whatsapp.w4b", "org.telegram.messenger", "com.google.android.apps.messaging",
            "com.android.mms", "com.samsung.android.messaging"
        )
        private val STRONG_PHRASES = listOf(
            "upi pin", "enter upi", "enter pin", "net banking", "netbanking", "internet banking", "card number",
            "pay securely", "proceed to pay", "complete payment", "confirm payment", "payment method",
            "bank account number", "ifsc", "debit card", "credit card", "send money", "one time password",
            "swipe to pay", "slide to pay"
        )
        private val STRONG_REGEX = listOf(Regex("\\botp\\b"), Regex("\\bcvv\\b"), Regex("\\bmpin\\b"), Regex("\\bupi\\b"))
        private val PAY_BUTTON = Regex("\\b(pay|payment|transfer|send money|confirm payment|place order|buy now|checkout)\\b")
        private val AD_HINTS = listOf("sponsored", "advertisement", "ad_badge", "ad_cta", "adchoice", "promoted")
        private val RISKY_BUTTON = Regex(
            "\\b(send|call|dial|delete|remove|erase|clear all|book|confirm|submit|order|uninstall|reset|format|block|report|logout|sign out)\\b|" +
                "भेजें|भेजो|कॉल|डिलीट|हटाएं|हटाओ|बुक|ऑर्डर|पुष्टि|отправить|позвонить|удалить|забронировать|подтвердить"
        )
    }
}
