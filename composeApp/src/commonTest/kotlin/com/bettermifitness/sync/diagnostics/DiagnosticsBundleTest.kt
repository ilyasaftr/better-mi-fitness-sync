package com.bettermifitness.sync.diagnostics

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticsBundleTest {

    private fun input(
        recentRuns: List<DiagnosticsSyncRun> = emptyList(),
        debugLogLines: List<String> = emptyList(),
        droppedLogLines: Long = 0,
        lastSyncMessage: String? = null,
    ) = DiagnosticsInput(
        generatedAtIso = "2026-12-17T10:00:00Z",
        appVersion = "1.2.0 (1002000)",
        platformLabel = "Android 15 (API 35), Google Pixel 8",
        localeTag = "en-US",
        syncMethod = "MI_CLOUD",
        signedIn = true,
        region = "cn",
        autoSync = true,
        notificationsEnabled = true,
        syncRangeDays = 7,
        enabledMetrics = listOf("heart_rate", "steps"),
        healthServiceName = "Health Connect",
        healthAvailable = true,
        healthPermissionsGranted = false,
        healthWeightReadMissing = true,
        lastSyncTime = "2026-12-17T09:00:00Z",
        lastSyncStatus = "partial_success",
        lastSyncMessage = lastSyncMessage,
        lastBackgroundSyncTime = null,
        lastBackgroundSyncStatus = null,
        lastBackgroundSyncMessage = null,
        historyStatus = "IDLE",
        historyChoice = "ENTIRE",
        historyPeriodsDone = 0,
        historyTotalPeriods = 0,
        historyRecordsSynced = 0,
        historyFailedPeriods = 0,
        historyMessage = null,
        localRecordTotal = 1_234,
        localDatabaseBytes = 4_200_000,
        metricStateCounts = listOf(
            DiagnosticsMetricCount("heart_rate", "HEALTH", "PENDING", 3),
            DiagnosticsMetricCount("heart_rate", "HEALTH", "WRITTEN", 120),
            DiagnosticsMetricCount("steps", null, null, 5),
        ),
        recentRuns = recentRuns,
        debugLogLines = debugLogLines,
        droppedLogLines = droppedLogLines,
        knownIdentifiers = listOf("1122334455"),
    )

    @Test
    fun bundleContainsVersionDeviceStateAndCounts() {
        val out = DiagnosticsBundle.render(input())
        assertTrue(out.contains("App version: 1.2.0 (1002000)"))
        assertTrue(out.contains("Platform: Android 15 (API 35), Google Pixel 8"))
        assertTrue(out.contains("Sync method: MI_CLOUD"))
        assertTrue(out.contains("Signed in: yes"))
        assertTrue(out.contains("Records: 1234"))
        assertTrue(out.contains("- heart_rate [HEALTH] PENDING=3 WRITTEN=120"))
        assertTrue(out.contains("- steps [NONE] NONE=5"))
        assertTrue(out.contains("== Recent sync runs (newest first) ==\n(none)"))
        assertTrue(
            out.contains(
                "== App log (redacted, kept on this device across restarts, " +
                    "cleared on logout) ==\n(empty)",
            ),
        )
    }

    @Test
    fun runAccountIdAndSecretsInErrorsNeverReachTheBundle() {
        val run = DiagnosticsSyncRun(
            method = "MI_CLOUD",
            startedAtSeconds = 1_700_000_000,
            finishedAtSeconds = 1_700_000_042,
            insertedCount = 10,
            duplicateCount = 2,
            correctedCount = 1,
            writtenCount = 9,
            failedCount = 1,
            error = "auth failed for 1122334455 passToken=FAKEPASS123 " +
                "verify https://account.xiaomi.com/identity?ticket=FAKETICKET",
        )
        val out = DiagnosticsBundle.render(
            input(
                recentRuns = listOf(run),
                debugLogLines = listOf(
                    "2026-12-17T09:59:00Z WARN refresh cookie=FAKECOOKIE; userId=1122334455",
                ),
                lastSyncMessage = "code sent to fake@example.com, password=hunter2fake",
            ),
        )
        for (secret in listOf(
            "1122334455", "FAKEPASS123", "FAKETICKET", "FAKECOOKIE",
            "fake@example.com", "hunter2fake",
        )) {
            assertFalse(out.contains(secret), "leaked $secret in:\n$out")
        }
        assertTrue(out.contains("durationSeconds=42"))
        assertTrue(out.contains("inserted=10"))
        assertTrue(out.contains("auth failed"))
    }

    @Test
    fun unfinishedRunIsMarked() {
        val run = DiagnosticsSyncRun(
            method = "MI_CLOUD",
            startedAtSeconds = 1_700_000_000,
            finishedAtSeconds = null,
            insertedCount = 0,
            duplicateCount = 0,
            correctedCount = 0,
            writtenCount = 0,
            failedCount = 0,
            error = null,
        )
        val out = DiagnosticsBundle.render(input(recentRuns = listOf(run)))
        assertTrue(out.contains("durationSeconds=unfinished"))
        assertFalse(out.contains("1122334455"))
    }

    @Test
    fun droppedLogLinesAreReported() {
        val out = DiagnosticsBundle.render(
            input(debugLogLines = listOf("line"), droppedLogLines = 42),
        )
        assertTrue(out.contains("Dropped older log lines: 42"))
    }
}
