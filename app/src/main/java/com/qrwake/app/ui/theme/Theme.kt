package com.qrwake.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val QRWakeDarkColors = darkColorScheme(
    primary = CoralOrange,
    onPrimary = TextPrimary,
    primaryContainer = CoralContainer,
    onPrimaryContainer = OnCoralContainer,
    secondary = ElectricCyan,
    onSecondary = MidnightNavy,
    secondaryContainer = CyanContainer,
    onSecondaryContainer = OnCyanContainer,
    tertiary = Emerald,
    onTertiary = MidnightNavy,
    tertiaryContainer = EmeraldContainer,
    onTertiaryContainer = OnEmeraldContainer,
    background = MidnightNavy,
    onBackground = TextPrimary,
    surface = SurfaceNavy,
    onSurface = TextPrimary,
    surfaceVariant = ElevatedSurface,
    onSurfaceVariant = TextSecondary,
    outline = OutlineSlate,
    outlineVariant = OutlineMuted,
    error = Crimson,
    onError = TextPrimary,
    errorContainer = CrimsonContainer,
    onErrorContainer = OnCrimsonContainer,
    scrim = androidx.compose.ui.graphics.Color(0xCC000000)
)

private val QRWakeTypography = Typography()

@Composable
fun QRWakeTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = QRWakeDarkColors,
        typography = QRWakeTypography,
        content = content
    )
}
