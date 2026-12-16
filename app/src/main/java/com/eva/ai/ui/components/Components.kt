package com.eva.ai.ui.components

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.eva.ai.ui.theme.EvaColors
import com.eva.ai.vm.VoiceState
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

fun Modifier.glass(radius: Dp = 22.dp, strong: Boolean = false): Modifier =
    this.clip(RoundedCornerShape(radius))
        .background(if (strong) EvaColors.GlassStrong else EvaColors.Glass)
        .border(1.dp, EvaColors.Border, RoundedCornerShape(radius))

@Composable
fun EvaScreen(brush: Brush = EvaColors.ScreenBg, content: @Composable BoxScope.() -> Unit) {
    Box(Modifier.fillMaxSize().background(brush).statusBarsPadding().navigationBarsPadding(), content = content)
}

@Composable
fun CircleIconButton(icon: ImageVector, desc: String, onClick: () -> Unit, size: Dp = 44.dp, modifier: Modifier = Modifier) {
    Box(
        modifier.size(size).glass(size / 2, strong = true).clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) { Icon(icon, desc, tint = Color.White, modifier = Modifier.size(size * 0.45f)) }
}

@Composable
fun GradientButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Box(
        modifier.fillMaxWidth().height(52.dp).clip(RoundedCornerShape(26.dp))
            .background(if (enabled) EvaColors.CtaBrush else Brush.horizontalGradient(listOf(Color(0xFF3B2A55), Color(0xFF3B2A55))))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) { Text(text, color = Color.White, style = MaterialTheme.typography.labelLarge.copy(fontSize = 16.sp)) }
}

@Composable
fun DarkButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier.fillMaxWidth().height(52.dp).clip(RoundedCornerShape(26.dp)).background(Color(0xFF2B2238)).clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) { Text(text, color = Color.White, style = MaterialTheme.typography.labelLarge.copy(fontSize = 16.sp)) }
}

@Composable
fun TopBar(title: String, onBack: () -> Unit, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        CircleIconButton(Icons.Rounded.ArrowBack, "Back", onBack)
        Spacer(Modifier.width(12.dp))
        Text(title, style = MaterialTheme.typography.titleLarge, color = Color.White, modifier = Modifier.weight(1f), maxLines = 1)
        trailing()
    }
}

@Composable
fun StatusPill(text: String, modifier: Modifier = Modifier) {
    Box(modifier.glass(14.dp, strong = true).padding(horizontal = 12.dp, vertical = 5.dp)) {
        Text(text, color = Color.White, style = MaterialTheme.typography.labelMedium)
    }
}

/** Static glowing mic orb used on the onboarding screen (blue → magenta ring, white mic). */
@Composable
fun GlowMicOrb(modifier: Modifier = Modifier) {
    val t = rememberInfiniteTransition(label = "glow")
    val glow by t.animateFloat(0.85f, 1f, infiniteRepeatable(tween(2200, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "g")
    Box(modifier, contentAlignment = Alignment.Center) {
        Box(
            Modifier.fillMaxSize().drawBehind {
                drawCircle(Brush.radialGradient(listOf(EvaColors.Purple.copy(alpha = 0.45f * glow), Color.Transparent)), radius = size.minDimension * 0.62f)
                val r = size.minDimension * 0.42f
                drawCircle(Brush.sweepGradient(listOf(Color(0xFF3B82F6), EvaColors.Purple, EvaColors.Pink, Color(0xFFFF4DA6), EvaColors.Purple, Color(0xFF3B82F6))), radius = r, style = Stroke(r * 0.12f))
                drawCircle(Brush.radialGradient(listOf(Color(0xFF3A1FD8), Color(0xFF2A0F7A), Color(0xFF14083A)), radius = r), radius = r * 0.93f)
            }
        )
        Icon(Icons.Rounded.Mic, null, tint = Color(0xFFF4EEFF), modifier = Modifier.fillMaxSize(0.4f))
    }
}

/** Animated swirl orb + waveform used on the voice screen. Reacts to listening / thinking / speaking. */
@Composable
fun VoiceOrb(state: VoiceState, level: Float, modifier: Modifier = Modifier) {
    val t = rememberInfiniteTransition(label = "orb")
    val spin by t.animateFloat(0f, 360f, infiniteRepeatable(tween(if (state == VoiceState.Thinking) 3500 else 11000, easing = LinearEasing)), label = "spin")
    val breathe by t.animateFloat(0.97f, 1.03f, infiniteRepeatable(tween(1600, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "breathe")
    val phase by t.animateFloat(0f, (2 * PI).toFloat(), infiniteRepeatable(tween(if (state == VoiceState.Speaking) 700 else 1400, easing = LinearEasing)), label = "phase")
    val amp = when (state) {
        VoiceState.Idle -> 0.12f
        VoiceState.Listening -> 0.2f + level * 0.8f
        VoiceState.Thinking -> 0.28f
        VoiceState.Speaking -> 0.7f
    }
    val animAmp by animateFloatAsState(amp, tween(120), label = "amp")

    Canvas(modifier.aspectRatio(1f)) {
        val c = center
        val r = size.minDimension / 2f * 0.82f * breathe
        drawCircle(Brush.radialGradient(listOf(EvaColors.Purple.copy(alpha = 0.5f), Color.Transparent), center = c, radius = r * 1.45f), radius = r * 1.45f, center = c)
        drawCircle(Brush.radialGradient(listOf(Color(0xFF1A0838), Color(0xFF0A0418)), center = c, radius = r), radius = r, center = c)
        for (i in 0 until 6) {
            rotate(spin * (if (i % 2 == 0) 1f else -0.7f) + i * 30f, c) {
                drawOval(
                    brush = Brush.sweepGradient(
                        listOf(Color.Transparent, EvaColors.Purple.copy(alpha = 0.9f), EvaColors.Pink.copy(alpha = 0.8f), Color.Transparent, Color.Transparent),
                        center = c
                    ),
                    topLeft = Offset(c.x - r * (0.95f - i * 0.06f), c.y - r * (0.42f + i * 0.07f)),
                    size = Size(2 * r * (0.95f - i * 0.06f), 2 * r * (0.42f + i * 0.07f)),
                    style = Stroke(width = r * (0.07f - i * 0.006f), cap = StrokeCap.Round)
                )
            }
        }
        drawCircle(Brush.sweepGradient(listOf(EvaColors.Violet, EvaColors.Pink, EvaColors.Purple, EvaColors.Violet), center = c), radius = r, center = c, style = Stroke(r * 0.025f))
        // waveform
        val bars = 17; val bw = r * 0.055f; val gap = r * 0.045f
        val total = bars * bw + (bars - 1) * gap
        for (i in 0 until bars) {
            val envelope = 1f - abs(i - bars / 2f) / (bars / 2f) * 0.75f
            val h = (r * 0.12f + r * 0.5f * animAmp * envelope * (0.35f + 0.65f * abs(sin(phase + i * 0.55f))))
            val x = c.x - total / 2f + i * (bw + gap)
            drawRoundRect(
                Brush.verticalGradient(listOf(Color.White, EvaColors.Pink), startY = c.y - h / 2, endY = c.y + h / 2),
                topLeft = Offset(x, c.y - h / 2), size = Size(bw, h), cornerRadius = CornerRadius(bw / 2)
            )
        }
    }
}

@Composable
fun MicButton(state: VoiceState, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val t = rememberInfiniteTransition(label = "mic")
    val ring by t.animateFloat(1f, 1.28f, infiniteRepeatable(tween(1200), RepeatMode.Restart), label = "ring")
    val active = state == VoiceState.Listening
    Box(modifier.size(96.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.size(96.dp).drawBehind {
            drawCircle(Color.White.copy(alpha = 0.10f), radius = size.minDimension / 2f * (if (active) ring else 1f), style = Stroke(1.5.dp.toPx()))
            drawCircle(Color.White.copy(alpha = 0.05f), radius = size.minDimension / 2f * 0.92f)
        })
        Box(
            Modifier.size(62.dp).clip(CircleShape)
                .background(if (active) EvaColors.CtaBrush else Brush.verticalGradient(listOf(Color(0xFF4B2D7F), Color(0xFF2E1A52))))
                .border(1.dp, EvaColors.Border, CircleShape).clickable(onClick = onClick),
            contentAlignment = Alignment.Center
        ) { Icon(Icons.Rounded.Mic, "Microphone", tint = Color.White, modifier = Modifier.size(28.dp)) }
    }
}

@Composable
fun SectionHeader(title: String, action: String? = null, onAction: () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = Color.White, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        if (action != null) Text(action, color = EvaColors.TextDim, style = MaterialTheme.typography.bodySmall, modifier = Modifier.clickable(onClick = onAction))
    }
}

@Composable
fun BoldLabel(text: String) = Text(text, color = Color.White, fontWeight = FontWeight.SemiBold)
