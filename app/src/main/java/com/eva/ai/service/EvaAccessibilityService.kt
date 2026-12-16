package com.eva.ai.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class A11yResult(val ok: Boolean, val message: String)

/**
 * Optional phone-control helper (enable it in Settings → Accessibility → EVA AI).
 *
 * What it does, only on the user's request: scroll, swipe left/right, Back/Home/Recents, tap a button by its label,
 * type into a text box, read the visible text, and finish a WhatsApp message by pressing Send.
 *
 * SAFETY: on every window change (and, throttled, on content changes) the current screen is checked. If it looks
 * like a payment / UPI / net-banking / card / PIN screen, the service enters a "paused" state: scrolling, swiping,
 * tapping, typing, reading and the WhatsApp helper all refuse to run, and the pause lifts automatically once the user leaves that
 * screen. Back / Home / Recents stay available so the user can always get out. Password fields are never read.
 * The service never types into password fields and never taps anything that looks like a pay / transfer button.
 */
class EvaAccessibilityService : AccessibilityService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile private var pauseReason: String? = null
    private var lastWindowClass: String? = null
    private var lastCheck = 0L

    val isPaused: Boolean get() = pauseReason != null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        pausedState.value = false
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) { instance = null; pausedState.value = false }
        scope.cancel()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {
        e ?: return
        if (e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) lastWindowClass = e.className?.toString()
        else if (e.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return
        val now = SystemClock.elapsedRealtime()
        // Window changes are always checked; content churn is throttled.
        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && now - lastCheck < 500) return
        lastCheck = now
        evaluateSafety(e.packageName?.toString())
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
        if (reason != null && was == null) {
            Toast.makeText(this, "EVA paused: this looks like $reason.", Toast.LENGTH_SHORT).show()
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

    fun back() = global(GLOBAL_ACTION_BACK, "Went back.")
    fun home() = global(GLOBAL_ACTION_HOME, "Went to the home screen.")
    fun recents() = global(GLOBAL_ACTION_RECENTS, "Opened recent apps.")

    private fun global(action: Int, ok: String) =
        if (performGlobalAction(action)) A11yResult(true, ok) else A11yResult(false, "Android didn't allow that action.")

    // ------------------------------------------------------------------ screen interaction (paused on sensitive screens)

    fun scroll(down: Boolean): A11yResult {
        blockedNow()?.let { return it }
        val root = rootInActiveWindow ?: return A11yResult(false, "I can't see the current screen.")
        val target = findScrollable(root) ?: return A11yResult(false, "Nothing scrollable on this screen.")
        val actions = target.actionList
        val vertical = AccessibilityAction.ACTION_SCROLL_DOWN in actions || AccessibilityAction.ACTION_SCROLL_UP in actions
        val id = when {
            vertical && down -> AccessibilityAction.ACTION_SCROLL_DOWN.id
            vertical -> AccessibilityAction.ACTION_SCROLL_UP.id
            down -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        }
        return if (target.performAction(id)) A11yResult(true, if (down) "Scrolled down." else "Scrolled up.")
        else A11yResult(false, "Can't scroll further ${if (down) "down" else "up"}.")
    }

    /** One horizontal finger swipe across the middle of the screen. [left] = the finger moves right-to-left. */
    suspend fun swipe(left: Boolean): A11yResult = withContext(Dispatchers.Main) {
        // A gesture is blind, so never send one unless the screen could be checked first.
        if (rootInActiveWindow == null) return@withContext A11yResult(false, "I can't see the current screen.")
        blockedNow()?.let { return@withContext it }
        val metrics = resources.displayMetrics
        val y = metrics.heightPixels * 0.5f
        // Staying within 25%..75% avoids the system back-gesture edges and the floating orb.
        val fromX = metrics.widthPixels * (if (left) 0.75f else 0.25f)
        val toX = metrics.widthPixels * (if (left) 0.25f else 0.75f)
        val path = Path().apply { moveTo(fromX, y); lineTo(toX, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, SWIPE_MS))
            .build()
        val finished = CompletableDeferred<Boolean>()
        val accepted = dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) { finished.complete(true) }
            override fun onCancelled(g: GestureDescription?) { finished.complete(false) }
        }, null)
        if (accepted && withTimeoutOrNull(2_000L) { finished.await() } == true)
            A11yResult(true, if (left) "Swiped left." else "Swiped right.")
        else A11yResult(false, "Android didn't run the swipe. Try turning EVA's accessibility access off and on again.")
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

    fun tap(label: String): A11yResult {
        blockedNow()?.let { return it }
        val l = label.trim()
        if (l.isEmpty()) return A11yResult(false, "Tell me what to tap.")
        if (PAY_BUTTON.containsMatchIn(l.lowercase())) return A11yResult(false, "I won't tap payment or transfer buttons. Please do that yourself.")
        val root = rootInActiveWindow ?: return A11yResult(false, "I can't see the current screen.")
        // "press send" must hit the real Send button, never a message or label that merely contains "send".
        if (l.equals("send", true)) {
            val sent = clickSend(root, root.packageName?.toString().orEmpty()) ||
                root.findAccessibilityNodeInfosByText(l).orEmpty()
                    .any { it.text?.toString().equals(l, true) && clickNodeOrAncestor(it) }
            return if (sent) A11yResult(true, "Pressed Send.") else A11yResult(false, "I couldn't find a Send button on this screen.")
        }
        return if (clickByLabel(root, l)) A11yResult(true, "Tapped \"$l\".")
        else A11yResult(false, "I couldn't find \"$l\" on this screen.")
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
        private const val MAX_READ_CHARS = 1_800
        private const val WHATSAPP_TIMEOUT_MS = 20_000L
        private const val SWIPE_MS = 250L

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
        private val PAY_BUTTON = Regex("\\b(pay|payment|transfer|send money|confirm payment|place order|buy now)\\b")
    }
}
