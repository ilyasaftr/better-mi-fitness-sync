package com.bettermifitness.sync.data.localstore

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.bettermifitness.sync.data.api.ActiveCaloriesSample
import com.bettermifitness.sync.data.api.BloodPressureSample
import com.bettermifitness.sync.data.api.DistanceSample
import com.bettermifitness.sync.data.api.HeartRateSample
import com.bettermifitness.sync.data.api.HrvSample
import com.bettermifitness.sync.data.api.SleepSession
import com.bettermifitness.sync.data.api.SleepStage
import com.bettermifitness.sync.data.api.SpO2Sample
import com.bettermifitness.sync.data.api.StepsRecord
import com.bettermifitness.sync.data.api.TemperatureSample
import com.bettermifitness.sync.data.api.Vo2MaxSample
import com.bettermifitness.sync.data.api.WeightMeasurement
import com.bettermifitness.sync.data.api.WorkoutSession
import com.bettermifitness.sync.data.api.WorkoutTimedSample
import com.bettermifitness.sync.data.localstore.db.HealthRecordDatabase
import com.bettermifitness.sync.health.HealthQuotaExceededException
import com.bettermifitness.sync.health.HealthRecordDeleter
import com.bettermifitness.sync.health.HealthRecordRef
import com.bettermifitness.sync.health.HealthSampleWriter
import com.bettermifitness.sync.sync.SyncMethod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class HealthDestinationWriterTest {

    private val now = 1_800_000_000L
    private val t = 1_700_000_100L // inside a 5-minute HR window

    private class FakeHealthWriter : HealthSampleWriter, HealthRecordDeleter {
        var failNextWrite = false
        var writeException: Exception? = null
        var writeAttempts = 0
        val heartRateWrites = mutableListOf<List<HeartRateSample>>()
        val stepsWrites = mutableListOf<List<StepsRecord>>()
        val weightWrites = mutableListOf<List<WeightMeasurement>>()
        val sleepWrites = mutableListOf<List<SleepSession>>()
        val workoutWrites = mutableListOf<List<WorkoutSession>>()
        var workoutComplete = true
        val deletedRefs = mutableListOf<HealthRecordRef>()
        override var unsupportedMetrics: Set<String> = emptySet()
        override var metricsShadowedBySibling: Map<String, String> = emptyMap()
        /** Candidate IDs whose deletion cannot be confirmed. */
        val failDeleteCandidateIds = mutableSetOf<String>()
        var deleteException: Exception? = null
        val temperatureWrites = mutableListOf<List<TemperatureSample>>()
        val bloodPressureWrites = mutableListOf<List<BloodPressureSample>>()

        private fun maybeFail() {
            writeAttempts++
            writeException?.let { throw it }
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
        override suspend fun writeSleep(sessions: List<SleepSession>) {
            maybeFail()
            sleepWrites += sessions
        }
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

        override suspend fun writeBloodPressure(samples: List<BloodPressureSample>) {
            maybeFail()
            bloodPressureWrites += samples
        }
        override suspend fun writeTemperature(samples: List<TemperatureSample>) {
            maybeFail()
            temperatureWrites += samples
        }
        override suspend fun writeVo2Max(samples: List<Vo2MaxSample>) = maybeFail()
        override suspend fun writeHrv(samples: List<HrvSample>) = maybeFail()

        override suspend fun deleteRecords(
            refs: List<HealthRecordRef>,
        ): List<HealthRecordRef> {
            deletedRefs += refs
            deleteException?.let { throw it }
            return refs.filter { ref ->
                ref.candidateIds.any { it in failDeleteCandidateIds }
            }
        }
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
                    source = SyncMethod.MI_CLOUD,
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
                    source = SyncMethod.MI_CLOUD,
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
    fun quotaFailureStopsPassAndLeavesRecordsPending() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val writer = writer(store, fake)
            store.upsert(
                "account-a",
                CloudRecordMapper.steps(
                    listOf(StepsRecord(date = t.toString(), steps = 1200, endTime = t + 899)),
                    now,
                    null,
                    source = SyncMethod.MI_CLOUD,
                ) + CloudRecordMapper.heartRate(
                    listOf(HeartRateSample(t, 70)),
                    now,
                    null,
                    source = SyncMethod.MI_CLOUD,
                ),
            )
            fake.writeException = HealthQuotaExceededException(
                retryAfterMs = 60_000,
                cause = null,
            )
            val thrown = assertFailsWith<HealthQuotaExceededException> {
                writer.writePending("account-a", setOf("steps", "heart_rate"))
            }
            assertEquals(60_000L, thrown.retryAfterMs)
            // The pass stopped at the first family: one attempt, and
            // neither record was marked FAILED.
            assertEquals(1, fake.writeAttempts)
            assertEquals(
                DestinationState.PENDING,
                store.recordWithDestination("account-a", "mifit-steps-$t:15m")?.state,
            )
            assertEquals(
                DestinationState.PENDING,
                store.recordWithDestination("account-a", "mifit-hr-$t")?.state,
            )

            // After backoff the same records write normally.
            fake.writeException = null
            val resumed = writer.writePending("account-a", setOf("steps", "heart_rate"))
            assertEquals(2, resumed.written)
            assertEquals(0L, store.pendingCount("account-a"))
        }
    }

    @Test
    fun quotaFailureDuringWorkoutsStopsRemainingWorkouts() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val records = (0 until 3).map { i ->
                val session = WorkoutSession(
                    startTime = t + i * 7_200L,
                    endTime = t + i * 7_200L + 3_600,
                    activityType = "running",
                )
                CloudRecordMapper.workout(
                    session, 42L, complete = true, now, null,
                    source = SyncMethod.MI_CLOUD,
                )!!
            }
            store.upsert("account-a", records)
            fake.writeException = HealthQuotaExceededException(
                retryAfterMs = 120_000,
                cause = null,
            )
            val thrown = assertFailsWith<HealthQuotaExceededException> {
                writer(store, fake).writePending("account-a", setOf("workouts"))
            }
            assertEquals(120_000L, thrown.retryAfterMs)
            assertEquals(1, fake.writeAttempts)
            assertEquals(3L, store.pendingCount("account-a"))
            val pending = store.pendingForDestination(
                "account-a",
                limit = 10,
                metrics = setOf("workouts"),
            )
            assertTrue(pending.all { it.state == DestinationState.PENDING })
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
                    source = SyncMethod.MI_CLOUD,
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
                    source = SyncMethod.MI_CLOUD,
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
            store.upsert("account-a", CloudRecordMapper.heartRate(samples, now, null, source = SyncMethod.MI_CLOUD))
            writer.writePending("account-a", setOf("heart_rate"))
            assertEquals(3, fake.heartRateWrites.single().size)

            // One corrected sample must not replace the Android window
            // record with a single sample.
            store.upsert(
                "account-a",
                CloudRecordMapper.heartRate(listOf(HeartRateSample(t + 60, 80)), now, null, source = SyncMethod.MI_CLOUD),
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
                    source = SyncMethod.MI_CLOUD,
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
                    source = SyncMethod.MI_CLOUD,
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
            val record = CloudRecordMapper.workout(session, 42L, complete = true, now, null, source = SyncMethod.MI_CLOUD)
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
    fun workoutBacklogPagesPastFailuresWithGlobalProgress() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            // More workouts than one small batch (issue #135): the
            // oldest write fails, the rest must still be attempted
            // in the same pass, and progress counts the backlog.
            val total = HealthDestinationWriter.WORKOUT_BATCH_SIZE + 3
            val records = (0 until total).map { i ->
                val session = WorkoutSession(
                    startTime = t + i * 7_200L,
                    endTime = t + i * 7_200L + 3_600,
                    activityType = "running",
                )
                CloudRecordMapper.workout(
                    session, 42L, complete = true, now, null,
                    source = SyncMethod.MI_CLOUD,
                )!!
            }
            store.upsert("account-a", records)

            var failFirst = true
            fake.workoutComplete = true
            val progress = mutableListOf<Pair<Int, Int>>()
            // First workout write is partial; later ones complete.
            val flaky = object : HealthSampleWriter by fake {
                override suspend fun writeWorkouts(
                    sessions: List<WorkoutSession>,
                ): Boolean {
                    if (failFirst) {
                        failFirst = false
                        fake.workoutWrites += sessions
                        return false
                    }
                    return fake.writeWorkouts(sessions)
                }
            }
            val result = HealthDestinationWriter(store, flaky, fake).writePending(
                "account-a",
                setOf("workouts"),
                onWorkoutProgress = { done, totalCount ->
                    progress += done to totalCount
                },
            )
            assertEquals(total - 1, result.written)
            assertEquals(1, result.failed)
            assertEquals(1L, store.pendingCount("account-a"))
            assertTrue(progress.isNotEmpty())
            assertTrue(progress.all { it.second == total })
            assertEquals(total to total, progress.last())
        }
    }

    @Test
    fun eraseIsAccountScoped() = runBlocking {
        withStore { store ->
            val records = CloudRecordMapper.steps(
                listOf(StepsRecord(date = t.toString(), steps = 1200, endTime = t + 899)),
                now,
                null,
                source = SyncMethod.MI_CLOUD,
            )
            store.upsert("account-a", records)
            store.upsert("account-b", records)
            store.clearAccount("account-a")
            assertEquals(0L, store.recordCount("account-a"))
            assertEquals(1L, store.recordCount("account-b"))
            assertEquals(1L, store.pendingCount("account-b"))
        }
    }

    @Test
    fun historyPeriodRerun_insertsNothingAndWritesNothingNew() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val writer = writer(store, fake)
            val ingestor = CloudIngestor(store)
            // One history period's worth of records, ingested and
            // checkpointed to Health as the period completes.
            val period = listOf(
                CloudRecordMapper.METRIC_STEPS to CloudRecordMapper.steps(
                    listOf(
                        StepsRecord(date = t.toString(), steps = 1200, endTime = t + 899),
                        StepsRecord(date = (t + 900).toString(), steps = 800, endTime = t + 1799),
                    ),
                    now,
                    null,
                    source = SyncMethod.MI_CLOUD,
                ),
                CloudRecordMapper.METRIC_WEIGHT to CloudRecordMapper.weight(
                    listOf(
                        WeightMeasurement(timestamp = t, weightKg = 70.0),
                        WeightMeasurement(timestamp = t + 86_400, weightKg = 70.4),
                    ),
                    now,
                    null,
                    source = SyncMethod.MI_CLOUD,
                ),
            )
            var inserted = 0
            for ((metric, records) in period) {
                inserted += ingestor.ingest("account-a", metric, records.size, records, source = SyncMethod.MI_CLOUD).inserted
                writer.writePending("account-a", CloudRecordMapper.familyMetrics(metric))
            }
            assertEquals(4, inserted)
            assertEquals(0L, store.pendingCount("account-a"))
            val stepsWrites = fake.stepsWrites.size
            val weightWrites = fake.weightWrites.size

            // Interruption + resume re-runs the same period: identity
            // dedupe inserts 0 new and Health is not rewritten.
            for ((metric, records) in period) {
                val rerun = ingestor.ingest("account-a", metric, records.size, records, source = SyncMethod.MI_CLOUD)
                assertEquals(0, rerun.inserted, metric)
                assertEquals(records.size, rerun.duplicatesSkipped, metric)
                val written = writer.writePending(
                    "account-a",
                    CloudRecordMapper.familyMetrics(metric),
                )
                assertEquals(0, written.written, metric)
            }
            assertEquals(stepsWrites, fake.stepsWrites.size)
            assertEquals(weightWrites, fake.weightWrites.size)
            assertEquals(4L, store.recordCount("account-a"))
        }
    }

    @Test
    fun undecodableSleepFailsWithoutBlockingBatch() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val writer = writer(store, fake)
            val good = CloudRecordMapper.sleep(
                listOf(
                    SleepSession(
                        startTime = t,
                        endTime = t + 28_800,
                        stages = listOf(SleepStage(t, t + 28_800, 3)),
                    ),
                ),
                now,
                null,
                source = SyncMethod.MI_CLOUD,
            ).single()
            val corrupt = CloudRecordMapper.sleep(
                listOf(
                    SleepSession(
                        startTime = t + 86_400,
                        endTime = t + 115_200,
                        stages = listOf(SleepStage(t + 86_400, t + 115_200, 3)),
                    ),
                ),
                now,
                null,
                source = SyncMethod.MI_CLOUD,
            ).single().copy(payloadJson = "{not json")
            store.upsert("account-a", listOf(good, corrupt))

            val result = writer.writePending("account-a", setOf("sleep"))
            assertEquals(1, result.written)
            assertEquals(1, result.failed)
            assertEquals(setOf(corrupt.fingerprint), result.failedFingerprints)
            assertEquals(1, fake.sleepWrites.single().size)
            // Corrupt record stays pending for retry, never WRITTEN.
            assertEquals(1L, store.pendingCount("account-a"))
        }
    }

    @Test
    fun siblingMissingWeightFailsInsteadOfMarkingWritten() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val writer = writer(store, fake)
            val companionOnly = CloudRecordMapper.weight(
                listOf(WeightMeasurement(t, 70.0, bodyFatPercent = 18.5)),
                now,
                null,
                source = SyncMethod.MI_CLOUD,
            ).filter { it.metric != "weight" }
            store.upsert("account-a", companionOnly)

            val result = writer.writePending(
                "account-a",
                CloudRecordMapper.familyMetrics("weight"),
            )
            assertEquals(0, result.written)
            assertEquals(companionOnly.size, result.failed)
            assertTrue(fake.weightWrites.isEmpty())
            assertEquals(companionOnly.size.toLong(), store.pendingCount("account-a"))
        }
    }

    private fun stepsPieces(
        bucket: Long,
        vararg pieces: Triple<Long, Long, Int>,
    ) = CloudRecordMapper.steps(
        pieces.map { (start, end, steps) ->
            StepsRecord(
                date = start.toString(),
                steps = steps,
                endTime = end,
                workoutAdjusted = true,
            )
        },
        now,
        null,
        source = SyncMethod.MI_CLOUD,
    )

    private fun legacyTombstone(bucket: Long) =
        CloudRecordMapper.legacyActivityTombstone(
            CloudRecordMapper.METRIC_STEPS, bucket, now, null, SyncMethod.MI_CLOUD,
        )

    @Test
    fun rangeReplacement_migratesLegacyBucketAndIsIdempotent() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val writer = writer(store, fake)
            val bucket = t - 900
            // Pre-#106 local row: adjusted 15-minute bucket, written.
            store.upsert(
                "account-a",
                listOf(
                    LocalHealthRecord(
                        fingerprint = "mifit-steps-$bucket:15m",
                        metric = "steps",
                        timestampSeconds = bucket,
                        endTimestampSeconds = bucket + 899,
                        value = 700.0,
                        source = SyncMethod.MI_CLOUD,
                        payloadJson = "",
                        observedAtSeconds = now,
                        flags = CloudRecordMapper.FLAG_WORKOUT_ADJUSTED,
                    ),
                ),
            )
            writer.writePending("account-a", setOf("steps"))
            assertTrue(fake.deletedRefs.isEmpty())

            // New geometry: two pieces around a workout. The legacy
            // bucket row retires and its :15m Health record is
            // deleted by ID after the pieces land.
            val pieces = stepsPieces(
                bucket,
                Triple(bucket, bucket + 299, 300),
                Triple(bucket + 600, bucket + 899, 200),
            )
            val replaced = store.replaceRange(
                accountId = "account-a",
                metric = "steps",
                rangeStartSeconds = bucket,
                rangeEndExclusiveSeconds = bucket + 900,
                records = pieces,
                tombstones = listOf(legacyTombstone(bucket)),
            )
            assertEquals(2, replaced.upsert.inserted)
            val written = writer.writePending("account-a", setOf("steps"))
            assertEquals(2, written.written)
            val deletedIds = fake.deletedRefs.flatMap { it.candidateIds }
            assertTrue("mifit-steps-$bucket:15m" in deletedIds, "$deletedIds")
            assertEquals(2L, store.recordCount("account-a"))
            assertEquals(0L, store.pendingCount("account-a"))

            // Repeated sync: duplicates only, no rewrite, no re-delete,
            // and a plain re-ingest of the legacy bucket cannot
            // resurrect the retired tombstone.
            val deletesBefore = fake.deletedRefs.size
            val writesBefore = fake.stepsWrites.size
            val again = store.replaceRange(
                accountId = "account-a",
                metric = "steps",
                rangeStartSeconds = bucket,
                rangeEndExclusiveSeconds = bucket + 900,
                records = pieces,
                tombstones = listOf(legacyTombstone(bucket)),
            )
            assertEquals(2, again.upsert.duplicatesSkipped)
            store.upsert(
                "account-a",
                CloudRecordMapper.steps(
                    listOf(
                        StepsRecord(
                            date = bucket.toString(),
                            steps = 1200,
                            endTime = bucket + 899,
                        ),
                    ),
                    now,
                    null,
                    source = SyncMethod.MI_CLOUD,
                ),
            )
            val idle = writer.writePending("account-a", setOf("steps"))
            assertEquals(0, idle.written)
            assertEquals(deletesBefore, fake.deletedRefs.size)
            assertEquals(writesBefore, fake.stepsWrites.size)
            assertEquals(2L, store.recordCount("account-a"))
        }
    }

    @Test
    fun rangeReplacement_boundaryCorrectionRetiresOldPieces() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val writer = writer(store, fake)
            val bucket = t - 900
            suspend fun replaceAndWrite(
                pieces: List<LocalHealthRecord>,
                tombstones: List<LocalHealthRecord> = emptyList(),
            ) {
                store.replaceRange(
                    accountId = "account-a",
                    metric = "steps",
                    rangeStartSeconds = bucket,
                    rangeEndExclusiveSeconds = bucket + 900,
                    records = pieces,
                    tombstones = tombstones,
                )
                writer.writePending("account-a", setOf("steps"))
            }
            replaceAndWrite(
                stepsPieces(
                    bucket,
                    Triple(bucket, bucket + 299, 300),
                    Triple(bucket + 600, bucket + 899, 200),
                ),
                listOf(legacyTombstone(bucket)),
            )
            assertEquals(2L, store.recordCount("account-a"))

            // Workout boundary moves: old pieces retire by ID, new
            // pieces land, nothing overlaps or double-counts locally.
            fake.deletedRefs.clear()
            replaceAndWrite(
                stepsPieces(
                    bucket,
                    Triple(bucket, bucket + 119, 100),
                    Triple(bucket + 480, bucket + 899, 250),
                ),
                listOf(legacyTombstone(bucket)),
            )
            val deletedIds = fake.deletedRefs.flatMap { it.candidateIds }
            assertTrue(
                "mifit-steps-$bucket-${bucket + 299}:piece" in deletedIds,
                "$deletedIds",
            )
            assertTrue(
                "mifit-steps-${bucket + 600}-${bucket + 899}:piece" in deletedIds,
                "$deletedIds",
            )
            assertEquals(2L, store.recordCount("account-a"))
            assertEquals(0L, store.pendingCount("account-a"))

            // Workout removed: legacy bucket returns through the
            // authoritative replacement, pieces retire.
            fake.deletedRefs.clear()
            replaceAndWrite(
                CloudRecordMapper.steps(
                    listOf(
                        StepsRecord(
                            date = bucket.toString(),
                            steps = 1200,
                            endTime = bucket + 899,
                        ),
                    ),
                    now,
                    null,
                    source = SyncMethod.MI_CLOUD,
                ),
            )
            assertEquals(1L, store.recordCount("account-a"))
            assertEquals(1200, fake.stepsWrites.last().single().steps)
            val pieceDeletes = fake.deletedRefs.flatMap { it.candidateIds }
            assertTrue(
                "mifit-steps-$bucket-${bucket + 119}:piece" in pieceDeletes,
                "$pieceDeletes",
            )
        }
    }

    @Test
    fun rangeReplacement_failedWriteKeepsLegacyUntilRetry() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val writer = writer(store, fake)
            val bucket = t - 900
            store.upsert(
                "account-a",
                CloudRecordMapper.steps(
                    listOf(
                        StepsRecord(
                            date = bucket.toString(),
                            steps = 1200,
                            endTime = bucket + 899,
                        ),
                    ),
                    now,
                    null,
                    source = SyncMethod.MI_CLOUD,
                ),
            )
            writer.writePending("account-a", setOf("steps"))
            store.replaceRange(
                accountId = "account-a",
                metric = "steps",
                rangeStartSeconds = bucket,
                rangeEndExclusiveSeconds = bucket + 900,
                records = stepsPieces(bucket, Triple(bucket, bucket + 299, 300)),
                tombstones = listOf(legacyTombstone(bucket)),
            )
            fake.failNextWrite = true
            val failed = writer.writePending("account-a", setOf("steps"))
            assertEquals(1, failed.failed)
            // Replacement did not land, so the legacy Health record
            // must not be deleted yet.
            assertTrue(fake.deletedRefs.isEmpty())
            val retried = writer.writePending("account-a", setOf("steps"))
            assertEquals(1, retried.written)
            val deletedIds = fake.deletedRefs.flatMap { it.candidateIds }
            assertTrue("mifit-steps-$bucket:15m" in deletedIds, "$deletedIds")
            assertEquals(1L, store.recordCount("account-a"))
        }
    }

    @Test
    fun unsupportedWeightCompanionsAreNotWrittenCountedOrReprocessed() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            fake.unsupportedMetrics = setOf(
                "bmi",
                "body_water_percent",
                "muscle_mass",
                "muscle_percent",
                "visceral_fat",
                "protein_percent",
                "protein_mass",
                "fat_mass",
            )
            val writer = writer(store, fake)
            val records = CloudRecordMapper.weight(
                listOf(
                    WeightMeasurement(
                        timestamp = t,
                        weightKg = 70.0,
                        bodyFatPercent = 18.5,
                        bmi = 22.9,
                        bodyWaterPercent = 55.0,
                        muscleMassKg = 28.0,
                        musclePercent = 40.0,
                        visceralFat = 8.0,
                        proteinPercent = 16.0,
                        proteinMassKg = 11.2,
                        fatMassKg = 13.0,
                    ),
                ),
                now,
                null,
                source = SyncMethod.MI_CLOUD,
            )
            store.upsert("account-a", records)

            val result = writer.writePending(
                "account-a",
                CloudRecordMapper.familyMetrics("weight"),
            )
            // Only weight + body fat land in Health; the eight
            // companions the platform cannot represent are unsupported,
            // never written and never failed.
            assertEquals(2, result.written)
            assertEquals(8, result.unsupported)
            assertEquals(0, result.failed)
            assertEquals(0L, store.pendingCount("account-a"))
            val unsupported = records.filter { it.metric in fake.unsupportedMetrics }
            assertEquals(
                unsupported.map { it.fingerprint }.toSet(),
                result.unsupportedFingerprints,
            )
            for (record in unsupported) {
                assertEquals(
                    DestinationState.UNSUPPORTED,
                    store.recordWithDestination("account-a", record.fingerprint)?.state,
                    record.metric,
                )
            }

            // Not reprocessed on the next sync while still unsupported.
            val again = writer.writePending(
                "account-a",
                CloudRecordMapper.familyMetrics("weight"),
            )
            assertEquals(0, again.written)
            assertEquals(0, again.unsupported)
            assertEquals(1, fake.weightWrites.size)

            // Support appears: requeued and written on the next pass.
            fake.unsupportedMetrics = emptySet()
            val supported = writer.writePending(
                "account-a",
                CloudRecordMapper.familyMetrics("weight"),
            )
            assertEquals(8, supported.written)
            assertEquals(0, supported.unsupported)
            for (record in unsupported) {
                assertEquals(
                    DestinationState.WRITTEN,
                    store.recordWithDestination("account-a", record.fingerprint)?.state,
                    record.metric,
                )
            }
        }
    }

    @Test
    fun bloodPressurePulseIsUnsupportedNotWritten() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            fake.unsupportedMetrics = setOf("blood_pressure_pulse")
            val writer = writer(store, fake)
            store.upsert(
                "account-a",
                CloudRecordMapper.bloodPressure(
                    listOf(BloodPressureSample(t, 120, 80, pulseBpm = 62)),
                    now,
                    null,
                    source = SyncMethod.MI_CLOUD,
                ),
            )
            val result = writer.writePending(
                "account-a",
                CloudRecordMapper.familyMetrics("blood_pressure"),
            )
            assertEquals(2, result.written)
            assertEquals(1, result.unsupported)
            assertEquals(0, result.failed)
            assertEquals(62, fake.bloodPressureWrites.single().single().pulseBpm)
            assertEquals(0L, store.pendingCount("account-a"))
        }
    }

    @Test
    fun shadowedSkinTemperatureIsUnsupportedOnlyWithBodySibling() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            fake.metricsShadowedBySibling = mapOf(
                "skin_temperature" to "body_temperature",
            )
            val writer = writer(store, fake)
            store.upsert(
                "account-a",
                CloudRecordMapper.temperature(
                    listOf(
                        TemperatureSample(t, bodyCelsius = 36.6, skinCelsius = 33.1),
                        TemperatureSample(t + 3600, skinCelsius = 33.4),
                    ),
                    now,
                    null,
                    source = SyncMethod.MI_CLOUD,
                ),
            )
            val result = writer.writePending(
                "account-a",
                CloudRecordMapper.familyMetrics("temperature"),
            )
            // Body + skin-only fallback write; skin next to body is
            // dropped by the platform writer, so it is unsupported.
            assertEquals(2, result.written)
            assertEquals(1, result.unsupported)
            assertEquals(0, result.failed)
            assertEquals(0L, store.pendingCount("account-a"))

            val again = writer.writePending(
                "account-a",
                CloudRecordMapper.familyMetrics("temperature"),
            )
            assertEquals(0, again.written)
            assertEquals(0, again.unsupported)
        }
    }

    @Test
    fun retirementFailedDeleteStaysRetryableUntilConfirmed() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val writer = writer(store, fake)
            val bucket = t - 900
            store.replaceRange(
                accountId = "account-a",
                metric = "steps",
                rangeStartSeconds = bucket,
                rangeEndExclusiveSeconds = bucket + 900,
                records = stepsPieces(
                    bucket,
                    Triple(bucket, bucket + 299, 300),
                    Triple(bucket + 600, bucket + 899, 200),
                ),
                tombstones = listOf(legacyTombstone(bucket)),
            )
            writer.writePending("account-a", setOf("steps"))

            // Boundary moves: both pieces retire, one delete fails.
            val retiringPiece = "mifit-steps-$bucket-${bucket + 299}:piece"
            fake.failDeleteCandidateIds += retiringPiece
            store.replaceRange(
                accountId = "account-a",
                metric = "steps",
                rangeStartSeconds = bucket,
                rangeEndExclusiveSeconds = bucket + 900,
                records = stepsPieces(
                    bucket,
                    Triple(bucket, bucket + 119, 100),
                    Triple(bucket + 480, bucket + 899, 250),
                ),
                tombstones = listOf(legacyTombstone(bucket)),
            )
            val result = writer.writePending("account-a", setOf("steps"))
            assertEquals(2, result.written)
            assertEquals(0, result.failed)

            // Confirmed piece finalized; failed piece stays
            // RETIRE_PENDING with the reason recorded.
            val failed = store.recordWithDestination("account-a", retiringPiece)
            assertEquals(DestinationState.RETIRE_PENDING, failed?.state)
            assertTrue(failed?.lastError?.isNotBlank() == true, "${failed?.lastError}")
            val confirmed = store.recordWithDestination(
                "account-a",
                "mifit-steps-${bucket + 600}-${bucket + 899}:piece",
            )
            assertEquals(DestinationState.RETIRED, confirmed?.state)

            // Next sync retries the delete even with nothing pending.
            fake.failDeleteCandidateIds.clear()
            fake.deletedRefs.clear()
            writer.writePending("account-a", setOf("steps"))
            assertTrue(
                fake.deletedRefs.any { retiringPiece in it.candidateIds },
                "${fake.deletedRefs}",
            )
            assertEquals(
                DestinationState.RETIRED,
                store.recordWithDestination("account-a", retiringPiece)?.state,
            )
        }
    }

    @Test
    fun retirementDeleterThrowingKeepsRetirementsRetryable() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val writer = writer(store, fake)
            val bucket = t - 900
            store.replaceRange(
                accountId = "account-a",
                metric = "steps",
                rangeStartSeconds = bucket,
                rangeEndExclusiveSeconds = bucket + 900,
                records = stepsPieces(bucket, Triple(bucket, bucket + 299, 300)),
                tombstones = listOf(legacyTombstone(bucket)),
            )
            fake.deleteException = IllegalStateException("health unavailable")
            // The replacement write still lands and is counted; the
            // unconfirmed retirement does not fail the pass.
            val result = writer.writePending("account-a", setOf("steps"))
            assertEquals(1, result.written)
            assertEquals(0, result.failed)
            val tombstone = store.recordWithDestination(
                "account-a",
                "mifit-steps-$bucket:15m",
            )
            assertEquals(DestinationState.RETIRE_PENDING, tombstone?.state)
            assertEquals("health unavailable", tombstone?.lastError)

            fake.deleteException = null
            writer.writePending("account-a", setOf("steps"))
            assertEquals(
                DestinationState.RETIRED,
                store.recordWithDestination("account-a", "mifit-steps-$bucket:15m")?.state,
            )
        }
    }

    @Test
    fun correctionDeleteFailureDoesNotBlockRewrite() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val writer = writer(store, fake)
            store.upsert(
                "account-a",
                CloudRecordMapper.steps(
                    listOf(StepsRecord(date = t.toString(), steps = 1200, endTime = t + 899)),
                    now,
                    null,
                    source = SyncMethod.MI_CLOUD,
                ),
            )
            writer.writePending("account-a", setOf("steps"))

            fake.failDeleteCandidateIds += "mifit-steps-$t:15m"
            store.upsert(
                "account-a",
                CloudRecordMapper.steps(
                    listOf(StepsRecord(date = t.toString(), steps = 1150, endTime = t + 899)),
                    now,
                    null,
                    source = SyncMethod.MI_CLOUD,
                ),
            )
            val result = writer.writePending("account-a", setOf("steps"))
            assertEquals(1, result.written)
            assertEquals(1150, fake.stepsWrites.last().single().steps)
            assertEquals(0L, store.pendingCount("account-a"))
        }
    }

    @Test
    fun sessionFenceTripped_writesNothingAndKeepsRecordsPending() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val writer = writer(store, fake)
            store.upsert(
                "account-a",
                CloudRecordMapper.steps(
                    listOf(StepsRecord(date = t.toString(), steps = 1200, endTime = t + 899)),
                    now,
                    null,
                    source = SyncMethod.MI_CLOUD,
                ),
            )

            // Logout already landed: no Health write, no store
            // mutation, the record stays pending for the next
            // same-account sign-in.
            val fenced = writer.writePending(
                "account-a",
                setOf("steps"),
                sessionFence = { false },
            )
            assertTrue(fenced.sessionChanged)
            assertEquals(0, fenced.written)
            assertEquals(0, fenced.failed)
            assertTrue(fake.stepsWrites.isEmpty())
            assertEquals(1L, store.pendingCount("account-a"))

            // The same record lands once the session is live again.
            val written = writer.writePending("account-a", setOf("steps"))
            assertEquals(1, written.written)
            assertEquals(0L, store.pendingCount("account-a"))
        }
    }

    @Test
    fun sourceDeletedHeartRateSample_retiresAndRewritesWindow() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val writer = writer(store, fake)
            store.upsert(
                "account-a",
                CloudRecordMapper.heartRate(
                    listOf(
                        HeartRateSample(t, 70),
                        HeartRateSample(t + 60, 72),
                        HeartRateSample(t + 120, 74),
                        // Outside the replacement range below.
                        HeartRateSample(t + 7_200, 68),
                    ),
                    now,
                    null,
                    source = SyncMethod.MI_CLOUD,
                ),
            )
            writer.writePending("account-a", setOf("heart_rate"))

            // A provably complete fetch no longer returns the
            // middle sample: it retires unflagged (a source
            // deletion, not workout suppression), its Health copy
            // is deleted, and the window rewrites with survivors.
            // The sample outside the range is untouched.
            store.replaceRange(
                accountId = "account-a",
                metric = "heart_rate",
                rangeStartSeconds = t - 3_600,
                rangeEndExclusiveSeconds = t + 3_600,
                records = CloudRecordMapper.heartRate(
                    listOf(HeartRateSample(t, 70), HeartRateSample(t + 120, 74)),
                    now,
                    null,
                    source = SyncMethod.MI_CLOUD,
                ),
            )
            val result = writer.writePending("account-a", setOf("heart_rate"))
            assertEquals(0, result.failed)
            val deleted = store.recordWithDestination("account-a", "mifit-hr-${t + 60}")
            assertEquals(DestinationState.RETIRED, deleted?.state)
            assertEquals(
                0L,
                deleted!!.record.flags and
                    CloudRecordMapper.FLAG_SUPPRESSED_BY_WORKOUT_HR,
            )
            assertTrue(
                fake.deletedRefs.any { "mifit-hr-${t + 60}" in it.candidateIds },
                "${fake.deletedRefs}",
            )
            assertEquals(
                listOf(t, t + 120),
                fake.heartRateWrites.last().map { it.timestamp },
            )
            assertEquals(
                DestinationState.WRITTEN,
                store.recordWithDestination("account-a", "mifit-hr-${t + 7_200}")?.state,
            )
        }
    }

    @Test
    fun deletedBloodPressurePulse_siblingsRewriteWithoutIt() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            fake.unsupportedMetrics = setOf("blood_pressure_pulse")
            val writer = writer(store, fake)
            val family = CloudRecordMapper.familyMetrics("blood_pressure")
            store.upsert(
                "account-a",
                CloudRecordMapper.bloodPressure(
                    listOf(BloodPressureSample(t, 120, 80, pulseBpm = 62)),
                    now,
                    null,
                    source = SyncMethod.MI_CLOUD,
                ),
            )
            writer.writePending("account-a", family)
            assertEquals(62, fake.bloodPressureWrites.single().single().pulseBpm)

            // The source drops the pulse but keeps the reading. The
            // pulse record retires; deleting by the shared blood
            // pressure ID removes the combined Health record, so
            // systolic and diastolic rewrite it without the pulse.
            val kept = CloudRecordMapper.bloodPressure(
                listOf(BloodPressureSample(t, 120, 80)),
                now,
                null,
                source = SyncMethod.MI_CLOUD,
            )
            for (storeMetric in family) {
                store.replaceRange(
                    accountId = "account-a",
                    metric = storeMetric,
                    rangeStartSeconds = t - 3_600,
                    rangeEndExclusiveSeconds = t + 3_600,
                    records = kept.filter { it.metric == storeMetric },
                )
            }
            val result = writer.writePending("account-a", family)
            assertEquals(0, result.failed)
            assertEquals(
                DestinationState.RETIRED,
                store.recordWithDestination("account-a", "mifit-bp-$t:pulse")?.state,
            )
            val rewritten = fake.bloodPressureWrites.last().single()
            assertEquals(120, rewritten.systolicMmhg)
            assertEquals(80, rewritten.diastolicMmhg)
            assertEquals(null, rewritten.pulseBpm)
            assertEquals(
                DestinationState.WRITTEN,
                store.recordWithDestination("account-a", "mifit-bp-$t:sys")?.state,
            )
            assertEquals(0L, store.pendingCount("account-a"))
        }
    }

    private fun workoutWithHeartRate(
        series: List<WorkoutTimedSample>,
    ) = CloudRecordMapper.workout(
        session = WorkoutSession(
            startTime = t,
            endTime = t + 1_800,
            activityType = "running",
            heartRateSeries = series,
        ),
        summaryFingerprint = 42L,
        complete = true,
        observedAtSeconds = now,
        ingestRunId = null,
        source = SyncMethod.MI_CLOUD,
    )!!

    private fun backgroundHeartRate() = CloudRecordMapper.heartRate(
        listOf(
            HeartRateSample(t, 70),
            HeartRateSample(t + 60, 140),
            HeartRateSample(t + 120, 150),
            HeartRateSample(t + 180, 145),
            HeartRateSample(t + 240, 72),
        ),
        now,
        null,
        source = SyncMethod.MI_CLOUD,
    )

    private fun workoutSeries() = listOf(
        WorkoutTimedSample(t + 60, 140.0),
        WorkoutTimedSample(t + 120, 150.0),
        WorkoutTimedSample(t + 180, 145.0),
    )

    @Test
    fun workoutHeartRate_backgroundFirstRetiresAndRewritesWindow() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val writer = writer(store, fake)
            // Background samples land first, all in one Android
            // 5-minute window record.
            store.upsert("account-a", backgroundHeartRate())
            writer.writePending("account-a", setOf("heart_rate"))
            assertEquals(5, fake.heartRateWrites.single().size)

            // The workout arrives later with the same minutes as its
            // series. Reconciliation retires the background copies
            // and rewrites the window with only the survivors, so
            // the workout minutes are weighted once.
            store.upsert("account-a", listOf(workoutWithHeartRate(workoutSeries())))
            writer.writePending("account-a", setOf("workouts"))
            val result = writer.reconcileWorkoutHeartRate(
                "account-a",
                t - 3_600,
                t + 3_600,
            )
            assertEquals(0, result.failed)
            for (offset in listOf(60L, 120L, 180L)) {
                val retired = store.recordWithDestination(
                    "account-a",
                    "mifit-hr-${t + offset}",
                )
                assertEquals(DestinationState.RETIRED, retired?.state)
                assertTrue(
                    retired!!.record.flags and
                        CloudRecordMapper.FLAG_SUPPRESSED_BY_WORKOUT_HR != 0L,
                )
            }
            assertEquals(
                listOf(t, t + 240),
                fake.heartRateWrites.last().map { it.timestamp },
            )
            for (offset in listOf(0L, 240L)) {
                assertEquals(
                    DestinationState.WRITTEN,
                    store.recordWithDestination(
                        "account-a",
                        "mifit-hr-${t + offset}",
                    )?.state,
                )
            }
            assertEquals(0L, store.pendingCount("account-a"))
        }
    }

    @Test
    fun workoutHeartRate_workoutFirstBackgroundNeverWritten() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val writer = writer(store, fake)
            store.upsert("account-a", listOf(workoutWithHeartRate(workoutSeries())))
            writer.writePending("account-a", setOf("workouts"))

            // Background samples ingest after the workout: the
            // covered ones retire before any Health write, the rest
            // of the window writes normally.
            store.upsert("account-a", backgroundHeartRate())
            val result = writer.reconcileWorkoutHeartRate(
                "account-a",
                t - 3_600,
                t + 3_600,
            )
            assertEquals(0, result.failed)
            // Covered samples are never in a Health write. The
            // survivors may write twice: once as pending, once
            // after the retirement delete removes their Android
            // window record along with the retired copies.
            assertTrue(fake.heartRateWrites.isNotEmpty())
            for (write in fake.heartRateWrites) {
                assertEquals(listOf(t, t + 240), write.map { it.timestamp })
            }
            for (offset in listOf(60L, 120L, 180L)) {
                assertEquals(
                    DestinationState.RETIRED,
                    store.recordWithDestination(
                        "account-a",
                        "mifit-hr-${t + offset}",
                    )?.state,
                )
            }
            assertEquals(0L, store.pendingCount("account-a"))
        }
    }

    @Test
    fun workoutHeartRate_seriesRemovedRestoresBackground() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val writer = writer(store, fake)
            store.upsert("account-a", backgroundHeartRate())
            writer.writePending("account-a", setOf("heart_rate"))
            store.upsert("account-a", listOf(workoutWithHeartRate(workoutSeries())))
            writer.writePending("account-a", setOf("workouts"))
            writer.reconcileWorkoutHeartRate("account-a", t - 3_600, t + 3_600)
            assertEquals(
                listOf(t, t + 240),
                fake.heartRateWrites.last().map { it.timestamp },
            )

            // The workout is corrected to carry no series: the
            // flagged background samples are the only copy again
            // and come back, flag cleared.
            store.upsert("account-a", listOf(workoutWithHeartRate(emptyList())))
            writer.writePending("account-a", setOf("workouts"))
            val result = writer.reconcileWorkoutHeartRate(
                "account-a",
                t - 3_600,
                t + 3_600,
            )
            assertEquals(0, result.failed)
            assertEquals(
                listOf(t, t + 60, t + 120, t + 180, t + 240),
                fake.heartRateWrites.last().map { it.timestamp },
            )
            for (offset in listOf(60L, 120L, 180L)) {
                val restored = store.recordWithDestination(
                    "account-a",
                    "mifit-hr-${t + offset}",
                )
                assertEquals(DestinationState.WRITTEN, restored?.state)
                assertEquals(
                    0L,
                    restored!!.record.flags and
                        CloudRecordMapper.FLAG_SUPPRESSED_BY_WORKOUT_HR,
                )
            }
        }
    }

    @Test
    fun workoutHeartRate_unconfirmedDeleteKeepsWindowUntilRetry() = runBlocking {
        withStore { store ->
            val fake = FakeHealthWriter()
            val writer = writer(store, fake)
            store.upsert("account-a", backgroundHeartRate())
            writer.writePending("account-a", setOf("heart_rate"))
            store.upsert("account-a", listOf(workoutWithHeartRate(workoutSeries())))
            writer.writePending("account-a", setOf("workouts"))

            // The retirement delete cannot be confirmed: samples
            // stay RETIRE_PENDING and the window is not rewritten
            // under a delete that will retry.
            fake.failDeleteCandidateIds += "mifit-hr-${t + 60}"
            writer.reconcileWorkoutHeartRate("account-a", t - 3_600, t + 3_600)
            assertEquals(1, fake.heartRateWrites.size)
            assertEquals(
                DestinationState.RETIRE_PENDING,
                store.recordWithDestination("account-a", "mifit-hr-${t + 60}")?.state,
            )

            fake.failDeleteCandidateIds.clear()
            writer.reconcileWorkoutHeartRate("account-a", t - 3_600, t + 3_600)
            assertEquals(
                listOf(t, t + 240),
                fake.heartRateWrites.last().map { it.timestamp },
            )
            assertEquals(
                DestinationState.RETIRED,
                store.recordWithDestination("account-a", "mifit-hr-${t + 60}")?.state,
            )
        }
    }

    private fun writer(
        store: LocalHealthRecordStore,
        fake: FakeHealthWriter,
    ) = HealthDestinationWriter(store, fake, fake)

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
