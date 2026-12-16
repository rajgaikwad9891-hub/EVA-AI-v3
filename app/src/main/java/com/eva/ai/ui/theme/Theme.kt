package com.eva.ai.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object EvaColors {
    val Black = Color(0xFF07030F)
    val Deep = Color(0xFF1B0B33)
    val Plum = Color(0xFF2A1048)
    val Purple = Color(0xFF9D4EFF)
    val Violet = Color(0xFF6D28D9)
    val Pink = Color(0xFFE040FB)
    val Blue = Color(0xFF4F46E5)
    val Glass = Color(0x14FFFFFF)
    val GlassStrong = Color(0x24FFFFFF)
    val Border = Color(0x33FFFFFF)
    val TextDim = Color(0xB3FFFFFF)
    val TextFaint = Color(0x80FFFFFF)
    val Accent = Color(0xFF7C4DFF)

    val ScreenBg = Brush.verticalGradient(listOf(Color(0xFF12061F), Black))
    val HomeBg = Brush.verticalGradient(listOf(Color(0xFF2A0F4A), Color(0xFF14072A), Black))
    val CtaBrush = Brush.horizontalGradient(listOf(Color(0xFF8B3DFF), Color(0xFFC77DFF), Color(0xFF8B3DFF)))
}

private val Serif = FontFamily.Serif

private val EvaType = Typography(
    headlineLarge = TextStyle(fontFamily = Serif, fontWeight = FontWeight.Medium, fontSize = 30.sp, lineHeight = 36.sp),
    headlineMedium = TextStyle(fontFamily = Serif, fontWeight = FontWeight.Medium, fontSize = 24.sp, lineHeight = 30.sp),
    titleLarge = TextStyle(fontFamily = Serif, fontWeight = FontWeight.Medium, fontSize = 20.sp),
    titleMedium = TextStyle(fontFamily = Serif, fontWeight = FontWeight.Medium, fontSize = 16.sp),
    bodyLarge = TextStyle(fontFamily = Serif, fontSize = 16.sp, lineHeight = 23.sp),
    bodyMedium = TextStyle(fontFamily = Serif, fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontFamily = Serif, fontSize = 12.sp, lineHeight = 16.sp),
    labelLarge = TextStyle(fontFamily = Serif, fontWeight = FontWeight.Medium, fontSize = 14.sp),
    labelMedium = TextStyle(fontFamily = Serif, fontSize = 12.sp)
)

@Composable
fun EvaTheme(content: @Composable () -> Unit) {
    // EVA is dark-only by design (matches the reference UI), regardless of system theme.
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = EvaColors.Purple, onPrimary = Color.White,
            secondary = EvaColors.Pink, background = EvaColors.Black, onBackground = Color.White,
            surface = EvaColors.Deep, onSurface = Color.White, surfaceVariant = EvaColors.Plum,
            onSurfaceVariant = EvaColors.TextDim, outline = EvaColors.Border, error = Color(0xFFFF6B8A)
        ),
        typography = EvaType,
        content = content
    )
}
