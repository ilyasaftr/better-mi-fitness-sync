package com.bettermifitness.sync.directble

import androidx.compose.runtime.Composable
import kotlin.time.Clock
import kotlin.time.Instant

internal interface DirectBleLogExportActions {
    fun save(fileName: String, content: String)
    fun share(fileName: String, content: String)
}

@Composable
internal expect fun rememberDirectBleLogExportActions(): DirectBleLogExportActions

internal fun directBleDebugLogFileContents(
    logLines: List<String>,
    activitySummary: String?,
): String = buildString {
    appendLine("Better Mi Fitness Sync - Direct BLE debug log")
    if (logLines.isEmpty()) {
        appendLine("No diagnostic events yet.")
    } else {
        logLines.forEach(::appendLine)
    }
    appendLine()
    appendLine("Parsed activity summary")
    appendLine(activitySummary?.takeIf(String::isNotBlank) ?: "No parsed activity summary available.")
}

internal fun directBleDebugLogFileName(
    timestamp: Instant = Clock.System.now(),
): String {
    val safeTimestamp = timestamp.toString().filter { it.isDigit() || it == 'T' || it == 'Z' }
    return "direct-ble-debug-$safeTimestamp.log"
}
