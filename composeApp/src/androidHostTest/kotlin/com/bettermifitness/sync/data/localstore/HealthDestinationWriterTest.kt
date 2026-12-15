package com.bettermifitness.sync.data.localstore

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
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
import com.bettermifitness.sync.data.localstore.db.HealthRecordDatabase
import com.bettermifitness.sync.health.HealthRecordRef
import com.bettermifitness.sync.health.HealthSampleWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class HealthDestinationWriterTest {

    private val now = 1_800_000_000L
    private val t = 1_700_000_100L // inside a 5-minute HR window

    private class FakeHealthWriter : HealthSampleWriter {
        var failNextWrite = false
        val heartRateWrites = mutableListOf<List<HeartRateSample>>()
        val stepsWrites = mutableListOf<List<StepsRecord>>()
        val weightWrites = mutableListOf<List<WeightMeasurement>>()
        val workoutWrites = mutableListOf<List<WorkoutSession>>()
        var workoutComplete = true
        val deletedRefs = mutableListOf<HealthRecordRef>()

        private fun maybeFail() {
            if (failNextWrite) {
                failNextWrite = false
                throw IllegalStateException("health unavailable")
            }
        }

        override suspend fun writeHeartRate(samples: List<HeartRateSample>) {
            maybeFail()
            heartRateWrites += samples
        }

        override suspend fun writeRestingHeartRate(samples: List<HeartRateSample>) = maybeFail()
        override suspend fun writeSleep(sessions: List<SleepSession>) = maybeFail()
        override suspend fun writeSteps(records: List<StepsRecord>) {
            maybeFail()
            stepsWrites += records
        }

        override suspend fun writeDistance(samples: List<DistanceSample>) = maybeFail()
        override suspend fun writeActiveCalories(samples: List<ActiveCaloriesSample>) = maybeFail()
        override suspend fun writeSpO2(samples: List<SpO2Sample>) = maybeFail()
        override suspend fun writeWeight(measurements: List<WeightMeasurement>) {
            maybeFail()
            weightWrites += measurements
        }

        override suspend fun writeWorkouts(sessions: List<WorkoutSession>): Boolean {
            maybeFail()
            workoutWrites += sessions
            return workoutComplete
        }

        override suspend fun writeBloodPressure(samples: List<BloodPressureSample>) = maybeFail()
        override suspend fun writeTemperature(samples: List<TemperatureSample>) = maybeFail()
        override suspend fun writeVo2Max(samples: List<Vo2MaxSample>) = maybeFail()
        override suspend fun writeHrv(samples: List<HrvSample>) = maybeFail()
    }

    @Test
    fun pendingWritesMarkWrittenAndDoNotRewrite() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val writer = writer(store, fake)
            store.upsert(
                "account-a",
                CloudRecordMapper.steps(
                    listOf(StepsRecord(date = t.toString(), steps = 1200, endTime = t + 899)),
                    now,
                    null,
                ),
            )
            val result = writer.writePending("account-a", setOf("steps"))
            assertEquals(1, result.written)
            assertEquals(0, result.failed)
            assertEquals(1200, fake.stepsWrites.single().single().steps)
            assertEquals(0L, store.pendingCount("account-a"))

            // Second pass has nothing pending: no rewrite.
            val again = writer.writePending("account-a", setOf("steps"))
            assertEquals(0, again.written)
            assertEquals(1, fake.stepsWrites.size)
        }
    }

    @Test
    fun failedWriteStaysPendingAndRetriesFromStore() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val writer = writer(store, fake)
            store.upsert(
                "account-a",
                CloudRecordMapper.steps(
                    listOf(StepsRecord(date = t.toString(), steps = 1200, endTime = t + 899)),
                    now,
                    null,
                ),
            )
            fake.failNextWrite = true
            val failed = writer.writePending("account-a", setOf("steps"))
            assertEquals(0, failed.written)
            assertEquals(1, failed.failed)
            assertEquals("health unavailable", failed.firstError)
            assertEquals(1L, store.pendingCount("account-a"))

            // Retry needs no refetch: the record is read from the store.
            val retried = writer.writePending("account-a", setOf("steps"))
            assertEquals(1, retried.written)
            assertEquals(1200, fake.stepsWrites.single().single().steps)
            assertEquals(0L, store.pendingCount("account-a"))
        }
    }

    @Test
    fun correctionDeletesOldHealthRecordBeforeRewrite() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val writer = writer(store, fake)
            store.upsert(
                "account-a",
                CloudRecordMapper.steps(
                    listOf(StepsRecord(date = t.toString(), steps = 1200, endTime = t + 899)),
                    now,
                    null,
                ),
            )
            writer.writePending("account-a", setOf("steps"))
            assertTrue(fake.deletedRefs.isEmpty())

            // Corrected value for the same bucket: rewrite with delete.
            store.upsert(
                "account-a",
                CloudRecordMapper.steps(
                    listOf(StepsRecord(date = t.toString(), steps = 1150, endTime = t + 899)),
                    now,
                    null,
                ),
            )
            val result = writer.writePending("account-a", setOf("steps"))
            assertEquals(1, result.written)
            assertEquals(1, fake.deletedRefs.size)
            assertEquals("mifit-steps-$t:15m", fake.deletedRefs.single().externalId)
            assertEquals(1150, fake.stepsWrites.last().single().steps)
            assertEquals(0L, store.pendingCount("account-a"))
        }
    }

    @Test
    fun heartRateCorrectionRewritesWholeWindow() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val writer = writer(store, fake)
            val samples = listOf(
                HeartRateSample(t, 70),
                HeartRateSample(t + 60, 72),
                HeartRateSample(t + 120, 74),
            )
            store.upsert("account-a", CloudRecordMapper.heartRate(samples, now, null))
            writer.writePending("account-a", setOf("heart_rate"))
            assertEquals(3, fake.heartRateWrites.single().size)

            // One corrected sample must not replace the Android window
            // record with a single sample.
            store.upsert(
                "account-a",
                CloudRecordMapper.heartRate(listOf(HeartRateSample(t + 60, 80)), now, null),
            )
            val result = writer.writePending("account-a", setOf("heart_rate"))
            assertEquals(1, result.written)
            val rewritten = fake.heartRateWrites.last()
            assertEquals(3, rewritten.size)
            assertEquals(80, rewritten.single { it.timestamp == t + 60 }.bpm)
            assertEquals(1, fake.deletedRefs.size)
        }
    }

    @Test
    fun weightCompanionCorrectionRecombinesSiblings() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val writer = writer(store, fake)
            store.upsert(
                "account-a",
                CloudRecordMapper.weight(
                    listOf(WeightMeasurement(t, 70.0, bodyFatPercent = 18.5)),
                    now,
                    null,
                ),
            )
            writer.writePending("account-a", CloudRecordMapper.familyMetrics("weight"))
            assertEquals(70.0, fake.weightWrites.single().single().weightKg)

            // Only body fat changes; the write still carries the weight.
            store.upsert(
                "account-a",
                CloudRecordMapper.weight(
                    listOf(WeightMeasurement(t, 70.0, bodyFatPercent = 18.0)),
                    now,
                    null,
                ),
            )
            val result = writer.writePending(
                "account-a",
                CloudRecordMapper.familyMetrics("weight"),
            )
            assertEquals(1, result.written)
            val rewritten = fake.weightWrites.last().single()
            assertEquals(70.0, rewritten.weightKg)
            assertEquals(18.0, rewritten.bodyFatPercent)
        }
    }

    @Test
    fun partialWorkoutWriteStaysFailedForRetry() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val writer = writer(store, fake)
            val session = WorkoutSession(
                startTime = t,
                endTime = t + 3600,
                activityType = "running",
                distanceMeters = 10_000.0,
            )
            val record = CloudRecordMapper.workout(session, 42L, complete = true, now, null)
            assertTrue(record != null)
            store.upsert("account-a", listOf(record))

            fake.workoutComplete = false
            val partial = writer.writePending("account-a", setOf("workouts"))
            assertEquals(0, partial.written)
            assertEquals(1, partial.failed)
            assertEquals(1L, store.pendingCount("account-a"))

            fake.workoutComplete = true
            val retried = writer.writePending("account-a", setOf("workouts"))
            assertEquals(1, retried.written)
            assertEquals(0L, store.pendingCount("account-a"))
            assertEquals(2, fake.workoutWrites.size)
        }
    }

    @Test
    fun eraseIsAccountScoped() = runBlocking {
        withStore { store ->
            val records = CloudRecordMapper.steps(
                listOf(StepsRecord(date = t.toString(), steps = 1200, endTime = t + 899)),
                now,
                null,
            )
            store.upsert("account-a", records)
            store.upsert("account-b", records)
            store.clearAccount("account-a")
            assertEquals(0L, store.recordCount("account-a"))
            assertEquals(1L, store.recordCount("account-b"))
            assertEquals(1L, store.pendingCount("account-b"))
        }
    }

    private fun writer(
        store: LocalHealthRecordStore,
        fake: FakeHealthWriter,
    ) = HealthDestinationWriter(store, fake) { refs -> fake.deletedRefs += refs }

    private suspend fun withStore(block: suspend (LocalHealthRecordStore) -> Unit) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            HealthRecordDatabase.Schema.create(driver)
            block(LocalHealthRecordStore(HealthRecordDatabase(driver)))
        } finally {
            driver.close()
        }
    }
}
