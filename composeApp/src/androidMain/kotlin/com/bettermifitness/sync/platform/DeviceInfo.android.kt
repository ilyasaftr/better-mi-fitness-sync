package com.bettermifitness.sync.platform

import android.os.Build
import java.util.Locale

actual fun diagnosticsPlatformLabel(): String {
    val manufacturer = Build.MANUFACTURER?.takeIf { it.isNotBlank() }
    val model = Build.MODEL?.takeIf { it.isNotBlank() } ?: "unknown device"
    val device = if (manufacturer != null && !model.startsWith(manufacturer, ignoreCase = true)) {
        "$manufacturer $model"
    } else {
        model
    }
    return "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), $device"
}

actual fun diagnosticsLocaleTag(): String = Locale.getDefault().toLanguageTag()
