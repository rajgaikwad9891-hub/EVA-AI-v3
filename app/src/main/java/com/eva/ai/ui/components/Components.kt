package com.eva.ai.ui.components

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronLeft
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.eva.ai.ui.theme.EvaColors
import com.eva.ai.vm.VoiceState
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

fun Modifier.glass(radius: Dp = 20.dp, strong: Boolean = false): Modifier =
    this.clip(RoundedCornerShape(radius))
        .background(if (strong) EvaColors.GlassStrong else EvaColors.Glass)
        .border(1.dp, EvaColors.GlassBorderBrush, RoundedCornerShape(radius))

@Composable
fun EvaScreen(brush: Brush = EvaColors.ScreenBg, content: @Composable BoxScope.() -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(brush)
            .drawBehind {
                // Soft cosmic nebula glows matching the reference UI backdrop
                drawCircle(
                    brush = Brush.radialGradient(
                        listOf(Color(0x3643B8FF), Color.Transparent),
                        center = Offset(size.width * 0.12f, size.height * 0.14f),
                        radius = size.width * 0.72f
                    ),
                    radius = size.width * 0.72f,
                    center = Offset(size.width * 0.12f, size.height * 0.14f)
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        listOf(Color(0x3D8F4BFF), Color.Transparent),
                        center = Offset(size.width * 0.90f, size.height * 0.42f),
                        radius = size.width * 0.78f
                    ),
                    radius = size.width * 0.78f,
                    center = Offset(size.width * 0.90f, size.height * 0.42f)
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        listOf(Color(0x305845FF), Color.Transparent),
                        center = Offset(size.width * 0.50f, size.height * 0.92f),
                        radius = size.width * 0.85f
                    ),
                    radius = size.width * 0.85f,
                    center = Offset(size.width * 0.50f, size.height * 0.92f)
                )
            }
            .statusBarsPadding()
            .navigationBarsPadding(),
        content = content
    )
}

@Composable
fun CircleIconButton(icon: ImageVector, desc: String, onClick: () -> Unit, size: Dp = 42.dp, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .background(Color(0x26FFFFFF))
            .border(1.dp, EvaColors.GlassBorderBrush, CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) { Icon(icon, desc, tint = Color.White, modifier = Modifier.size(size * 0.48f)) }
}

@Composable
fun GradientButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    Box(
        modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(RoundedCornerShape(26.dp))
            .background(if (enabled) EvaColors.CtaBrush else Brush.horizontalGradient(listOf(Color(0xFF2B2F52), Color(0xFF2B2F52))))
            .border(1.dp, Color(0x40FFFFFF), RoundedCornerShape(26.dp))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) { Text(text, color = Color.White, style = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp)) }
}

@Composable
fun DarkButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .height(52.dp)
            .glass(26.dp, strong = false)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) { Text(text, color = Color.White, style = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp)) }
}

@Composable
fun TopBar(title: String, onBack: () -> Unit, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CircleIconButton(Icons.Rounded.ChevronLeft, "Back", onBack, 40.dp)
        Spacer(Modifier.width(12.dp))
        Text(title, style = MaterialTheme.typography.titleLarge, color = Color.White, modifier = Modifier.weight(1f), maxLines = 1)
        trailing()
    }
}

@Composable
fun StatusPill(text: String, modifier: Modifier = Modifier) {
    Box(modifier.glass(16.dp, strong = true).padding(horizontal = 12.dp, vertical = 5.dp)) {
        Text(text, color = Color.White, style = MaterialTheme.typography.labelMedium)
    }
}

/** Static glowing mic orb used on the onboarding screen. */
@Composable
fun GlowMicOrb(modifier: Modifier = Modifier) {
    val t = rememberInfiniteTransition(label = "glow")
    val glow by t.animateFloat(0.85f, 1f, infiniteRepeatable(tween(2200, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "g")
    Box(modifier, contentAlignment = Alignment.Center) {
        Box(
            Modifier.fillMaxSize().drawBehind {
                drawCircle(Brush.radialGradient(listOf(EvaColors.Cyan.copy(alpha = 0.35f * glow), Color.Transparent)), radius = size.minDimension * 0.62f)
                val r = size.minDimension * 0.42f
                drawCircle(
                    Brush.sweepGradient(listOf(EvaColors.Cyan, EvaColors.Blue, EvaColors.Purple, EvaColors.Pink, EvaColors.Cyan)),
                    radius = r, style = Stroke(r * 0.11f)
                )
                drawCircle(
                    Brush.radialGradient(listOf(Color(0xFF4267FF), Color(0xFF28207A), Color(0xFF14133D)), radius = r),
                    radius = r * 0.93f
                )
            }
        )
        Icon(Icons.Rounded.Mic, null, tint = Color.White, modifier = Modifier.fillMaxSize(0.38f))
    }
}

/** Luminous 3D cyan-to-violet glass sphere with flowing translucent neon sine-wave ribbons. */
@Composable
fun VoiceOrb(state: VoiceState, level: Float, modifier: Modifier = Modifier) {
    val t = rememberInfiniteTransition(label = "orb")
    val phase by t.animateFloat(
        0f, (2 * PI).toFloat(),
        infiniteRepeatable(tween(if (state == VoiceState.Thinking) 1200 else 2800, easing = LinearEasing)),
        label = "phase"
    )
    val breathe by t.animateFloat(
        0.97f, 1.03f,
        infiniteRepeatable(tween(2000, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "breathe"
    )
    val targetAmp = when (state) {
        VoiceState.Idle -> 0.22f
        VoiceState.Listening -> 0.38f + level.coerceIn(0f, 1f) * 0.62f
        VoiceState.Thinking -> 0.45f
        VoiceState.Speaking -> 0.80f
    }
    val animAmp by animateFloatAsState(targetAmp, tween(140), label = "amp")

    Canvas(modifier.aspectRatio(1f)) {
        val c = center
        val r = size.minDimension / 2f * 0.78f * breathe

        // Outer luminous cyan (top-left) + magenta-violet (bottom-right) atmospheric aura
        drawCircle(
            brush = Brush.radialGradient(
                listOf(Color(0x5538D9FF), Color.Transparent),
                center = Offset(c.x - r * 0.28f, c.y - r * 0.24f),
                radius = r * 1.32f
            ),
            radius = r * 1.32f,
            center = Offset(c.x - r * 0.28f, c.y - r * 0.24f)
        )
        drawCircle(
            brush = Brush.radialGradient(
                listOf(Color(0x66C04BFF), Color.Transparent),
                center = Offset(c.x + r * 0.28f, c.y + r * 0.28f),
                radius = r * 1.32f
            ),
            radius = r * 1.32f,
            center = Offset(c.x + r * 0.28f, c.y + r * 0.28f)
        )

        // Core translucent 3D glass sphere gradient
        drawCircle(
            brush = Brush.linearGradient(
                colors = listOf(
                    Color(0xFF47E3FF),
                    Color(0xFF3E7BFA),
                    Color(0xFF5D46E8),
                    Color(0xFFB54CFF),
                    Color(0xFFE06CFF)
                ),
                start = Offset(c.x - r, c.y - r),
                end = Offset(c.x + r, c.y + r)
            ),
            radius = r,
            center = c
        )

        // Inner depth shading for 3D glass dome look
        drawCircle(
            brush = Brush.radialGradient(
                colorStops = arrayOf(
                    0.0f to Color(0x30101A48),
                    0.58f to Color(0x48141E54),
                    0.85f to Color(0x208860FF),
                    1.0f to Color(0x88E4F7FF)
                ),
                center = Offset(c.x + r * 0.05f, c.y + r * 0.08f),
                radius = r
            ),
            radius = r,
            center = c
        )

        // Top-left specular glass highlight
        drawCircle(
            brush = Brush.radialGradient(
                listOf(Color(0x80C8F8FF), Color(0x2068D8FF), Color.Transparent),
                center = Offset(c.x - r * 0.36f, c.y - r * 0.42f),
                radius = r * 0.62f
            ),
            radius = r * 0.62f,
            center = Offset(c.x - r * 0.36f, c.y - r * 0.42f)
        )

        // Flowing translucent horizontal wave ribbons extending slightly across the orb
        val waveCount = 7
        val spanStart = c.x - r * 1.22f
        val spanEnd = c.x + r * 1.22f
        val steps = 48
        for (w in 0 until waveCount) {
            val frac = w / (waveCount - 1f)
            val path = Path()
            val freq = 1.65f + w * 0.14f
            val localPhase = phase + w * 0.45f
            val ampY = r * (0.14f + 0.20f * animAmp) * (0.65f + 0.35f * sin(w * 0.9f))
            for (s in 0..steps) {
                val u = s / steps.toFloat()
                val x = spanStart + (spanEnd - spanStart) * u
                val envelope = sin(u * PI).toFloat().let { it * it }
                val y = c.y + sin(u * PI.toFloat() * 2f * freq + localPhase) * ampY * envelope +
                    cos(u * PI.toFloat() * 3f - localPhase * 0.7f) * (ampY * 0.25f) * envelope
                if (s == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            val waveAlpha = 0.22f + (1f - kotlin.math.abs(frac - 0.5f) * 1.4f).coerceAtLeast(0.1f) * 0.45f
            drawPath(
                path = path,
                brush = Brush.horizontalGradient(
                    listOf(
                        Color.Transparent,
                        EvaColors.Cyan.copy(alpha = waveAlpha),
                        Color.White.copy(alpha = waveAlpha * 0.9f),
                        EvaColors.Pink.copy(alpha = waveAlpha),
                        Color.Transparent
                    ),
                    startX = spanStart,
                    endX = spanEnd
                ),
                style = Stroke(width = (1.6f + (w % 3) * 0.8f).dp.toPx(), cap = StrokeCap.Round)
            )
        }

        // Crisp luminous glass rim
        val orbClip = Path().apply { addOval(androidx.compose.ui.geometry.Rect(c - Offset(r, r), androidx.compose.ui.geometry.Size(r * 2, r * 2))) }
        clipPath(orbClip) {
            drawCircle(
                brush = Brush.linearGradient(
                    listOf(Color(0xAAE2FAFF), Color(0x406E8BFF), Color(0xCCE88BFF)),
                    start = Offset(c.x - r, c.y - r),
                    end = Offset(c.x + r, c.y + r)
                ),
                radius = r,
                center = c,
                style = Stroke(width = 2.4.dp.toPx())
            )
        }
    }
}

@Composable
fun MicButton(state: VoiceState, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val t = rememberInfiniteTransition(label = "mic")
    val ring by t.animateFloat(1f, 1.24f, infiniteRepeatable(tween(1300), RepeatMode.Restart), label = "ring")
    val active = state == VoiceState.Listening
    Box(modifier.size(92.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(92.dp).drawBehind {
                // Soft purple-cyan radiant glow halo
                drawCircle(
                    brush = Brush.radialGradient(
                        listOf(
                            (if (active) EvaColors.Cyan else EvaColors.Purple).copy(alpha = 0.45f),
                            EvaColors.Pink.copy(alpha = 0.18f),
                            Color.Transparent
                        )
                    ),
                    radius = size.minDimension * 0.62f
                )
                drawCircle(
                    color = Color.White.copy(alpha = if (active) 0.28f else 0.16f),
                    radius = size.minDimension / 2f * (if (active) ring * 0.82f else 0.88f),
                    style = Stroke(1.4.dp.toPx())
                )
            }
        )
        Box(
            Modifier
                .size(66.dp)
                .clip(CircleShape)
                .background(
                    Brush.linearGradient(
                        if (active) listOf(Color(0xFF47C8FF), Color(0xFF7B5CFF), Color(0xFFD55BFF))
                        else listOf(Color(0xFF6B54FF), Color(0xFF935CFF), Color(0xFFC56CFF))
                    )
                )
                .border(1.8.dp, Color(0x88FFFFFF), CircleShape)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Rounded.Mic, "Microphone", tint = Color.White, modifier = Modifier.size(30.dp))
        }
    }
}

@Composable
fun SectionHeader(title: String, action: String? = null, onAction: () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = Color.White, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        if (action != null) {
            Text(
                action,
                color = EvaColors.TextDim,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.clickable(onClick = onAction)
            )
        }
    }
}

@Composable
fun BoldLabel(text: String) = Text(text, color = Color.White, fontWeight = FontWeight.SemiBold)
