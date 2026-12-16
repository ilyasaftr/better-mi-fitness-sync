package com.bettermifitness.sync.data.localstore

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.bettermifitness.sync.data.api.HeartRateSample
import com.bettermifitness.sync.data.api.SleepSession
import com.bettermifitness.sync.data.api.SleepStage
import com.bettermifitness.sync.data.api.StepsRecord
import com.bettermifitness.sync.data.api.WeightMeasurement
import com.bettermifitness.sync.data.localstore.db.HealthRecordDatabase
import com.bettermifitness.sync.sync.SyncMethod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

/**
 * Dual-write count equality: every mapped record is accounted for as
 * inserted, duplicate, or corrected, on first ingest and on refetch.
 */
class CloudIngestorTest {

    private val now = 1_800_000_000L
    private val t = 1_700_000_000L

    @Test
    fun mappedCountsEqualIngestOutcomes() = runBlocking {
        withStore { store ->
            val ingestor = CloudIngestor(store)
            val fixture = fixture()
            var totalMapped = 0
            for ((metric, records) in fixture) {
                totalMapped += records.size
                val result = ingestor.ingest("account-a", metric, records.size, records, source = SyncMethod.MI_CLOUD)
                assertEquals(records.size, result.inserted, metric)
                assertEquals(0, result.duplicatesSkipped, metric)
                assertEquals(0, result.corrected, metric)
            }
            assertEquals(totalMapped.toLong(), store.recordCount("account-a"))

            // Refetch of the same cloud data inserts nothing new.
            for ((metric, records) in fixture) {
                val result = ingestor.ingest("account-a", metric, records.size, records, source = SyncMethod.MI_CLOUD)
                assertEquals(0, result.inserted, metric)
                assertEquals(records.size, result.duplicatesSkipped, metric)
                assertEquals(0, result.corrected, metric)
            }
            assertEquals(totalMapped.toLong(), store.recordCount("account-a"))

            // One corrected value updates one record in place.
            val correctedSteps = CloudRecordMapper.steps(
                listOf(StepsRecord(date = t.toString(), steps = 1150, endTime = t + 899)),
                now,
                null,
                source = SyncMethod.MI_CLOUD,
            )
            val correction = ingestor.ingest("account-a", "steps", 1, correctedSteps, source = SyncMethod.MI_CLOUD)
            assertEquals(UpsertResult(corrected = 1), correction)
            assertEquals(totalMapped.toLong(), store.recordCount("account-a"))
        }
    }

    @Test
    fun ingestStampsSourceOnStoredRecords() = runBlocking {
        withStore { store ->
            val ingestor = CloudIngestor(store)
            val records = CloudRecordMapper.heartRate(
                listOf(HeartRateSample(t, 72)),
                now,
                null,
                source = SyncMethod.MI_CLOUD,
            )
            ingestor.ingest(
                "account-a",
                "heart_rate",
                records.size,
                records,
                source = SyncMethod.DIRECT_BLE,
            )
            val stored = store.pendingForDestination("account-a").single().record
            assertEquals(SyncMethod.DIRECT_BLE, stored.source)

            // Cloud runs keep recording MI_CLOUD exactly as before.
            ingestor.ingest(
                "account-b",
                "heart_rate",
                records.size,
                records,
                source = SyncMethod.MI_CLOUD,
            )
            val cloudStored = store.pendingForDestination("account-b").single().record
            assertEquals(SyncMethod.MI_CLOUD, cloudStored.source)
        }
    }

    private fun fixture(): List<Pair<String, List<LocalHealthRecord>>> = listOf(
        "heart_rate" to CloudRecordMapper.heartRate(
            listOf(HeartRateSample(t, 72), HeartRateSample(t + 60, 74), HeartRateSample(t + 120, 71)),
            now,
            null,
            source = SyncMethod.MI_CLOUD,
        ),
        "steps" to CloudRecordMapper.steps(
            listOf(
                StepsRecord(date = t.toString(), steps = 1200, endTime = t + 899),
                StepsRecord(date = (t + 900).toString(), steps = 800, endTime = t + 1799),
            ),
            now,
            null,
            source = SyncMethod.MI_CLOUD,
        ),
        "sleep" to CloudRecordMapper.sleep(
            listOf(
                SleepSession(
                    startTime = t,
                    endTime = t + 28_800,
                    inBedStart = t - 600,
                    inBedEnd = t + 29_100,
                    stages = listOf(SleepStage(t, t + 28_800, 3)),
                ),
            ),
            now,
            null,
            source = SyncMethod.MI_CLOUD,
        ),
        "weight" to CloudRecordMapper.weight(
            listOf(WeightMeasurement(timestamp = t, weightKg = 70.0, bodyFatPercent = 18.5)),
            now,
            null,
            source = SyncMethod.MI_CLOUD,
        ),
    )

    private suspend fun withStore(block: suspend (LocalHealthRecordStore) -> Unit) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            HealthRecordDatabase.Schema.create(driver)
            block(LocalHealthRecordStore(HealthRecordDatabase(driver), driver))
        } finally {
            driver.close()
        }
    }
}
