package com.eva.ai.ui.theme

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
    val Black = Color(0xFF0A0F24)
    val Deep = Color(0xFF141B3A)
    val Plum = Color(0xFF1F1D4A)
    val Purple = Color(0xFF7B5CFF)
    val Violet = Color(0xFF6B4BFF)
    val Pink = Color(0xFFD96BFF)
    val Cyan = Color(0xFF38D9FF)
    val Blue = Color(0xFF4F6BFF)
    val OnlineGreen = Color(0xFF34E89E)

    val Glass = Color(0x19FFFFFF)
    val GlassStrong = Color(0x28FFFFFF)
    val GlassDark = Color(0x38121735)
    val Border = Color(0x36FFFFFF)
    val BorderBright = Color(0x58B4C6FF)
    val TextDim = Color(0xC8E8ECFF)
    val TextFaint = Color(0x8AC9D2F5)
    val Accent = Color(0xFF7B5CFF)

    val ScreenBg = Brush.verticalGradient(
        listOf(Color(0xFF1A2552), Color(0xFF161A42), Color(0xFF1C1647), Color(0xFF0E1330))
    )
    val HomeBg = Brush.verticalGradient(
        listOf(Color(0xFF1D2A5C), Color(0xFF191D48), Color(0xFF1E174C), Color(0xFF111638))
    )
    val VoiceBg = Brush.verticalGradient(
        listOf(Color(0xFF19285E), Color(0xFF151C48), Color(0xFF1D154A), Color(0xFF101536))
    )
    val CtaBrush = Brush.horizontalGradient(
        listOf(Color(0xFF6E4AFF), Color(0xFF9C5BFF), Color(0xFF5E7BFF))
    )
    val UserBubbleBrush = Brush.horizontalGradient(
        listOf(Color(0xFF6C4BFF), Color(0xFF8355FF))
    )
    val GlassBorderBrush = Brush.linearGradient(
        listOf(Color(0x55FFFFFF), Color(0x229C8CFF), Color(0x3A58D8FF))
    )
    val NavBarBg = Color(0x42171E46)
}

private val Sans = FontFamily.SansSerif

private val EvaType = Typography(
    headlineLarge = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Bold, fontSize = 28.sp, lineHeight = 34.sp),
    headlineMedium = TextStyle(fontFamily = Sans, fontWeight = FontWeight.SemiBold, fontSize = 22.sp, lineHeight = 28.sp),
    titleLarge = TextStyle(fontFamily = Sans, fontWeight = FontWeight.SemiBold, fontSize = 19.sp, lineHeight = 24.sp),
    titleMedium = TextStyle(fontFamily = Sans, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 22.sp),
    bodyLarge = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Normal, fontSize = 15.sp, lineHeight = 22.sp),
    bodyMedium = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Normal, fontSize = 12.sp, lineHeight = 16.sp),
    labelLarge = TextStyle(fontFamily = Sans, fontWeight = FontWeight.SemiBold, fontSize = 14.sp),
    labelMedium = TextStyle(fontFamily = Sans, fontWeight = FontWeight.Medium, fontSize = 12.sp)
)

@Composable
fun EvaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = EvaColors.Purple, onPrimary = Color.White,
            secondary = EvaColors.Cyan, background = EvaColors.Black, onBackground = Color.White,
            surface = EvaColors.Deep, onSurface = Color.White, surfaceVariant = EvaColors.Plum,
            onSurfaceVariant = EvaColors.TextDim, outline = EvaColors.Border, error = Color(0xFFFF6B8A)
        ),
        typography = EvaType,
        content = content
    )
}
