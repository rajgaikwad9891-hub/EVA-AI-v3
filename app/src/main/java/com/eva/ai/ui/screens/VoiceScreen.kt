package com.eva.ai.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.eva.ai.ui.components.*
import com.eva.ai.ui.theme.EvaColors
import com.eva.ai.vm.AssistantUi
import com.eva.ai.vm.VoiceState
import kotlin.math.PI
import kotlin.math.sin

@Composable
fun VoiceScreen(
    ui: AssistantUi, online: Boolean, modelName: String, autoStart: Boolean,
    onEnter: () -> Unit, onLeave: () -> Unit, onMic: () -> Unit,
    onSettings: () -> Unit, onChat: () -> Unit, onNewChat: () -> Unit, onClose: () -> Unit,
    onConfirm: () -> Unit, onCancelAction: () -> Unit, onToggleHandsFree: () -> Unit
) {
    val ctx = LocalContext.current
    val view = LocalView.current
    var permissionDenied by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionDenied = !granted
        if (granted) onMic()
    }
    fun micWithPermission() {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) onMic()
        else launcher.launch(Manifest.permission.RECORD_AUDIO)
    }
    // Keep the screen awake while actively listening, speaking, or in hands-free / car mode.
    val keepAwake = ui.handsFree || ui.carMode || ui.voice != VoiceState.Idle
    DisposableEffect(view, keepAwake) {
        view.keepScreenOn = keepAwake
        onDispose { view.keepScreenOn = false }
    }
    DisposableEffect(Unit) { onEnter(); onDispose { onLeave() } }
    LaunchedEffect(autoStart) {
        if (autoStart && ui.voice == VoiceState.Idle) micWithPermission()
    }

    EvaScreen(EvaColors.VoiceBg) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Top bar: back button | EVA AI + green Online dot | settings sliders
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                CircleIconButton(Icons.Rounded.ChevronLeft, "Back", onClose, 42.dp)
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        "EVA AI",
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(if (online) EvaColors.OnlineGreen else Color(0xFFFFB74D))
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            if (online) "Online" else "Offline · local",
                            color = EvaColors.TextDim,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
                CircleIconButton(Icons.Rounded.Tune, "Settings", onSettings, 42.dp)
            }

            Spacer(Modifier.weight(0.35f))

            // Centerpiece 3D glowing cyan-to-violet plasma glass orb
            VoiceOrb(ui.voice, ui.level, Modifier.fillMaxWidth(0.76f))

            Spacer(Modifier.height(14.dp))

            // Primary status headline ("I'm listening...")
            val headline = when (ui.voice) {
                VoiceState.Listening -> if (ui.handsFree) "I'm listening…" else "I'm listening…"
                VoiceState.Thinking -> "Thinking…"
                VoiceState.Speaking -> "Speaking…"
                VoiceState.Idle -> "Ask me anything"
            }
            Text(
                headline,
                color = Color.White,
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center
            )

            Spacer(Modifier.height(6.dp))

            // Live transcript / reply / subtitle
            val lastUser = ui.messages.lastOrNull { it.role == "user" }?.text.orEmpty()
            val subtitle = when {
                ui.partial.isNotBlank() -> ui.partial
                ui.voice == VoiceState.Speaking || (ui.lastReply.isNotBlank() && ui.voice == VoiceState.Idle) -> ui.lastReply.take(200)
                lastUser.isNotBlank() && ui.voice == VoiceState.Thinking -> lastUser
                else -> "Ask me anything"
            }
            Text(
                subtitle,
                color = if (ui.partial.isNotBlank()) EvaColors.Cyan else EvaColors.TextDim,
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 12.dp)
            )

            val msg = if (permissionDenied) "Microphone permission is off. Enable it in system settings to talk to EVA." else ui.notice?.takeIf { it != subtitle }
            if (msg != null) {
                Text(
                    msg,
                    color = Color(0xFFFFB4C8),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }

            Spacer(Modifier.weight(0.45f))

            // 3 Frosted Glass Action Cards matching the 3-card row in the reference voice screen
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                VoiceGlassCard(
                    text = if (ui.handsFree) "Hands-Free\nMode: ON" else "Hands-Free\nMode: OFF",
                    highlighted = ui.handsFree,
                    modifier = Modifier.weight(1f),
                    onClick = onToggleHandsFree
                )
                VoiceGlassCard(
                    text = "Start a\nnew voice\nchat",
                    highlighted = false,
                    modifier = Modifier.weight(1f),
                    onClick = onNewChat
                )
                VoiceGlassCard(
                    text = "Switch to\nAI Chat\nscreen",
                    highlighted = false,
                    modifier = Modifier.weight(1f),
                    onClick = onChat
                )
            }

            Spacer(Modifier.height(18.dp))

            // Bottom dock: Keyboard button + animated wave + glowing MicButton + animated wave + Close button
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CircleIconButton(Icons.Rounded.Keyboard, "Text conversation", onChat, 46.dp)
                WaveConnector(
                    active = ui.voice == VoiceState.Listening || ui.voice == VoiceState.Speaking,
                    level = ui.level,
                    modifier = Modifier.weight(1f).height(34.dp)
                )
                MicButton(ui.voice, ::micWithPermission)
                WaveConnector(
                    active = ui.voice == VoiceState.Listening || ui.voice == VoiceState.Speaking,
                    level = ui.level,
                    modifier = Modifier.weight(1f).height(34.dp)
                )
                CircleIconButton(Icons.Rounded.Close, "Close", onClose, 46.dp)
            }
            Spacer(Modifier.height(6.dp))
        }
    }
    ui.pending?.let { p -> ConfirmDialog(p.label, onConfirm, onCancelAction) }
}

@Composable
private fun VoiceGlassCard(text: String, highlighted: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier
            .height(82.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(if (highlighted) Color(0x3838D9FF) else EvaColors.Glass)
            .border(
                1.dp,
                if (highlighted) Brush.linearGradient(listOf(EvaColors.Cyan, EvaColors.Purple)) else EvaColors.GlassBorderBrush,
                RoundedCornerShape(18.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Text(
            text,
            color = if (highlighted) Color.White else EvaColors.TextDim,
            style = MaterialTheme.typography.bodySmall,
            lineHeight = 16.sp,
            fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}

@Composable
private fun WaveConnector(active: Boolean, level: Float, modifier: Modifier) {
    val t = rememberInfiniteTransition(label = "wave")
    val phase by t.animateFloat(0f, (2 * PI).toFloat(), infiniteRepeatable(tween(1200, easing = LinearEasing)), label = "wp")
    val amp by animateFloatAsState(if (active) 0.35f + level.coerceIn(0f, 1f) * 0.65f else 0.14f, tween(140), label = "wa")

    Canvas(modifier) {
        val midY = size.height / 2f
        val path = Path()
        val steps = 28
        for (i in 0..steps) {
            val u = i / steps.toFloat()
            val x = size.width * u
            val env = sin(u * PI).toFloat()
            val y = midY + sin(u * PI.toFloat() * 4f + phase) * (size.height * 0.38f * amp) * env
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(
            path = path,
            brush = Brush.horizontalGradient(listOf(Color.Transparent, EvaColors.Cyan.copy(alpha = 0.7f), EvaColors.Pink.copy(alpha = 0.85f), Color.Transparent)),
            style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round)
        )
    }
}

@Composable
fun ConfirmDialog(label: String, onConfirm: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel, containerColor = EvaColors.Deep,
        title = { Text("Confirm action", color = Color.White) },
        text = { Text(label, color = EvaColors.TextDim) },
        confirmButton = { TextButton(onConfirm) { Text("Allow", color = EvaColors.Cyan) } },
        dismissButton = { TextButton(onCancel) { Text("Cancel", color = EvaColors.TextDim) } }
    )
}
