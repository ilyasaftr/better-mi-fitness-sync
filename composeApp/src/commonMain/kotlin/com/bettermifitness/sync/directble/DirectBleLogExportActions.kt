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
    appendLine(
        "direct storage=account-scoped SQLDelight; fingerprint dedupe; Health-written state and file ACK state persisted",
    )
    appendLine(
        "health dedupe=existing record-id/timestamp normalization for same-app writes; " +
            "exact third-party sample matching is not implemented; Mi Cloud sync path unchanged",
    )
    appendLine("live HR Health write=disabled; authenticated live values are preview-only")
    appendLine(
        "live BLE=foreground-only, authenticated V2, maximum 120 seconds; battery confirmation at or below 15%",
    )
    appendLine("background behavior=best-effort; OS may defer or stop execution")
    appendLine(
        "iOS limits=background tasks are opportunistic; force-quit normally prevents relaunch; iOS 26+ only " +
            "restores apps set up with AccessorySetupKit, which this Mi Fitness-paired flow does not use; Feather/sideload " +
            "signing may further limit delivery",
    )
    appendLine(
        "connection policy=disconnect after sync to release the band for Mi Fitness; a Freeband-style held " +
            "session is not enabled because it monopolizes the BLE channel and requires a persistent " +
            "authenticated frame listener; its idle battery cost is unmeasured; Android uses FE95 PendingIntent scans and a temporary " +
            "connected-device foreground worker with bounded scan re-arming on errors",
    )
    appendLine(
        "reconnect=one bounded retry on transient BLE connection/timeout errors; authentication and " +
            "device-not-found errors are not retried",
    )
    appendLine()
    appendLine("Band 10 Direct BLE parity checklist (Freeband + Mi Fitness APK)")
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
