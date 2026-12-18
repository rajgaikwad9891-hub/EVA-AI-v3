package com.eva.ai.vm

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.eva.ai.data.*
import com.eva.ai.device.*
import com.eva.ai.evaApp
import com.eva.ai.net.GeminiException
import com.eva.ai.net.LocalLlmException
import com.eva.ai.service.EvaAccessibilityService
import com.eva.ai.service.EvaNotificationListener
import com.eva.ai.service.OverlayBus
import com.eva.ai.net.Turn
import com.eva.ai.mediapipe.EvaGesture
import com.eva.ai.voice.SttEngine
import com.eva.ai.voice.SttEvent
import com.eva.ai.voice.SttSessionState
import com.eva.ai.voice.TtsEngine
import com.eva.ai.voice.VoiceSessionGuard
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

enum class VoiceState { Idle, Listening, Thinking, Speaking }

data class UiMessage(val id: Long, val role: String, val text: String, val live: Boolean = false, val hasImage: Boolean = false)
data class PendingAction(val action: EvaAction, val label: String)

data class AssistantUi(
    val sessionId: Long = 0,
    val title: String = "New chat",
    val messages: List<UiMessage> = emptyList(),
    val voice: VoiceState = VoiceState.Idle,
    val partial: String = "",
    val level: Float = 0f,
    val busy: Boolean = false,
    val notice: String? = null,
    val pending: PendingAction? = null,
    val lastReply: String = "",
    val attachmentLabel: String? = null,
    /** Voice "car mode on/off": short spoken replies and automatic re-listening after each reply. */
    val carMode: Boolean = false,
    /** Continuous hands-free command loop ("hands-free on/off"): keeps listening across commands without repeating "Hey EVA". */
    val handsFree: Boolean = false
)

class AssistantViewModel(app: Application) : AndroidViewModel(app) {
    private val loc = app.evaApp().locator
    private val dao = loc.db.dao()
    private val device = DeviceActions(app)
    private val stt = SttEngine(app)
    private val tts = TtsEngine(app)

    val settings = loc.settings.flow.stateIn(viewModelScope, SharingStarted.Eagerly, Settings())
    /** False until DataStore has delivered the first real values (prevents a wrong start screen). */
    val ready: StateFlow<Boolean> = loc.settings.flow.map { true }.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val online = loc.online
    val sessions = dao.sessions()
    val notes = dao.notes()
    val reminders = dao.reminders()
    val memories = dao.memories()

    private val _ui = MutableStateFlow(AssistantUi())
    val ui: StateFlow<AssistantUi> = _ui

    private val _keyState = MutableStateFlow(KeyState(loc.keys.hasKey()))
    val keyState: StateFlow<KeyState> = _keyState

    private val _groqKeyState = MutableStateFlow(KeyState(loc.keys.hasGroqKey()))
    val groqKeyState: StateFlow<KeyState> = _groqKeyState

    data class KeyState(val hasKey: Boolean, val status: String? = null, val ok: Boolean? = null, val testing: Boolean = false)

    private var listenJob: Job? = null
    private var sendJob: Job? = null
    private var conversation = false
    private var retries = 0
    private var pendingImage: String? = null
    private var pendingDoc: AttachedDoc? = null
    private var nextId = 1L
    private var carMode = false
    private var handsFree = false

    data class LocalStatus(val text: String, val ok: Boolean?, val testing: Boolean = false)
    private val _localStatus = MutableStateFlow<LocalStatus?>(null)
    val localStatus: StateFlow<LocalStatus?> = _localStatus

    init {
        // Mirrors the voice state to the floating EVA orb (a separate service in the same process).
        viewModelScope.launch { ui.map { it.voice }.distinctUntilChanged().collect { OverlayBus.voice.value = it } }
        // Short-tapping the floating EVA orb starts/stops voice in-place over the active app.
        viewModelScope.launch {
            OverlayBus.orbTapRequests.collect {
                VoiceSessionGuard.clearStop()
                retries = 0
                if (_ui.value.voice == VoiceState.Idle) conversation = true
                micTapped()
            }
        }
        // Car mode: read an incoming notification aloud, but only while EVA is completely idle
        // (not listening, thinking or speaking) and no confirmation is waiting.
        viewModelScope.launch {
            EvaNotificationListener.posted.collect { n ->
                val u = _ui.value
                if (carMode && u.voice == VoiceState.Idle && !u.busy && u.pending == null) speak("New notification. $n", guessLang(n))
            }
        }
        viewModelScope.launch(Dispatchers.IO) { InstalledAppIndex.warmUp(app) }
        viewModelScope.launch {
            loc.gestures.gestures.collect { g ->
                when (g) {
                    EvaGesture.STOP_OR_MUTE -> stopEverything()
                    EvaGesture.CONFIRM -> confirmPending()
                    EvaGesture.START_LISTENING -> if (_ui.value.voice == VoiceState.Idle && !_ui.value.busy) startListening()
                }
            }
        }
    }

    // ---------- sessions ----------
    fun newSession() {
        stopEverything()
        pendingImage = null; pendingDoc = null
        _ui.value = AssistantUi(carMode = carMode, handsFree = handsFree)
    }

    fun openSession(id: Long) = viewModelScope.launch {
        stopEverything()
        pendingImage = null; pendingDoc = null
        val s = dao.session(id) ?: return@launch
        val msgs = dao.messages(id).map { UiMessage(it.id, it.role, it.text, it.live) }
        _ui.value = AssistantUi(sessionId = id, title = s.title, messages = msgs, carMode = carMode, handsFree = handsFree)
    }

    fun deleteSession(id: Long) = viewModelScope.launch {
        dao.deleteMessages(id); dao.deleteSession(id)
        if (_ui.value.sessionId == id) _ui.value = AssistantUi(carMode = carMode, handsFree = handsFree)
    }

    fun deleteAllHistory() = viewModelScope.launch {
        dao.deleteAllMessages(); dao.deleteAllSessions(); _ui.value = AssistantUi(carMode = carMode, handsFree = handsFree)
    }

    fun searchSessions(q: String) = if (q.isBlank()) dao.sessions() else dao.searchSessions(q.trim())

    fun startWithPrompt(prompt: String, spoken: Boolean = false) { newSession(); send(prompt, spoken = spoken) }

    // ---------- attachments (Image + PDF / Text Document) ----------
    fun attachImage(uri: Uri) = viewModelScope.launch {
        pendingDoc = null
        pendingImage = withContext(Dispatchers.IO) {
            try {
                val src = getApplication<Application>().contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } ?: return@withContext null
                val scale = 1024f / maxOf(src.width, src.height).coerceAtLeast(1)
                val bmp = if (scale < 1f) Bitmap.createScaledBitmap(src, (src.width * scale).toInt(), (src.height * scale).toInt(), true) else src
                val out = ByteArrayOutputStream(); bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
                Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            } catch (e: Exception) { null }
        }
        _ui.update {
            it.copy(
                attachmentLabel = if (pendingImage != null) "Image attached" else null,
                notice = if (pendingImage != null) "Image attached — ask anything about it." else "Couldn't read that image."
            )
        }
    }

    fun attachDocument(uri: Uri) = viewModelScope.launch {
        pendingImage = null
        val res = DocumentReader.read(getApplication(), uri)
        res.onSuccess { doc ->
            pendingDoc = doc
            _ui.update {
                it.copy(
                    attachmentLabel = "📄 ${doc.fileName}",
                    notice = "Attached ${doc.fileName} — ask EVA to summarize or answer questions about it."
                )
            }
        }.onFailure { err ->
            pendingDoc = null
            _ui.update { it.copy(attachmentLabel = null, notice = err.message ?: "Couldn't read that document.") }
        }
    }

    fun clearAttachment() {
        pendingImage = null; pendingDoc = null
        _ui.update { it.copy(attachmentLabel = null) }
    }

    fun hasPendingImage() = pendingImage != null || pendingDoc != null

    fun send(text: String, spoken: Boolean = false) {
        val t = text.trim()
        if (t.isEmpty() && pendingImage == null && pendingDoc == null) return
        val fallbackPrompt = when {
            pendingDoc != null -> "Summarize this document (${pendingDoc!!.fileName}) and highlight key points."
            else -> "Describe this image."
        }
        sendJob?.cancel()
        sendJob = viewModelScope.launch { handle(t.ifEmpty { fallbackPrompt }, spoken) }
    }

    private suspend fun handle(text: String, spoken: Boolean) {
        val image = pendingImage; pendingImage = null
        val doc = pendingDoc; pendingDoc = null
        var sid = _ui.value.sessionId
        if (sid == 0L) {
            sid = dao.insertSession(SessionEntity(title = text.take(48), updatedAt = System.currentTimeMillis(), voice = spoken))
            _ui.update { it.copy(sessionId = sid, title = text.take(48)) }
        }
        val userLabel = if (doc != null) "[📄 ${doc.fileName}]\n$text" else text
        addMessage(sid, "user", userLabel, hasImage = image != null)
        _ui.update { it.copy(busy = true, notice = null, attachmentLabel = null, voice = if (spoken) VoiceState.Thinking else it.voice) }

        // 1. Voice confirmation ("yes" / "cancel") for an active risky-action overlay card.
        val a11y = EvaAccessibilityService.instance
        if (a11y != null && a11y.hasPendingRisky) {
            LocalCommands.voiceConfirmation(text)?.let { confirmed ->
                val msg = if (confirmed) {
                    a11y.confirmPendingRisky()?.message ?: "No action was waiting."
                } else {
                    a11y.cancelPendingRisky()
                    "Cancelled."
                }
                reply(sid, msg, null, spoken)
                return
            }
        }

        // 2. Voice confirmation ("yes" / "cancel") for an in-app pending action dialog.
        if (_ui.value.pending != null) {
            LocalCommands.voiceConfirmation(text)?.let { confirmed ->
                val p = _ui.value.pending!!
                _ui.update { it.copy(pending = null) }
                if (confirmed) {
                    runAction(sid, p.action, spoken)
                    finishTurn(spoken)
                } else {
                    reply(sid, "Cancelled.", null, spoken)
                }
                return
            }
        }

        // 3. "stop listening / sunna band karo" immediately halts continuous listening.
        if (LocalCommands.isStopListening(text)) {
            handsFree = false
            conversation = false
            _ui.update { it.copy(handsFree = false) }
            stopListening()
            reply(sid, "Stopped listening.", null, spoken = false)
            return
        }

        // 4. "hands-free on/off" works with every engine, online or offline.
        LocalCommands.handsFreeMode(text)?.let { on ->
            handsFree = on
            _ui.update { it.copy(handsFree = on) }
            val (msg, lang) = LocalCommands.handsFreeReply(text, on)
            reply(sid, msg, lang, spoken)
            return
        }

        // 5. "car mode on/off" works with every engine, online or offline.
        LocalCommands.carMode(text)?.let { on ->
            carMode = on
            _ui.update { it.copy(carMode = on) }
            val (msg, lang) = LocalCommands.carModeReply(text, on)
            reply(sid, msg, lang, spoken)
            return
        }

        // 6. A ringing phone can't wait for a model reply: silence it first, with every engine.
        if (LocalCommands.isSilenceCall(text)) {
            runChain(sid, listOf(EvaAction("silence_call", JSONObject().put("type", "silence_call"))), spoken)
            return
        }

        // 7. On-demand Morning Briefing ("morning briefing" / "daily briefing" / "aaj ka briefing").
        if (isBriefingRequest(text)) {
            val s = settings.value
            val summary = MorningBriefingWorker.buildBriefing(getApplication(), s.briefingCity, s.userName)
            reply(sid, summary, null, spoken)
            return
        }

        // 8. Instant on-device phone control (show numbers, tap 5, scroll, swipe, back, home) runs at 0 ms even when online.
        LocalCommands.parseFastPhoneControl(text)?.let { fastChain ->
            runChain(sid, fastChain, spoken)
            return
        }

        val key = loc.keys.load()
        val groqKey = loc.keys.loadGroq()
        val isOnline = loc.isOnlineNow()
        val s = settings.value
        // Local LLM is used when the user turned it on, or when neither Gemini nor Groq key is saved.
        val useLocal = (key == null && groqKey == null) || s.localLlmEnabled
        val useOfflineGemma = loc.offlineGemma.hasAnyReadyModel() &&
            (loc.offlineGemma.offlinePreferred.value || !isOnline || (key == null && groqKey == null && !s.localLlmEnabled))
        // Offline / no-key path: local commands first (single or 2-step chain). Never pretend Gemini is available.
        if (!isOnline || (key == null && groqKey == null)) {
            val chain = LocalCommands.parseAll(text)
            if (chain != null) { runChain(sid, chain, spoken); return }
            if (!useLocal && !useOfflineGemma) {
                reply(sid, "You're offline, so I can't reach Gemini. Offline I can: show numbers, tap by number, scroll, go back, battery, network status, open apps/settings, notes, to-dos and simple reminders.", null, spoken)
                return
            }
        }

        // Recall relevant long-term personal memories before calling the AI model.
        val relevantMemories = recallMemories(text)

        val history = dao.messages(sid).filter { !it.live }.takeLast(24)
        val turns = history.mapIndexed { i, m ->
            val isLastUser = m.role == "user" && i == history.lastIndex
            when {
                isLastUser && doc?.inlineBase64 != null ->
                    Turn(m.role, m.text, imageBase64 = doc.inlineBase64, mimeType = doc.mimeType)
                isLastUser && doc?.extractedText != null ->
                    Turn(m.role, "Attached document (${doc.fileName}):\n\"\"\"\n${doc.extractedText}\n\"\"\"\n\nUser request: $text")
                isLastUser && image != null ->
                    Turn(m.role, m.text, imageBase64 = image, mimeType = "image/jpeg")
                else -> Turn(m.role, m.text)
            }
        }
        val sb = StringBuilder(); var grounded = false
        val placeholder = nextId++
        _ui.update { it.copy(messages = it.messages + UiMessage(placeholder, "model", "")) }
        var failure: String? = null
        try {
            when {
                useOfflineGemma -> {
                    val sys = systemPrompt(local = true, memories = relevantMemories)
                    val conv = turns.takeLast(8).joinToString("\n") { "${if (it.role == "user") "User" else "EVA"}: ${it.text}" }
                    loc.offlineGemma.generateStream("$sys\n\n$conv\nEVA:").collect { chunk ->
                        sb.append(chunk)
                        val shown = display(sb.toString())
                        _ui.update { u -> u.copy(messages = u.messages.map { if (it.id == placeholder) it.copy(text = shown) else it }) }
                    }
                }
                key != null && !s.localLlmEnabled -> {
                    try {
                        loc.gemini.stream(key, s.model, systemPrompt(memories = relevantMemories), turns, s.grounding).collect { c ->
                            sb.append(c.text); if (c.grounded) grounded = true
                            val shown = display(sb.toString())
                            _ui.update { u -> u.copy(messages = u.messages.map { if (it.id == placeholder) it.copy(text = shown) else it }) }
                        }
                    } catch (e: GeminiException) {
                        // Seamless fallback to Groq free API if Gemini is busy (503/429) and a Groq key is configured.
                        if (sb.isEmpty() && groqKey != null && doc?.inlineBase64 == null) {
                            loc.gemini.streamGroq(groqKey, systemPrompt(local = true, memories = relevantMemories), turns).collect { c ->
                                sb.append(c.text)
                                val shown = display(sb.toString())
                                _ui.update { u -> u.copy(messages = u.messages.map { if (it.id == placeholder) it.copy(text = shown) else it }) }
                            }
                        } else {
                            throw e
                        }
                    }
                }
                groqKey != null && !s.localLlmEnabled -> {
                    loc.gemini.streamGroq(groqKey, systemPrompt(local = true, memories = relevantMemories), turns).collect { c ->
                        sb.append(c.text)
                        val shown = display(sb.toString())
                        _ui.update { u -> u.copy(messages = u.messages.map { if (it.id == placeholder) it.copy(text = shown) else it }) }
                    }
                }
                else -> {
                    loc.localLlm.stream(s.localLlmEndpoint, s.localLlmModel, systemPrompt(local = true, memories = relevantMemories), turns).collect { c ->
                        sb.append(c.text)
                        val shown = display(sb.toString())
                        _ui.update { u -> u.copy(messages = u.messages.map { if (it.id == placeholder) it.copy(text = shown) else it }) }
                    }
                }
            }
        } catch (e: GeminiException) {
            failure = e.userMessage
        } catch (e: LocalLlmException) {
            failure = if (key == null && groqKey == null) e.userMessage + "\n\nTip: you can also add a Gemini or Groq API key in Settings → API Configuration." else e.userMessage
        } catch (e: IllegalStateException) {
            failure = e.message ?: "Offline AI model could not run right now."
        }
        _ui.update { u -> u.copy(messages = u.messages.filterNot { it.id == placeholder }) }
        if (failure != null) { reply(sid, failure, null, spoken, isError = true); return }
        val full = sb.toString()

        // Extract and persist any [[MEMORY:...]] facts the AI learned from the user.
        extractAndSaveMemories(full)

        // If a model omits the [[LANG:...]] tag, infer from script so TTS still speaks in the right language.
        val lang = Regex("\\[\\[LANG:([A-Za-z-]+)]]").find(full)?.groupValues?.get(1) ?: guessLang(display(full))
        var shown = display(full)
        if (grounded) shown += "\n\n🌐 Used live Google Search results."
        val action = EvaAction.parse(full) ?: UniversalWebRouter.recoverMissingWebAction(text, shown)
        if (action != null && !action.needsConfirmation && (action.type in LAUNCH_TYPES || action.type.startsWith("ui_"))) {
            // Run browser/app launches and on-screen taps immediately with zero TTS delay.
            addMessage(sid, "model", shown)
            _ui.update { it.copy(busy = false, lastReply = shown) }
            val alreadySpoke = runAction(sid, action, spoken)
            if (!alreadySpoke) {
                val reopen = VoiceSessionGuard.shouldReopenMicAfterAction(
                    action.type, spoken, conversation, carMode, handsFree, overlayEnabled = settings.value.overlayEnabled
                )
                finishTurn(reopen)
            }
        } else if (action != null && action.needsConfirmation) {
            _ui.update { it.copy(pending = PendingAction(action, action.describe())) }
            val ask = if (shown.isNotBlank()) "$shown Say allow or cancel." else "${action.describe()}. Say allow or cancel."
            reply(sid, ask, lang, spoken)
        } else {
            reply(sid, shown, lang, spoken)
            if (action != null) runAction(sid, action, spoken)
        }
    }

    private fun isBriefingRequest(text: String): Boolean {
        val l = text.lowercase().trim()
        return l in setOf("morning briefing", "daily briefing", "briefing", "aaj ka briefing", "morning digest") ||
            l.contains("morning briefing") || l.contains("daily briefing") || l.contains("aaj ka briefing")
    }

    private suspend fun recallMemories(query: String): List<String> {
        val all = dao.allMemoriesNow()
        if (all.isEmpty()) return emptyList()
        return loc.smartMemory.recall(query, all, limit = 6)
    }

    private suspend fun extractAndSaveMemories(raw: String) {
        val matches = Regex("\\[\\[MEMORY:([^\\]]+)]]").findAll(raw).map { it.groupValues[1].trim() }.filter { it.length >= 4 }.toList()
        if (matches.isEmpty()) return
        val existing = dao.allMemoriesNow().map { it.content.lowercase() }.toSet()
        val now = System.currentTimeMillis()
        matches.forEach { fact ->
            if (fact.lowercase() !in existing) {
                dao.insertMemory(MemoryEntity(content = fact, tags = "", createdAt = now))
            }
        }
    }

    private fun display(raw: String): String =
        raw.replace(Regex("(?s)<think>.*?(?:</think>|\\z)"), "")   // reasoning models (deepseek-r1, qwen3 ...) may emit this
            .replace(Regex("\\[\\[LANG:[^\\]]*]]"), "")
            .replace(Regex("\\[\\[MEMORY:[^\\]]*]]"), "")
            .substringBefore("[[ACTION").trim()

    private fun guessLang(t: String): String? = when {
        Regex("[\\u0400-\\u04FF]").containsMatchIn(t) -> "ru-RU"
        Regex("[\\u0A00-\\u0A7F]").containsMatchIn(t) -> "pa-IN"
        Regex("[\\u0A80-\\u0AFF]").containsMatchIn(t) -> "gu-IN"
        Regex("[\\u0900-\\u097F]").containsMatchIn(t) -> if (MARATHI_HINT.containsMatchIn(t)) "mr-IN" else "hi-IN"
        HINGLISH_HINT.findAll(t).count() >= 2 -> "hi-IN"
        else -> null
    }

    /** 2-step offline chain: run each step in order, giving a launched app a moment to come to the front. */
    private suspend fun runChain(sid: Long, actions: List<EvaAction>, spoken: Boolean) {
        val texts = mutableListOf<String>(); var lang: String? = null
        for ((i, a) in actions.withIndex()) {
            if (i > 0 && actions[i - 1].type in LAUNCH_TYPES) delay(1500)
            val r = device.execute(a)
            if (r.ok && a.type in EXTERNAL_LAUNCH_TYPES && !settings.value.overlayEnabled) conversation = false
            texts += r.text
            if (lang == null) lang = r.lang
            if (!r.ok) break   // never run step 2 after step 1 failed
        }
        val settleMs = actions.lastOrNull()?.let { VoiceSessionGuard.postNavigationDelayMs(it.type) } ?: 0L
        if (settleMs > 0L) delay(settleMs)
        val reopen = actions.lastOrNull()?.let {
            VoiceSessionGuard.shouldReopenMicAfterAction(
                it.type, spoken, conversation, carMode, handsFree, overlayEnabled = settings.value.overlayEnabled
            )
        } ?: spoken
        reply(sid, texts.joinToString(" "), lang, reopen)
    }

    /** Car mode: speak at most two short sentences, no markdown or links. */
    private fun forSpeech(text: String): String {
        if (!carMode) return text
        val t = text.replace(Regex("[*_#`]"), "").replace(Regex("https?://\\S+"), "").trim()
        val short = Regex("(?<=[.!?।])\\s+").split(t).take(2).joinToString(" ")
        return if (short.length > 220) short.take(220).substringBeforeLast(' ') else short
    }

    private suspend fun addMessage(sid: Long, role: String, text: String, live: Boolean = false, hasImage: Boolean = false) {
        val id = dao.insertMessage(MessageEntity(sessionId = sid, role = role, text = text, live = live, ts = System.currentTimeMillis()))
        dao.touchSession(sid, _ui.value.title, System.currentTimeMillis())
        _ui.update { it.copy(messages = it.messages + UiMessage(id, role, text, live, hasImage)) }
    }

    private suspend fun reply(sid: Long, text: String, lang: String?, spoken: Boolean, isError: Boolean = false) {
        addMessage(sid, "model", text)
        _ui.update { it.copy(busy = false, lastReply = text, notice = if (isError) text else it.notice) }
        // Speak replies aloud in both Voice screen and Chat screen when Speak Replies is ON.
        // Only reopen the mic after TTS when the turn originated from voice (spoken == true).
        val shouldSpeak = (spoken && (settings.value.speakReplies || carMode || handsFree)) || (!isError && settings.value.speakReplies)
        if (shouldSpeak) speak(text, lang ?: guessLang(text), reopenMic = spoken) else finishTurn(spoken)
    }

    private suspend fun speak(text: String, lang: String?, reopenMic: Boolean = true) {
        _ui.update { it.copy(voice = VoiceState.Speaking) }
        tts.speak(forSpeech(text), lang)?.let { w -> _ui.update { it.copy(notice = w) } }
        finishTurn(reopenMic)
    }

    /** After TTS (or a silent reply) the mic re-opens in voice mode, floating orb mode, car mode, or hands-free mode. */
    private fun finishTurn(reopenMic: Boolean = false) {
        _ui.update { it.copy(voice = VoiceState.Idle, busy = false) }
        val appInFront = com.eva.ai.service.WakeBus.appVisible.value
        if (reopenMic && ((conversation && (appInFront || settings.value.overlayEnabled)) || carMode || handsFree)) startListening()
    }

    // ---------- actions ----------
    fun confirmPending() {
        val p = _ui.value.pending ?: return
        _ui.update { it.copy(pending = null) }
        viewModelScope.launch { runAction(_ui.value.sessionId, p.action, false) }
    }
    fun dismissPending() { _ui.update { it.copy(pending = null, notice = "Cancelled.") } }
    fun dismissNotice() { _ui.update { it.copy(notice = null) } }

    fun toggleHandsFree() {
        handsFree = !handsFree
        _ui.update { it.copy(handsFree = handsFree) }
        if (handsFree && _ui.value.voice == VoiceState.Idle && !_ui.value.busy) {
            retries = 0
            startListening()
        } else if (!handsFree && !conversation && !carMode) {
            stopListening()
        }
    }

    private suspend fun runAction(sid: Long, a: EvaAction, spoken: Boolean): Boolean {
        val r = device.execute(a)
        if (r.ok && a.type in EXTERNAL_LAUNCH_TYPES && !settings.value.overlayEnabled) conversation = false
        addMessage(sid, "model", (if (r.isLive) "📡 Live data\n" else "") + r.text, live = r.isLive)
        val settleMs = VoiceSessionGuard.postNavigationDelayMs(a.type)
        if (settleMs > 0L) delay(settleMs)
        // Phone control & Screen Agent may leave EVA behind another app, so results and failures have to be heard.
        val mustHear = r.isLive || a.type == "alarm" || a.type == "ui_read" || a.type == "ui_agent" || (!r.ok && a.type.startsWith("ui_"))
        if (spoken && mustHear && (settings.value.speakReplies || carMode || handsFree)) {
            // Close the mic first so EVA never takes its own voice (or text read off the screen) as a command.
            listenJob?.cancel()
            com.eva.ai.service.WakeBus.appUsingMic.value = false
            val reopen = VoiceSessionGuard.shouldReopenMicAfterAction(
                a.type, spoken, conversation, carMode, handsFree, overlayEnabled = settings.value.overlayEnabled
            )
            speak(r.text, r.lang ?: if (a.type == "ui_read" || a.type == "ui_agent") guessLang(r.text) else null, reopenMic = reopen)
            return true
        }
        return false
    }

    // ---------- voice ----------
    fun enterVoiceMode() { conversation = true }
    fun leaveVoiceMode() { conversation = false; if (!handsFree) stopEverything() }

    fun micTapped() {
        when (_ui.value.voice) {
            VoiceState.Listening -> stopListening()
            VoiceState.Speaking -> { tts.stop(); sendJob?.cancel(); VoiceSessionGuard.clearStop(); retries = 0; _ui.update { it.copy(voice = VoiceState.Idle) }; startListening() }
            VoiceState.Thinking -> { sendJob?.cancel(); _ui.update { it.copy(voice = VoiceState.Idle, busy = false) } }
            VoiceState.Idle -> { VoiceSessionGuard.clearStop(); retries = 0; startListening() }
        }
    }

    fun startListening() {
        if (!stt.available) { _ui.update { it.copy(notice = "Speech recognition isn't available on this device.") }; return }
        VoiceSessionGuard.clearStop()
        listenJob?.cancel()
        com.eva.ai.service.WakeBus.appUsingMic.value = true
        _ui.update { it.copy(voice = VoiceState.Listening, partial = "", notice = null) }
        listenJob = viewModelScope.launch {
            stt.listen(settings.value.langHint, preferOffline = !loc.isOnlineNow()).collect { ev ->
                when (ev) {
                    is SttEvent.Level -> _ui.update { it.copy(level = ev.value) }
                    is SttEvent.Partial -> _ui.update { it.copy(partial = ev.text) }
                    is SttEvent.Final -> {
                        retries = 0
                        com.eva.ai.service.WakeBus.appUsingMic.value = false
                        _ui.update { it.copy(partial = "", level = 0f) }
                        send(ev.text, spoken = true)
                    }
                    is SttEvent.Error -> {
                        com.eva.ai.service.WakeBus.appUsingMic.value = false
                        _ui.update { it.copy(level = 0f, partial = "") }
                        val retryDelay = VoiceSessionGuard.nextRetryDelayMs(
                            errorCode = ev.code, retryable = ev.retryable, quiet = ev.quiet,
                            attemptIndex = retries, conversation = conversation, carMode = carMode, handsFree = handsFree
                        )
                        if (retryDelay != null) {
                            retries++
                            delay(retryDelay)
                            if (VoiceSessionGuard.state != SttSessionState.STOPPING) startListening()
                        } else {
                            // Errors 6/7 (nothing was said) are quiet: go back to idle and pause background orb loop to save battery.
                            if (ev.quiet && !com.eva.ai.service.WakeBus.appVisible.value && !handsFree && !carMode) {
                                conversation = false
                            }
                            _ui.update { it.copy(voice = VoiceState.Idle, notice = if (ev.quiet) null else ev.message) }
                        }
                    }
                }
            }
        }
    }

    fun stopListening() {
        VoiceSessionGuard.requestStop()
        listenJob?.cancel()
        com.eva.ai.service.WakeBus.appUsingMic.value = false
        _ui.update { it.copy(voice = VoiceState.Idle, partial = "", level = 0f) }
    }

    private fun stopEverything() {
        VoiceSessionGuard.requestStop()
        listenJob?.cancel(); sendJob?.cancel(); tts.stop()
        com.eva.ai.service.WakeBus.appUsingMic.value = false
        _ui.update { it.copy(voice = VoiceState.Idle, partial = "", level = 0f, busy = false) }
    }

    // ---------- API keys (Gemini + optional Groq backup) ----------
    fun saveKey(k: String) {
        if (k.isBlank()) { _keyState.value = KeyState(loc.keys.hasKey(), "Enter a key first.", false); return }
        loc.keys.save(k); _keyState.value = KeyState(true, "Key saved securely on this device.", true)
    }
    fun removeKey() { loc.keys.clear(); _keyState.value = KeyState(false, "Key removed.", null) }
    fun testKey() = viewModelScope.launch {
        val k = loc.keys.load() ?: run { _keyState.value = KeyState(false, "No key saved yet.", false); return@launch }
        _keyState.value = KeyState(true, "Testing…", null, testing = true)
        _keyState.value = try {
            KeyState(true, loc.gemini.test(k, settings.value.model), true)
        } catch (e: GeminiException) { KeyState(true, e.userMessage, false) }
    }
    fun maskedKey(): String = loc.keys.load()?.let { if (it.length > 8) it.take(4) + "••••••••" + it.takeLast(4) else "••••••••" } ?: ""

    fun saveGroqKey(k: String) {
        if (k.isBlank()) { _groqKeyState.value = KeyState(loc.keys.hasGroqKey(), "Enter a Groq key first.", false); return }
        loc.keys.saveGroq(k); _groqKeyState.value = KeyState(true, "Groq backup key saved securely.", true)
    }
    fun removeGroqKey() { loc.keys.clearGroq(); _groqKeyState.value = KeyState(false, "Groq backup key removed.", null) }
    fun testGroqKey() = viewModelScope.launch {
        val k = loc.keys.loadGroq() ?: run { _groqKeyState.value = KeyState(false, "No Groq key saved yet.", false); return@launch }
        _groqKeyState.value = KeyState(true, "Testing Groq…", null, testing = true)
        _groqKeyState.value = try {
            KeyState(true, loc.gemini.testGroq(k), true)
        } catch (e: GeminiException) { KeyState(true, e.userMessage, false) }
    }
    fun maskedGroqKey(): String = loc.keys.loadGroq()?.let { if (it.length > 8) it.take(4) + "••••••••" + it.takeLast(4) else "••••••••" } ?: ""

    // ---------- settings / memory / briefing / productivity ----------
    fun setModel(v: String) = viewModelScope.launch { loc.settings.setModel(v) }
    fun setProfile(n: String) = viewModelScope.launch { loc.settings.setProfile(n) }
    fun setLangHint(v: String) = viewModelScope.launch { loc.settings.setLangHint(v) }
    fun setGrounding(v: Boolean) = viewModelScope.launch { loc.settings.setGrounding(v) }
    fun setWake(v: Boolean) = viewModelScope.launch { loc.settings.setWake(v) }
    fun setSpeak(v: Boolean) = viewModelScope.launch { loc.settings.setSpeak(v) }
    fun setOverlay(v: Boolean) = viewModelScope.launch { loc.settings.setOverlay(v) }
    fun setLocalLlmEnabled(v: Boolean) = viewModelScope.launch { loc.settings.setLocalLlmEnabled(v) }
    fun saveLocalLlm(endpoint: String, model: String) = viewModelScope.launch {
        loc.settings.setLocalLlm(endpoint, model)
        _localStatus.value = LocalStatus("Saved.", null)
    }
    fun testLocalLlm(endpoint: String, model: String) = viewModelScope.launch {
        _localStatus.value = LocalStatus("Testing…", null, testing = true)
        _localStatus.value = try {
            LocalStatus(loc.localLlm.test(endpoint, model), true)
        } catch (e: LocalLlmException) { LocalStatus(e.userMessage, false) }
    }

    fun setBriefing(enabled: Boolean, hour: Int, minute: Int, city: String) = viewModelScope.launch {
        loc.settings.setBriefing(enabled, hour, minute, city)
        if (enabled) MorningBriefingWorker.scheduleNext(getApplication(), hour, minute)
        else MorningBriefingWorker.cancel(getApplication())
    }
    fun runBriefingNow() { MorningBriefingWorker.runNow(getApplication()) }

    fun addMemory(content: String) = viewModelScope.launch {
        val clean = content.trim()
        if (clean.isNotEmpty()) dao.insertMemory(MemoryEntity(content = clean, createdAt = System.currentTimeMillis()))
    }
    fun deleteMemory(id: Long) = viewModelScope.launch { dao.deleteMemory(id) }
    fun deleteAllMemories() = viewModelScope.launch { dao.deleteAllMemories() }

    fun saveNote(n: NoteEntity) = viewModelScope.launch { dao.upsertNote(n.copy(updatedAt = System.currentTimeMillis())) }
    fun deleteNote(id: Long) = viewModelScope.launch { dao.deleteNote(id) }
    fun addReminder(text: String, at: Long) = viewModelScope.launch {
        val id = dao.insertReminder(ReminderEntity(text = text, triggerAt = at))
        ReminderWorker.schedule(getApplication(), id, text, at)
    }
    fun deleteReminder(id: Long) = viewModelScope.launch {
        ReminderWorker.cancel(getApplication(), id); dao.deleteReminder(id)
    }

    private fun systemPrompt(local: Boolean = false, memories: List<String> = emptyList()): String {
        val now = ZonedDateTime.now().format(DateTimeFormatter.ofPattern("EEEE, yyyy-MM-dd'T'HH:mm xxx"))
        val name = settings.value.userName.ifBlank { "the user" }
        val base = """
You are EVA, a JARVIS-like personal assistant running inside an Android app. The user is $name. Current local time: $now.

LANGUAGE: CRITICAL: If the user speaks or writes Hindi OR Romanized Hinglish (e.g. "kya kar sakti ho", "chrome kholo"), ALWAYS reply in natural Devanagari Hindi (हिन्दी) with [[LANG:hi-IN]] so Indian Hindi TTS sounds natural (never reply in Romanized Hinglish). For all other languages, ALWAYS reply strictly in the EXACT same language and script the user used (Russian -> Russian, Marathi -> Marathi, Punjabi -> Punjabi, Spanish -> Spanish, Gujarati -> Gujarati, Hindi -> Hindi, English -> English). NEVER switch to another language unless the user explicitly asks to translate. Always set the matching [[LANG:xx-XX]] tag. If the user switches language in a new message, follow the new message. Never ask which language to use.

FORMAT: The very first line of every reply must be exactly [[LANG:<BCP-47 tag>]] for the language you reply in (e.g. [[LANG:mr-IN]], [[LANG:hi-IN]], [[LANG:pa-IN]], [[LANG:gu-IN]], [[LANG:en-US]], [[LANG:ru-RU]], [[LANG:es-ES]]; for Hindi or Hinglish use [[LANG:hi-IN]] and write the reply in natural Devanagari Hindi). Then the reply. Keep replies short and natural when the user spoke by voice; use plain text, no markdown tables.

PERSONAL MEMORY: When the user explicitly asks you to remember something ("remember that...", "yaad rakhna...") or shares an enduring personal preference/fact, add a hidden line [[MEMORY:<concise fact>]] at the end of your reply so it is saved locally on their phone. Never save passwords, PINs, OTPs, or payment details.

DEVICE ACTIONS: When the user wants something done on the phone, answer briefly (say you are preparing/opening it — never claim it already succeeded), then add one final line: [[ACTION:{json}]] using one of:
{"type":"open_app","name":"WhatsApp"}  {"type":"open_settings","page":"wifi|bluetooth|display|sound|battery|apps|location|notifications|main"}
{"type":"call","number":"+91..."}  {"type":"sms","number":"+91...","body":"text"}  {"type":"alarm","hour":7,"minute":30,"label":""}
{"type":"reminder","text":"...","at":"YYYY-MM-DDTHH:mm"}  {"type":"event","title":"...","start":"YYYY-MM-DDTHH:mm","end":"YYYY-MM-DDTHH:mm","location":""}
{"type":"web","query":"..."} or {"type":"web","url":"..."}  {"type":"map","query":"..."}  {"type":"navigate","destination":"..."}  {"type":"share","text":"..."}
{"type":"battery"}  {"type":"network"}  {"type":"notifications"}  {"type":"note","title":"...","body":"...","todo":false}
{"type":"weather","city":"..."}  {"type":"currency","amount":100,"from":"USD","to":"INR"}  {"type":"news","topic":"optional"}
{"type":"web_search","query":"...","engine":"google|youtube"}  {"type":"open_url","url":"example.com"}  {"type":"answer_call"}  {"type":"reject_call"}
{"type":"ui_scroll","direction":"up|down"}  {"type":"ui_back"}  {"type":"ui_home"}  {"type":"ui_recents"}  {"type":"ui_tap","text":"button label"}  {"type":"ui_read"}
{"type":"ui_numbers_show"}  {"type":"ui_numbers_hide"}  {"type":"ui_tap_number","number":3}
{"type":"ui_agent","goal":"multi-step task to perform on screen"}
{"type":"ui_swipe","direction":"left|right|up|down"}  {"type":"ui_long_press_number","number":5}  {"type":"ui_notifications"}  {"type":"ui_quick_settings"}  {"type":"ui_type","text":"exact words to type"}  {"type":"silence_call"}
{"type":"whatsapp_send","contact":"name or +91 number","message":"text"}
For answer_call/reject_call act only when the user clearly asks to pick up / reject an incoming call. ui_* and whatsapp_send need EVA's accessibility access and are paused automatically on payment/UPI/bank screens; never use them to make payments or enter PINs/passwords.
ui_numbers_show puts numbered badges on clickable items on screen; ui_tap_number taps one by number (risky buttons ask for confirmation first); ui_numbers_hide clears the badges.
Use ui_agent for multi-step on-screen tasks that require inspecting and navigating an app (e.g. "open YouTube, search Arijit Singh, and play the first video" or "turn on dark mode in Settings"). Never use ui_agent for payments, banking, or passwords.
ui_swipe: the direction is the way the finger moves. ui_type: only when the user asks you to type or reply with something; it replaces the text in the open box and does NOT send. To send, the user says "press send" ({"type":"ui_tap","text":"Send"}). Never use ui_type for passwords, PINs, OTPs or payment details. silence_call only quiets a call that is ringing; it does not answer, reject or mute an active call.
For weather, currency and news ALWAYS use the action (never invent live data). Only one action per reply. If a phone number is missing for a call/SMS, ask for it instead of guessing.

HONESTY: You cannot see real-time information unless it comes from an action or search result; say so when unsure. Do not claim to have performed device actions.
""".trimIndent()
        val a11yActive = com.eva.ai.service.EvaAccessibilityService.instance != null
        val activePkg = try {
            com.eva.ai.service.EvaAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString()
                ?.takeIf { it.isNotBlank() && it != getApplication<Application>().packageName }
        } catch (_: Exception) {
            null
        }
        val extra = buildString {
            if (memories.isNotEmpty()) {
                append("\n\nSAVED PERSONAL MEMORIES ABOUT THE USER:\n")
                memories.forEach { append("- $it\n") }
            }
            if (a11yActive) {
                append("\n\nSCREEN CONTROL STATUS: ACTIVE & ENABLED. You HAVE full Accessibility permission to click, tap, scroll, type, read the screen, and navigate apps via ui_tap, ui_numbers_show, ui_tap_number, ui_type, whatsapp_send, and ui_agent. NEVER say you do not have access to click on screen! Whenever the user asks to click/tap an option, find someone in an app, search inside an app, or do any on-screen task, ALWAYS emit the matching [[ACTION:{...}]] (prefer ui_tap for a visible button or ui_agent for multi-step app navigation).")
                if (activePkg != null) {
                    append("\nCURRENT FOREGROUND APP PACKAGE: $activePkg")
                }
                append("\nON-SCREEN PRIORITY RULE: When the user is already viewing an app or website (like Chrome, BookMyShow, YouTube, Amazon, WhatsApp, etc.) and asks to open, click, play, or select an item/movie/video/card/button on that page (e.g. \"Avengers Doomsday kholo\", \"first video chalao\", \"book tickets\"), NEVER emit web_search or open_url to leave the page! ALWAYS use ui_tap (for a clearly visible button/title) or ui_agent (to locate and tap/scroll to it inside the current screen).")
            }
            if (local) append("\n\nREMINDER (most important): the very first line of your reply MUST be exactly [[LANG:xx-XX]]. For Hindi or Romanized Hinglish, ALWAYS reply in natural Devanagari Hindi (हिन्दी) with [[LANG:hi-IN]]. For all other languages, reply strictly in the user's exact language and script. Never switch language. Do not print <think> tags or your reasoning.")
            if (carMode) append("\n\nCAR MODE IS ON: the user is driving. Reply in at most two short sentences (about 25 words), no lists, no markdown, no links, and never ask them to look at or touch the screen. Keep the exact-same-language rule and the [[LANG:xx-XX]] first line.")
            append(UniversalWebRouter.GEMINI_URL_PROMPT_RULE)
        }
        return base + extra
    }

    override fun onCleared() { OverlayBus.voice.value = VoiceState.Idle; loc.gestures.stop(); tts.shutdown(); super.onCleared() }

    private companion object {
        val LAUNCH_TYPES = setOf("open_app", "alarm", "youtube", "web_search", "open_url", "open_settings", "web", "map", "navigate")
        val EXTERNAL_LAUNCH_TYPES = LAUNCH_TYPES - "alarm"
        val MARATHI_HINT = Regex("(आहे|आहेत|नाही|तुम्ही|मला|करतो|करते|सांगा|कृपया)")
        val HINGLISH_HINT = Regex("\\b(kya|hai|hain|nahi|tum|aap|mein|karo|kholo|batao|kaise|sakti|sakta|hoon|hun|mera|meri|kar|raha|rahi|theek|thik|haan)\\b", RegexOption.IGNORE_CASE)
    }
}
