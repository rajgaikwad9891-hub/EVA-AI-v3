package com.eva.ai.device

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Browser
import org.json.JSONObject
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

object UniversalWebRouter {
    const val CHROME_PACKAGE = "com.android.chrome"

    private val I = RegexOption.IGNORE_CASE

    val GOOGLE_SEARCH_REGEX = Regex(
        "^(?:search\\s+(?:on\\s+)?google\\s+(?:for\\s+)?|" +
            "google\\s+search\\s+(?:for\\s+)?|" +
            "google\\s+(?:par|pe|mein|me)\\s+|" +
            "chrome\\s+(?:par|pe|mein|me)\\s+(?!.*\\b(?:kholo|khol\\s+do|open)\\b)|" +
            "web\\s+(?:search|browse)\\s+|" +
            "browse\\s+|" +
            "search\\s+for\\s+|" +
            "search\\s+|" +
            "google\\s+(?!chrome\\b|maps\\b|play\\b|pay\\b|drive\\b|docs\\b|photos\\b|meet\\b|calendar\\b|translate\\b))(.+)$",
        I
    )

    private val KNOWN_SITES: Map<String, String> = mapOf(
        "google" to "https://www.google.com",
        "youtube" to "https://www.youtube.com",
        "wikipedia" to "https://www.wikipedia.org",
        "wiki" to "https://www.wikipedia.org",
        "amazon" to "https://www.amazon.in",
        "flipkart" to "https://www.flipkart.com",
        "imdb" to "https://www.imdb.com",
        "bookmyshow" to "https://in.bookmyshow.com",
        "book my show" to "https://in.bookmyshow.com",
        "irctc" to "https://www.irctc.co.in",
        "github" to "https://github.com",
        "reddit" to "https://www.reddit.com",
        "netflix" to "https://www.netflix.com",
        "hotstar" to "https://www.hotstar.com",
        "jiohotstar" to "https://www.hotstar.com",
        "chatgpt" to "https://chatgpt.com",
        "claude" to "https://claude.ai",
        "cricbuzz" to "https://www.cricbuzz.com",
        "espncricinfo" to "https://www.espncricinfo.com",
        "zomato" to "https://www.zomato.com",
        "swiggy" to "https://www.swiggy.com",
        "myntra" to "https://www.myntra.com",
        "meesho" to "https://www.meesho.com",
        "ajio" to "https://www.ajio.com",
        "makemytrip" to "https://www.makemytrip.com",
        "linkedin" to "https://www.linkedin.com",
        "instagram" to "https://www.instagram.com",
        "facebook" to "https://www.facebook.com",
        "twitter" to "https://x.com",
        "x" to "https://x.com",
        "whatsapp web" to "https://web.whatsapp.com",
        "gmail" to "https://mail.google.com",
        "stackoverflow" to "https://stackoverflow.com",
        "quora" to "https://www.quora.com",
        "canva" to "https://www.canva.com",
        "spotify" to "https://open.spotify.com",
        "prime video" to "https://www.primevideo.com"
    )

    private val EXPLICIT_DOMAIN_OPEN = Regex(
        "^(?:(?:open|go\\s+to|visit|launch)\\s+)?((?:https?://)?(?:www\\.)?[a-z0-9-]+(?:\\.[a-z0-9-]+)+(?:/\\S*)?)(?:\\s+(?:kholo|khol\\s+do|open(?:\\s+karo)?|chalu\\s+karo|खोलो|खोल\\s+दो))?$",
        I
    )
    private val SPOKEN_DOT_DOMAIN = Regex(
        "^(?:(?:open|go\\s+to|visit)\\s+)?(?:the\\s+)?(?:website|web\\s*site|site|url|link)?\\s*([a-z0-9-]+(?:\\s+dot\\s+[a-z0-9-]+)+)(?:\\s+(?:kholo|khol\\s+do|open(?:\\s+karo)?))?$",
        I
    )
    private val WEBSITE_EN = Regex(
        "^(?:open|go\\s+to|visit)\\s+(?:the\\s+)?(?:(?:website|web\\s*site|site|url|link)\\s+(.+)|(.+?)\\s+(?:website|web\\s*site|site))$",
        I
    )
    private val WEBSITE_HI = Regex(
        "^(.+?)\\s+(?:(?:ki|ka|ke)\\s+)?(?:website|web\\s*site|site|वेबसाइट)\\s+(?:kholo|khol\\s+do|open(?:\\s+karo)?|खोलो|खोल\\s+दो)$",
        I
    )
    private val KNOWN_SITES_COMPACT: Map<String, String> by lazy {
        KNOWN_SITES.entries.associate { (k, v) ->
            k.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "") to v
        }
    }

    private val LEADING_FILLER = Regex(
        "^(?:(?:hey|ok|okay)\\s+)?(?:eva|yuva|ईवा|इवा|abhi|ab|please|plz|zara|jara|ek\\s+baar|kindly)[,\\s]+",
        I
    )
    private val TRAILING_POLITE = Regex(
        "(?:[,\\s]+(?:na|please|plz|zara|jara|eva|yuva|ईवा|इवा|ना))+$",
        I
    )
    private val LEADING_WEB_CONTEXT = Regex(
        "^(?:" +
            "(?:google\\s+)?(?:chrome|browser)\\s+(?:par|pe|mein|me|पर|में)\\s+|" +
            "(?:ek\\s+|a\\s+)?(?:naya|new)(?:\\s+new)?\\s+tab\\s+(?:(?:khula|open)\\s+(?:hua\\s+)?(?:hai\\s+)?)?(?:par|pe|mein|me|में|ke\\s+andar|uske\\s+andar|iske\\s+andar)\\s+|" +
            "(?:uske|iske|tab\\s+ke)\\s+andar\\s+" +
            ")",
        I
    )
    private val TRAILING_WEB_CONTEXT = Regex(
        "\\s+(?:" +
            "in\\s+(?:a\\s+)?(?:new|naya)\\s+tab|" +
            "(?:new|naya|naye)\\s+tab\\s+(?:par|pe|mein|me|में)|" +
            "in\\s+(?:google\\s+)?(?:chrome|browser)|" +
            "(?:google\\s+)?(?:chrome|browser)\\s+(?:par|pe|mein|me|में)|" +
            "(?:नए|नये|न्यू)\\s+टैब\\s+(?:में|पर)|" +
            "(?:गूगल\\s+)?क्रोम\\s+(?:में|पर)" +
            ")$",
        I
    )
    private val CHROME_OPEN_SITE = Regex(
        "^(?:(?:google\\s+)?chrome|browser)\\s+(?:par|pe|mein|me|पर|में)\\s+" +
            "(?:(?:ek\\s+|a\\s+)?(?:naya|new)(?:\\s+new)?\\s+tab\\s+(?:(?:khula|open)\\s+(?:hua\\s+)?(?:hai\\s+)?)?(?:par|pe|mein|me|में|ke\\s+andar|uske\\s+andar|iske\\s+andar)\\s+)?" +
            "(?:(?:uske|iske)\\s+andar\\s+)?" +
            "(.+?)\\s+(?:kholo|khol\\s+do|open(?:\\s+karo)?|खोलो|खोल\\s+दो)$",
        I
    )
    private val DIRECT_SITE_EN = Regex(
        "^(?:open|go\\s+to|visit|launch)\\s+(?:the\\s+)?(.+)$",
        I
    )
    private val DIRECT_SITE_HI = Regex(
        "^(.+?)\\s+(?:kholo|khol\\s+do|open(?:\\s+karo)?|chalu\\s+karo|खोलो|खोल\\s+दो)$",
        I
    )
    private val WEB_INTENT_CUE = Regex(
        "\\b(?:open|visit|go\\s+to|website|web\\s*site|site|chrome|browser|url|link|kholo|khol\\s+do)\\b|खोलो|खोल\\s+दो|वेबसाइट",
        I
    )
    private val URL_IN_REPLY = Regex(
        "(https?://[^\\s<>\"'\\)\\]]+|\\b(?:www\\.)?[a-z0-9-]+\\.(?:com|org|net|in|co\\.in|gov\\.in|edu|io|ai|app|tv|me|gg|to|info|xyz|uk|us|de|movies|watch)(?:/[^\\s<>\"'\\)\\]]*)?)",
        I
    )

    fun resolveKnownSiteUrl(raw: String): String? {
        val lower = raw.trim().lowercase(Locale.ROOT)
            .replace(Regex("^(?:the\\s+)"), "")
            .replace(Regex("\\s+(?:app|website|web\\s*site|site)$"), "")
            .trim()
        if (lower.isEmpty()) return null
        KNOWN_SITES[lower]?.let { return it }
        val compact = lower.replace(Regex("[^a-z0-9]"), "")
        if (compact.length < 2) return null
        return KNOWN_SITES_COMPACT[compact]
    }

    private fun stripFillers(input: String): String {
        var cur = input.trim().trimEnd('.', '!', '?', '।', ' ')
        while (true) {
            val next = cur.replace(LEADING_FILLER, "").trim()
            if (next == cur) break
            cur = next
        }
        return cur.replace(TRAILING_POLITE, "").trim()
    }

    private fun stripWebContext(input: String): Pair<String, Boolean> {
        var cur = input
        var stripped = false
        while (true) {
            val next = cur
                .replace(LEADING_WEB_CONTEXT, "")
                .replace(TRAILING_WEB_CONTEXT, "")
                .trim()
            if (next == cur) break
            cur = next
            stripped = true
        }
        return cur to stripped
    }

    fun parseWebsiteAction(rawInput: String): EvaAction? {
        val r = stripFillers(rawInput)
        if (r.isEmpty()) return null

        val (ctxBody, hadWebContext) = stripWebContext(r)
        val candidates = if (hadWebContext && ctxBody.isNotEmpty()) listOf(r, ctxBody) else listOf(r)

        for (c in candidates) {
            SPOKEN_DOT_DOMAIN.find(c)?.let { m ->
                val domain = m.groupValues[1].trim().replace(Regex("\\s+dot\\s+", I), ".")
                if (normalizeUrl(domain) != null) return openUrlAction(domain)
            }
            EXPLICIT_DOMAIN_OPEN.find(c)?.let { m ->
                val candidate = m.groupValues[1].trim()
                if (normalizeUrl(candidate) != null) return openUrlAction(candidate)
            }
        }

        val extracted = CHROME_OPEN_SITE.find(r)?.groupValues?.get(1)
            ?: WEBSITE_EN.find(ctxBody)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
            ?: WEBSITE_HI.find(ctxBody)?.groupValues?.get(1)

        if (extracted != null) {
            val cleaned = extracted.trim()
                .replace(Regex("\\s+dot\\s+", I), ".")
                .replace(Regex("\\s*\\.\\s*"), ".")
                .trim()
            if (cleaned.isNotEmpty()) {
                if (cleaned.contains('.') || cleaned.contains("://")) {
                    normalizeUrl(cleaned)?.let { return openUrlAction(it) }
                }
                resolveKnownSiteUrl(cleaned)?.let { return openUrlAction(it) }
            }
        }

        // Direct known-site phrase ("BookMyShow kholo", "open Book My Show", "new tab mein BookMyShow kholo").
        // Only bypass native app launch when the site is NOT an installed app (or when user explicitly asked for Chrome/new tab).
        val directSite = DIRECT_SITE_EN.find(ctxBody)?.groupValues?.get(1)
            ?: DIRECT_SITE_HI.find(ctxBody)?.groupValues?.get(1)
            ?: return null
        val siteClean = directSite.trim()
        val knownUrl = resolveKnownSiteUrl(siteClean) ?: return null
        if (hadWebContext || InstalledAppIndex.resolve(null, siteClean) == null) {
            return openUrlAction(knownUrl)
        }
        return null
    }

    fun normalizeUrl(raw: String): String? {
        val s = raw.trim().trimEnd('.', ',', ';', ')', ']', '"', '\'')
        if (s.isEmpty() || s.any { it.isWhitespace() }) return null
        val url = when {
            s.contains("://") -> if (s.startsWith("http://", true) || s.startsWith("https://", true)) s else return null
            Regex("^[A-Za-z][A-Za-z0-9+.-]*:(?!\\d+(/|$))").containsMatchIn(s) -> return null
            else -> "https://$s"
        }
        val host = Uri.parse(url).host ?: return null
        return if (host.contains('.') || host.equals("localhost", true)) url else null
    }

    fun openInChrome(ctx: Context, rawUrl: String): ActionResult {
        val url = normalizeUrl(rawUrl)
            ?: return ActionResult("That doesn't look like a web address I can safely open.", ok = false)
        val uri = Uri.parse(url)
        val host = uri.host?.removePrefix("www.") ?: url

        val chromeIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            setPackage(CHROME_PACKAGE)
            putExtra(Browser.EXTRA_APPLICATION_ID, ctx.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (tryLaunch(ctx, chromeIntent)) {
            return ActionResult("Opened $host in Chrome.")
        }

        val fallbackIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (tryLaunch(ctx, fallbackIntent)) {
            ActionResult("Opened $host in your browser.")
        } else {
            ActionResult("No browser found to open $host.", ok = false)
        }
    }

    fun searchInChrome(ctx: Context, query: String): ActionResult {
        val q = query.trim()
        if (q.isEmpty()) return ActionResult("What should I search for?", ok = false)
        val url = "https://www.google.com/search?q=${Uri.encode(q)}"
        val res = openInChrome(ctx, url)
        return if (res.ok) ActionResult("Searching \"$q\" in Chrome.") else res
    }

    fun recoverMissingWebAction(userText: String, modelReply: String): EvaAction? {
        if (!WEB_INTENT_CUE.containsMatchIn(userText)) return null
        val match = URL_IN_REPLY.find(modelReply) ?: return null
        val url = normalizeUrl(match.groupValues[1]) ?: return null
        return openUrlAction(url)
    }

    fun formatAlarmTime(hour: Int, minute: Int): String {
        val safeHour = hour.coerceIn(0, 23)
        val safeMin = minute.coerceIn(0, 59)
        return LocalTime.of(safeHour, safeMin)
            .format(DateTimeFormatter.ofPattern("h:mm a", Locale.US))
    }

    const val GEMINI_URL_PROMPT_RULE: String =
        "\n\nWEBSITE RESOLUTION: Whenever the user asks to open ANY website, web portal, or streaming/shopping/news site (in English, Hindi, or Hinglish — even without saying '.com'), resolve its real official https:// URL and ALWAYS append [[ACTION:{\"type\":\"open_url\",\"url\":\"https://...\"}]] so EVA opens it directly in Chrome. Never claim you opened a website without emitting [[ACTION:...]]."

    private fun openUrlAction(url: String): EvaAction =
        EvaAction("open_url", JSONObject().put("type", "open_url").put("url", url))

    private fun tryLaunch(ctx: Context, intent: Intent): Boolean = try {
        ctx.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: Exception) {
        false
    }
}

object NaturalScrollParser {
    private val I = RegexOption.IGNORE_CASE

    private val TOP_CMD = Regex(
        "^(?:please\\s+)?(?:" +
            "(?:go|scroll|back|jump)\\s+(?:to\\s+)?(?:the\\s+)?top|" +
            "top\\s+(?:pe|par|me|mein)\\s+(?:jao|chalo|le\\s+jao|karo)|" +
            "sabse\\s+(?:upar|ooper)(?:\\s+(?:jao|chalo|karo))?|" +
            "(?:टॉप|सबसे\\s+ऊपर)\\s+(?:पर\\s+)?(?:जाओ|चलो|ले\\s+जाओ)" +
            ")$",
        I
    )

    private val DOWN_SMALL = Regex(
        "^(?:please\\s+)?(?:" +
            "(?:thoda|thoda\\s+sa|zara|jara|halka)\\s+(?:neeche|niche)(?:\\s+(?:jao|karo|kar\\s+do|chalo|scroll(?:\\s+karo)?|aao|dekho))?|" +
            "(?:neeche|niche)\\s+(?:thoda|thoda\\s+sa)(?:\\s+(?:jao|karo|kar\\s+do|scroll(?:\\s+karo)?))?|" +
            "(?:a\\s+)?(?:little|bit|slightly)\\s+(?:more\\s+)?down|" +
            "scroll\\s+down\\s+(?:a\\s+)?(?:little|bit)|" +
            "(?:थोड़ा|थोड़ा|ज़रा|जरा)\\s+(?:सा\\s+)?नीचे(?:\\s+(?:जाओ|करो|कर\\s+दो|स्क्रॉल(?:\\s+करो)?))?" +
            ")$",
        I
    )

    private val UP_SMALL = Regex(
        "^(?:please\\s+)?(?:" +
            "(?:thoda|thoda\\s+sa|zara|jara|halka)\\s+(?:upar|ooper)(?:\\s+(?:jao|karo|kar\\s+do|chalo|scroll(?:\\s+karo)?|aao|dekho))?|" +
            "(?:upar|ooper)\\s+(?:thoda|thoda\\s+sa)(?:\\s+(?:jao|karo|kar\\s+do|scroll(?:\\s+karo)?))?|" +
            "(?:a\\s+)?(?:little|bit|slightly)\\s+(?:more\\s+)?up|" +
            "scroll\\s+up\\s+(?:a\\s+)?(?:little|bit)|" +
            "(?:थोड़ा|थोड़ा|ज़रा|जरा)\\s+(?:सा\\s+)?(?:ऊपर|उपर)(?:\\s+(?:जाओ|करो|कर\\s+दो|स्क्रॉल(?:\\s+करो)?))?" +
            ")$",
        I
    )

    private val DOWN_NORMAL = Regex(
        "^(?:please\\s+)?(?:" +
            "(?:aur\\s+)?(?:neeche|niche)\\s+(?:jao|chalo|karo|kar\\s+do|aao|dekho|khiskao|scroll(?:\\s+kar(?:o|\\s+do))?)|" +
            "aur\\s+(?:neeche|niche)|" +
            "scroll\\s+(?:neeche|niche)(?:\\s+kar(?:o|\\s+do))?|" +
            "(?:go|move|page|scroll)\\s+(?:more\\s+)?down(?:\\s+more|\\s+please)?|" +
            "more\\s+down|" +
            "(?:और\\s+)?नीचे(?:\\s+(?:जाओ|चलो|करो|कर\\s+दो|देखो|स्क्रॉल(?:\\s+(?:करो|कीजिए|कर\\s+दो))?))?" +
            ")$",
        I
    )

    private val UP_NORMAL = Regex(
        "^(?:please\\s+)?(?:" +
            "(?:aur\\s+)?(?:upar|ooper)\\s+(?:jao|chalo|karo|kar\\s+do|aao|dekho|khiskao|scroll(?:\\s+kar(?:o|\\s+do))?)|" +
            "aur\\s+(?:upar|ooper)|" +
            "scroll\\s+(?:upar|ooper)(?:\\s+kar(?:o|\\s+do))?|" +
            "(?:go|move|page|scroll)\\s+(?:more\\s+)?up(?:\\s+more|\\s+please)?|" +
            "more\\s+up|" +
            "(?:और\\s+)?(?:ऊपर|उपर)(?:\\s+(?:जाओ|चलो|करो|कर\\s+दो|देखो|स्क्रॉल(?:\\s+(?:करो|कीजिए|कर\\s+दो))?))?" +
            ")$",
        I
    )

    fun parse(cleanLower: String): EvaAction? {
        val c = cleanLower.trim().trimEnd('.', '!', '?', '।', ' ')
        if (c.isEmpty() || c.split(Regex("\\s+")).size > 6) return null
        return when {
            TOP_CMD.matches(c) -> scrollAction("up", "top")
            DOWN_SMALL.matches(c) -> scrollAction("down", "small")
            UP_SMALL.matches(c) -> scrollAction("up", "small")
            DOWN_NORMAL.matches(c) -> scrollAction("down", "normal")
            UP_NORMAL.matches(c) -> scrollAction("up", "normal")
            else -> null
        }
    }

    private fun scrollAction(direction: String, amount: String): EvaAction = EvaAction(
        "ui_scroll",
        JSONObject()
            .put("type", "ui_scroll")
            .put("direction", direction)
            .put("amount", amount)
    )
}
