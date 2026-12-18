package com.eva.ai.device

import android.content.Context
import com.eva.ai.evaApp
import com.eva.ai.net.Turn
import com.eva.ai.service.EvaAccessibilityService
import com.eva.ai.service.ScreenSnapshot
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import org.json.JSONObject

/**
 * Closed-loop multi-step autonomous screen agent.
 *
 * Reads the live Accessibility UI tree ([EvaAccessibilityService.captureScreenSnapshot]), asks the
 * active LLM (Gemini or Local LLM) for one structured JSON step at a time, executes it, and repeats
 * until the goal is reached (up to [MAX_STEPS] steps).
 *
 * SAFETY:
 *  - Aborts immediately if Pay Guard activates on any step (banking, UPI, card, password/PIN).
 *  - Ads and payment buttons are excluded from interactive targets.
 *  - If any step lands on a risky button (Send, Call, Delete, Book, etc.), the agent pauses on the
 *    Risky Action Confirmation Card and waits for the user to tap Allow or say "yes" / "cancel".
 */
class ScreenAgent(private val ctx: Context, private val device: DeviceActions) {

    suspend fun runGoal(goal: String): ActionResult {
        val cleanGoal = goal.trim()
        if (cleanGoal.isEmpty()) return ActionResult("Tell me what you want me to do on screen.", ok = false)

        val svc = EvaAccessibilityService.instance
            ?: return ActionResult("Phone control is off. Enable \"EVA AI\" in Accessibility settings first.", ok = false)

        if (svc.isPaused) {
            return ActionResult("Screen control is paused on a sensitive screen. Leave it first, then try again.", ok = false)
        }

        val loc = ctx.evaApp().locator
        val settings = loc.settings.flow.first()
        val key = loc.keys.load()
        val canUseGemini = key != null && !settings.localLlmEnabled && loc.isOnlineNow()
        val canUseLocal = key == null || settings.localLlmEnabled
        if (!canUseGemini && !canUseLocal) {
            return ActionResult("You're offline and Local LLM isn't enabled, so the multi-step screen agent can't plan steps right now.", ok = false)
        }

        // Move EVA out of the way so we inspect the real app underneath (unless the first step will open an app).
        svc.leaveEva()

        val trace = ArrayList<String>()
        val actionCounts = HashMap<String, Int>()
        val isHindiOrHinglish = HINDI_GOAL_HINT.containsMatchIn(cleanGoal)
        for (step in 1..MAX_STEPS) {
            if (svc.isPaused) {
                return ActionResult("Stopped automatically: a payment, banking, or password screen appeared.", ok = false)
            }

            val snap = svc.captureScreenSnapshot()
                ?: return ActionResult("I paused because I couldn't safely read the current screen.", ok = false)

            val prompt = buildStepPrompt(cleanGoal, step, trace, snap)
            val rawReply = try {
                askPlanner(canUseGemini, key, settings.model, settings.localLlmEndpoint, settings.localLlmModel, prompt)
            } catch (e: Exception) {
                return ActionResult("Screen agent couldn't reach the AI planner: ${e.message ?: "error"}", ok = false)
            }

            val cmd = parseJsonCommand(rawReply)
                ?: return ActionResult("Screen agent couldn't decide the next step safely. Please take over.", ok = false)

            val op = cmd.optString("op").lowercase().trim()
            val actionArg = when (op) {
                "open_app" -> cmd.optString("name").trim()
                "tap_number", "long_press_number" -> cmd.optInt("number", -1).toString()
                "type" -> cmd.optString("text").trim()
                "tap_and_type" -> "${cmd.optInt("number", -1)}:${cmd.optString("text").trim()}"
                "scroll", "swipe" -> cmd.optString("direction").trim().lowercase()
                "open_url" -> cmd.optString("url").trim()
                else -> ""
            }
            val sig = "$op($actionArg)"
            val repeatCount = (actionCounts[sig] ?: 0) + 1
            actionCounts[sig] = repeatCount

            when (op) {
                "done" -> {
                    val summary = cmd.optString("summary").ifBlank { "Done." }
                    return ActionResult(summary, ok = true)
                }
                "fail" -> {
                    val reason = cmd.optString("reason").ifBlank { "I couldn't complete that on screen." }
                    return ActionResult(reason, ok = false)
                }
                "ask_user" -> {
                    val fallbackQ = if (isHindiOrHinglish) {
                        "आगे बढ़ने के लिए कृपया अपना विकल्प बताएं।"
                    } else {
                        "Please tell me which option you prefer so I can continue."
                    }
                    val question = cmd.optString("question").trim().ifBlank { fallbackQ }
                    return ActionResult(question, ok = true, lang = if (isHindiOrHinglish) "hi-IN" else "en-US")
                }
                "open_app" -> {
                    val appName = cmd.optString("name").trim()
                    val r = device.execute(EvaAction("open_app", JSONObject().put("type", "open_app").put("name", appName)))
                    trace.add("Step $step: open_app($appName) -> ${if (r.ok) "ok" else "failed: ${r.text}"}")
                    if (!r.ok) return ActionResult(r.text, ok = false)
                    delay(950)
                }
                "tap_number" -> {
                    val num = cmd.optInt("number", -1)
                    val r = svc.tapNumber(num)
                    trace.add("Step $step: tap_number($num) -> ${r.message}")
                    if (svc.hasPendingRisky) {
                        // Hand off to the user on the Risky Action Confirmation Card.
                        return ActionResult(r.message, ok = true)
                    }
                    if (!r.ok) delay(300) else delay(550)
                }
                "tap_and_type" -> {
                    val num = cmd.optInt("number", -1)
                    val txt = cmd.optString("text")
                    val tapRes = svc.tapNumber(num)
                    if (svc.hasPendingRisky) {
                        trace.add("Step $step: tap_and_type($num, \"$txt\") -> ${tapRes.message}")
                        return ActionResult(tapRes.message, ok = true)
                    }
                    if (!tapRes.ok) {
                        trace.add("Step $step: tap_and_type($num, \"$txt\") -> tap failed: ${tapRes.message}")
                        delay(300)
                    } else {
                        delay(250)
                        val typeRes = svc.typeText(txt)
                        trace.add("Step $step: tap_and_type($num, \"$txt\") -> ${typeRes.message}")
                        delay(400)
                    }
                }
                "type" -> {
                    val txt = cmd.optString("text")
                    val r = svc.typeText(txt)
                    trace.add("Step $step: type -> ${r.message}")
                    delay(400)
                }
                "scroll" -> {
                    val down = !cmd.optString("direction", "down").equals("up", ignoreCase = true)
                    val r = svc.scroll(down)
                    trace.add("Step $step: scroll(${if (down) "down" else "up"}) -> ${r.message}")
                    delay(450)
                }
                "swipe" -> {
                    val dir = cmd.optString("direction", "left").lowercase().trim()
                    val r = svc.swipe(dir)
                    trace.add("Step $step: swipe($dir) -> ${r.message}")
                    delay(450)
                }
                "long_press_number" -> {
                    val num = cmd.optInt("number", -1)
                    val r = svc.longPressNumber(num)
                    trace.add("Step $step: long_press_number($num) -> ${r.message}")
                    delay(500)
                }
                "notifications" -> {
                    val r = svc.openNotificationsShade()
                    trace.add("Step $step: notifications -> ${r.message}")
                    delay(500)
                }
                "back" -> {
                    val r = svc.back()
                    trace.add("Step $step: back -> ${r.message}")
                    delay(450)
                }
                "home" -> {
                    val r = svc.home()
                    trace.add("Step $step: home -> ${r.message}")
                    delay(900)
                }
                "wait" -> {
                    trace.add("Step $step: wait")
                    delay(700)
                }
                "open_url" -> {
                    val url = cmd.optString("url").trim()
                    val r = device.execute(EvaAction("open_url", JSONObject().put("type", "open_url").put("url", url)))
                    trace.add("Step $step: open_url($url) -> ${if (r.ok) "ok" else "failed: ${r.text}"}")
                    if (!r.ok) return ActionResult(r.text, ok = false)
                    delay(1_200)
                }
                "show_numbers" -> {
                    val r = svc.showNumbers()
                    return ActionResult(r.message, ok = r.ok)
                }
                else -> {
                    return ActionResult("Screen agent stopped on an unsupported step \"$op\".", ok = false)
                }
            }

            if (repeatCount >= 2) {
                trace.add("STUCK GUARD: You repeated $sig $repeatCount times. Do NOT repeat it again — scroll down/up, go back, pick a different element, or emit ask_user.")
            }
        }

        val summary = if (isHindiOrHinglish) {
            "मैंने $MAX_STEPS स्टेप्स पूरे कर लिए हैं। कृपया स्क्रीन देख लें और बताएं कि आगे क्या करना है।"
        } else {
            "I completed $MAX_STEPS steps. Check the screen and tell me if you want me to continue."
        }
        return ActionResult(summary, ok = true, lang = if (isHindiOrHinglish) "hi-IN" else "en-US")
    }

    private suspend fun askPlanner(
        useGemini: Boolean,
        apiKey: String?,
        geminiModel: String,
        localEndpoint: String,
        localModel: String,
        userPrompt: String
    ): String {
        val loc = ctx.evaApp().locator
        val turns = listOf(Turn("user", userPrompt))
        val sb = StringBuilder()
        if (useGemini && apiKey != null) {
            try {
                loc.gemini.stream(apiKey, geminiModel, PLANNER_SYSTEM_PROMPT, turns, grounding = false)
                    .collect { chunk -> sb.append(chunk.text) }
                return sb.toString()
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                val groqKey = loc.keys.loadGroq()
                if (!groqKey.isNullOrBlank()) {
                    sb.clear()
                    loc.gemini.streamGroq(groqKey, PLANNER_SYSTEM_PROMPT, turns)
                        .collect { chunk -> sb.append(chunk.text) }
                    return sb.toString()
                }
                throw e
            }
        }
        loc.localLlm.stream(localEndpoint, localModel, PLANNER_SYSTEM_PROMPT, turns)
            .collect { chunk -> sb.append(chunk.text) }
        return sb.toString()
    }

    private fun buildStepPrompt(goal: String, step: Int, trace: List<String>, snap: ScreenSnapshot): String = buildString {
        appendLine("USER GOAL: $goal")
        appendLine("STEP: $step / $MAX_STEPS")
        appendLine("CURRENT APP PACKAGE: ${snap.packageName.ifBlank { "unknown" }}")
        if (trace.isNotEmpty()) {
            appendLine("PREVIOUS STEPS:")
            trace.forEach { appendLine("- $it") }
        }
        appendLine("CLICKABLE ELEMENTS ON SCREEN:")
        if (snap.targets.isEmpty()) {
            appendLine("(none detected)")
        } else {
            for (t in snap.targets) {
                val lbl = t.label.ifBlank { "(unlabelled icon)" }.take(60)
                val riskTag = if (t.isRisky) " [RISKY]" else ""
                appendLine("[${t.index}] $lbl$riskTag")
            }
        }
        if (snap.visibleText.isNotBlank()) {
            appendLine("VISIBLE TEXT SUMMARY:")
            appendLine(snap.visibleText.take(600))
        }
        appendLine("Return ONLY a single raw JSON object for the next action.")
    }

    private fun parseJsonCommand(raw: String): JSONObject? {
        val cleaned = raw
            .replace(Regex("(?s)<think>.*?(?:</think>|\\z)"), "")
            .replace("```json", "")
            .replace("```", "")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            JSONObject(cleaned.substring(start, end + 1))
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val MAX_STEPS = 12

        private val HINDI_GOAL_HINT = Regex(
            "[\\u0900-\\u097F]|\\b(?:kholo|khol\\s+do|karo|kar\\s+do|mein|hai|hain|naya|andar|dikhao|dabao|chalu|jao|batao|abhi)\\b",
            RegexOption.IGNORE_CASE
        )

        private val PLANNER_SYSTEM_PROMPT = """
You are EVA's Android Screen Agent planner. You see the live list of numbered clickable elements on the user's phone screen and choose ONE next action to achieve the user's goal.

Reply with ONLY ONE valid JSON object (no markdown, no explanation, no extra text). Include an optional concise "thought" field (1 short sentence: what is on screen -> what is missing -> why this action is best) BEFORE "op":
- {"thought":"...","op":"open_app","name":"YouTube"}
- {"thought":"...","op":"tap_number","number":5}
- {"thought":"...","op":"tap_and_type","number":5,"text":"search query"}
- {"thought":"...","op":"type","text":"search query"}
- {"thought":"...","op":"scroll","direction":"down"} or {"thought":"...","op":"scroll","direction":"up"}
- {"thought":"...","op":"swipe","direction":"left|right|up|down"} (left=right-to-left, right=left-to-right, up=bottom-to-top, down=top-to-bottom)
- {"thought":"...","op":"long_press_number","number":5} or {"thought":"...","op":"notifications"}
- {"thought":"...","op":"back"} or {"thought":"...","op":"home"} or {"thought":"...","op":"wait"} or {"thought":"...","op":"show_numbers"}
- {"thought":"...","op":"open_url","url":"https://..."}
- {"thought":"...","op":"ask_user","question":"Short question in USER GOAL language when user preference is needed (2D/3D, theatre, time, seat, variant)"}
- {"thought":"...","op":"done","summary":"Short confirmation in the exact same language as USER GOAL"}
- {"thought":"...","op":"fail","reason":"Short honest reason in the exact same language as USER GOAL"}

RULES:
1. Never repeat the exact same failing step twice.
2. When the goal is already achieved on screen, immediately return {"thought":"...","op":"done","summary":"..."}.
3. Never attempt payments, UPI, banking, or entering passwords/PINs/OTPs.
4. Keep "summary", "reason", and "question" short (1 sentence) in the exact same language as USER GOAL (use natural Devanagari Hindi for Hindi/Hinglish goals).
5. For opening ANY website, domain, or web portal (e.g. BookMyShow, IRCTC, Amazon, Flipkart, Wikipedia, etc.) inside Chrome or a new tab, IMMEDIATELY emit {"thought":"...","op":"open_url","url":"https://..."} as Step 1 (then {"thought":"...","op":"done",...} once open). NEVER waste steps manually typing a website name into Chrome's address bar.
6. Use "tap_and_type" when you need to focus a search/input box and enter text in one step.
7. Scroll down/up if the target element is not visible yet; NEVER guess user preferences (such as 2D/3D format, theatre, showtime, seat, or product variant) — emit "ask_user" instead.
""".trimIndent()
    }
}
