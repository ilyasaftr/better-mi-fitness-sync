package com.bettermifitness.sync.data.repository

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.bettermifitness.sync.data.SessionRefreshResult
import com.bettermifitness.sync.data.api.ActiveCaloriesSample
import com.bettermifitness.sync.data.api.BloodPressureSample
import com.bettermifitness.sync.data.api.DistanceSample
import com.bettermifitness.sync.data.api.HeartRateSample
import com.bettermifitness.sync.data.api.HrvSample
import com.bettermifitness.sync.data.api.SleepSession
import com.bettermifitness.sync.data.api.SpO2Sample
import com.bettermifitness.sync.data.api.StepsRecord
import com.bettermifitness.sync.data.api.TemperatureSample
import com.bettermifitness.sync.data.api.Vo2MaxSample
import com.bettermifitness.sync.data.api.WeightMeasurement
import com.bettermifitness.sync.data.api.WorkoutSession
import com.bettermifitness.sync.data.localstore.CloudIngestor
import com.bettermifitness.sync.data.localstore.DestinationState
import com.bettermifitness.sync.data.localstore.CloudRecordMapper
import com.bettermifitness.sync.data.localstore.HealthDestinationWriter
import com.bettermifitness.sync.data.localstore.LocalHealthRecordStore
import com.bettermifitness.sync.data.localstore.db.HealthRecordDatabase
import com.bettermifitness.sync.data.localstore.pendingCount
import com.bettermifitness.sync.health.HealthRecordDeleter
import com.bettermifitness.sync.health.HealthRecordRef
import com.bettermifitness.sync.health.HealthSampleWriter
import com.bettermifitness.sync.sync.SyncMethod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Issue #71: the ingest pipeline fences on the bound session, so a
 * sync that outlives logout stores nothing new, writes nothing to
 * Health, and leaves already-ingested records pending under their
 * account for the next same-account sign-in.
 */
class IngestPipelineTest {

    private val now = 1_800_000_000L
    private val t = 1_700_000_100L

    private class FakeHealthWriter : HealthSampleWriter, HealthRecordDeleter {
        val stepsWrites = mutableListOf<List<StepsRecord>>()
        val spo2Writes = mutableListOf<List<SpO2Sample>>()
        val deletedRefs = mutableListOf<HealthRecordRef>()
        var onStepsWrite: () -> Unit = {}

        override suspend fun writeSteps(records: List<StepsRecord>) {
            stepsWrites += records
            onStepsWrite()
        }

        override suspend fun writeHeartRate(samples: List<HeartRateSample>) = Unit
        override suspend fun writeRestingHeartRate(samples: List<HeartRateSample>) = Unit
        override suspend fun writeSleep(sessions: List<SleepSession>) = Unit
        override suspend fun writeDistance(samples: List<DistanceSample>) = Unit
        override suspend fun writeActiveCalories(samples: List<ActiveCaloriesSample>) = Unit
        override suspend fun writeSpO2(samples: List<SpO2Sample>) {
            spo2Writes += samples
        }
        override suspend fun writeWeight(measurements: List<WeightMeasurement>) = Unit
        override suspend fun writeWorkouts(sessions: List<WorkoutSession>): Boolean = true
        override suspend fun writeBloodPressure(samples: List<BloodPressureSample>) = Unit
        override suspend fun writeTemperature(samples: List<TemperatureSample>) = Unit
        override suspend fun writeVo2Max(samples: List<Vo2MaxSample>) = Unit
        override suspend fun writeHrv(samples: List<HrvSample>) = Unit
        override suspend fun deleteRecords(
            refs: List<HealthRecordRef>,
        ): List<HealthRecordRef> {
            deletedRefs += refs
            return emptyList()
        }
    }

    private fun syncRun(sessionCurrent: () -> Boolean) = SyncRunState(
        source = SyncMethod.MI_CLOUD,
        boundUserId = "account-a",
        boundApi = null,
        resolveApi = { error("fetch not used in pipeline tests") },
        sharedRefresh = SharedAuthRefresh { SessionRefreshResult.Success },
        sessionCurrent = sessionCurrent,
    )

    private fun pipeline(
        store: LocalHealthRecordStore,
        fake: FakeHealthWriter,
    ) = IngestPipeline(
        localStore = store,
        ingestor = CloudIngestor(store),
        destinationWriter = HealthDestinationWriter(store, fake, fake),
        activeUserId = { "account-a" },
    )

    private fun stepsRecords(count: Int) = CloudRecordMapper.steps(
        (0 until count).map { i ->
            val start = t + i * 900L
            StepsRecord(date = start.toString(), steps = 100, endTime = start + 899)
        },
        now,
        null,
        source = SyncMethod.MI_CLOUD,
    )

    @Test
    fun logoutBeforeIngest_storesAndWritesNothing() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            assertFailsWith<SessionChangedDuringSyncException> {
                pipeline(store, fake).ingestAndDestinationWrite(
                    run = syncRun { false },
                    metricKey = "steps",
                    fetchedCount = 1,
                    records = stepsRecords(1),
                )
            }
            assertEquals(0L, store.pendingCount("account-a"))
            assertTrue(fake.stepsWrites.isEmpty())
        }
    }

    @Test
    fun logoutBetweenIngestAndWrite_leavesRecordPending() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            // Current for the pre-ingest check, gone by the
            // pre-write check: logout landed during ingest.
            var checks = 0
            assertFailsWith<SessionChangedDuringSyncException> {
                pipeline(store, fake).ingestAndDestinationWrite(
                    run = syncRun { ++checks == 1 },
                    metricKey = "steps",
                    fetchedCount = 1,
                    records = stepsRecords(1),
                )
            }
            // Ingested under its account, not written to Health.
            assertEquals(1L, store.pendingCount("account-a"))
            assertTrue(fake.stepsWrites.isEmpty())

            // Next same-account sign-in lands it without refetching.
            pipeline(store, fake).ingestAndDestinationWrite(
                run = syncRun { true },
                metricKey = "steps",
                fetchedCount = 0,
                records = emptyList(),
            )
            assertEquals(0L, store.pendingCount("account-a"))
            assertEquals(1, fake.stepsWrites.single().size)
        }
    }

    @Test
    fun logoutMidBacklog_stopsAtNextBatch() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            var current = true
            // Logout lands while the first destination batch writes.
            fake.onStepsWrite = { current = false }
            val total = HealthDestinationWriter.BATCH_SIZE + 1
            assertFailsWith<SessionChangedDuringSyncException> {
                pipeline(store, fake).ingestAndDestinationWrite(
                    run = syncRun { current },
                    metricKey = "steps",
                    fetchedCount = total,
                    records = stepsRecords(total),
                )
            }
            // First batch landed; the remainder stays pending.
            assertEquals(1, fake.stepsWrites.size)
            assertEquals(HealthDestinationWriter.BATCH_SIZE, fake.stepsWrites.single().size)
            assertEquals(1L, store.pendingCount("account-a"))
        }
    }

    @Test
    fun liveSession_ingestsAndWritesNormally() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            pipeline(store, fake).ingestAndDestinationWrite(
                run = syncRun { true },
                metricKey = "steps",
                fetchedCount = 1,
                records = stepsRecords(1),
            )
            assertEquals(0L, store.pendingCount("account-a"))
            assertEquals(1, fake.stepsWrites.single().size)
        }
    }

    @Test
    fun completeReplacement_retiresSourceDeletedRecord() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val pipe = pipeline(store, fake)
            fun spo2Records(vararg offsets: Long) = CloudRecordMapper.spo2(
                offsets.map { SpO2Sample(t + it, 98) },
                now,
                null,
                source = SyncMethod.MI_CLOUD,
            )
            pipe.ingestAndDestinationWrite(
                run = syncRun { true },
                metricKey = "spo2",
                fetchedCount = 2,
                records = spo2Records(0, 3_600),
            )
            assertEquals(2, fake.spo2Writes.single().size)

            // A plain re-ingest that omits a record deletes
            // nothing: absence without a completeness proof is not
            // a deletion.
            pipe.ingestAndDestinationWrite(
                run = syncRun { true },
                metricKey = "spo2",
                fetchedCount = 1,
                records = spo2Records(0),
            )
            assertEquals(
                DestinationState.WRITTEN,
                store.recordWithDestination("account-a", "mifit-spo2-${t + 3_600}")?.state,
            )
            assertTrue(fake.deletedRefs.isEmpty())

            // The authoritative replacement for the window retires
            // the omitted record and deletes its Health copy.
            pipe.ingestReplacementFamilyAndDestinationWrite(
                run = syncRun { true },
                metricKey = "spo2",
                fetchedCount = 1,
                replacements = listOf("spo2" to spo2Records(0)),
                rangeStartSeconds = t - 3_600,
                rangeEndExclusiveSeconds = t + 7_200,
            )
            assertEquals(
                DestinationState.RETIRED,
                store.recordWithDestination("account-a", "mifit-spo2-${t + 3_600}")?.state,
            )
            assertTrue(
                fake.deletedRefs.any { "mifit-spo2-${t + 3_600}" in it.candidateIds },
                "${fake.deletedRefs}",
            )
            assertEquals(
                DestinationState.WRITTEN,
                store.recordWithDestination("account-a", "mifit-spo2-$t")?.state,
            )
        }
    }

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
