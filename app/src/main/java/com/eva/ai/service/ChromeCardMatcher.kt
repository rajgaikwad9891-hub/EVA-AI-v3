package com.eva.ai.service

import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import java.text.Normalizer
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

object ChromeCardMatcher {
    private const val MAX_ROLLUP_DEPTH = 5
    private const val MAX_ROLLUP_NODES = 32
    private const val MAX_LABEL_CHARS = 140
    private const val MATCH_THRESHOLD = 0.58f

    private val BROWSER_PACKAGES = setOf(
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
        "com.brave.browser",
        "com.microsoft.emmx",
        "org.mozilla.firefox",
        "com.opera.browser",
        "com.sec.android.app.sbrowser",
        "com.vivo.browser",
        "com.kiwibrowser.browser"
    )

    private val GENERIC_LABELS = setOf(
        "image", "img", "icon", "link", "button", "graphic", "photo", "thumbnail", "poster", "card"
    )

    private val STOP_WORDS = setOf(
        "the", "a", "an", "on", "in", "of", "to", "for", "this", "that",
        "yeh", "ye", "woh", "wo", "wala", "wali", "wale", "ka", "ki", "ke", "ko",
        "open", "tap", "click", "press", "kholo", "dabao", "card", "button", "link", "poster"
    )

    private val NUMBER_WORD_MAP = mapOf(
        "one" to "1", "ek" to "1",
        "two" to "2", "do" to "2",
        "three" to "3", "teen" to "3",
        "four" to "4", "char" to "4",
        "five" to "5", "paanch" to "5", "panch" to "5",
        "six" to "6", "seven" to "7", "eight" to "8", "nine" to "9", "ten" to "10"
    )

    fun isBrowserPackage(pkg: String?): Boolean {
        val p = pkg?.lowercase(Locale.ROOT).orEmpty()
        return p in BROWSER_PACKAGES || p.contains("chrome") || p.contains("browser")
    }

    data class ScrollStroke(
        val fromX: Float,
        val fromY: Float,
        val toX: Float,
        val toY: Float,
        val durationMs: Long,
        val repeats: Int = 1
    )

    fun scrollStroke(screenW: Float, screenH: Float, down: Boolean, amount: String = "normal"): ScrollStroke {
        val cx = screenW * 0.50f
        return when (amount.lowercase(Locale.ROOT)) {
            "small" -> if (down) {
                ScrollStroke(cx, screenH * 0.62f, cx, screenH * 0.38f, durationMs = 220L)
            } else {
                ScrollStroke(cx, screenH * 0.38f, cx, screenH * 0.62f, durationMs = 220L)
            }
            "top" -> ScrollStroke(cx, screenH * 0.30f, cx, screenH * 0.75f, durationMs = 210L, repeats = 3)
            else -> if (down) {
                ScrollStroke(cx, screenH * 0.75f, cx, screenH * 0.30f, durationMs = 250L)
            } else {
                ScrollStroke(cx, screenH * 0.30f, cx, screenH * 0.75f, durationMs = 250L)
            }
        }
    }

    fun extractDeepLabel(node: AccessibilityNodeInfo, isBrowser: Boolean): String {
        val direct = readSingleNodeLabel(node)
        val shouldRollUp = direct.isEmpty() || (isBrowser && direct.lowercase(Locale.ROOT) in GENERIC_LABELS)
        if (!shouldRollUp) return direct.take(MAX_LABEL_CHARS)

        val parts = LinkedHashSet<String>()
        if (direct.isNotEmpty() && direct.lowercase(Locale.ROOT) !in GENERIC_LABELS) {
            parts.add(direct)
        }

        val maxDepth = if (isBrowser) MAX_ROLLUP_DEPTH else 2
        val maxVisited = if (isBrowser) MAX_ROLLUP_NODES else 8
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { queue.add(it to 1) }
        }

        var visited = 0
        var totalChars = 0
        while (queue.isNotEmpty() && visited < maxVisited && totalChars < MAX_LABEL_CHARS) {
            val (child, depth) = queue.removeFirst()
            visited++
            if (child.isPassword || !child.isVisibleToUser) continue

            val piece = readSingleNodeLabel(child)
            if (piece.isNotEmpty() && piece.lowercase(Locale.ROOT) !in GENERIC_LABELS) {
                if (parts.add(piece)) {
                    totalChars += piece.length + 1
                }
            }
            if (depth < maxDepth) {
                for (i in 0 until child.childCount) {
                    child.getChild(i)?.let { queue.add(it to (depth + 1)) }
                }
            }
        }
        return parts.joinToString(" ").trim().take(MAX_LABEL_CHARS)
    }

    private fun readSingleNodeLabel(node: AccessibilityNodeInfo): String {
        val text = node.text?.toString()?.trim().orEmpty()
        if (text.isNotEmpty()) return text
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (desc.isNotEmpty()) return desc
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val tip = node.tooltipText?.toString()?.trim().orEmpty()
            if (tip.isNotEmpty()) return tip
        }
        return ""
    }

    data class FuzzyMatch(val target: NumberTarget, val score: Float)

    fun findBestTarget(query: String, targets: List<NumberTarget>): FuzzyMatch? {
        val qNorm = normalize(query)
        if (qNorm.isEmpty()) return null
        val qTokens = tokenize(qNorm)
        if (qTokens.isEmpty()) return null
        val qSkeleton = consonantSkeleton(qNorm)

        var best: FuzzyMatch? = null
        for (t in targets) {
            if (t.label.isBlank()) continue
            val score = scoreCandidate(qNorm, qTokens, qSkeleton, t.label)
            if (score >= MATCH_THRESHOLD && (best == null || score > best.score)) {
                best = FuzzyMatch(t, score)
            }
        }
        return best
    }

    fun hasUnlabeledCards(targets: List<NumberTarget>, pkg: String?): Boolean {
        if (targets.isEmpty()) return false
        val unlabeled = targets.count { it.label.isBlank() }
        return isBrowserPackage(pkg) || unlabeled >= 2 || unlabeled * 3 >= targets.size
    }

    internal fun scoreCandidate(
        qNorm: String,
        qTokens: List<String>,
        qSkeleton: String,
        candidateLabel: String
    ): Float {
        val cNorm = normalize(candidateLabel)
        if (cNorm.isEmpty()) return 0f
        if (cNorm == qNorm) return 1.0f
        if (cNorm.contains(qNorm) || (qNorm.length >= 5 && qNorm.contains(cNorm))) return 0.93f

        val cTokens = tokenize(cNorm)
        if (cTokens.isEmpty()) return 0f

        var tokenSum = 0f
        for (qt in qTokens) {
            var bestTok = 0f
            for (ct in cTokens) {
                val sim = when {
                    qt == ct -> 1.0f
                    ct.startsWith(qt) || qt.startsWith(ct) -> 0.88f
                    else -> levenshteinSim(qt, ct)
                }
                if (sim > bestTok) bestTok = sim
            }
            tokenSum += bestTok
        }
        val tokenScore = tokenSum / qTokens.size.toFloat()

        val windowSize = qTokens.size.coerceAtMost(cTokens.size)
        var bestWindowSim = levenshteinSim(qNorm, cNorm)
        if (cTokens.size > windowSize) {
            for (start in 0..(cTokens.size - windowSize)) {
                val window = cTokens.subList(start, start + windowSize).joinToString(" ")
                val sim = levenshteinSim(qNorm, window)
                if (sim > bestWindowSim) bestWindowSim = sim
            }
        }

        var bestSkeletonSim = if (qSkeleton.isNotEmpty()) {
            levenshteinSim(qSkeleton, consonantSkeleton(cNorm))
        } else {
            0f
        }
        if (qSkeleton.isNotEmpty() && cTokens.size > windowSize) {
            for (start in 0..(cTokens.size - windowSize)) {
                val windowSkel = consonantSkeleton(cTokens.subList(start, start + windowSize).joinToString(" "))
                val sim = levenshteinSim(qSkeleton, windowSkel)
                if (sim > bestSkeletonSim) bestSkeletonSim = sim
            }
        }

        return (0.45f * tokenScore + 0.30f * bestWindowSim + 0.25f * bestSkeletonSim).coerceIn(0f, 1f)
    }

    private fun normalize(raw: String): String {
        val decomposed = Normalizer.normalize(raw.lowercase(Locale.ROOT), Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        return decomposed
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun tokenize(norm: String): List<String> {
        val raw = norm.split(' ').filter { it.isNotEmpty() }.map { NUMBER_WORD_MAP[it] ?: it }
        val filtered = raw.filter { it !in STOP_WORDS }
        return if (filtered.isNotEmpty()) filtered else raw
    }

    private fun consonantSkeleton(norm: String): String {
        val phonetic = norm
            .replace("ph", "f")
            .replace("sh", "s")
            .replace("ch", "k")
            .replace('c', 'k')
            .replace('q', 'k')
            .replace('j', 'g')
            .replace('w', 'v')
            .replace('z', 's')
        val sb = StringBuilder(phonetic.length)
        var prev = '\u0000'
        for (ch in phonetic) {
            if (ch == ' ' || ch in "aeiouhy") continue
            if (ch != prev) {
                sb.append(ch)
                prev = ch
            }
        }
        return sb.toString()
    }

    private fun levenshteinSim(a: String, b: String): Float {
        if (a == b) return 1f
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 1f
        val dist = levenshtein(a, b)
        return (1f - dist.toFloat() / maxLen.toFloat()).coerceAtLeast(0f)
    }

    private fun levenshtein(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        if (m == 0) return n
        if (n == 0) return m
        var prev = IntArray(n + 1) { it }
        var curr = IntArray(n + 1)
        for (i in 1..m) {
            curr[0] = i
            val ca = a[i - 1]
            for (j in 1..n) {
                val cost = if (ca == b[j - 1]) 0 else 1
                curr[j] = min(
                    min(curr[j - 1] + 1, prev[j] + 1),
                    prev[j - 1] + cost
                )
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[n]
    }
}
