package com.personal.pixelagent.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

private val Paper = lightColorScheme(
    primary = Color(0xFF136453),
    onPrimary = Color(0xFFF9FFF7),
    primaryContainer = Color(0xFFE6EFE7),
    onPrimaryContainer = Color(0xFF1A302C),
    secondary = Color(0xFF42695A),
    secondaryContainer = Color(0xFFE6EFE7),
    onSecondaryContainer = Color(0xFF136453),
    tertiary = Color(0xFF90431F),
    tertiaryContainer = Color(0xFFFAE7DA),
    onTertiaryContainer = Color(0xFF90431F),
    background = Color(0xFFFCFAF5),
    onBackground = Color(0xFF1A302C),
    surface = Color(0xFFFCFAF5),
    surfaceContainerLow = Color(0xFFF3F3EC),
    surfaceContainer = Color(0xFFEEEFE8),
    surfaceContainerHigh = Color(0xFFE6EFE7),
    surfaceVariant = Color(0xFFE6EFE7),
    onSurface = Color(0xFF1A302C),
    onSurfaceVariant = Color(0xFF576961),
    outline = Color(0xFF78877F),
    outlineVariant = Color(0xFFDEDFD6)
)

private val Night = darkColorScheme(
    primary = Color(0xFFAFF0CF),
    onPrimary = Color(0xFF103B34),
    primaryContainer = Color(0xFF254139),
    onPrimaryContainer = Color(0xFFF2F4E9),
    secondary = Color(0xFFACCBC0),
    secondaryContainer = Color(0xFF254139),
    onSecondaryContainer = Color(0xFFAFF0CF),
    tertiary = Color(0xFFFFC19E),
    tertiaryContainer = Color(0xFF4E3023),
    onTertiaryContainer = Color(0xFFFFC19E),
    background = Color(0xFF152321),
    onBackground = Color(0xFFF2F4E9),
    surface = Color(0xFF152321),
    surfaceContainerLow = Color(0xFF1C2E2B),
    surfaceContainer = Color(0xFF213631),
    surfaceContainerHigh = Color(0xFF254139),
    surfaceVariant = Color(0xFF254139),
    onSurface = Color(0xFFF2F4E9),
    onSurfaceVariant = Color(0xFFAEBFB8),
    outline = Color(0xFF899F95),
    outlineVariant = Color(0xFF364740)
)

private val JoanType = Typography(
    headlineLarge = TextStyle(fontFamily = FontFamily.Serif, fontSize = 32.sp, lineHeight = 39.sp, letterSpacing = (-0.85).sp),
    headlineSmall = TextStyle(fontFamily = FontFamily.Serif, fontSize = 25.sp, lineHeight = 32.sp, letterSpacing = (-0.5).sp),
    titleMedium = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 22.sp),
    titleSmall = TextStyle(fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 23.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontSize = 13.sp, lineHeight = 18.sp),
    labelLarge = TextStyle(fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp),
    labelMedium = TextStyle(fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp),
    labelSmall = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 1.15.sp)
)

@Composable
fun JoanTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) Night else Paper,
        typography = JoanType,
        content = content
    )
}
