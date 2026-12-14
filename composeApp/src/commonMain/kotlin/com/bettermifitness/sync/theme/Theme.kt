package com.bettermifitness.sync.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.bettermifitness.sync.platform.dynamicColorSchemeOrNull

private val LightColorScheme = lightColorScheme(
    primary = BrandColors.Orange,
    onPrimary = Color.White,
    primaryContainer = Color(0xFF5C2E1C),
    onPrimaryContainer = Color(0xFFFFDBCC),
    secondary = BrandColors.Info,
    onSecondary = Color.White,
    secondaryContainer = BrandColors.InfoContainerDark,
    onSecondaryContainer = BrandColors.OnDark,
    tertiary = BrandColors.Caution,
    onTertiary = Color.White,
    tertiaryContainer = BrandColors.CautionContainerDark,
    onTertiaryContainer = Color(0xFFFFE0A3),
    background = BrandColors.NavyDeep,
    onBackground = BrandColors.OnDark,
    surface = BrandColors.NavyMid,
    onSurface = BrandColors.OnDark,
    surfaceVariant = BrandColors.NavySoft,
    onSurfaceVariant = BrandColors.OnDarkMuted,
    outline = Color(0xFF33465F),
    outlineVariant = Color(0xFF24344C),
    error = Color(0xFFEF9A9A),
    onError = Color.White,
    errorContainer = BrandColors.DangerContainerDark,
    onErrorContainer = Color(0xFFFFDAD6),
)

private val DarkColorScheme = darkColorScheme(
    primary = BrandColors.OrangeBright,
    onPrimary = BrandColors.NavyDeep,
    primaryContainer = Color(0xFF5C2E1C),
    onPrimaryContainer = Color(0xFFFFDBCC),
    secondary = Color(0xFF90CAF9),
    onSecondary = BrandColors.NavyDeep,
    secondaryContainer = BrandColors.InfoContainerDark,
    onSecondaryContainer = BrandColors.OnDark,
    tertiary = Color(0xFFFFB74D),
    onTertiary = BrandColors.NavyDeep,
    tertiaryContainer = BrandColors.CautionContainerDark,
    onTertiaryContainer = Color(0xFFFFE0A3),
    // Whoop-style dark navy surfaces — brand orange stays primary
    background = BrandColors.NavyDeep,
    onBackground = BrandColors.OnDark,
    surface = BrandColors.NavyMid,
    onSurface = BrandColors.OnDark,
    surfaceVariant = BrandColors.NavySoft,
    onSurfaceVariant = BrandColors.OnDarkMuted,
    outline = Color(0xFF33465F),
    outlineVariant = Color(0xFF24344C),
    error = Color(0xFFEF9A9A),
    onError = Color(0xFF1C1C1E),
    errorContainer = BrandColors.DangerContainerDark,
    onErrorContainer = Color(0xFFFFDAD6),
)

@Composable
fun BetterMiFitnessSyncTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit,
) {
    // Brand scheme stays the default; dynamic color is an opt-in (Android 12+).
    val dynamicScheme = if (dynamicColor) dynamicColorSchemeOrNull(darkTheme) else null
    MaterialTheme(
        colorScheme = dynamicScheme ?: if (darkTheme) DarkColorScheme else LightColorScheme,
        typography = brandTypography(),
        content = content,
    )
}
