package com.eva.ai.device

import org.json.JSONObject
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Tiny offline command parser used when there is no internet or no API key.
 * It deliberately covers only simple English/Hinglish phrases; everything else needs Gemini (online).
 */
object LocalCommands {
    private val I = RegexOption.IGNORE_CASE

    // --- incoming calls ---
    private val callWord = Regex("\\b(?:call|phone)\\b|कॉल|फोन")
    private val answerVerb = Regex("^(?:please\\s+)?(?:answer|accept|pick\\s*up|pickup|receive|utha(?:o|lo)?)\\b")
    private val answerAlt = Regex("\\b(?:call|phone)\\s+(?:utha|uthao|uthalo|receive)|(?:कॉल|फोन)\\s+उठा")
    private val rejectVerb = Regex("^(?:please\\s+)?(?:reject|decline|cut|disconnect|hang\\s*up)\\b")
    private val rejectAlt = Regex("\\bcall\\s+(?:kaat|cut|reject|decline)|कॉल\\s+काट")
    private val callEn = Regex("^(?:please\\s+)?(?:call|dial|phone)\\s+(.+)$", I)
    private val callHi = Regex("^(.+?)\\s+(?:ko|को)\\s+(?:call|phone|कॉल|फोन)\\s+(?:karo|lagao|करो|लगाओ)$", I)

    // --- dictation, swipe, silence a ringing call ---
    private val typeCmd = Regex("^(?:please\\s+)?(?:type|reply\\s+karo|reply(?!\\s+karo\\b))\\s+(.+)$", setOf(I, RegexOption.DOT_MATCHES_ALL))
    private val swipeEn = Regex("^(?:please\\s+)?swipe\\s+(?:to\\s+(?:the\\s+)?)?(left|right)(?:\\s+please)?$")
    private val swipeHinglish = Regex("^(?:(baaye|baye|bayen|daaye|daye|dayen)\\s+swipe|swipe\\s+(baaye|baye|bayen|daaye|daye|dayen))(?:\\s+kar(?:o|\\s+do)?)?$")
    private val swipeHi = Regex("^(बाएं|बाएँ|बायें|दाएं|दाएँ|दायें)\\s+स्वाइप(?:\\s+(?:करो|कीजिए|करें|कर\\s+दो))?$")
    private val silenceCmd = Regex(
        "^(?:please\\s+)?(?:(?:silent|silence|mute)\\s+(?:the\\s+|this\\s+|my\\s+)?(?:call|phone|ringer)|" +
            "(?:call|phone)\\s+(?:ko\\s+)?(?:silent|mute)(?:\\s+(?:karo|kar\\s+do))?)(?:\\s+please)?$|" +
            "^(?:कॉल|फोन|फ़ोन)\\s+(?:को\\s+)?(?:साइलेंट|म्यूट)(?:\\s+(?:करो|कीजिए|करें|कर\\s+दो))?$"
    )

    fun isSilenceCall(raw: String): Boolean = silenceCmd.matches(raw.trim().lowercase().trimEnd('।', '.', '!', '?', ' '))

    // --- web (raw text so URLs/queries keep their case) ---
    private val ytOpen = Regex("^(?:open\\s+youtube(?:\\s+app)?|youtube(?:\\s+(?:kholo|open))?)$", I)
    private val ytSuffix = Regex("^(?:search|find|play)\\s+(.+?)\\s+on\\s+youtube$", I)
    private val ytPrefix = Regex("^(?:search\\s+(?:on\\s+)?youtube\\s+(?:for\\s+)?|youtube\\s+search\\s+(?:for\\s+)?|open\\s+youtube\\s+(?:and\\s+)?(?:search\\s+(?:for\\s+)?)?|youtube\\s+)(.+)$", I)
    private val googleSearch = Regex("^(?:search\\s+(?:on\\s+)?google\\s+(?:for\\s+)?|google\\s+search\\s+(?:for\\s+)?|search\\s+for\\s+|search\\s+|google\\s+)(.+)$", I)
    private val trailingGoogle = Regex("\\s+on\\s+google$", I)
    private val openWebsite = Regex("^(?:open|go\\s+to|visit)\\s+(?:the\\s+)?(?:website|web\\s*site|site|url|link)\\s+(.+)$", I)
    private val openDomain = Regex("^(?:open|go\\s+to|visit)\\s+((?:https?://)?[a-z0-9-]+(?:\\.[a-z0-9-]+)+(?:/\\S*)?)$", I)

    // --- phone control (accessibility) ---
    private val scrollEn = Regex("^(?:please\\s+)?(?:scroll|page)\\s+(down|up)\\b.*$")
    private val scrollHi = Regex("^(neeche|niche|upar|ooper)\\s+scroll(?:\\s+kar(?:o)?)?$")
    private val backCmd = Regex("^(?:go\\s+)?back(?:\\s+please)?$|^(?:peeche|wapas)\\s+jao$")
    private val homeCmd = Regex("^(?:go\\s+(?:to\\s+)?)?home(?:\\s+screen)?$|^home\\s+jao$")
    private val recentsCmd = Regex("^(?:show\\s+|open\\s+)?(?:recent\\s+apps|recents|app\\s+switcher)$")
    private val readCmd = Regex("^(?:read|tell\\s+me\\s+what'?s\\s+on)\\s+(?:the\\s+|my\\s+)?screen(?:\\s+aloud)?$|^screen\\s+(?:padho|read\\s+karo)$")
    private val tapCmd = Regex("^(?:tap|click|press)(?:\\s+on)?\\s+(.+)$", I)
    private val waTo = Regex("^(?:send\\s+)?(?:a\\s+)?whatsapp(?:\\s+message)?\\s+to\\s+(.+?)\\s+(?:saying|that\\s+says|that|message|text)\\s+(.+)$", I)
    private val waOn = Regex("^(?:message|msg|text)\\s+(.+?)\\s+on\\s+whatsapp\\s+(?:saying|that|:)\\s*(.+)$", I)
    private val waShort = Regex("^whatsapp\\s+(.+?)\\s+(?:saying|bolo|likho)\\s+(.+)$", I)

    // --- Devanagari Hindi phone commands ---
    private val hiOpen = "(?:खोलो|खोलिए|खोलिये|खोल\\s+दो|खोल\\s+दीजिए)"
    private val hiYoutube = Regex("^(?:यूट्यूब|यूटयूब|यू\\s+ट्यूब)\\s+$hiOpen$")
    private val hiWhatsapp = Regex("^(?:व्हाट्सएप|व्हाट्सऐप|व्हॉट्सएप|व्हॉट्सऐप|वाट्सएप|वाट्सऐप)\\s+$hiOpen$")
    private val hiSettings = Regex("^(?:सेटिंग्स|सेटिंग|सैटिंग्स)\\s+$hiOpen$")
    private val hiScroll = Regex("^(नीचे|ऊपर|उपर)\\s+स्क्रॉल(?:\\s+(?:करो|कीजिए|कर\\s+दो))?$")
    private val hiBack = Regex("^(?:वापस|पीछे)\\s+(?:जाओ|जाइए|चलो)$")
    private val hiHome = Regex("^होम(?:\\s+(?:स्क्रीन|पर))?\\s+(?:जाओ|जाइए|चलो)$")

    // --- offline time / date (en, hi, mr, pa, ru, es) ---
    private val timeRx = Regex(
        "what(?:'s| is)? the time|what time is it|current time|tell me the time|^time$|^the time$|" +
            "टाइम|समय|कितने बजे|क्या बजे|कितना बजा|वेळ|किती वाजले|ਕਿੰਨੇ ਵਜੇ|ਸਮਾਂ|ਟਾਈਮ|" +
            "сколько времени|который час|qué hora|que hora|kitne baje|time kya hai|samay kya hai"
    )
    private val dateRx = Regex(
        "what(?:'s| is)?\\s+(?:the\\s+|today'?s\\s+)?date|today'?s date|what day is (?:it|today)|" +
            "तारीख|तारिख|कौन सा दिन|कौनसा दिन|कोणता दिवस|ਤਾਰੀਖ|ਮਿਤੀ|ਕਿਹੜਾ ਦਿਨ|" +
            "какое сегодня число|какое число|какая сегодня дата|какой сегодня день|" +
            "qué fecha|que fecha|qué día|que dia|fecha de hoy|aaj ki tarikh|tarikh kya|aaj kaun sa din"
    )
    private val marathiHint = Regex("वेळ|वाजले|आजची|कोणता|झाली|आहे")
    private val spanishHint = Regex("qué|que hora|que fecha|que dia|fecha|hora es|día")

    private fun langOf(t: String): String = when {
        Regex("[\\u0400-\\u04FF]").containsMatchIn(t) -> "ru"
        Regex("[\\u0A00-\\u0A7F]").containsMatchIn(t) -> "pa"
        marathiHint.containsMatchIn(t) -> "mr"
        Regex("[\\u0900-\\u097F]").containsMatchIn(t) -> "hi"
        spanishHint.containsMatchIn(t) -> "es"
        else -> "en"
    }

    // --- offline arithmetic ---
    private val calcFiller = Regex("^(?:what(?:'s| is)|calculate|calc|compute|solve|कितना होता है|हिसाब लगाओ)\\s+")
    private val calcTail = Regex("\\s*(?:=|\\?|equals?|कितना होता है|कितना हुआ)?\\s*\\??$")
    private val calcChars = Regex("^[\\d\\s+\\-*/().]+$")
    private val calcHasOp = Regex("\\d\\s*[+*/]\\s*[\\d(]|\\d\\s+-\\s+[\\d(]")

    private fun asciiDigits(s: String): String = buildString {
        for (c in s) append(if (c in '\u0966'..'\u096F') ('0' + (c - '\u0966')) else c)   // Devanagari digits
    }

    private fun parseCalc(t: String): String? {
        var e = asciiDigits(t).replace(calcFiller, "")
        e = e.replace(Regex("\\s+(?:multiplied by|times|into|गुणा)\\s+"), " * ")
            .replace(Regex("\\s+(?:divided by|by|भाग)\\s+"), " / ")
            .replace(Regex("\\s+(?:plus|जमा|और)\\s+"), " + ")
            .replace(Regex("\\s+(?:minus|घटा|ऋण)\\s+"), " - ")
            .replace(Regex("(?<=\\d)\\s*[x×]\\s*(?=[\\d(])"), " * ")
            .replace('÷', '/')
            .replace(calcTail, "")
            .trim()
        if (!calcChars.matches(e) || !calcHasOp.containsMatchIn(e)) return null
        return e.replace(Regex("\\s+"), " ")
    }

    // --- offline alarm (English + Devanagari Hindi) ---
    private val alarmWord = Regex("अलार्म|अलारम|alarm")
    private val alarmCancel = Regex("हटाओ|हटा दो|बंद|रद्द|cancel|delete|remove|turn off|stop")
    private val alarmDuration = Regex("\\b(?:minutes?|mins?|hours?)\\b|मिनट|घंटे|घंटा")
    private val alarmTime = Regex("(\\d{1,2})(?:[:.](\\d{2}))?(?:\\s*बजकर\\s*(\\d{1,2}))?")
    private val pmWord = Regex("(?<![a-z])p\\.?m\\b|शाम|दोपहर|evening|afternoon")
    private val amWord = Regex("(?<![a-z])a\\.?m\\b|सुबह|सवेरे|morning")
    private val nightWord = Regex("रात|night")

    private fun parseAlarm(t: String): EvaAction? {
        if (!alarmWord.containsMatchIn(t) || alarmCancel.containsMatchIn(t) || alarmDuration.containsMatchIn(t)) return null
        val txt = asciiDigits(t)
        val m = alarmTime.find(txt) ?: return null
        var h = m.groupValues[1].toInt()
        val min = (m.groupValues[2].ifEmpty { m.groupValues[3] }.ifEmpty { "0" }).toInt()
        if (h > 23 || min > 59) return null
        val pm = pmWord.containsMatchIn(txt); val am = amWord.containsMatchIn(txt); val night = nightWord.containsMatchIn(txt)
        when {
            pm && h < 12 -> h += 12
            night && h in 6..11 -> h += 12
            night && h == 12 -> h = 0
            am && h == 12 -> h = 0
            !pm && !am && !night && h in 1..12 -> {
                // No am/pm given: use the next time that hour:minute happens (e.g. "7 बजे" at 6 pm means 7 pm).
                val now = java.time.LocalTime.now()
                val nowMin = now.hour * 60 + now.minute
                val a = (h % 12) * 60 + min
                val b = a + 12 * 60
                h = (if (a > nowMin) a else if (b > nowMin) b else a) / 60
            }
        }
        return EvaAction("alarm", JSONObject().put("type", "alarm").put("hour", h).put("minute", min).put("label", "EVA alarm"))
    }

    // --- memory (याद रखना) and weather (मौसम) ---
    private val memPrefix = Regex("^(?:मुझे\\s+)?याद\\s+रख(?:ना|ो|ियेगा|िएगा)\\s+(?:कि\\s+)?(.+)$")
    private val memSuffix = Regex("^(.+?)\\s+याद\\s+रख(?:ना|ो|ियेगा|िएगा)$")
    private val memEn = Regex("^remember(?:\\s+that)?\\s+(.+)$", I)
    private val weatherRx = Regex("\\bweather\\b|मौसम|बारिश|तापमान")
    private val wxCityHi = Regex("^(.+?)\\s+(?:का|की|के|में)\\s+(?:मौसम|तापमान|बारिश)")
    private val wxCityHi2 = Regex("(?:मौसम|तापमान|बारिश)\\s+(?:(?:कैसा|कैसी|क्या)\\s+(?:है|होगा|होगी)\\s*)?(?:(?:में|का)\\s+)?(.*)$")
    private val wxCityEn = Regex("weather\\s+(?:in|for|at|of)\\s+(.+)$", I)
    private val wxStopWords = setOf("क्या", "होगी", "होगा", "कैसा", "कैसी", "है", "हैं", "hai", "kya")
    private val wxLead = Regex("^(?:(?:आज|अभी|कल|आजकल|अब)(?:\\s+|$))+")

    fun parse(rawInput: String): EvaAction? {
        val r = rawInput.trim()
        val t = r.lowercase()
        fun act(type: String, vararg kv: Pair<String, Any>) = EvaAction(type, JSONObject().put("type", type).also { o -> kv.forEach { o.put(it.first, it.second) } })

        // Dictation first: words being typed must never run as a command ("type call cut ho gaya").
        typeCmd.find(r)?.let { return act("ui_type", "text" to it.groupValues[1].trim()) }
        if (isSilenceCall(r)) return act("silence_call")

        // Incoming call pickup / reject (checked first so "answer the call" never reaches the generic rules).
        if (callWord.containsMatchIn(t) || t.startsWith("hang up")) {
            if (answerVerb.containsMatchIn(t) || answerAlt.containsMatchIn(t)) return act("answer_call")
            if (rejectVerb.containsMatchIn(t) || rejectAlt.containsMatchIn(t)) return act("reject_call")
        }
        callEn.find(r)?.let { m -> return act("call", "number" to m.groupValues[1].trim()) }
        callHi.find(r)?.let { m -> return act("call", "number" to m.groupValues[1].trim()) }
        // Devanagari Hindi phone commands (यूट्यूब खोलो, नीचे स्क्रॉल, वापस जाओ ...).
        val hi = t.trimEnd('।', '.', '!', '?', ' ')
        if (hiYoutube.matches(hi)) return act("youtube")
        if (hiWhatsapp.matches(hi)) return act("open_app", "name" to "whatsapp")
        if (hiSettings.matches(hi)) return act("open_settings", "page" to "main")
        hiScroll.find(hi)?.let { return act("ui_scroll", "direction" to if (it.groupValues[1] == "नीचे") "down" else "up") }
        if (hiBack.matches(hi)) return act("ui_back")
        if (hiHome.matches(hi)) return act("ui_home")
        // Swipe left / right (English, Hinglish, Hindi).
        swipeEn.find(hi)?.let { return act("ui_swipe", "direction" to it.groupValues[1]) }
        swipeHinglish.find(hi)?.let {
            val word = it.groupValues[1].ifEmpty { it.groupValues[2] }
            return act("ui_swipe", "direction" to if (word.startsWith("b")) "left" else "right")
        }
        swipeHi.find(hi)?.let { return act("ui_swipe", "direction" to if (it.groupValues[1].startsWith("बा")) "left" else "right") }
        // WhatsApp helper.
        (waTo.find(r) ?: waOn.find(r) ?: waShort.find(r))?.let {
            return act("whatsapp_send", "contact" to it.groupValues[1].trim(), "message" to it.groupValues[2].trim())
        }
        // YouTube / Google / websites.
        if (ytOpen.matches(r)) return act("youtube")
        ytSuffix.find(r)?.let { return act("youtube", "query" to it.groupValues[1].trim()) }
        ytPrefix.find(r)?.let { return act("youtube", "query" to it.groupValues[1].trim()) }
        openWebsite.find(r)?.let { m ->
            val site = m.groupValues[1].trim().replace(Regex("\\s+dot\\s+", I), ".").replace(Regex("\\s*\\.\\s*"), ".")
            return act("open_url", "url" to site.let { if (it.contains('.') || it.contains("://")) it else "$it.com" })
        }
        openDomain.find(r)?.let { return act("open_url", "url" to it.groupValues[1]) }
        googleSearch.find(r)?.let { m ->
            val q = m.groupValues[1].replace(trailingGoogle, "").trim()
            if (q.isNotEmpty()) return act("web_search", "query" to q, "engine" to "google")
        }
        // Offline alarm / time & date / arithmetic / memory / weather (English + Hindi/Marathi/Punjabi/Russian/Spanish).
        parseAlarm(t)?.let { return it }
        val shortCmd = t.split(Regex("\\s+")).size <= 8
        if (shortCmd) {
            val wantsTime = timeRx.containsMatchIn(t)
            val wantsDate = dateRx.containsMatchIn(t)
            if (wantsTime || wantsDate) {
                val what = if (wantsTime && wantsDate) "both" else if (wantsDate) "date" else "time"
                return act("time_date", "what" to what, "lang" to langOf(t))
            }
        }
        parseCalc(t)?.let { return act("calc", "expr" to it) }
        (memPrefix.find(r) ?: memSuffix.find(r) ?: memEn.find(r))?.let {
            val hi = Regex("[\\u0900-\\u097F]").containsMatchIn(r)
            return act("note", "title" to (if (hi) "याद" else "Memory"), "body" to it.groupValues[1].trim(), "todo" to false, "lang" to (if (hi) "hi" else "en"))
        }
        if (weatherRx.containsMatchIn(t)) {
            val hi = Regex("[\\u0900-\\u097F]").containsMatchIn(r)
            var city = (wxCityEn.find(r) ?: wxCityHi.find(r) ?: wxCityHi2.find(r))?.groupValues?.get(1).orEmpty()
            city = city.replace(wxLead, "").replace("?", " ").trim()
                .split(Regex("\\s+")).filter { it.isNotEmpty() && it !in wxStopWords }.joinToString(" ")
            return act("weather", "city" to city, "lang" to (if (hi) "hi" else "en"))
        }
        // Phone control.
        scrollEn.find(t)?.let { return act("ui_scroll", "direction" to it.groupValues[1]) }
        scrollHi.find(t)?.let { return act("ui_scroll", "direction" to if (it.groupValues[1].startsWith("n")) "down" else "up") }
        if (backCmd.matches(t)) return act("ui_back")
        if (homeCmd.matches(t)) return act("ui_home")
        if (recentsCmd.matches(t)) return act("ui_recents")
        if (readCmd.matches(t)) return act("ui_read")
        tapCmd.find(r)?.let { return act("ui_tap", "text" to it.groupValues[1].trim()) }

        return when {
            Regex("battery|बैटरी").containsMatchIn(t) -> act("battery")
            Regex("internet|network|wifi status|नेटवर्क").containsMatchIn(t) && !t.startsWith("open") -> act("network")
            t.startsWith("open settings") || t.startsWith("settings kholo") -> act("open_settings", "page" to "main")
            t.startsWith("open wifi") -> act("open_settings", "page" to "wifi")
            t.startsWith("open bluetooth") -> act("open_settings", "page" to "bluetooth")
            t.startsWith("open ") -> act("open_app", "name" to t.removePrefix("open ").trim())
            t.endsWith(" kholo") || t.endsWith(" khol do") -> act("open_app", "name" to t.removeSuffix(" khol do").removeSuffix(" kholo").trim())
            t.startsWith("note ") || t.startsWith("note down ") || t.startsWith("add note ") ->
                act("note", "title" to "Voice note", "body" to t.substringAfter("note").removePrefix(" down").removePrefix(" ").trim(), "todo" to false)
            t.startsWith("add todo ") || t.startsWith("todo ") ->
                act("note", "title" to t.substringAfter("todo ").trim(), "body" to "", "todo" to true)
            else -> Regex("remind me in (\\d+) (minute|minutes|min|hour|hours) to (.+)").find(t)?.let {
                val n = it.groupValues[1].toLong()
                val mins = if (it.groupValues[2].startsWith("h")) n * 60 else n
                act("reminder", "text" to it.groupValues[3], "at" to LocalDateTime.now().plusMinutes(mins).format(DateTimeFormatter.ISO_LOCAL_DATE_TIME))
            }
        }
    }

    // ------------------------------------------------------------------ 2-step chaining
    // "open whatsapp and then scroll down", "battery batao uske baad network", "बैटरी फिर नेटवर्क"
    private val chainSep = Regex("\\s+(?:and\\s+then|then|and|uske\\s+baad|uske\\s+bad|फिर|उसके\\s+बाद|और\\s+फिर)\\s+", I)
    /** Free-text actions are never split: the text after "and" is probably part of the message, not a new command. */
    private val chainFreeText = setOf("note", "whatsapp_send", "reminder", "ui_type")

    /**
     * Splits [raw] at "and" / "then" / "and then" / "uske baad" / "फिर" into exactly two offline commands, but only
     * when BOTH halves are understood on their own. Steps that need confirmation (calls, SMS, alarms, WhatsApp...)
     * are never chained. Returns null when [raw] isn't a clean 2-step chain.
     */
    fun parseChain(raw: String): List<EvaAction>? {
        val r = raw.trim()
        val whole = parse(r)
        if (whole != null && whole.type in chainFreeText) return null
        for (m in chainSep.findAll(r)) {
            val left = r.substring(0, m.range.first).trim()
            val right = r.substring(m.range.last + 1).trim()
            if (left.isEmpty() || right.isEmpty()) continue
            val a = parse(left) ?: continue
            val b = parse(right) ?: continue
            if (a.needsConfirmation || b.needsConfirmation) return null
            // "open youtube and search lofi" is one YouTube search, not "open YouTube" + a Google search.
            if (a.type == "youtube" && !a.args.has("query") && b.type == "web_search") {
                val q = b.args.optString("query")
                return listOf(EvaAction("youtube", JSONObject().put("type", "youtube").put("query", q)))
            }
            return listOf(a, b)
        }
        return null
    }

    /** A 2-step chain if there is one, else the single command, else null. */
    fun parseAll(raw: String): List<EvaAction>? = parseChain(raw) ?: parse(raw)?.let { listOf(it) }

    // ------------------------------------------------------------------ car mode
    private val carWord = Regex("car\\s*mode|कार\\s*मोड", I)
    private val carOnWord = Regex("\\b(?:on|enable|enabled|start|activate|chalu|chaalu|shuru)\\b|चालू|शुरू|ऑन", I)
    private val carOffWord = Regex("\\b(?:off|disable|disabled|stop|deactivate|exit|band|bandh)\\b|बंद|ऑफ", I)

    /** true = "car mode on", false = "car mode off", null = not a car-mode command. */
    fun carMode(raw: String): Boolean? {
        val t = raw.trim()
        if (typeCmd.matches(t)) return null   // "type car mode on" is dictation, not a switch
        if (t.split(Regex("\\s+")).size > 7 || !carWord.containsMatchIn(t)) return null
        val on = carOnWord.containsMatchIn(t)
        val off = carOffWord.containsMatchIn(t)
        return when {
            on && !off -> true
            off && !on -> false
            else -> null
        }
    }

    /** Confirmation text in the language the command was given in, plus its BCP-47 tag for TTS. */
    fun carModeReply(raw: String, on: Boolean): Pair<String, String> {
        val devanagari = Regex("[\\u0900-\\u097F]").containsMatchIn(raw)
        val hinglish = Regex("\\b(?:chalu|chaalu|shuru|band|bandh|karo|kar do)\\b", I).containsMatchIn(raw)
        return when {
            devanagari -> (if (on) "कार मोड चालू है। जवाब छोटे रहेंगे और सुनना जारी रहेगा।" else "कार मोड बंद।") to "hi-IN"
            hinglish -> (if (on) "Car mode chalu hai. Jawab chhote rahenge aur sunna jaari rahega." else "Car mode band.") to "hi-IN"
            else -> (if (on) "Car mode on. I'll keep replies short and keep listening." else "Car mode off.") to "en-US"
        }
    }
}
