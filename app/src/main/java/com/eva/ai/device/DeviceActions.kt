package com.eva.ai.device

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.Settings
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.eva.ai.data.NoteEntity
import com.eva.ai.data.ReminderEntity
import com.eva.ai.evaApp
import com.eva.ai.service.EvaAccessibilityService
import com.eva.ai.service.EvaNotificationListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.time.ZoneId

data class EvaAction(val type: String, val args: JSONObject) {
    /** Actions that touch other people, spend money/time or leave the app need explicit user confirmation. */
    val needsConfirmation: Boolean get() = type in setOf("call", "sms", "share", "event", "alarm", "whatsapp_send")

    fun describe(): String = when (type) {
        "call" -> "Call ${args.optString("number")}"
        "sms" -> "Prepare SMS to ${args.optString("number")}: \"${args.optString("body")}\""
        "share" -> "Share: \"${args.optString("text").take(80)}\""
        "event" -> "Add calendar event \"${args.optString("title")}\" at ${args.optString("start")}"
        "alarm" -> "Set alarm %02d:%02d".format(args.optInt("hour"), args.optInt("minute"))
        "whatsapp_send" -> "Send WhatsApp to ${args.optString("contact")}: \"${args.optString("message").take(80)}\""
        else -> type
    }

    companion object {
        private val rx = Regex("\\[\\[ACTION:(.*?)]]", RegexOption.DOT_MATCHES_ALL)
        fun parse(text: String): EvaAction? {
            val m = rx.find(text) ?: return null
            return try {
                val o = JSONObject(m.groupValues[1].trim())
                EvaAction(o.getString("type"), o)
            } catch (e: Exception) { null }
        }
    }
}

/** isLive = true when the text came from a real-time API and should be labelled as live data. */
/** [lang] = BCP-47 tag the text is written in (so TTS can speak it in that language), or null if unknown. */
data class ActionResult(val text: String, val isLive: Boolean = false, val ok: Boolean = true, val lang: String? = null)

class DeviceActions(private val ctx: Context) {
    private companion object {
        /** Outlives the screen that asked, so a muted ringer is still restored. */
        val ringerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        const val RINGER_RESTORE_MAX_MS = 120_000L
    }

    private val loc get() = ctx.evaApp().locator
    private val screenAgent by lazy { ScreenAgent(ctx, this) }

    private fun launch(i: Intent): Boolean = try {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); ctx.startActivity(i); true
    } catch (e: Exception) { false }

    suspend fun execute(a: EvaAction): ActionResult = try {
        run(a)
    } catch (e: Exception) {
        ActionResult("Couldn't do that: ${e.message ?: "unknown error"}", ok = false)
    }

    private suspend fun run(a: EvaAction): ActionResult {
        val g = a.args
        return when (a.type) {
            "open_app" -> openApp(g.optString("name"))
            "open_settings" -> openSettings(g.optString("page"))
            "call" -> call(g.optString("number"))
            "sms" -> {
                val i = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(g.optString("number"))}"))
                    .putExtra("sms_body", g.optString("body"))
                if (launch(i)) ActionResult("Opened your messaging app with the message ready. Press send there to deliver it.")
                else ActionResult("No messaging app found.", ok = false)
            }
            "alarm" -> {
                val base = Intent(AlarmClock.ACTION_SET_ALARM)
                    .putExtra(AlarmClock.EXTRA_HOUR, g.optInt("hour"))
                    .putExtra(AlarmClock.EXTRA_MINUTES, g.optInt("minute"))
                    .putExtra(AlarmClock.EXTRA_MESSAGE, g.optString("label", "EVA alarm"))
                val hhmm = "%02d:%02d".format(g.optInt("hour"), g.optInt("minute"))
                // EXTRA_SKIP_UI = set it silently, without opening the Clock app.
                if (launch(Intent(base).putExtra(AlarmClock.EXTRA_SKIP_UI, true))) ActionResult("Alarm set for $hhmm.")
                else if (launch(base)) ActionResult("Opened your Clock app with the alarm for $hhmm ready — confirm it there.")
                else ActionResult("No clock app available to set the alarm.", ok = false)
            }
            "reminder" -> reminder(g.optString("text"), g.optString("at"))
            "event" -> {
                val start = parseMillis(g.optString("start"))
                val end = g.optString("end").takeIf { it.isNotBlank() }?.let { parseMillis(it) } ?: (start + 3_600_000)
                val i = Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
                    .putExtra(CalendarContract.Events.TITLE, g.optString("title"))
                    .putExtra(CalendarContract.Events.EVENT_LOCATION, g.optString("location"))
                    .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, start)
                    .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end)
                if (launch(i)) ActionResult("Opened your calendar with the event filled in. Tap Save there to add it.")
                else ActionResult("No calendar app found.", ok = false)
            }
            "web" -> if (g.optString("url").isNotBlank()) openUrl(g.optString("url")) else webSearch(g.optString("query"), "google")
            "web_search" -> webSearch(g.optString("query"), g.optString("engine", "google"))
            "youtube" -> youtube(g.optString("query"))
            "open_url" -> openUrl(g.optString("url"))
            "answer_call" -> answerCall()
            "reject_call" -> rejectCall()
            "silence_call" -> silenceCall()
            "ui_scroll", "ui_swipe", "ui_type", "ui_back", "ui_home", "ui_recents", "ui_tap", "ui_read",
            "ui_numbers_show", "ui_numbers_hide", "ui_tap_number", "ui_long_press_number",
            "ui_notifications", "ui_quick_settings" -> accessibility(a)
            "ui_agent" -> screenAgent.runGoal(g.optString("goal"))
            "whatsapp_send" -> whatsappSend(g.optString("contact"), g.optString("message"))
            "map" -> if (launch(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(g.optString("query"))}"))))
                ActionResult("Opened maps for \"${g.optString("query")}\".") else ActionResult("No maps app found.", ok = false)
            "navigate" -> {
                val d = Uri.encode(g.optString("destination"))
                val ok = launch(Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$d")))
                    || launch(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$d")))
                if (ok) ActionResult("Started navigation to ${g.optString("destination")}.") else ActionResult("No navigation app found.", ok = false)
            }
            "share" -> {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, g.optString("text"))
                if (launch(Intent.createChooser(send, "Share via"))) ActionResult("Opened the share sheet.") else ActionResult("Nothing to share with.", ok = false)
            }
            "battery" -> battery()
            "network" -> network()
            "notifications" -> notifications()
            "note" -> {
                loc.db.dao().upsertNote(
                    NoteEntity(title = g.optString("title").ifBlank { "Note" }, body = g.optString("body"),
                        isTodo = g.optBoolean("todo"), updatedAt = System.currentTimeMillis())
                )
                if (g.optString("lang") == "hi") ActionResult(if (g.optBoolean("todo")) "टू-डू सूची में जोड़ दिया।" else "नोट्स में सेव कर दिया।", lang = "hi-IN")
                else ActionResult(if (g.optBoolean("todo")) "Added to your to-do list." else "Saved to Notes.")
            }
            "weather" -> if (g.optString("city").isBlank()) {
                if (g.optString("lang") == "hi") ActionResult("किस शहर का मौसम बताऊँ? जैसे \"मुंबई का मौसम\"।", ok = false, lang = "hi-IN")
                else ActionResult("Which city's weather? Say for example \"weather in Mumbai\".", ok = false)
            } else ActionResult(loc.live.weather(g.optString("city")), isLive = true)
            "time_date" -> timeDate(g.optString("what", "time"), g.optString("lang", "en"))
            "calc" -> calc(g.optString("expr"))
            "currency" -> ActionResult(loc.live.currency(g.optDouble("amount", 1.0), g.optString("from"), g.optString("to")), isLive = true)
            "news" -> ActionResult(loc.live.news(g.optString("topic")), isLive = true)
            else -> ActionResult("I don't know how to do \"${a.type}\" yet.", ok = false)
        }
    }

    private fun parseMillis(iso: String): Long =
        LocalDateTime.parse(iso.trim().take(19)).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private suspend fun reminder(text: String, at: String): ActionResult {
        val t = parseMillis(at)
        if (t <= System.currentTimeMillis()) return ActionResult("That time is already in the past.", ok = false)
        val id = loc.db.dao().insertReminder(ReminderEntity(text = text, triggerAt = t))
        ReminderWorker.schedule(ctx, id, text, t)
        return ActionResult("Reminder set for ${LocalDateTime.parse(at.trim().take(19)).toString().replace('T', ' ')}. " +
            "It's stored on this phone and works offline (delivery can be a few minutes late in battery saver).")
    }

    private fun lookupContactNumber(nameQuery: String): String? {
        if (!PhonePermissions.hasContacts(ctx)) return null
        val q = nameQuery.trim()
        if (q.isEmpty()) return null
        val proj = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        ctx.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            proj,
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
            arrayOf("%$q%"),
            null
        )?.use { c ->
            var fallback: String? = null
            while (c.moveToNext()) {
                val name = c.getString(0).orEmpty().trim()
                val num = c.getString(1).orEmpty().trim()
                if (num.isNotBlank()) {
                    if (name.equals(q, ignoreCase = true)) return num
                    if (fallback == null) fallback = num
                }
            }
            return fallback
        }
        return null
    }

    private fun call(numberOrName: String): ActionResult {
        val raw = numberOrName.trim()
        if (raw.isBlank()) return ActionResult("I need a phone number or contact name to call.", ok = false)
        val hasLetters = raw.any { it.isLetter() }
        val number = if (hasLetters) {
            if (!PhonePermissions.hasContacts(ctx)) {
                PhonePermissions.requestContacts(ctx)
                return ActionResult("I need Contacts permission to look up $raw. Allow it, then ask again.", ok = false)
            }
            lookupContactNumber(raw)
                ?: return ActionResult("I couldn't find $raw in your contacts.", ok = false)
        } else {
            raw
        }
        val uri = Uri.parse("tel:${Uri.encode(number)}")
        val granted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val label = if (hasLetters) "$raw ($number)" else number
        return if (granted && launch(Intent(Intent.ACTION_CALL, uri))) ActionResult("Calling $label…")
        else if (launch(Intent(Intent.ACTION_DIAL, uri))) ActionResult("Opened the dialer with $label. Press call to dial (direct calling needs the Phone permission).")
        else ActionResult("No dialer found.", ok = false)
    }

    private fun openApp(name: String): ActionResult {
        val pm = ctx.packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(main, 0)
        val q = name.trim().lowercase()
        val hit = apps.firstOrNull { it.loadLabel(pm).toString().lowercase() == q }
            ?: apps.firstOrNull { it.loadLabel(pm).toString().lowercase().contains(q) }
            ?: return ActionResult("I couldn't find an installed app named \"$name\".", ok = false)
        val i = pm.getLaunchIntentForPackage(hit.activityInfo.packageName)
            ?: return ActionResult("\"$name\" can't be launched.", ok = false)
        return if (launch(i)) ActionResult("Opening ${hit.loadLabel(pm)}.") else ActionResult("Couldn't open $name.", ok = false)
    }

    private fun openSettings(page: String): ActionResult {
        val action = when (page.lowercase()) {
            "wifi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound" -> Settings.ACTION_SOUND_SETTINGS
            "battery" -> Intent.ACTION_POWER_USAGE_SUMMARY
            "apps" -> Settings.ACTION_APPLICATION_SETTINGS
            "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "notifications" -> Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        return if (launch(Intent(action))) ActionResult("Opened ${page.ifBlank { "Settings" }} settings.")
        else ActionResult("Couldn't open that settings page.", ok = false)
    }

    private fun battery(): ActionResult {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val st = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
        return ActionResult("Battery is at ${level * 100 / scale}%${if (charging) " and charging" else ""}.")
    }

    private fun network(): ActionResult {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val kind = when {
            caps == null -> "offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "connected via Wi‑Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "connected via mobile data"
            else -> "connected"
        }
        return ActionResult("You are $kind.")
    }

    private fun notifications(): ActionResult {
        if (!EvaNotificationListener.connected) {
            launch(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            return ActionResult("Notification access is off. I opened the settings page — enable EVA AI there, then ask again.", ok = false)
        }
        val n = EvaNotificationListener.snapshot()
        return if (n.isEmpty()) ActionResult("No new notifications since I started listening.")
        else ActionResult("Recent notifications:\n" + n.take(8).joinToString("\n") { "• $it" })
    }
    // ------------------------------------------------------------------ web search / URLs

    private fun webSearch(query: String, engine: String): ActionResult {
        val q = query.trim()
        if (q.isEmpty()) return ActionResult("What should I search for?", ok = false)
        if (engine.equals("youtube", ignoreCase = true)) return youtube(q)
        val ok = launch(Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, q)) ||
            launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=${Uri.encode(q)}")))
        return if (ok) ActionResult("Searching Google for \"$q\".") else ActionResult("No browser found.", ok = false)
    }

    private fun youtube(query: String): ActionResult {
        val pkg = "com.google.android.youtube"
        val q = query.trim()
        if (q.isEmpty()) {
            val app = ctx.packageManager.getLaunchIntentForPackage(pkg)
            return when {
                app != null && launch(app) -> ActionResult("Opening YouTube.")
                launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com"))) -> ActionResult("Opened YouTube in your browser.")
                else -> ActionResult("No YouTube app or browser found.", ok = false)
            }
        }
        val inApp = launch(Intent(Intent.ACTION_SEARCH).setPackage(pkg).putExtra("query", q))
        if (inApp) return ActionResult("Searching YouTube for \"$q\".")
        val web = launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(q)}")))
        return if (web) ActionResult("Searching YouTube for \"$q\".") else ActionResult("No YouTube app or browser found.", ok = false)
    }

    private fun openUrl(raw: String): ActionResult {
        val url = normalizeUrl(raw) ?: return ActionResult("That doesn't look like a web address I can safely open.", ok = false)
        return if (launch(Intent(Intent.ACTION_VIEW, Uri.parse(url)))) ActionResult("Opened $url in your browser.")
        else ActionResult("No browser found.", ok = false)
    }

    /** Only http/https links are opened; "javascript:", "intent:", "file:", "content:" etc. are refused. */
    internal fun normalizeUrl(raw: String): String? {
        val s = raw.trim()
        if (s.isEmpty() || s.any { it.isWhitespace() }) return null
        val url = when {
            s.contains("://") -> if (s.startsWith("http://", true) || s.startsWith("https://", true)) s else return null
            Regex("^[A-Za-z][A-Za-z0-9+.-]*:(?!\\d+(/|$))").containsMatchIn(s) -> return null   // scheme-like, e.g. javascript:
            else -> "https://$s"
        }
        val host = Uri.parse(url).host ?: return null
        return if (host.contains('.') || host.equals("localhost", true)) url else null
    }

    // ------------------------------------------------------------------ incoming calls

    private val answerLabels = listOf("Answer", "Accept", "Pick up")
    private val declineLabels = listOf("Decline", "Reject")

    /** null = unknown (READ_PHONE_STATE not granted). */
    @Suppress("DEPRECATION")
    private fun callState(): Int? {
        if (!PhonePermissions.hasReadState(ctx)) return null
        val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return null
        return try { tm.callState } catch (e: SecurityException) { null }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun answerCall(): ActionResult {
        val state = callState()
        if (state != null && state != TelephonyManager.CALL_STATE_RINGING)
            return ActionResult("There's no incoming call ringing right now.", ok = false)
        if (PhonePermissions.hasAnswer(ctx)) {
            try {
                val tm = ctx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                tm.acceptRingingCall()                      // API 26+, needs ANSWER_PHONE_CALLS
                return ActionResult("Answering the call…")
            } catch (e: SecurityException) { /* fall through to the fallbacks below */ }
            catch (e: Exception) { /* some OEM builds throw; fall through */ }
        }
        // Fallback 1: press the on-screen Answer button through the accessibility service, if enabled.
        if (EvaAccessibilityService.instance?.clickAny(answerLabels) == true)
            return ActionResult("Tapped Answer on the incoming-call screen.")
        // Fallback 2: ask for the permission and tell the user honestly.
        return if (!PhonePermissions.hasAnswer(ctx)) {
            PhonePermissions.requestMissing(ctx)
            ActionResult("I need the Phone permission to answer calls. Allow it when asked, then say \"answer the call\" again.", ok = false)
        } else ActionResult("Your phone didn't let me answer that call. Please use the on-screen Answer button.", ok = false)
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun rejectCall(): ActionResult {
        val state = callState()
        // Never hang up a call that is already in progress when the user only asked to reject an incoming one.
        if (state != null && state != TelephonyManager.CALL_STATE_RINGING)
            return ActionResult("There's no incoming call to reject.", ok = false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && PhonePermissions.hasAnswer(ctx)) {
            try {
                val tm = ctx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                if (tm.endCall()) return ActionResult("Rejected the call.")   // API 28+, needs ANSWER_PHONE_CALLS
            } catch (e: SecurityException) { /* fall through */ }
            catch (e: Exception) { /* fall through */ }
        }
        // Fallback (Android 8/8.1, missing permission, or the OEM refused): press Decline via accessibility.
        if (EvaAccessibilityService.instance?.clickAny(declineLabels) == true)
            return ActionResult("Tapped Decline on the incoming-call screen.")
        return when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.P ->
                ActionResult("Rejecting calls by command needs Android 9 or newer. Turn on EVA's accessibility access and I can tap Decline for you, or use the on-screen button.", ok = false)
            !PhonePermissions.hasAnswer(ctx) -> {
                PhonePermissions.requestMissing(ctx)
                ActionResult("I need the Phone permission to reject calls. Allow it when asked, then say \"reject the call\" again.", ok = false)
            }
            else -> ActionResult("Your phone didn't let me reject that call. Please use the on-screen Decline button.", ok = false)
        }
    }

    /** Quiets a ringing call without answering or rejecting it. */
    @SuppressLint("MissingPermission")
    private fun silenceCall(): ActionResult {
        val state = callState()
        if (state != null && state != TelephonyManager.CALL_STATE_RINGING)
            return ActionResult("There's no incoming call ringing right now.", ok = false)
        // Android only allows this for the default Phone app (or system apps), so it usually throws for EVA.
        try {
            (ctx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager).silenceRinger()
            return ActionResult("Silenced the ringer.")
        } catch (e: SecurityException) { /* use the ringer-mode fallback */ }
        catch (e: Exception) { /* some OEM builds throw; use the fallback */ }
        // The fallback changes a phone-wide setting, so EVA must be able to see when ringing ends to undo it.
        if (state == null) {
            PhonePermissions.requestMissing(ctx)
            return ActionResult("I need the Phone permission so I can restore your ringer after the call. Allow it, then ask again.", ok = false)
        }
        return muteRingerUntilCallEnds()
    }

    private fun muteRingerUntilCallEnds(): ActionResult {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val before = am.ringerMode
        if (before == AudioManager.RINGER_MODE_SILENT) return ActionResult("Your phone is already silent.")
        // True silent needs Do Not Disturb access; vibrate mode (ringtone off) does not.
        val full = ctx.getSystemService(NotificationManager::class.java).isNotificationPolicyAccessGranted
        val target = if (full) AudioManager.RINGER_MODE_SILENT else AudioManager.RINGER_MODE_VIBRATE
        val tip = if (full) "" else " It can still vibrate; for full silence, allow EVA AI under Do Not Disturb access in Android settings."
        if (before == target) return ActionResult("The ringtone is already off.$tip")
        val failed = ActionResult("Your phone didn't let me mute the ringer. Press a volume button to silence it.", ok = false)
        try { am.ringerMode = target } catch (e: SecurityException) { return failed }
        if (am.ringerMode == before) return failed
        ringerScope.launch {
            withTimeoutOrNull(RINGER_RESTORE_MAX_MS) {
                while (callState() == TelephonyManager.CALL_STATE_RINGING) delay(1_000)
            }
            // Leave it alone if the user changed the ringer in the meantime.
            if (am.ringerMode == target) try { am.ringerMode = before } catch (_: SecurityException) {}
        }
        return ActionResult("Muted the ringer. I'll restore it when the ringing stops.$tip")
    }

    // ------------------------------------------------------------------ accessibility automation

    private fun a11yOff(): ActionResult {
        launch(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        return ActionResult("Phone control is off. I opened Accessibility settings — turn on \"EVA AI\" there, then ask again.", ok = false)
    }

    private suspend fun accessibility(a: EvaAction): ActionResult {
        val svc = EvaAccessibilityService.instance ?: return a11yOff()
        // These are meant for the app underneath, but a voice command leaves EVA's own screen on top.
        val forOtherApp = a.type in setOf(
            "ui_scroll", "ui_swipe", "ui_type", "ui_tap", "ui_read",
            "ui_numbers_show", "ui_tap_number", "ui_long_press_number"
        )
        if (forOtherApp && !svc.leaveEva())
            return ActionResult("I couldn't get my own screen out of the way. Switch to the other app and try again.", ok = false)
        val r = when (a.type) {
            "ui_scroll" -> svc.scroll(down = !a.args.optString("direction", "down").equals("up", ignoreCase = true))
            "ui_swipe" -> when (val dir = a.args.optString("direction").lowercase().trim()) {
                "left", "right", "up", "down" -> svc.swipe(dir)
                else -> return ActionResult("Swipe which way: left, right, up, or down?", ok = false)
            }
            "ui_long_press_number" -> svc.longPressNumber(a.args.optInt("number", -1))
            "ui_notifications" -> svc.openNotificationsShade()
            "ui_quick_settings" -> svc.openQuickSettings()
            "ui_type" -> svc.typeText(a.args.optString("text"))
            "ui_back" -> svc.back()
            "ui_home" -> svc.home()
            "ui_recents" -> svc.recents()
            "ui_tap" -> svc.tap(a.args.optString("text"))
            "ui_numbers_show" -> svc.showNumbers()
            "ui_numbers_hide" -> svc.hideNumbers()
            "ui_tap_number" -> svc.tapNumber(a.args.optInt("number", -1))
            else -> svc.readScreen()
        }
        return ActionResult(r.message, ok = r.ok)
    }

    private fun whatsappPackage(): String? {
        val pm = ctx.packageManager
        return listOf("com.whatsapp", "com.whatsapp.w4b").firstOrNull { pm.getLaunchIntentForPackage(it) != null }
    }

    private suspend fun whatsappSend(contact: String, message: String): ActionResult {
        val who = contact.trim()
        val text = message.trim()
        if (who.isEmpty() || text.isEmpty()) return ActionResult("I need who to message and what to say.", ok = false)
        val pkg = whatsappPackage() ?: return ActionResult("WhatsApp isn't installed.", ok = false)
        val svc = EvaAccessibilityService.instance
        if (svc != null && svc.isPaused) return ActionResult("I paused phone control because a payment or bank screen is open. Try again after leaving it.", ok = false)

        val resolved = if (who.any { it.isLetter() }) lookupContactNumber(who) ?: who else who
        val digits = resolved.filter { it.isDigit() }
        val isNumber = digits.length >= 8 && resolved.none { it.isLetter() }
        val intent = if (isNumber)
            Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$digits?text=${Uri.encode(text)}")).setPackage(pkg)
        else
            Intent(Intent.ACTION_SEND).setType("text/plain").setPackage(pkg).putExtra(Intent.EXTRA_TEXT, text)
        if (!launch(intent)) return ActionResult("Couldn't open WhatsApp.", ok = false)

        if (svc == null) {
            return ActionResult(
                if (isNumber) "Opened WhatsApp with your message ready — press Send. (Turn on EVA's accessibility access and I can press it for you.)"
                else "Opened WhatsApp's share screen. Pick $who and press Send. (Turn on EVA's accessibility access and I can do that for you.)"
            )
        }
        val r = svc.completeWhatsAppSend(pkg, if (isNumber) null else who)
        return ActionResult(r.message, ok = r.ok)
    }
    // ------------------------------------------------------------------ offline time / date / calculator

    private fun timeDate(what: String, lang: String): ActionResult {
        val tag = when (lang) { "hi" -> "hi-IN"; "mr" -> "mr-IN"; "pa" -> "pa-IN"; "ru" -> "ru-RU"; "es" -> "es-ES"; else -> "en-IN" }
        val locale = Locale.forLanguageTag(tag)
        val now = ZonedDateTime.now()
        val time = now.format(DateTimeFormatter.ofPattern("h:mm a", locale))
        val date = now.format(DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy", locale))
        val timeOnly: String; val dateOnly: String
        when (lang) {
            "hi" -> { timeOnly = "अभी समय $time है।"; dateOnly = "आज की तारीख $date है।" }
            "mr" -> { timeOnly = "आत्ता वेळ $time आहे."; dateOnly = "आजची तारीख $date आहे." }
            "pa" -> { timeOnly = "ਹੁਣ ਸਮਾਂ $time ਹੈ।"; dateOnly = "ਅੱਜ ਦੀ ਤਾਰੀਖ਼ $date ਹੈ।" }
            "ru" -> { timeOnly = "Сейчас $time."; dateOnly = "Сегодня $date." }
            "es" -> { timeOnly = "La hora es $time."; dateOnly = "Hoy es $date." }
            else -> { timeOnly = "It's $time."; dateOnly = "Today is $date." }
        }
        val text = when (what) { "date" -> dateOnly; "both" -> "$timeOnly $dateOnly"; else -> timeOnly }
        return ActionResult(text, lang = tag)
    }

    /** Small safe calculator (+ - * / and parentheses). No eval, no scripting. */
    private fun calc(expr: String): ActionResult {
        val e = expr.trim()
        val v = try { ExprParser(e).parse() } catch (ex: ArithmeticException) {
            return ActionResult("I can't divide by zero.", ok = false)
        } catch (ex: Exception) {
            return ActionResult("I couldn't work that out.", ok = false)
        }
        if (v.isNaN() || v.isInfinite()) return ActionResult("I couldn't work that out.", ok = false)
        val shown = BigDecimal(v).setScale(8, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
        return ActionResult("$e = $shown")
    }

    private class ExprParser(private val s: String) {
        private var i = 0
        fun parse(): Double {
            val v = expr()
            skip()
            if (i != s.length) throw IllegalArgumentException("trailing input")
            return v
        }
        private fun skip() { while (i < s.length && s[i] == ' ') i++ }
        private fun expr(): Double {
            var v = term()
            while (true) {
                skip()
                if (i < s.length && (s[i] == '+' || s[i] == '-')) { val op = s[i++]; val r = term(); v = if (op == '+') v + r else v - r }
                else return v
            }
        }
        private fun term(): Double {
            var v = factor()
            while (true) {
                skip()
                if (i < s.length && (s[i] == '*' || s[i] == '/')) {
                    val op = s[i++]; val r = factor()
                    if (op == '/' && r == 0.0) throw ArithmeticException("div by zero")
                    v = if (op == '*') v * r else v / r
                } else return v
            }
        }
        private fun factor(): Double {
            skip()
            if (i < s.length && s[i] == '-') { i++; return -factor() }
            if (i < s.length && s[i] == '(') {
                i++
                val v = expr()
                skip()
                if (i >= s.length || s[i] != ')') throw IllegalArgumentException("missing )")
                i++
                return v
            }
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
            if (start == i) throw IllegalArgumentException("number expected")
            return s.substring(start, i).toDouble()
        }
    }
}
