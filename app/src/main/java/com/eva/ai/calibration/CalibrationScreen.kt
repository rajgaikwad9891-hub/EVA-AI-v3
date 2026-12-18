package com.eva.ai.calibration

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings as AndroidSettings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Brightness6
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.eva.ai.data.Settings
import com.eva.ai.device.DeviceRamGate
import com.eva.ai.device.RamTier
import com.eva.ai.ui.components.EvaScreen
import com.eva.ai.ui.components.GradientButton
import com.eva.ai.ui.components.TopBar
import com.eva.ai.ui.components.glass
import com.eva.ai.ui.theme.EvaColors
import kotlinx.coroutines.launch

@Composable
fun CalibrationScreen(s: Settings, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val hud by CalibrationBus.state.collectAsState()
    val ramInfo = remember(ctx) { DeviceRamGate.inspect(ctx) }
    val deviceName = remember {
        val mfr = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        when {
            mfr.isEmpty() -> model.ifEmpty { "Android Device" }
            model.startsWith(mfr, ignoreCase = true) -> model
            else -> "${mfr.replaceFirstChar { it.uppercaseChar() }} $model"
        }
    }
    val tierLabel = remember(ramInfo) {
        when (ramInfo.tier) {
            RamTier.TIER_8GB_PLUS -> "Flagship Tier (${ramInfo.formattedTotal()} RAM)"
            RamTier.TIER_6GB -> "Standard Tier (${ramInfo.formattedTotal()} RAM)"
            RamTier.UNSUPPORTED -> "Low RAM (${ramInfo.formattedTotal()} RAM)"
        }
    }
    val hasOverlay = AndroidSettings.canDrawOverlays(ctx)

    EvaScreen {
        Column(Modifier.fillMaxSize()) {
            TopBar("5-Sense Calibration", onBack)

            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Awakening Header Card
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .glass(18.dp, strong = true)
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = EvaColors.Cyan,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = deviceName,
                                color = Color.White,
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                text = tierLabel,
                                color = EvaColors.Cyan,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }

                    if (s.calibrationSummary.isNotBlank()) {
                        Text(
                            text = "Last check: ${s.calibrationSummary}",
                            color = EvaColors.OnlineGreen,
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else {
                        Text(
                            text = "Verify EVA's Haath, Aankhen, Awaaz, Kaan & Roshni on this device in one live pass.",
                            color = EvaColors.TextDim,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }

                    if (hud.running || hud.statusLine.isNotBlank()) {
                        if (hud.running) {
                            LinearProgressIndicator(
                                progress = { hud.progressFraction.coerceIn(0f, 1f) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(RoundedCornerShape(3.dp)),
                                color = EvaColors.Cyan,
                                trackColor = Color(0x33FFFFFF)
                            )
                        }
                        if (hud.statusLine.isNotBlank()) {
                            Text(
                                text = hud.statusLine,
                                color = if (hud.cancelled) Color(0xFFFFB74D) else EvaColors.TextDim,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }

                    if (!hasOverlay && !hud.running) {
                        Text(
                            text = "Overlay permission is off — calibration will run smoothly right here inside EVA.",
                            color = EvaColors.TextFaint,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }

                // 5 Sense Cards
                hud.senses.forEach { sense ->
                    SenseRowCard(
                        sense = sense,
                        onFixClick = { openSenseSetup(ctx, sense.id) }
                    )
                }

                Spacer(Modifier.height(6.dp))
            }

            // Bottom Primary CTA / Prominent Red "Rok do" Button
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp)
            ) {
                if (hud.running) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                            .clip(RoundedCornerShape(26.dp))
                            .background(Color(0xFFEF4444))
                            .border(1.dp, Color(0x66FFFFFF), RoundedCornerShape(26.dp))
                            .clickable { CalibrationBus.requestStop() },
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Rok do",
                            color = Color.White,
                            style = MaterialTheme.typography.labelLarge.copy(fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        )
                    }
                } else {
                    GradientButton(
                        text = "Start Live Home-Screen Calibration",
                        onClick = {
                            scope.launch {
                                FiveSenseCalibrator(ctx).runLiveCalibration(goToHomeScreen = true)
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun SenseRowCard(sense: SenseResult, onFixClick: () -> Unit) {
    val clickableSetup = sense.status == SenseStatus.NEEDS_SETUP
    val cardMod = Modifier
        .fillMaxWidth()
        .glass(18.dp, strong = sense.status == SenseStatus.RUNNING)
        .let { m -> if (clickableSetup) m.clickable(onClick = onFixClick) else m }
        .padding(horizontal = 14.dp, vertical = 13.dp)

    Row(modifier = cardMod, verticalAlignment = Alignment.CenterVertically) {
        Icon(
            imageVector = senseIcon(sense.id),
            contentDescription = null,
            tint = when (sense.status) {
                SenseStatus.RUNNING -> EvaColors.Cyan
                SenseStatus.PASSED -> EvaColors.OnlineGreen
                SenseStatus.NEEDS_SETUP -> Color(0xFFFFB74D)
                SenseStatus.PENDING -> EvaColors.TextDim
            },
            modifier = Modifier.size(22.dp)
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = "${sense.id.name.lowercase().replaceFirstChar { it.uppercaseChar() }} · ${sense.hindiTitle} (${sense.title})",
                color = Color.White,
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 14.sp)
            )
            Text(
                text = sense.detail,
                color = if (clickableSetup) Color(0xFFFFD54F) else EvaColors.TextDim,
                style = MaterialTheme.typography.bodySmall
            )
            if (clickableSetup) {
                Text(
                    text = "Tap to open Android settings",
                    color = EvaColors.Cyan,
                    style = MaterialTheme.typography.labelMedium
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        when (sense.status) {
            SenseStatus.RUNNING -> CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
                color = EvaColors.Cyan
            )
            SenseStatus.PASSED -> Icon(
                Icons.Rounded.CheckCircle,
                contentDescription = "Passed",
                tint = EvaColors.OnlineGreen,
                modifier = Modifier.size(22.dp)
            )
            SenseStatus.NEEDS_SETUP -> Icon(
                Icons.Rounded.WarningAmber,
                contentDescription = "Needs setup",
                tint = Color(0xFFFFB74D),
                modifier = Modifier.size(22.dp)
            )
            SenseStatus.PENDING -> Icon(
                Icons.Rounded.RadioButtonUnchecked,
                contentDescription = "Pending",
                tint = EvaColors.TextFaint,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

private fun senseIcon(id: SenseId): ImageVector = when (id) {
    SenseId.HAATH -> Icons.Rounded.TouchApp
    SenseId.AANKHEN -> Icons.Rounded.Visibility
    SenseId.AWAAZ -> Icons.Rounded.VolumeUp
    SenseId.KAAN -> Icons.Rounded.Mic
    SenseId.ROSHNI -> Icons.Rounded.Brightness6
}

private fun openSenseSetup(ctx: Context, id: SenseId) {
    val intent = when (id) {
        SenseId.AANKHEN -> Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS)
        SenseId.AWAAZ -> Intent(AndroidSettings.ACTION_SOUND_SETTINGS)
        SenseId.ROSHNI -> Intent(AndroidSettings.ACTION_DISPLAY_SETTINGS)
        SenseId.KAAN, SenseId.HAATH -> Intent(
            AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", ctx.packageName, null)
        )
    }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        ctx.startActivity(intent)
    } catch (_: Exception) {
    }
}
