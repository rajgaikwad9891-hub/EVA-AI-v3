package com.eva.ai.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.eva.ai.data.Settings
import com.eva.ai.service.EvaFloatingOverlayService
import com.eva.ai.service.EvaNotificationListener
import com.eva.ai.service.WakeWordService
import com.eva.ai.ui.components.*
import com.eva.ai.ui.theme.EvaColors
import com.eva.ai.vm.AssistantViewModel
import com.eva.ai.voice.VoskModelManager
import com.eva.ai.voice.VoskModelState
import kotlinx.coroutines.launch

@Composable
private fun Row2(icon: ImageVector, title: String, sub: String? = null, onClick: (() -> Unit)? = null, trailing: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().glass(18.dp).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = EvaColors.Purple); Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, style = MaterialTheme.typography.bodyLarge)
            if (sub != null) Text(sub, color = EvaColors.TextDim, style = MaterialTheme.typography.bodySmall)
        }
        trailing()
    }
}

@Composable
fun SettingsScreen(
    s: Settings, onBack: () -> Unit, onApi: () -> Unit, onLang: () -> Unit, onHistory: () -> Unit,
    onNotes: () -> Unit, onReminders: () -> Unit, onAbout: () -> Unit,
    onSpeak: (Boolean) -> Unit, onWake: (Boolean) -> Unit, onOverlay: (Boolean) -> Unit
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val voskState by VoskModelManager.state.collectAsState()
    LaunchedEffect(Unit) { VoskModelManager.refresh(ctx) }

    var wakeNote by remember { mutableStateOf<String?>(null) }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) { onWake(true); WakeWordService.start(ctx) } else wakeNote = "Microphone permission is required for Hey EVA."
    }
    var overlayNote by remember { mutableStateOf<String?>(null) }
    // "Display over other apps" is a special permission: the user grants it on a system screen, then we check on return.
    val overlayLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (AndroidSettings.canDrawOverlays(ctx)) { overlayNote = null; onOverlay(true); EvaFloatingOverlayService.start(ctx) }
        else overlayNote = "Allow “Display over other apps” for EVA AI to show the floating orb."
    }
    EvaScreen {
        Column(Modifier.fillMaxSize()) {
            TopBar("Settings", onBack)
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row2(Icons.Rounded.Key, "API Configuration", "Gemini key, model, connection test", onApi)
                Row2(Icons.Rounded.Translate, "Language", "Automatic detection (optional recognition hint)", onLang)
                Row2(Icons.Rounded.RecordVoiceOver, "Speak replies aloud", "Text-to-speech in the detected language") { Switch(s.speakReplies, onSpeak) }
                Row2(Icons.Rounded.Hearing, "“Hey EVA” wake word", "Foreground service · uses offline Vosk + AEC when installed") {
                    Switch(s.wakeWord, { on ->
                        if (!on) { onWake(false); WakeWordService.stop(ctx) }
                        else if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) { onWake(true); WakeWordService.start(ctx) }
                        else micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    })
                }
                wakeNote?.let { Text(it, color = Color(0xFFFFB4C8), style = MaterialTheme.typography.bodySmall) }

                // Offline Vosk + Hardware AEC model manager
                val voskSub = when (val st = voskState) {
                    is VoskModelState.Ready -> "Installed · 100% offline, zero-beep + Hardware AEC"
                    is VoskModelState.Downloading -> "Downloading Indian-English model… ${st.percent}%"
                    is VoskModelState.Extracting -> "Extracting offline model…"
                    is VoskModelState.Error -> "Error: ${st.message}"
                    VoskModelState.Missing -> "Download ~36 MB model for silent offline “Hey EVA” + AEC"
                }
                Row2(Icons.Rounded.GraphicEq, "Offline Wake Engine (Vosk + AEC)", voskSub) {
                    when (voskState) {
                        is VoskModelState.Ready -> TextButton(onClick = { scope.launch { VoskModelManager.deleteModel(ctx) } }) {
                            Text("Remove", color = Color(0xFFFF8A80))
                        }
                        is VoskModelState.Downloading, is VoskModelState.Extracting -> CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            strokeWidth = 2.dp,
                            color = Color(0xFF40C4FF)
                        )
                        is VoskModelState.Missing, is VoskModelState.Error -> TextButton(onClick = { scope.launch { VoskModelManager.downloadAndInstall(ctx) } }) {
                            Text("Download", color = Color(0xFF40C4FF))
                        }
                    }
                }
                if (voskState is VoskModelState.Downloading) {
                    val pct = (voskState as VoskModelState.Downloading).percent
                    LinearProgressIndicator(
                        progress = { (pct / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                        color = Color(0xFF40C4FF)
                    )
                }

                Text(
                    "Hey EVA keeps listening while the notification “EVA is listening” is visible. With the Vosk model installed, wake-word detection runs offline with hardware echo cancellation and no recognizer beeps.",
                    color = EvaColors.TextFaint, style = MaterialTheme.typography.bodySmall
                )
                Row2(Icons.Rounded.Layers, "Floating EVA orb", "Draggable orb over other apps · tap to talk · shows Ready, Listening, Thinking, Speaking, Pay Guard") {
                    Switch(s.overlayEnabled, { on ->
                        overlayNote = null
                        if (!on) { onOverlay(false); EvaFloatingOverlayService.stop(ctx) }
                        else if (AndroidSettings.canDrawOverlays(ctx)) { onOverlay(true); EvaFloatingOverlayService.start(ctx) }
                        else overlayLauncher.launch(Intent(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}")))
                    })
                }
                overlayNote?.let { Text(it, color = Color(0xFFFFB4C8), style = MaterialTheme.typography.bodySmall) }
                Text(
                    "The orb hides while EVA is open. “Pay Guard” shows when EVA's accessibility access is on and you are on a payment, UPI or bank screen; it returns to Ready when you leave it.",
                    color = EvaColors.TextFaint, style = MaterialTheme.typography.bodySmall
                )
                Row2(Icons.Rounded.NotificationsActive, "Notification access", if (EvaNotificationListener.connected) "Enabled — EVA can read recent notifications on request" else "Off — tap to enable so EVA can read notifications", {
                    ctx.startActivity(Intent(AndroidSettings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                })
                Row2(Icons.Rounded.StickyNote2, "Notes & To-do", onClick = onNotes)
                Row2(Icons.Rounded.Alarm, "Reminders", onClick = onReminders)
                Row2(Icons.Rounded.History, "Chat history", "Search, open and delete conversations", onHistory)
                Row2(Icons.Rounded.Info, "About EVA", onClick = onAbout)
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
fun ApiScreen(vm: AssistantViewModel, s: Settings, onBack: () -> Unit) {
    val ks by vm.keyState.collectAsState()
    var key by remember { mutableStateOf("") }
    var show by remember { mutableStateOf(false) }
    var model by remember(s.model) { mutableStateOf(s.model) }
    val local by vm.localStatus.collectAsState()
    var llmUrl by remember(s.localLlmEndpoint) { mutableStateOf(s.localLlmEndpoint) }
    var llmModel by remember(s.localLlmModel) { mutableStateOf(s.localLlmModel) }
    EvaScreen {
        Column(Modifier.fillMaxSize()) {
            TopBar("API Configuration", onBack)
            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth().glass(16.dp).padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    val (txt, col) = when {
                        ks.testing -> "Testing…" to Color(0xFFFFCC80)
                        ks.ok == true -> "Connected" to Color(0xFF69F0AE)
                        ks.ok == false -> "Problem" to Color(0xFFFF8A80)
                        ks.hasKey -> "Key saved (not tested)" to Color(0xFFFFCC80)
                        else -> "No key" to EvaColors.TextDim
                    }
                    Text("Status: ", color = EvaColors.TextDim); Text(txt, color = col, style = MaterialTheme.typography.titleMedium)
                }
                if (ks.hasKey) Text("Saved key: ${vm.maskedKey()}", color = EvaColors.TextDim, style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    key, { key = it }, label = { Text(if (ks.hasKey) "Replace API key" else "Gemini API key") }, singleLine = true,
                    visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = { IconButton({ show = !show }) { Icon(if (show) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility, "Toggle", tint = Color.White) } },
                    modifier = Modifier.fillMaxWidth(), colors = evaFieldColors()
                )
                GradientButton(if (ks.hasKey) "Update key" else "Save key", { vm.saveKey(key); key = "" }, enabled = key.isNotBlank())
                DarkButton("Test connection", { vm.testKey() })
                if (ks.hasKey) DarkButton("Remove key", { vm.removeKey() })
                ks.status?.let { Text(it, color = if (ks.ok == false) Color(0xFFFFB4C8) else EvaColors.TextDim, style = MaterialTheme.typography.bodySmall) }
                Text("Model", color = Color.White, style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(model, { model = it }, singleLine = true, modifier = Modifier.fillMaxWidth(), colors = evaFieldColors(), label = { Text("Gemini model name") })
                var modelSaved by remember { mutableStateOf<String?>(null) }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("gemini-3.5-flash-lite", "gemini-2.5-flash-lite", "gemini-4-hydrogen").forEach { m ->
                        AssistChip({ model = m; modelSaved = null }, { Text(m, style = MaterialTheme.typography.labelMedium) })
                    }
                }
                DarkButton("Save model", { val clean = model.trim().lowercase(); model = clean; vm.setModel(clean); modelSaved = "Saved model: $clean" })
                modelSaved?.let { Text(it, color = Color(0xFF69F0AE), style = MaterialTheme.typography.bodySmall) }
                Row2(Icons.Rounded.Public, "Live web grounding", "Lets Gemini use Google Search for current facts (may need a billing-enabled key)") {
                    Switch(s.grounding, { vm.setGrounding(it) })
                }
                Text("Local LLM (Ollama / llama.cpp)", color = Color.White, style = MaterialTheme.typography.titleMedium)
                Row2(Icons.Rounded.Memory, "Use Local LLM", "Replies come from your own server instead of Gemini. Also used automatically when no Gemini key is saved.") {
                    Switch(s.localLlmEnabled, { vm.setLocalLlmEnabled(it) })
                }
                OutlinedTextField(llmUrl, { llmUrl = it }, singleLine = true, modifier = Modifier.fillMaxWidth(), colors = evaFieldColors(), label = { Text("Endpoint") })
                OutlinedTextField(llmModel, { llmModel = it }, singleLine = true, modifier = Modifier.fillMaxWidth(), colors = evaFieldColors(), label = { Text("Local model name") })
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("llama3.2", "qwen2.5:3b", "gemma2:2b").forEach { m ->
                        AssistChip({ llmModel = m }, { Text(m, style = MaterialTheme.typography.labelMedium) })
                    }
                }
                DarkButton("Save Local LLM", { vm.saveLocalLlm(llmUrl, llmModel) })
                DarkButton("Test Local LLM", { vm.testLocalLlm(llmUrl, llmModel) })
                local?.let {
                    Text(it.text, color = when (it.ok) { true -> Color(0xFF69F0AE); false -> Color(0xFFFFB4C8); null -> EvaColors.TextDim }, style = MaterialTheme.typography.bodySmall)
                }
                Text(
                    "127.0.0.1 is this phone, e.g. Ollama (port 11434) or llama.cpp's llama-server (usually http://127.0.0.1:8080) running in Termux. " +
                        "EVA tries Ollama's API first, then the OpenAI-compatible one. Plain http:// is allowed only for 127.0.0.1, localhost and 10.0.2.2. " +
                        "EVA gives local models the same rule — reply strictly in your language with a [[LANG:xx-XX]] tag — but small models follow it less reliably than Gemini.",
                    color = EvaColors.TextFaint, style = MaterialTheme.typography.bodySmall
                )
                Text(
                    "Your key is encrypted with an Android Keystore key on this device and sent only to Google's Gemini API over HTTPS. " +
                        "It is not in the app's source code. For a shared or published app, put the key on a backend proxy instead of the device.",
                    color = EvaColors.TextFaint, style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

private val langOptions = listOf(
    "auto" to "Auto-Detect", "en-IN" to "English", "hi-IN" to "Hindi", "mr-IN" to "Marathi",
    "pa-IN" to "Punjabi", "gu-IN" to "Gujarati", "ru-RU" to "Russian", "es-ES" to "Spanish"
)

@Composable
fun LanguageScreen(current: String, onSelect: (String) -> Unit, onBack: () -> Unit) {
    EvaScreen {
        Column(Modifier.fillMaxSize()) {
            TopBar("Language", onBack)
            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "EVA understands your language automatically and answers in it — you never have to pick one. " +
                        "If your phone's speech recognizer struggles to hear a particular language, you can give it a hint below. " +
                        "Replies are always in the language you speak.",
                    color = EvaColors.TextDim, style = MaterialTheme.typography.bodyMedium
                )
                langOptions.forEach { (tag, label) ->
                    Row2(if (current == tag) Icons.Rounded.RadioButtonChecked else Icons.Rounded.RadioButtonUnchecked, label, if (tag == "auto") "Recommended — detects the language you speak" else "Speech recognition hint: $tag", { onSelect(tag) })
                }
            }
        }
    }
}

@Composable
fun AboutScreen(onBack: () -> Unit) {
    EvaScreen {
        Column(Modifier.fillMaxSize()) {
            TopBar("About EVA", onBack)
            Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                GlowMicOrb(Modifier.fillMaxWidth(0.5f).aspectRatio(1f))
                Text("EVA AI Personal Assistant", style = MaterialTheme.typography.headlineMedium, color = Color.White)
                Text("Version 3.6.0", color = EvaColors.TextDim)
                Text(
                    "Powered by Google Gemini, optional Local LLM, and offline Vosk + Hardware AEC wake-word engine. Weather: Open-Meteo. Currency: Frankfurter (ECB). News: Google News RSS.\n\n" +
                        "Privacy: chats, notes and reminders stay on this phone. Text you send to EVA goes to Google's Gemini API to get a reply; wake-word audio runs 100% on-device when Vosk is installed.",
                    color = EvaColors.TextDim, style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }
}
