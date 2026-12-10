package com.bettermifitness.sync.platform

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable

/** Material You dynamic color is available (Android 12+). */
expect fun supportsDynamicColor(): Boolean

/** Dynamic color scheme for the current wallpaper, or null if unsupported. */
@Composable
expect fun dynamicColorSchemeOrNull(darkTheme: Boolean): ColorScheme?

/** Framework per-app language settings exist (Android 13+). */
expect fun supportsPerAppLanguage(): Boolean

/** Open system per-app language settings for this app. No-op if unsupported. */
expect fun openPerAppLanguageSettings()
