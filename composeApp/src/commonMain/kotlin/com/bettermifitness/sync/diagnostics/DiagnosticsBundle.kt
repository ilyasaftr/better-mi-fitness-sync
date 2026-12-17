package com.bettermifitness.sync.diagnostics

import kotlin.time.Instant

/**
 * Everything a diagnostics bundle may contain, gathered by the
 * settings view model. The field list is the audit surface: app and
 * device labels, sync configuration and state, local-store counts,
 * recent sync-run counters and the captured debug log. No credential,
 * account ID, health value or record payload has a field here, so
 * none can be emitted; [knownIdentifiers] exists only so the final
 * redaction pass can scrub the account ID out of free text (stored
 * error messages, log lines) wherever it appears.
 *
 * Counts and runs cover every account stored on the device, labeled
 * as such, so the bundle stays useful while signed out.
 */
/** One local-store count row, without any account identity. */
data class DiagnosticsMetricCount(
    val metric: String,
    val destination: String?,
    val state: String?,
    val count: Long,
)

/**
 * One recent sync run's counters. Deliberately not the stored
 * sync-run type: that carries the account ID and run ID, neither of
 * which has a field here, so neither can reach the bundle.
 */
data class DiagnosticsSyncRun(
    val method: String,
    val startedAtSeconds: Long,
    val finishedAtSeconds: Long?,
    val insertedCount: Int,
    val duplicateCount: Int,
    val correctedCount: Int,
    val writtenCount: Int,
    val failedCount: Int,
    val error: String?,
)

data class DiagnosticsInput(
    val generatedAtIso: String,
    val appVersion: String,
    val platformLabel: String,
    val localeTag: String,
    val syncMethod: String,
    val signedIn: Boolean,
    val region: String?,
    val autoSync: Boolean,
    val notificationsEnabled: Boolean,
    val syncRangeDays: Int,
    val enabledMetrics: List<String>,
    val healthServiceName: String,
    val healthAvailable: Boolean?,
    val healthPermissionsGranted: Boolean?,
    val healthWeightReadMissing: Boolean?,
    val lastSyncTime: String?,
    val lastSyncStatus: String?,
    val lastSyncMessage: String?,
    val lastBackgroundSyncTime: String?,
    val lastBackgroundSyncStatus: String?,
    val lastBackgroundSyncMessage: String?,
    val historyStatus: String,
    val historyChoice: String,
    val historyPeriodsDone: Int,
    val historyTotalPeriods: Int,
    val historyRecordsSynced: Long,
    val historyFailedPeriods: Int,
    val historyMessage: String?,
    val localRecordTotal: Long?,
    val localDatabaseBytes: Long?,
    val metricStateCounts: List<DiagnosticsMetricCount>,
    val recentRuns: List<DiagnosticsSyncRun>,
    val debugLogLines: List<String>,
    val droppedLogLines: Long = 0,
    val knownIdentifiers: List<String> = emptyList(),
)

/**
 * Renders [DiagnosticsInput] as one plain-text bundle the user can
 * share or paste into a bug report. Plain text over a zip: it pastes
 * into an issue as-is and the user can read exactly what they are
 * sending before they send it.
 */
object DiagnosticsBundle {

    fun render(input: DiagnosticsInput): String {
        val text = buildString {
            appendLine("Better Mi Fitness Sync diagnostics")
            appendLine("Generated: ${input.generatedAtIso}")
            appendLine(
                "Redacted: tokens, passwords, cookies and account IDs are removed. " +
                    "No health values are included.",
            )
            appendLine()
            appendAppSection(input)
            appendSyncSection(input)
            appendHistorySection(input)
            appendLocalStoreSection(input)
            appendRecentRunsSection(input)
            appendDebugLogSection(input)
        }
        // Single choke point: free text (error messages, log lines)
        // is scrubbed here even if a future field forgets to be.
        return DiagnosticsRedactor.redact(text, input.knownIdentifiers)
    }

    private fun StringBuilder.appendAppSection(input: DiagnosticsInput) {
        appendLine("== App and device ==")
        appendLine("App version: ${input.appVersion}")
        appendLine("Platform: ${input.platformLabel}")
        appendLine("Locale: ${input.localeTag}")
        appendLine("Sync method: ${input.syncMethod}")
        appendLine("Signed in: ${yesNo(input.signedIn)}")
        appendLine("Mi region: ${input.region ?: "-"}")
        appendLine(
            "Health service: ${input.healthServiceName} " +
                "available=${input.healthAvailable ?: "unknown"} " +
                "permissionsGranted=${input.healthPermissionsGranted ?: "unknown"} " +
                "weightReadMissing=${input.healthWeightReadMissing ?: "unknown"}",
        )
        appendLine()
    }

    private fun StringBuilder.appendSyncSection(input: DiagnosticsInput) {
        appendLine("== Sync state ==")
        appendLine("Auto-sync: ${onOff(input.autoSync)}")
        appendLine("Notifications: ${onOff(input.notificationsEnabled)}")
        appendLine("Sync range days: ${input.syncRangeDays}")
        appendLine("Enabled metrics: ${input.enabledMetrics.joinToString(", ").ifEmpty { "-" }}")
        appendLine(
            "Last sync: ${input.lastSyncTime ?: "-"} " +
                "status=${input.lastSyncStatus ?: "-"} " +
                "message=${input.lastSyncMessage ?: "-"}",
        )
        appendLine(
            "Last background sync: ${input.lastBackgroundSyncTime ?: "-"} " +
                "status=${input.lastBackgroundSyncStatus ?: "-"} " +
                "message=${input.lastBackgroundSyncMessage ?: "-"}",
        )
        appendLine()
    }

    private fun StringBuilder.appendHistorySection(input: DiagnosticsInput) {
        appendLine("== History sync ==")
        appendLine(
            "Status: ${input.historyStatus} choice=${input.historyChoice} " +
                "periods=${input.historyPeriodsDone}/${input.historyTotalPeriods} " +
                "recordsSynced=${input.historyRecordsSynced} " +
                "failedPeriods=${input.historyFailedPeriods} " +
                "message=${input.historyMessage ?: "-"}",
        )
        appendLine()
    }

    private fun StringBuilder.appendLocalStoreSection(input: DiagnosticsInput) {
        appendLine("== Local store (all accounts on this device) ==")
        appendLine("Records: ${input.localRecordTotal ?: "unavailable"}")
        appendLine("Database used bytes: ${input.localDatabaseBytes ?: "unavailable"}")
        if (input.metricStateCounts.isEmpty()) {
            appendLine("Counts by metric and state: (none)")
        } else {
            appendLine("Counts by metric and state:")
            val grouped = input.metricStateCounts.groupBy { it.metric to it.destination }
            for ((metricAndDestination, counts) in grouped) {
                val (metric, destination) = metricAndDestination
                val states = counts.joinToString(" ") { "${it.state ?: "NONE"}=${it.count}" }
                appendLine("- $metric [${destination ?: "NONE"}] $states")
            }
        }
        appendLine()
    }

    private fun StringBuilder.appendRecentRunsSection(input: DiagnosticsInput) {
        appendLine("== Recent sync runs (newest first) ==")
        if (input.recentRuns.isEmpty()) {
            appendLine("(none)")
        }
        for (run in input.recentRuns) {
            appendLine(runLine(run))
        }
        appendLine()
    }

    private fun runLine(run: DiagnosticsSyncRun): String {
        val started = Instant.fromEpochSeconds(run.startedAtSeconds)
        val duration = run.finishedAtSeconds?.let { it - run.startedAtSeconds }
        return "- $started method=${run.method} " +
            "durationSeconds=${duration ?: "unfinished"} " +
            "inserted=${run.insertedCount} duplicate=${run.duplicateCount} " +
            "corrected=${run.correctedCount} written=${run.writtenCount} " +
            "failed=${run.failedCount} error=${run.error ?: "-"}"
    }

    private fun StringBuilder.appendDebugLogSection(input: DiagnosticsInput) {
        appendLine(
            "== App log (redacted, kept on this device across restarts, " +
                "cleared on logout) ==",
        )
        if (input.droppedLogLines > 0) {
            appendLine("Dropped older log lines: ${input.droppedLogLines}")
        }
        if (input.debugLogLines.isEmpty()) {
            appendLine("(empty)")
        }
        for (line in input.debugLogLines) {
            appendLine(line)
        }
    }

    private fun yesNo(value: Boolean): String = if (value) "yes" else "no"

    private fun onOff(value: Boolean): String = if (value) "on" else "off"
}
