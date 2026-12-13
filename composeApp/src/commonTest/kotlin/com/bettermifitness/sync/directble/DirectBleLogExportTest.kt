package com.bettermifitness.sync.directble

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class DirectBleLogExportTest {
    @Test
    fun exportContainsRedactedLogAndActivitySummaryAtEnd() {
        val content = directBleDebugLogFileContents(
            logLines = listOf("auth-step=verified", "activity aggregate steps=42"),
            activitySummary = "Latest steps/minute: 42\nLatest heart rate: 88 bpm",
        )

        assertEquals(
            """
            Better Mi Fitness Sync - Direct BLE debug log
            auth-step=verified
            activity aggregate steps=42

            Parsed activity summary
            Latest steps/minute: 42
            Latest heart rate: 88 bpm
            """.trimIndent() + "\n",
            content,
        )
    }

    @Test
    fun exportFileNameUsesSafeTimestampAndLogExtension() {
        assertEquals(
            "direct-ble-debug-20250102T030405Z.log",
            directBleDebugLogFileName(Instant.parse("2025-01-02T03:04:05Z")),
        )
    }
}
