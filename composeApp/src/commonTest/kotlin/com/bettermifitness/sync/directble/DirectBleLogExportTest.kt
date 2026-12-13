package com.bettermifitness.sync.directble

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class DirectBleLogExportTest {
    @Test
    fun exportContainsRedactedLogAndActivitySummaryAtEnd() {
        val content = directBleDebugLogFileContents(
            logLines = listOf("auth-step=verified", "activity aggregate steps=42"),
            activitySummary = "Latest steps/minute: 42\nLatest heart rate: 88 bpm",
            directAutoSyncEnabled = true,
        )

        assertTrue(content.startsWith("Better Mi Fitness Sync - Direct BLE debug log\n"))
        assertTrue(content.contains("auth-step=verified"))
        assertTrue(content.contains("Freeband-style held session is not enabled"))
        assertTrue(content.contains("Band 10 Direct BLE parity checklist (Freeband + Mi Fitness APK)"))
        assertTrue(content.contains("health dedupe=existing record-id/timestamp normalization"))
        assertTrue(content.contains("direct storage=account-scoped SQLDelight"))
        assertTrue(content.contains("live HR Health write=disabled"))
        val expectedSummary = """Parsed activity summary
Latest steps/minute: 42
Latest heart rate: 88 bpm
"""
        assertTrue(content.endsWith(expectedSummary))
    }

    @Test
    fun exportFileNameUsesSafeTimestampAndLogExtension() {
        assertEquals(
            "direct-ble-debug-20250102T030405Z.log",
            directBleDebugLogFileName(Instant.parse("2025-01-02T03:04:05Z")),
        )
    }

    @Test
    fun parityChecklistExplicitlyCoversEveryRequestedFeature() {
        val lines = DirectBleParityChecklist.diagnosticLines()
        val features = listOf(
            "connect",
            "authentication",
            "battery",
            "steps",
            "heart-rate",
            "resting-HR",
            "distance/calories",
            "SpO2",
            "stress",
            "sleep",
            "workouts",
            "live-HR/steps/activity",
            "live workout stats",
            "standard GATT HR sharing (180D/2A37)",
            "live Health HR",
            "phone-started workout control/raw sensor/GPS routes",
            "notifications",
            "alarms",
            "weather",
            "watch faces",
            "find band",
            "settings",
            "activity files",
            "acknowledgement",
        )

        features.forEach { feature ->
            val line = assertNotNull(lines.firstOrNull { it.startsWith("$feature:") }, feature)
            assertTrue(
                "[CODE]" in line || "not implemented" in line || "out of scope" in line,
                "Missing explicit status for $feature",
            )
        }

        assertTrue(lines.any { "`FitnessWearPbImpl`" in it && "type 8/id 5" in it })
        assertTrue(lines.any { "`FitnessDataParser`" in it && "recovery-rate" in it })
        assertTrue(lines.any { "`DistanceHeaderViewHolder.DataHandlerImpl`" in it && "8/47" in it })
        val live = assertNotNull(lines.firstOrNull { it.startsWith("live-HR/steps/activity:") })
        assertTrue("Android SettingsScreen.DirectLiveStatsSection" in live)
        assertTrue("iOS SettingsView" in live)
        assertFalse("out of scope" in live)
        assertTrue(lines.any { "`FitnessAutoSyncService`" in it && "900000 ms" in it })
        assertTrue(lines.any { "`AlarmConsoleService`" in it && "17/16" in it })
        assertTrue(lines.any { "`SyncWeatherManagerImp`" in it && "10/12" in it })
        assertTrue(lines.any { it.startsWith("local persistence:") && "fingerprint uniqueness" in it })
        assertTrue(lines.any { it.startsWith("Health sync:") && "optional for writes" in it })
        assertTrue(lines.any { it.startsWith("history:") && "seven days" in it })
        assertTrue(lines.any { it.startsWith("pairing/offline:") && "not implemented" in it })
        assertTrue(lines.any { it.startsWith("acknowledgement:") && "never by default" in it })
        assertTrue(lines.any { it.startsWith("live Health HR:") && "never writes" in it })
    }
}
