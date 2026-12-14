package com.bettermifitness.sync.directble

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.bettermifitness.sync.directble.db.DirectActivityDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DirectActivityStoreTest {
    @Test
    fun fingerprintsDeduplicateWithinAccountAndWrittenStateSurvivesReinsert() = runBlocking {
        val (store, driver) = newStore()
        try {
            val record = record(fingerprint = "same-fingerprint", timestamp = 1_700_000_000)
            assertEquals(1, store.persistBatch("account-a", listOf(record), emptyList()).insertedRecords)
            val duplicate = store.persistBatch("account-a", listOf(record), emptyList())
            assertEquals(0, duplicate.insertedRecords)
            assertEquals(1, duplicate.duplicatesSkipped)
            assertEquals(1 to 1, store.counts("account-a"))

            val pending = store.pendingHealthData("account-a")
            val marked = store.markSuccessfulMetricWrites(
                "account-a",
                pending,
                DirectHealthSyncResult(
                    listOf(
                        DirectHealthMetricResult(
                            metric = "heart-rate",
                            candidates = 1,
                            written = 1,
                            failed = 0,
                        ),
                    ),
                ),
            )
            assertEquals(1, marked)
            assertEquals(1 to 0, store.counts("account-a"))
            store.persistBatch("account-a", listOf(record), emptyList())
            assertEquals(1 to 0, store.counts("account-a"))

            store.persistBatch("account-b", listOf(record), emptyList())
            assertEquals(1 to 1, store.counts("account-b"))
        } finally {
            driver.close()
        }
    }

    @Test
    fun partialHealthResultMarksOnlyCompletelyWrittenMetrics() = runBlocking {
        val (store, driver) = newStore()
        try {
            val heartRate = record("hr", 1_700_000_000, metric = "heart_rate")
            val steps = record("steps", 1_700_000_001, metric = "steps")
            store.persistBatch("account-a", listOf(heartRate, steps), emptyList())

            val marked = store.markSuccessfulMetricWrites(
                "account-a",
                store.pendingHealthData("account-a"),
                DirectHealthSyncResult(
                    listOf(
                        DirectHealthMetricResult("heart-rate", 1, 1, 0),
                        DirectHealthMetricResult("steps", 1, 0, 1),
                    ),
                ),
            )

            assertEquals(1, marked)
            assertEquals(2 to 1, store.counts("account-a"))
        } finally {
            driver.close()
        }
    }

    @Test
    fun acknowledgementRequiresPersistedAndHealthWrittenFileRecords() = runBlocking {
        val (store, driver) = newStore()
        try {
            val now = 1_800_000_000L
            val fileId = dailyDetailsFile(now - 2 * DirectAutoSyncAckAge.SECONDS_PER_DAY)
            val fileIdHex = fileId.encode().toHex()
            val record = record(
                fingerprint = "steps-${fileId.timestampSeconds}",
                timestamp = fileId.timestampSeconds,
                metric = "steps",
                fileId = fileIdHex,
            )
            val file = DirectActivityFileInput(
                deviceId = "device-1",
                fileId = fileIdHex,
                parsedRecordCount = 1,
                parsedJson = Json.encodeToString(
                    MiWearActivityFileRecords(
                        fileId = fileId,
                        recordCount = 1,
                        minuteSamples = listOf(
                            MiWearMinuteSample(
                                timestampSeconds = fileId.timestampSeconds,
                                steps = 100,
                                activeCaloriesKcal = null,
                                distanceMeters = null,
                                heartRate = null,
                                spo2 = null,
                                stress = null,
                            ),
                        ),
                    ),
                ),
                unsupportedRecordCount = 0,
                warningCount = 0,
                lastSeenAtSeconds = now,
            )
            store.persistBatch("account-a", listOf(record), listOf(file))

            store.markFilesHealthWritten("account-a", "device-1")
            assertTrue(store.readyFilesToAcknowledge("account-a", now).isEmpty())

            store.markMetricTimestampWritten("account-a", "steps", record.timestampSeconds)
            store.markFilesHealthWritten("account-a", "device-1")
            val ready = store.readyFilesToAcknowledge("account-a", now)
            assertEquals(listOf(fileId), ready.map { it.fileId })

            store.markFileAckDelivered("account-a", "device-1", fileId)
            assertTrue(store.readyFilesToAcknowledge("account-a", now).isEmpty())
        } finally {
            driver.close()
        }
    }

    @Test
    fun unsupportedOrWarningFilesAreNeverEligibleForAcknowledgement() = runBlocking {
        val (store, driver) = newStore()
        try {
            val now = 1_800_000_000L
            val fileId = dailyDetailsFile(now - 2 * DirectAutoSyncAckAge.SECONDS_PER_DAY)
            val fileIdHex = fileId.encode().toHex()
            val timestamp = fileId.timestampSeconds
            val record = record(
                fingerprint = "hr-$timestamp",
                timestamp = timestamp,
                metric = "heart_rate",
                fileId = fileIdHex,
            )
            val file = DirectActivityFileInput(
                deviceId = "device-1",
                fileId = fileIdHex,
                parsedRecordCount = 1,
                parsedJson = Json.encodeToString(
                    MiWearActivityFileRecords(fileId = fileId, recordCount = 1),
                ),
                unsupportedRecordCount = 1,
                warningCount = 0,
                lastSeenAtSeconds = now,
            )
            store.persistBatch("account-a", listOf(record), listOf(file))
            store.markMetricTimestampWritten("account-a", "heart_rate", timestamp)
            store.markFilesHealthWritten("account-a", "device-1")

            assertTrue(store.readyFilesToAcknowledge("account-a", now).isEmpty())
        } finally {
            driver.close()
        }
    }

    @Test
    fun parserWarningsAndUnsettledFilesAreWithheld() = runBlocking {
        val (store, driver) = newStore()
        try {
            val now = 1_800_000_000L
            val warningId = dailyDetailsFile(now - 2 * DirectAutoSyncAckAge.SECONDS_PER_DAY)
            val unsettledId = dailyDetailsFile(now - 60 * 60)
            val warningHex = warningId.encode().toHex()
            val unsettledHex = unsettledId.encode().toHex()
            val warningRecord = record("warning", warningId.timestampSeconds, "heart_rate", warningHex)
            val unsettledRecord = record("unsettled", unsettledId.timestampSeconds, "heart_rate", unsettledHex)
            val files = listOf(
                DirectActivityFileInput(
                    deviceId = "device-1",
                    fileId = warningHex,
                    parsedRecordCount = 1,
                    parsedJson = Json.encodeToString(
                        MiWearActivityFileRecords(
                            fileId = warningId,
                            recordCount = 1,
                            warningCode = "crc_invalid",
                        ),
                    ),
                    unsupportedRecordCount = 0,
                    warningCount = 1,
                    lastSeenAtSeconds = now,
                ),
                DirectActivityFileInput(
                    deviceId = "device-1",
                    fileId = unsettledHex,
                    parsedRecordCount = 1,
                    parsedJson = Json.encodeToString(
                        MiWearActivityFileRecords(fileId = unsettledId, recordCount = 1),
                    ),
                    unsupportedRecordCount = 0,
                    warningCount = 0,
                    lastSeenAtSeconds = now,
                ),
            )
            store.persistBatch("account-a", listOf(warningRecord, unsettledRecord), files)
            store.markMetricTimestampWritten("account-a", "heart_rate", warningRecord.timestampSeconds)
            store.markMetricTimestampWritten("account-a", "heart_rate", unsettledRecord.timestampSeconds)
            store.markFilesHealthWritten("account-a", "device-1")

            assertTrue(store.readyFilesToAcknowledge("account-a", now).isEmpty())
        } finally {
            driver.close()
        }
    }

    @Test
    fun accountCleanupRemovesRowsFilesAndDeviceProfile() = runBlocking {
        val (store, driver) = newStore()
        try {
            val now = 1_800_000_000L
            val target = DirectBleTarget(
                "device-1",
                "Band",
                "model",
                bluetoothAddress = null,
                region = "CN",
            )
            store.saveDeviceProfile("account-a", target)
            store.saveDeviceProfile(
                "account-a",
                DirectBleTarget(
                    "device-2",
                    "Second band",
                    "model",
                    bluetoothAddress = null,
                    region = "CN",
                ),
            )
            assertEquals(2, store.deviceProfiles("account-a").size)
            store.persistBatch(
                "account-a",
                listOf(record(fingerprint = "cleanup", timestamp = now)),
                emptyList(),
            )

            store.clearAccount("account-a")

            assertEquals(0 to 0, store.counts("account-a"))
            assertNull(store.deviceProfile("account-a", "device-1"))
        } finally {
            driver.close()
        }
    }

    @Test
    fun historyGroupsBandLocalStepsAndMapsLatestStoredMetrics() = runBlocking {
        val (store, driver) = newStore()
        try {
            val now = 1_800_000_000L
            val timezone = 28
            val records = listOf(
                record("steps", now, metric = "steps").copy(
                    timezoneQuarterHours = timezone,
                    value = 1_579.0,
                ),
                record("hr", now - 10, metric = "heart_rate").copy(value = 95.0),
                record("spo2", now - 20, metric = "spo2").copy(value = 97.0),
                record("sleep", now - 30, metric = "sleep").copy(value = 420.0),
            )
            store.persistBatch("account-a", records, emptyList())

            val history = store.history("account-a", now)

            assertEquals(4, history.recordCount)
            assertEquals(4, history.pendingHealthWriteCount)
            assertEquals(1_579, history.todaySteps)
            assertEquals(95, history.latestHeartRateBpm)
            assertEquals(97, history.latestSpo2Percent)
            assertEquals(420, history.latestSleepMinutes)
            assertEquals(1, history.recentSteps.size)
            assertEquals(30, history.dailySeries.size)
            assertEquals(1_579, history.dailySeries.last().steps)
            assertEquals(95, history.dailySeries.last().avgHeartRateBpm)
            assertEquals(420, history.dailySeries.last().sleepMinutes)
        } finally {
            driver.close()
        }
    }

    private fun newStore(): Pair<DirectActivityStore, JdbcSqliteDriver> {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        DirectActivityDatabase.Schema.create(driver)
        return DirectActivityStore(DirectActivityDatabase(driver)) to driver
    }

    private fun record(
        fingerprint: String,
        timestamp: Long,
        metric: String = "heart_rate",
        fileId: String = "00000000000000",
    ) = DirectActivityRecordInput(
        fingerprint = fingerprint,
        deviceId = "device-1",
        fileId = fileId,
        metric = metric,
        timestampSeconds = timestamp,
        value = 72.0,
        payloadJson = "{}",
        observedAtSeconds = timestamp,
    )

    private fun dailyDetailsFile(timestamp: Long) = MiWearActivityFileId(
        timestampSeconds = timestamp,
        timezoneQuarterHours = 0,
        version = 1,
        type = MiWearActivityFileId.TYPE_ACTIVITY,
        subtype = MiWearActivityFileId.SUBTYPE_DAILY,
        detailType = MiWearActivityFileId.DETAIL_DETAILS,
    )

    private fun ByteArray.toHex(): String = joinToString("") {
        (it.toInt() and 0xff).toString(16).padStart(2, '0')
    }

    private object DirectAutoSyncAckAge {
        const val SECONDS_PER_DAY = 24 * 60 * 60L
    }
}
