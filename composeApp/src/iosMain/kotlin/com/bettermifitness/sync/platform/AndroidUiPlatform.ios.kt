package com.bettermifitness.sync.platform

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable

actual fun supportsDynamicColor(): Boolean = false

@Composable
actual fun dynamicColorSchemeOrNull(darkTheme: Boolean): ColorScheme? = null

actual fun supportsPerAppLanguage(): Boolean = false

actual fun openPerAppLanguageSettings() = Unit
