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
    directAutoSyncEnabled: Boolean = false,
    acknowledgementPolicy: com.bettermifitness.sync.data.preferences.DirectActivityAckPolicy =
        com.bettermifitness.sync.data.preferences.DirectActivityAckPolicy.NEVER,
    lastSyncStatus: String? = null,
): String = buildString {
    appendLine("Better Mi Fitness Sync - Direct BLE debug log")
    if (logLines.isEmpty()) {
        appendLine("No diagnostic events yet.")
    } else {
        logLines.forEach(::appendLine)
    }
    appendLine()
    appendLine("Direct sync policy")
    appendLine("auto-sync=$directAutoSyncEnabled")
    appendLine("app-file-ack-policy=${acknowledgementPolicy.storageKey}")
    appendLine("last-sync-status=${lastSyncStatus ?: "never"}")
    appendLine("health dedupe=existing record-id/timestamp normalization; Mi Cloud sync path unchanged")
    appendLine("background behavior=best-effort; OS may defer or stop execution")
    appendLine(
        "iOS limits=restoration requires a supported signing/background mode; force-quit prevents relaunch until " +
            "the app is opened again; Feather/sideload behavior depends on its signing profile",
    )
    appendLine(
        "connection policy=iOS disconnects after sync and uses opportunistic reconnect/state restoration for " +
            "active work; Android uses event-driven low-power scanning and a temporary connected-device " +
            "foreground notification; no periodic scans",
    )
    appendLine(
        "reconnect=one bounded retry on transient BLE connection/timeout errors; authentication and " +
            "device-not-found errors are not retried",
    )
    appendLine()
    appendLine("Band 10 Freeband parity checklist")
    DirectBleParityChecklist.diagnosticLines().forEach(::appendLine)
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
