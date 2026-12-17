package com.eva.ai.device

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import com.eva.ai.service.EvaAccessibilityService
import java.util.Locale

sealed interface OpenAppVerdict {
    data class LaunchApp(val resolvedName: String) : OpenAppVerdict
    data class RouteToScreenAgent(val goal: String) : OpenAppVerdict
    data object PassToAi : OpenAppVerdict
}

data class InstalledAppEntry(
    val label: String,
    val labelLower: String,
    val normalized: String,
    val packageName: String
)

object InstalledAppIndex {
    private const val CACHE_TTL_MS = 60_000L

    @Volatile private var appContext: Context? = null
    @Volatile private var cachedApps: List<InstalledAppEntry> = emptyList()
    @Volatile private var lastRefreshMs: Long = 0L

    private val I = RegexOption.IGNORE_CASE

    private val ALIASES: Map<String, List<String>> = mapOf(
        "wa" to listOf("whatsapp"),
        "watsapp" to listOf("whatsapp"),
        "whatsup" to listOf("whatsapp"),
        "yt" to listOf("youtube"),
        "insta" to listOf("instagram"),
        "ig" to listOf("instagram"),
        "fb" to listOf("facebook"),
        "chrome" to listOf("chrome"),
        "google chrome" to listOf("chrome"),
        "browser" to listOf("chrome", "browser"),
        "maps" to listOf("maps"),
        "google maps" to listOf("maps"),
        "gmaps" to listOf("maps"),
        "play store" to listOf("google play store", "play store"),
        "playstore" to listOf("google play store", "play store"),
        "gpay" to listOf("google pay", "gpay"),
        "google pay" to listOf("google pay", "gpay"),
        "phonepe" to listOf("phonepe"),
        "paytm" to listOf("paytm"),
        "gmail" to listOf("gmail"),
        "mail" to listOf("gmail", "email"),
        "photos" to listOf("photos", "albums", "gallery"),
        "gallery" to listOf("albums", "gallery", "photos"),
        "camera" to listOf("camera"),
        "calc" to listOf("calculator"),
        "calculator" to listOf("calculator"),
        "clock" to listOf("clock"),
        "alarm" to listOf("clock"),
        "calendar" to listOf("calendar"),
        "contacts" to listOf("contacts"),
        "messages" to listOf("messages"),
        "sms" to listOf("messages"),
        "phone" to listOf("phone", "dialer"),
        "dialer" to listOf("phone", "dialer"),
        "files" to listOf("files", "file manager"),
        "file manager" to listOf("files", "file manager"),
        "settings" to listOf("settings"),
        "telegram" to listOf("telegram"),
        "tg" to listOf("telegram"),
        "spotify" to listOf("spotify"),
        "netflix" to listOf("netflix"),
        "hotstar" to listOf("jiohotstar", "hotstar", "disney+ hotstar"),
        "jiocinema" to listOf("jiocinema", "jiohotstar"),
        "jiohotstar" to listOf("jiohotstar", "hotstar"),
        "prime video" to listOf("prime video"),
        "amazon" to listOf("amazon"),
        "flipkart" to listOf("flipkart"),
        "swiggy" to listOf("swiggy"),
        "zomato" to listOf("zomato"),
        "uber" to listOf("uber"),
        "ola" to listOf("ola"),
        "snapchat" to listOf("snapchat"),
        "snap" to listOf("snapchat"),
        "x" to listOf("x", "twitter"),
        "twitter" to listOf("x", "twitter"),
        "linkedin" to listOf("linkedin"),
        "chatgpt" to listOf("chatgpt"),
        "gemini" to listOf("gemini"),
        "truecaller" to listOf("truecaller"),
        "notes" to listOf("notes", "keep notes")
    )

    private val DEICTIC_ON_SCREEN = Regex(
        "\\b(?:yeh|ye|woh|wo|is|iss|us|uss|isko|usko|ise|use|wala|wali|wale|" +
            "this|that|these|those|it|here|there|first|second|third|next|last|" +
            "pehla|pehli|doosra|dusra|teesra|tisra|upar|neeche|niche|link|card|" +
            "poster|video|movie|trailer|episode|result|page|post|item|option|button)\\b|" +
            "यह|ये|वह|वो|इस|उस|इसको|उसको|वाला|वाली|वाले|पहला|दूसरा|वीडियो|लिंक|पेज|पोस्टर|कार्ड",
        I
    )

    private val CLAUSE_NOISE = Regex(
        "\\b(?:kar\\s*diya|kardiya|ho\\s*gaya|hogaya|ab|abhi|phir|fir|hai|hain|tha|thi|the|" +
            "ka|ki|ke|ko|par|pe|mein|me|se|mera|meri|mere|mujhe|bhi|toh|to|nahi|mat|kyu|kya|" +
            "click|tap|press|dabao|chala|chalao|dikhao|dekhna|dekho|website|web\\s*site|site|url)\\b|" +
            "कर\\s*दिया|हो\\s*गया|अब|अभी|का|की|के|को|पर|में|वेबसाइट",
        I
    )

    private val LEADING_FILLER = Regex(
        "^(?:hey\\s+eva|eva|ok\\s+eva|please|plz|zara|jara|ek\\s+baar|kindly|ab)\\s+",
        I
    )

    fun warmUp(ctx: Context) {
        appContext = ctx.applicationContext
        val now = SystemClock.elapsedRealtime()
        if (cachedApps.isEmpty() || now - lastRefreshMs > CACHE_TTL_MS) {
            refresh(ctx.applicationContext)
        }
    }

    @Synchronized
    fun refresh(ctx: Context): List<InstalledAppEntry> {
        val app = ctx.applicationContext
        appContext = app
        val pm = app.packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(main, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(main, 0)
            }
        } catch (_: Exception) {
            emptyList()
        }
        val list = resolved.mapNotNull { ri ->
            val label = try { ri.loadLabel(pm).toString().trim() } catch (_: Exception) { "" }
            val pkg = ri.activityInfo?.packageName.orEmpty()
            if (label.isEmpty() || pkg.isEmpty() || pkg == app.packageName) return@mapNotNull null
            val lower = label.lowercase(Locale.ROOT)
            InstalledAppEntry(
                label = label,
                labelLower = lower,
                normalized = normalize(lower),
                packageName = pkg
            )
        }.distinctBy { "${it.packageName}:${it.labelLower}" }
        cachedApps = list
        lastRefreshMs = SystemClock.elapsedRealtime()
        return list
    }

    private fun ensureCache(ctx: Context? = null): List<InstalledAppEntry> {
        val targetCtx = ctx?.applicationContext ?: appContext
        val now = SystemClock.elapsedRealtime()
        if (targetCtx != null && (cachedApps.isEmpty() || now - lastRefreshMs > CACHE_TTL_MS)) {
            return refresh(targetCtx)
        }
        return cachedApps
    }

    fun resolve(ctx: Context?, name: String): InstalledAppEntry? {
        val clean = stripFiller(name)
        if (clean.isEmpty()) return null
        val apps = ensureCache(ctx)
        if (apps.isEmpty()) return null

        val qLower = clean.lowercase(Locale.ROOT)
        val qNorm = normalize(qLower)
        if (qNorm.isEmpty()) return null

        apps.firstOrNull { it.labelLower == qLower || it.normalized == qNorm }?.let { return it }

        ALIASES[qLower]?.let { targets ->
            for (t in targets) {
                val tNorm = normalize(t)
                apps.firstOrNull { it.labelLower == t || it.normalized == tNorm }?.let { return it }
                apps.firstOrNull { it.labelLower.contains(t) }?.let { return it }
            }
        }

        if (qNorm.length >= 3) {
            apps.firstOrNull { it.labelLower.startsWith(qLower) || it.normalized.startsWith(qNorm) }?.let { return it }
        }

        if (qLower.length >= 3) {
            val wordRx = Regex("\\b${Regex.escape(qLower)}\\b")
            apps.firstOrNull { wordRx.containsMatchIn(it.labelLower) }?.let { return it }
        }

        if (qNorm.length >= 4) {
            apps.firstOrNull { it.normalized.contains(qNorm) }?.let { return it }
        }
        return null
    }

    fun evaluateOpenCandidate(rawInput: String, rawCandidate: String, ctx: Context? = null): OpenAppVerdict {
        val candidate = stripFiller(rawCandidate)
        val rawLower = rawInput.trim().lowercase(Locale.ROOT)

        val hasDeictic = DEICTIC_ON_SCREEN.containsMatchIn(candidate) || DEICTIC_ON_SCREEN.containsMatchIn(rawLower)
        val hasClauseNoise = CLAUSE_NOISE.containsMatchIn(candidate)
        if (hasDeictic || hasClauseNoise) {
            val mentionsWeb = Regex("\\b(?:website|web\\s*site|site|url)\\b|वेबसाइट", I).containsMatchIn(rawLower)
            val isQuestion = Regex("^(?:how|what|why|when|where|kaise|kya|kyu|explain|tell)\\b", I).containsMatchIn(rawLower)
            return if (!mentionsWeb && !isQuestion && EvaAccessibilityService.isRunning) {
                OpenAppVerdict.RouteToScreenAgent(rawInput.trim())
            } else {
                OpenAppVerdict.PassToAi
            }
        }

        if (candidate.length < 2 || candidate.length > 32) {
            return if (EvaAccessibilityService.isRunning && candidate.isNotEmpty()) {
                OpenAppVerdict.RouteToScreenAgent(rawInput.trim())
            } else {
                OpenAppVerdict.PassToAi
            }
        }
        if (candidate.any { it == ',' || it == '?' || it == '!' || it == ';' || it == ':' }) {
            return OpenAppVerdict.PassToAi
        }
        val words = candidate.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty() || words.size > 3) {
            return if (EvaAccessibilityService.isRunning) {
                OpenAppVerdict.RouteToScreenAgent(rawInput.trim())
            } else {
                OpenAppVerdict.PassToAi
            }
        }

        val apps = ensureCache(ctx)
        if (apps.isNotEmpty()) {
            val hit = resolve(ctx, candidate)
            return if (hit != null) {
                OpenAppVerdict.LaunchApp(hit.label)
            } else {
                OpenAppVerdict.PassToAi
            }
        }

        val lower = candidate.lowercase(Locale.ROOT)
        return if (lower in ALIASES) OpenAppVerdict.LaunchApp(candidate) else OpenAppVerdict.PassToAi
    }

    private fun stripFiller(input: String): String {
        var s = input.trim().trimEnd('.', '!', '?', '।', ' ')
        while (true) {
            val next = s.replace(LEADING_FILLER, "").trim()
            if (next == s) break
            s = next
        }
        return s.removePrefix("the ").removePrefix("app ").removeSuffix(" app").trim()
    }

    private fun normalize(s: String): String =
        s.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]"), "")
}
