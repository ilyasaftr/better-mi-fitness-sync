package com.bettermifitness.sync.directble

import com.bettermifitness.sync.data.preferences.DirectActivityAckPolicy
import com.bettermifitness.sync.data.preferences.DirectAutoSyncSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DirectAutoSyncPolicyTest {
    @Test
    fun directSyncDefaultsOffAndNeverAcknowledges() {
        val settings = DirectAutoSyncSettings()

        assertFalse(settings.enabled)
        assertFalse(settings.writeLiveHeartRateToHealth)
        assertEquals(DirectActivityAckPolicy.NEVER, settings.acknowledgementPolicy)
    }

    @Test
    fun reconnectRetriesOnlyTransientLinkFailuresOnce() {
        assertTrue(
            DirectAutoSyncPolicy.shouldRetryAfterDisconnect(
                DirectBleTransportException(null, IllegalStateException()),
                retries = 0,
            ),
        )
        assertTrue(
            DirectAutoSyncPolicy.shouldRetryAfterDisconnect(
                DirectBleTimeoutException(),
                retries = 0,
            ),
        )
        assertFalse(
            DirectAutoSyncPolicy.shouldRetryAfterDisconnect(
                DirectBleDeviceNotFoundException(),
                retries = 0,
            ),
        )
        assertFalse(
            DirectAutoSyncPolicy.shouldRetryAfterDisconnect(
                DirectBleAuthenticationException(),
                retries = 0,
            ),
        )
        assertFalse(
            DirectAutoSyncPolicy.shouldRetryAfterDisconnect(
                DirectBleActivityProtocolException("crc_invalid"),
                retries = 0,
            ),
        )
        assertFalse(
            DirectAutoSyncPolicy.shouldRetryAfterDisconnect(
                DirectBleTransportException(null, IllegalStateException()),
                retries = 1,
            ),
        )
    }

    @Test
    fun acknowledgementRequiresCompleteWritesAndSettledFile() {
        val now = 1_800_000_000L
        val fileId = MiWearActivityFileId(
            timestampSeconds = now - MiWearActivityFileAcknowledger.MIN_SETTLED_AGE_SECONDS,
            timezoneQuarterHours = 0,
            version = 5,
            type = MiWearActivityFileId.TYPE_ACTIVITY,
            subtype = MiWearActivityFileId.SUBTYPE_DAILY,
            detailType = MiWearActivityFileId.DETAIL_SUMMARY,
        )
        val preview = MiWearActivityPreviewBuilder(listOf(fileId), listOf(fileId)).apply {
            addFile(
                MiWearActivityFileRecords(
                    fileId = fileId,
                    recordCount = 1,
                    dailySteps = MiWearTimedValue(fileId.timestampSeconds, 240),
                ),
            )
        }.build()
        val complete = DirectHealthSyncResult(
            listOf(
                DirectHealthMetricResult("steps", candidates = 1, written = 1, failed = 0),
                DirectHealthMetricResult("stress", candidates = 0, written = 0, failed = 0),
            ),
        )
        val failed = complete.copy(
            metrics = listOf(
                DirectHealthMetricResult("steps", candidates = 1, written = 0, failed = 1),
            ),
        )

        assertEquals(
            listOf(fileId),
            DirectAutoSyncPolicy.acknowledgementFileIds(preview, complete, now),
        )
        assertEquals(
            emptyList(),
            DirectAutoSyncPolicy.acknowledgementFileIds(preview, failed, now),
        )
        assertEquals(
            emptyList(),
            DirectAutoSyncPolicy.acknowledgementFileIds(preview, complete, now - 1),
        )
    }

    @Test
    fun unsupportedStressAndParserWarningsWithholdAcknowledgements() {
        val now = 1_800_000_000L
        val fileId = MiWearActivityFileId(
            timestampSeconds = now - MiWearActivityFileAcknowledger.MIN_SETTLED_AGE_SECONDS,
            timezoneQuarterHours = 0,
            version = 4,
            type = MiWearActivityFileId.TYPE_ACTIVITY,
            subtype = MiWearActivityFileId.SUBTYPE_DAILY,
            detailType = MiWearActivityFileId.DETAIL_DETAILS,
        )
        val preview = MiWearActivityPreviewBuilder(listOf(fileId), listOf(fileId)).apply {
            addFile(
                MiWearActivityFileRecords(
                    fileId = fileId,
                    recordCount = 1,
                    stressValues = listOf(MiWearTimedValue(fileId.timestampSeconds, 35)),
                ),
            )
        }.build()
        val result = DirectHealthSyncResult(
            listOf(
                DirectHealthMetricResult("steps", candidates = 0, written = 0, failed = 0),
                DirectHealthMetricResult(
                    "stress",
                    candidates = 1,
                    written = 0,
                    failed = 0,
                    unsupported = 1,
                ),
            ),
        )

        assertEquals(emptyList(), DirectAutoSyncPolicy.acknowledgementFileIds(preview, result, now))
    }
}
