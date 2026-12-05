package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val VaaniDarkColorScheme = darkColorScheme(
    primary = SaffronAmber,
    onPrimary = MidnightCanvas,
    primaryContainer = Color(0xFF3A2910),
    onPrimaryContainer = SaffronAmber,
    secondary = ElectricCyan,
    onSecondary = MidnightCanvas,
    secondaryContainer = CyanMuted,
    onSecondaryContainer = Color(0xFFB8F5FC),
    tertiary = EmeraldSuccess,
    background = MidnightCanvas,
    onBackground = TextPrimaryDark,
    surface = DeepSlateSurface,
    onSurface = TextPrimaryDark,
    surfaceVariant = ElevatedSlate,
    onSurfaceVariant = TextSecondaryDark,
    outline = SubtleBorder,
    error = CoralError,
    onError = MidnightCanvas
)

private val VaaniLightColorScheme = lightColorScheme(
    primary = DeepAmberLight,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFE5C2),
    onPrimaryContainer = Color(0xFF3E1C00),
    secondary = DeepCyanLight,
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD0F4F9),
    onSecondaryContainer = Color(0xFF002D35),
    background = WarmIvoryCanvas,
    onBackground = TextPrimaryLight,
    surface = CrispWhiteSurface,
    onSurface = TextPrimaryLight,
    surfaceVariant = SoftSlateContainer,
    onSurfaceVariant = TextSecondaryLight,
    outline = Color(0xFFD0D8EA),
    error = Color(0xFFBA1A1A),
    onError = Color.White
)

@Composable
fun VaaniAiTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme || isSystemInDarkTheme()) {
        VaaniDarkColorScheme
    } else {
        VaaniLightColorScheme
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = VaaniTypography,
        content = content
    )
}
