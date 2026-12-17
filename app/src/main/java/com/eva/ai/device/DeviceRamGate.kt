package com.eva.ai.device

import android.app.ActivityManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.eva.ai.ui.components.DarkButton
import com.eva.ai.ui.components.EvaScreen
import com.eva.ai.ui.components.glass
import com.eva.ai.ui.theme.EvaColors
import java.util.Locale

enum class RamTier {
    UNSUPPORTED,
    TIER_6GB,
    TIER_8GB_PLUS
}

data class DeviceRamInfo(
    val totalBytes: Long,
    val availableBytes: Long,
    val tier: RamTier
) {
    val totalGb: Double get() = totalBytes / 1_000_000_000.0
    val availableGb: Double get() = availableBytes / 1_000_000_000.0

    fun formattedTotal(): String = String.format(Locale.US, "%.1f GB", totalGb)
    fun formattedAvailable(): String = String.format(Locale.US, "%.1f GB", availableGb)
}

/**
 * Mandatory physical RAM gate for EVA AI.
 * Uses ActivityManager.MemoryInfo.totalMem (real physical RAM only, never virtual/swap RAM).
 */
object DeviceRamGate {
    const val MIN_6GB_BYTES: Long = 5_200_000_000L
    const val MIN_8GB_BYTES: Long = 7_200_000_000L

    fun inspect(context: Context): DeviceRamInfo {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val total = memInfo.totalMem
        val tier = when {
            total < MIN_6GB_BYTES -> RamTier.UNSUPPORTED
            total < MIN_8GB_BYTES -> RamTier.TIER_6GB
            else -> RamTier.TIER_8GB_PLUS
        }
        return DeviceRamInfo(
            totalBytes = total,
            availableBytes = memInfo.availMem,
            tier = tier
        )
    }

    fun currentAvailableBytes(context: Context): Long {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        return memInfo.availMem
    }

    fun isSupported(context: Context): Boolean = inspect(context).tier != RamTier.UNSUPPORTED

    fun supportsGemma4B(tier: RamTier): Boolean = tier == RamTier.TIER_8GB_PLUS
}

/**
 * Hard-block screen rendered when physical RAM is below 5.2 GB (< 6 GB hardware class).
 * Prevents launching the main EVA UI or any MediaPipe native runtime.
 */
@Composable
fun UnsupportedRamScreen(
    ramInfo: DeviceRamInfo,
    onExit: () -> Unit
) {
    EvaScreen {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .glass(22.dp, strong = true)
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Memory,
                    contentDescription = "Physical RAM requirement",
                    tint = Color(0xFFFF8A80),
                    modifier = Modifier.size(52.dp)
                )
                Text(
                    text = "6 GB+ Physical RAM Required",
                    color = Color.White,
                    style = MaterialTheme.typography.headlineMedium,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = "Detected physical RAM: ${ramInfo.formattedTotal()}",
                    color = Color(0xFFFFB4C8),
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = "EVA AI requires at least 6 GB of real physical RAM (5.2 GB+ usable hardware memory) to safely run on-device MediaPipe Smart Memory, Hand Gestures, and Offline Gemma AI. Virtual RAM expansion is not supported.",
                    color = EvaColors.TextDim,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(6.dp))
                DarkButton(text = "Exit EVA AI", onClick = onExit)
            }
        }
    }
}
