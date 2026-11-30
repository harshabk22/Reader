package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.example.domain.model.ThemeMode

@Immutable
data class SafetyColors(
    val safe: Color,
    val onSafe: Color,
    val safeContainer: Color,
    val onSafeContainer: Color,
    val shield: Color,
    val onShield: Color,
    val shieldContainer: Color,
    val onShieldContainer: Color,
    val telemetry: Color,
    val onTelemetry: Color,
    val telemetryContainer: Color,
    val onTelemetryContainer: Color,
    val alert: Color,
    val onAlert: Color,
    val alertContainer: Color,
    val onAlertContainer: Color
)

private val LightSafetyColors = SafetyColors(
    safe = EmeraldLight,
    onSafe = OnEmeraldLight,
    safeContainer = EmeraldContainerLight,
    onSafeContainer = OnEmeraldContainerLight,
    shield = AmberLight,
    onShield = OnAmberLight,
    shieldContainer = AmberContainerLight,
    onShieldContainer = OnAmberContainerLight,
    telemetry = CobaltLight,
    onTelemetry = OnCobaltLight,
    telemetryContainer = CobaltContainerLight,
    onTelemetryContainer = OnCobaltContainerLight,
    alert = CoralLight,
    onAlert = OnCoralLight,
    alertContainer = CoralContainerLight,
    onAlertContainer = OnCoralContainerLight
)

private val DarkSafetyColors = SafetyColors(
    safe = EmeraldDark,
    onSafe = OnEmeraldDark,
    safeContainer = EmeraldContainerDark,
    onSafeContainer = OnEmeraldContainerDark,
    shield = AmberDark,
    onShield = OnAmberDark,
    shieldContainer = AmberContainerDark,
    onShieldContainer = OnAmberContainerDark,
    telemetry = CobaltDark,
    onTelemetry = OnCobaltDark,
    telemetryContainer = CobaltContainerDark,
    onTelemetryContainer = OnCobaltContainerDark,
    alert = CoralDark,
    onAlert = OnCoralDark,
    alertContainer = CoralContainerDark,
    onAlertContainer = OnCoralContainerDark
)

val LocalSafetyColors = staticCompositionLocalOf { LightSafetyColors }

private val DriveVaultLightColorScheme = lightColorScheme(
    primary = EmeraldLight,
    onPrimary = OnEmeraldLight,
    primaryContainer = EmeraldContainerLight,
    onPrimaryContainer = OnEmeraldContainerLight,
    secondary = CobaltLight,
    onSecondary = OnCobaltLight,
    secondaryContainer = CobaltContainerLight,
    onSecondaryContainer = OnCobaltContainerLight,
    tertiary = AmberLight,
    onTertiary = OnAmberLight,
    tertiaryContainer = AmberContainerLight,
    onTertiaryContainer = OnAmberContainerLight,
    error = CoralLight,
    onError = OnCoralLight,
    errorContainer = CoralContainerLight,
    onErrorContainer = OnCoralContainerLight,
    background = LightBackground,
    onBackground = LightOnBackground,
    surface = LightSurface,
    onSurface = LightOnSurface,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = LightOnSurfaceVariant,
    surfaceContainerHigh = LightSurfaceContainerHigh,
    outline = LightOutline,
    outlineVariant = LightOutlineVariant
)

private val DriveVaultDarkColorScheme = darkColorScheme(
    primary = EmeraldDark,
    onPrimary = OnEmeraldDark,
    primaryContainer = EmeraldContainerDark,
    onPrimaryContainer = OnEmeraldContainerDark,
    secondary = CobaltDark,
    onSecondary = OnCobaltDark,
    secondaryContainer = CobaltContainerDark,
    onSecondaryContainer = OnCobaltContainerDark,
    tertiary = AmberDark,
    onTertiary = OnAmberDark,
    tertiaryContainer = AmberContainerDark,
    onTertiaryContainer = OnAmberContainerDark,
    error = CoralDark,
    onError = OnCoralDark,
    errorContainer = CoralContainerDark,
    onErrorContainer = OnCoralContainerDark,
    background = DarkBackground,
    onBackground = DarkOnBackground,
    surface = DarkSurface,
    onSurface = DarkOnSurface,
    surfaceVariant = DarkSurfaceVariant,
    onSurfaceVariant = DarkOnSurfaceVariant,
    surfaceContainerHigh = DarkSurfaceContainerHigh,
    outline = DarkOutline,
    outlineVariant = DarkOutlineVariant
)

val DriveVaultShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun DriveVaultTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    content: @Composable () -> Unit
) {
    val darkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

    val colorScheme = if (darkTheme) DriveVaultDarkColorScheme else DriveVaultLightColorScheme
    val safetyColors = if (darkTheme) DarkSafetyColors else LightSafetyColors

    CompositionLocalProvider(LocalSafetyColors provides safetyColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = DriveVaultTypography,
            shapes = DriveVaultShapes,
            content = content
        )
    }
}
