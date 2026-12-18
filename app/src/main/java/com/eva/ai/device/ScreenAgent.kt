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
            when (op) {
                "done" -> {
                    val summary = cmd.optString("summary").ifBlank { "Done." }
                    return ActionResult(summary, ok = true)
                }
                "fail" -> {
                    val reason = cmd.optString("reason").ifBlank { "I couldn't complete that on screen." }
                    return ActionResult(reason, ok = false)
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
        }

        val isHindiOrHinglish = HINDI_GOAL_HINT.containsMatchIn(cleanGoal)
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
        val flow = if (useGemini && apiKey != null) {
            loc.gemini.stream(apiKey, geminiModel, PLANNER_SYSTEM_PROMPT, turns, grounding = false)
        } else {
            loc.localLlm.stream(localEndpoint, localModel, PLANNER_SYSTEM_PROMPT, turns)
        }
        flow.collect { chunk -> sb.append(chunk.text) }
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
        private const val MAX_STEPS = 6

        private val HINDI_GOAL_HINT = Regex(
            "[\\u0900-\\u097F]|\\b(?:kholo|khol\\s+do|karo|kar\\s+do|mein|hai|hain|naya|andar|dikhao|dabao|chalu|jao|batao|abhi)\\b",
            RegexOption.IGNORE_CASE
        )

        private val PLANNER_SYSTEM_PROMPT = """
You are EVA's Android Screen Agent planner. You see the live list of numbered clickable elements on the user's phone screen and choose ONE next action to achieve the user's goal.

Reply with ONLY ONE valid JSON object (no markdown, no explanation, no extra text):
- {"op":"open_app","name":"YouTube"}
- {"op":"tap_number","number":5}
- {"op":"type","text":"search query"}
- {"op":"scroll","direction":"down"} or {"op":"scroll","direction":"up"}
- {"op":"swipe","direction":"left|right|up|down"} (left=right-to-left, right=left-to-right, up=bottom-to-top, down=top-to-bottom)
- {"op":"long_press_number","number":5} or {"op":"notifications"}
- {"op":"back"} or {"op":"home"} or {"op":"wait"} or {"op":"show_numbers"}
- {"op":"open_url","url":"https://..."}
- {"op":"done","summary":"Short confirmation in the exact same language as USER GOAL"}
- {"op":"fail","reason":"Short honest reason in the exact same language as USER GOAL"}

RULES:
1. Never repeat the exact same failing step twice.
2. When the goal is already achieved on screen, immediately return {"op":"done","summary":"..."}.
3. Never attempt payments, UPI, banking, or entering passwords/PINs/OTPs.
4. Keep "summary" and "reason" short (1 sentence) in the exact same language as USER GOAL.
5. For opening ANY website, domain, or web portal (e.g. BookMyShow, IRCTC, Amazon, Flipkart, Wikipedia, etc.) inside Chrome or a new tab, IMMEDIATELY emit {"op":"open_url","url":"https://..."} as Step 1 (then {"op":"done",...} once open). NEVER waste steps manually typing a website name into Chrome's address bar.
""".trimIndent()
    }
}
