package com.eva.ai.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.eva.ai.ui.components.*
import com.eva.ai.ui.theme.EvaColors
import com.eva.ai.vm.AssistantUi
import com.eva.ai.vm.VoiceState

@Composable
fun VoiceScreen(
    ui: AssistantUi, online: Boolean, modelName: String, autoStart: Boolean,
    onEnter: () -> Unit, onLeave: () -> Unit, onMic: () -> Unit,
    onSettings: () -> Unit, onChat: () -> Unit, onNewChat: () -> Unit, onClose: () -> Unit,
    onConfirm: () -> Unit, onCancelAction: () -> Unit
) {
    val ctx = LocalContext.current
    var permissionDenied by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionDenied = !granted
        if (granted) onMic()
    }
    fun micWithPermission() {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) onMic()
        else launcher.launch(Manifest.permission.RECORD_AUDIO)
    }
    DisposableEffect(Unit) { onEnter(); onDispose { onLeave() } }
    LaunchedEffect(autoStart) {
        if (autoStart && ui.voice == VoiceState.Idle) micWithPermission()
    }

    EvaScreen(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color(0xFF1A0838), Color(0xFF0B0418), EvaColors.Black))) {
        Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                CircleIconButton(Icons.Rounded.Settings, "Settings", onSettings, 40.dp)
                Spacer(Modifier.weight(1f))
                StatusPill(if (online) "EVA · $modelName" else "Offline · basic commands")
                Spacer(Modifier.weight(1f))
                CircleIconButton(Icons.Rounded.AddComment, "New conversation", onNewChat, 40.dp)
            }
            Spacer(Modifier.weight(0.6f))
            VoiceOrb(ui.voice, ui.level, Modifier.fillMaxWidth(0.82f))
            Spacer(Modifier.height(10.dp))
            Text(
                when (ui.voice) { VoiceState.Listening -> "Listening…"; VoiceState.Thinking -> "Thinking…"; VoiceState.Speaking -> "Speaking — tap mic to interrupt"; VoiceState.Idle -> "Tap the mic to talk" },
                color = EvaColors.TextFaint, style = MaterialTheme.typography.bodySmall
            )
            Spacer(Modifier.weight(0.4f))
            val lastUser = ui.messages.lastOrNull { it.role == "user" }?.text.orEmpty()
            val text = buildAnnotatedString {
                when {
                    ui.partial.isNotBlank() -> withStyle(SpanStyle(color = EvaColors.Purple)) { append(ui.partial) }
                    ui.voice == VoiceState.Speaking || ui.lastReply.isNotBlank() && ui.voice == VoiceState.Idle -> withStyle(SpanStyle(color = Color.White)) { append(ui.lastReply.take(220)) }
                    lastUser.isNotBlank() && ui.voice == VoiceState.Thinking -> withStyle(SpanStyle(color = Color.White)) { append(lastUser) }
                    else -> { withStyle(SpanStyle(color = Color.White)) { append("Ask me anything.\n") }; withStyle(SpanStyle(color = EvaColors.Purple)) { append("Say it in any language.") } }
                }
            }
            Text(text, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center, maxLines = 6, modifier = Modifier.padding(horizontal = 8.dp))
            val msg = if (permissionDenied) "Microphone permission is off. Enable it in system settings to talk to EVA." else ui.notice
            if (msg != null) Text(msg, color = Color(0xFFFFB4C8), style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp))
            Spacer(Modifier.weight(0.5f))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                CircleIconButton(Icons.Rounded.Chat, "Text conversation", onChat, 48.dp)
                Spacer(Modifier.weight(1f))
                MicButton(ui.voice, ::micWithPermission)
                Spacer(Modifier.weight(1f))
                CircleIconButton(Icons.Rounded.Close, "Close", onClose, 48.dp)
            }
            Spacer(Modifier.height(8.dp))
        }
    }
    ui.pending?.let { p -> ConfirmDialog(p.label, onConfirm, onCancelAction) }
}

@Composable
fun ConfirmDialog(label: String, onConfirm: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel, containerColor = EvaColors.Deep,
        title = { Text("Confirm action", color = Color.White) },
        text = { Text(label, color = EvaColors.TextDim) },
        confirmButton = { TextButton(onConfirm) { Text("Allow") } },
        dismissButton = { TextButton(onCancel) { Text("Cancel") } }
    )
}
