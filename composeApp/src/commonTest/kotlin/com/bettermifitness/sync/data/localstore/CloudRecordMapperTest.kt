package com.bettermifitness.sync.data.localstore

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
import com.bettermifitness.sync.sync.SyncMethod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CloudRecordMapperTest {

    private val now = 1_800_000_000L
    private val t = 1_700_000_000L

    @Test
    fun pointSamplesUseTypedValueAndNoPayload() {
        val hr = CloudRecordMapper.heartRate(listOf(HeartRateSample(t, 72, 28)), now, "run-1", source = SyncMethod.MI_CLOUD)
        assertEquals(1, hr.size)
        assertEquals("heart_rate", hr.single().metric)
        assertEquals(72.0, hr.single().value)
        assertEquals("", hr.single().payloadJson)
        assertEquals(28, hr.single().timezoneQuarterHours)
        assertEquals(
            listOf(HeartRateSample(t, 72, 28)),
            CloudRecordMapper.toHeartRateSamples(hr),
        )

        val resting = CloudRecordMapper.restingHeartRate(listOf(HeartRateSample(t, 55)), now, null, source = SyncMethod.MI_CLOUD)
        assertEquals("resting_heart_rate", resting.single().metric)
        assertNotEquals(hr.single().fingerprint, resting.single().fingerprint)

        val spo2 = CloudRecordMapper.spo2(listOf(SpO2Sample(t, 98)), now, null, source = SyncMethod.MI_CLOUD)
        assertEquals(98.0, spo2.single().value)
        assertEquals(listOf(SpO2Sample(t, 98)), CloudRecordMapper.toSpO2Samples(spo2))

        val hrv = CloudRecordMapper.hrv(listOf(HrvSample(t, 42.5)), now, null, source = SyncMethod.MI_CLOUD)
        assertEquals(42.5, hrv.single().value)
        assertEquals(listOf(HrvSample(t, 42.5)), CloudRecordMapper.toHrvSamples(hrv))

        val vo2 = CloudRecordMapper.vo2Max(listOf(Vo2MaxSample(t, 38.0)), now, null, source = SyncMethod.MI_CLOUD)
        assertEquals(38.0, vo2.single().value)
        assertEquals(listOf(Vo2MaxSample(t, 38.0)), CloudRecordMapper.toVo2MaxSamples(vo2))
    }

    @Test
    fun sourceIsStampedFromParameter() {
        val cloud = CloudRecordMapper.heartRate(
            listOf(HeartRateSample(t, 72)),
            now,
            null,
            source = SyncMethod.MI_CLOUD,
        )
        assertEquals(SyncMethod.MI_CLOUD, cloud.single().source)

        val ble = CloudRecordMapper.heartRate(
            listOf(HeartRateSample(t, 72)),
            now,
            null,
            source = SyncMethod.DIRECT_BLE,
        )
        assertEquals(SyncMethod.DIRECT_BLE, ble.single().source)
        // Provenance is not identity: same record, either source.
        assertEquals(cloud.single().fingerprint, ble.single().fingerprint)

        val sleep = CloudRecordMapper.sleep(
            listOf(
                SleepSession(
                    startTime = t,
                    endTime = t + 28_800,
                    inBedStart = t,
                    inBedEnd = t + 28_800,
                    stages = listOf(SleepStage(t, t + 28_800, 3)),
                ),
            ),
            now,
            null,
            source = SyncMethod.DIRECT_BLE,
        )
        assertEquals(SyncMethod.DIRECT_BLE, sleep.single().source)

        val workout = CloudRecordMapper.workout(
            WorkoutSession(
                startTime = t,
                endTime = t + 3600,
                activityType = "running",
                distanceMeters = 10_000.0,
                totalSteps = 9_000,
            ),
            summaryFingerprint = 123L,
            complete = true,
            now,
            null,
            source = SyncMethod.DIRECT_BLE,
        )
        assertEquals(SyncMethod.DIRECT_BLE, workout?.source)
    }

    @Test
    fun invalidSamplesAreNormalizedOutBeforeIngest() {
        val records = CloudRecordMapper.heartRate(
            listOf(HeartRateSample(t, 72), HeartRateSample(t + 60, 300)),
            now,
            null,
            source = SyncMethod.MI_CLOUD,
        )
        assertEquals(1, records.size)
    }

    @Test
    fun intervalAggregatesKeepIntervalAndAdjustedFlag() {
        val steps = CloudRecordMapper.steps(
            listOf(
                StepsRecord(
                    date = t.toString(),
                    steps = 1200,
                    tzIn15Min = 28,
                    workoutAdjusted = true,
                    endTime = t + 899,
                ),
            ),
            now,
            null,
            source = SyncMethod.MI_CLOUD,
        )
        val record = steps.single()
        assertEquals("steps", record.metric)
        assertEquals(t, record.timestampSeconds)
        assertEquals(t + 899, record.endTimestampSeconds)
        assertEquals(1200.0, record.value)
        assertEquals("", record.payloadJson)
        val decoded = CloudRecordMapper.toStepsRecords(steps).single()
        assertEquals(1200, decoded.steps)
        assertTrue(decoded.workoutAdjusted)
        assertEquals(t + 899, decoded.endTime)

        val distance = CloudRecordMapper.distance(
            listOf(DistanceSample(t, t + 899, 850.5, workoutAdjusted = true)),
            now,
            null,
            source = SyncMethod.MI_CLOUD,
        )
        assertEquals(850.5, CloudRecordMapper.toDistanceSamples(distance).single().meters)
        assertTrue(CloudRecordMapper.toDistanceSamples(distance).single().workoutAdjusted)

        val calories = CloudRecordMapper.activeCalories(
            listOf(ActiveCaloriesSample(t, t + 899, 42.0)),
            now,
            null,
            source = SyncMethod.MI_CLOUD,
        )
        assertEquals(
            42.0,
            CloudRecordMapper.toActiveCaloriesSamples(calories).single().kilocalories,
        )
    }

    @Test
    fun sleepAndWorkoutUsePayload() {
        val session = SleepSession(
            startTime = t,
            endTime = t + 28_800,
            inBedStart = t - 600,
            inBedEnd = t + 28_800,
            stages = listOf(SleepStage(t, t + 3600, 2), SleepStage(t + 3600, t + 28_800, 3)),
            avgHrvMs = 45,
            tzIn15Min = 28,
        )
        val records = CloudRecordMapper.sleep(listOf(session), now, null, source = SyncMethod.MI_CLOUD)
        assertEquals(1, records.size)
        assertTrue(records.single().payloadJson.contains("\"v\":1"))
        assertEquals(session, CloudRecordMapper.toSleepSessions(records).single())
        // Delete candidates cover the Android session record and the
        // iOS in-bed plus stage samples.
        val candidates = CloudRecordMapper.deleteCandidateIds(records.single())
        assertEquals(4, candidates.size)
        assertTrue(candidates.contains("mifit-sleep-$t"))

        val workout = WorkoutSession(
            startTime = t,
            endTime = t + 3600,
            activityType = "running",
            distanceMeters = 10_000.0,
            totalSteps = 9_000,
            tzIn15Min = 28,
        )
        val record = CloudRecordMapper.workout(workout, summaryFingerprint = 123L, complete = true, now, null, source = SyncMethod.MI_CLOUD)
        assertTrue(record != null)
        val payload = CloudRecordMapper.toWorkoutPayload(record)
        assertEquals(123L, payload?.summaryFingerprint)
        assertEquals(true, payload?.complete)
        assertEquals("running", payload?.session?.activityType)
        assertEquals(10_000.0, payload?.session?.distanceMeters)
    }

    @Test
    fun weightCompositionSplitsIntoTypedRecordsAndRecombines() {
        val measurement = WeightMeasurement(
            timestamp = t,
            weightKg = 70.0,
            bodyFatPercent = 18.5,
            bmi = 22.9,
            leanBodyMassKg = 57.0,
            boneMassKg = 3.1,
            basalMetabolismKcal = 1650.0,
            tzIn15Min = 28,
        )
        val records = CloudRecordMapper.weight(listOf(measurement), now, null, source = SyncMethod.MI_CLOUD)
        assertEquals(6, records.size)
        assertTrue(records.all { it.payloadJson.isEmpty() })
        assertEquals(
            setOf("weight", "body_fat_percent", "bmi", "lean_body_mass", "bone_mass", "basal_metabolism"),
            records.map { it.metric }.toSet(),
        )
        assertEquals(measurement, CloudRecordMapper.toWeightMeasurements(records).single())
        assertEquals("weight", CloudRecordMapper.familyOf("body_fat_percent"))
    }

    @Test
    fun bloodPressureAndTemperatureSplitAndRecombine() {
        val bp = BloodPressureSample(t, 120, 80, pulseBpm = 62, tzIn15Min = 28)
        val bpRecords = CloudRecordMapper.bloodPressure(listOf(bp), now, null, source = SyncMethod.MI_CLOUD)
        assertEquals(3, bpRecords.size)
        assertTrue(bpRecords.all { it.payloadJson.isEmpty() })
        assertEquals(bp, CloudRecordMapper.toBloodPressureSamples(bpRecords).single())
        assertEquals(
            listOf("mifit-bp-$t"),
            CloudRecordMapper.deleteCandidateIds(bpRecords.first()),
        )

        val temp = TemperatureSample(t, bodyCelsius = 36.6, skinCelsius = 33.2)
        val tempRecords = CloudRecordMapper.temperature(listOf(temp), now, null, source = SyncMethod.MI_CLOUD)
        assertEquals(2, tempRecords.size)
        assertEquals(temp, CloudRecordMapper.toTemperatureSamples(tempRecords).single())
    }

    @Test
    fun identityIsStableAcrossRefetchAndValueCorrection() {
        val first = CloudRecordMapper.steps(
            listOf(StepsRecord(date = t.toString(), steps = 1200, endTime = t + 899)),
            now,
            null,
            source = SyncMethod.MI_CLOUD,
        ).single()
        val corrected = CloudRecordMapper.steps(
            listOf(StepsRecord(date = t.toString(), steps = 1150, endTime = t + 899)),
            now + 3600,
            null,
            source = SyncMethod.MI_CLOUD,
        ).single()
        assertEquals(first.fingerprint, corrected.fingerprint)
        assertEquals(
            RecordIdentity.identityHash("account-a", first),
            RecordIdentity.identityHash("account-a", corrected),
        )
        assertNotEquals(
            RecordIdentity.identityHash("account-a", first),
            RecordIdentity.identityHash("account-b", first),
        )
    }

    @Test
    fun legacyUnversionedPayloadsStillDecode() {
        val session = SleepSession(
            startTime = t,
            endTime = t + 28_800,
            stages = listOf(SleepStage(t, t + 28_800, 3)),
            tzIn15Min = 28,
        )
        val record = CloudRecordMapper.sleep(listOf(session), now, null, source = SyncMethod.MI_CLOUD).single()
        val legacy = record.copy(
            payloadJson = """{"startTime":$t,"endTime":${t + 28_800},""" +
                """"stages":[{"startTime":$t,"endTime":${t + 28_800},"stage":3}],"tzIn15Min":28}""",
        )
        assertEquals(session, CloudRecordMapper.toSleepSessions(listOf(legacy)).single())

        val workout = WorkoutSession(
            startTime = t,
            endTime = t + 3600,
            activityType = "running",
            tzIn15Min = 28,
        )
        val workoutRecord =
            CloudRecordMapper.workout(workout, 7L, complete = true, now, null, source = SyncMethod.MI_CLOUD)!!
        assertTrue(workoutRecord.payloadJson.contains("\"v\":1"))
        val legacyWorkout = workoutRecord.copy(
            payloadJson = """{"summaryFingerprint":7,"complete":true,"session":""" +
                """{"startTime":$t,"endTime":${t + 3600},""" +
                """"activityType":"running","tzIn15Min":28}}""",
        )
        assertEquals(7L, CloudRecordMapper.toWorkoutPayload(legacyWorkout)?.summaryFingerprint)
    }

    @Test
    fun unknownPayloadVersionIsUnreadableNotDropped() {
        val session = SleepSession(startTime = t, endTime = t + 28_800, stages = listOf(SleepStage(t, t + 28_800, 3)))
        val record = CloudRecordMapper.sleep(listOf(session), now, null, source = SyncMethod.MI_CLOUD).single()
            .copy(payloadJson = """{"v":99,"data":{"startTime":$t,"endTime":${t + 28_800}}}""")
        assertTrue(CloudRecordMapper.toSleepSessions(listOf(record)).isEmpty())
        val reasons = CloudRecordMapper.unreadableReasons("sleep", listOf(record), listOf(record))
        assertTrue(reasons.getValue(record.fingerprint).contains("Unsupported payload version"))
    }

    @Test
    fun siblingMissingWeightAndBpAreUnreadable() {
        val weightRecords = CloudRecordMapper.weight(
            listOf(WeightMeasurement(t, 70.0, bodyFatPercent = 18.5)),
            now,
            null,
            source = SyncMethod.MI_CLOUD,
        )
        val companionOnly = weightRecords.filter { it.metric != "weight" }
        assertEquals(
            companionOnly.map { it.fingerprint }.toSet(),
            CloudRecordMapper.unreadableReasons("weight", companionOnly, companionOnly).keys,
        )
        assertTrue(
            CloudRecordMapper.unreadableReasons("weight", weightRecords, weightRecords).isEmpty(),
        )

        val bpRecords = CloudRecordMapper.bloodPressure(
            listOf(BloodPressureSample(t, 120, 80, pulseBpm = 62)),
            now,
            null,
            source = SyncMethod.MI_CLOUD,
        )
        val noDiastolic = bpRecords.filter { it.metric != "blood_pressure_diastolic" }
        assertEquals(
            noDiastolic.map { it.fingerprint }.toSet(),
            CloudRecordMapper.unreadableReasons(
                "blood_pressure",
                noDiastolic,
                noDiastolic,
            ).keys,
        )
    }

    @Test
    fun sleep_overnightAndDaytimeNap_mapToDistinctRecords() {
        val dayStart = 1_700_000_000L
        // Reversed input: records come back sorted by session start.
        val records = CloudRecordMapper.sleep(
            listOf(daytimeNap(dayStart), overnightSleep(dayStart)),
            now,
            null,
            source = SyncMethod.MI_CLOUD,
        )

        assertEquals(2, records.size)
        assertEquals(
            listOf("mifit-sleep-${dayStart + 2_100}", "mifit-sleep-${dayStart + 46_080}"),
            records.map { it.fingerprint },
        )
        assertEquals(
            listOf(dayStart + 2_100, dayStart + 46_080),
            records.map { it.timestampSeconds },
        )
        assertEquals(
            listOf(dayStart + 27_360, dayStart + 48_660),
            records.map { it.endTimestampSeconds },
        )
        assertNotEquals(
            RecordIdentity.identityHash("account-a", records[0]),
            RecordIdentity.identityHash("account-a", records[1]),
        )
        // The nap round-trips with its synthesized unknown stage intact.
        val nap = CloudRecordMapper.toSleepSessions(records)[1]
        assertEquals(
            listOf(SleepStage(dayStart + 46_080, dayStart + 48_660, 0)),
            nap.stages,
        )
    }

    @Test
    fun sleep_remappingSameDay_keepsIdenticalIdentity() {
        val dayStart = 1_700_000_000L
        val sessions = listOf(overnightSleep(dayStart), daytimeNap(dayStart))
        val first = CloudRecordMapper.sleep(sessions, now, "run-1", SyncMethod.MI_CLOUD)
        val refetched = CloudRecordMapper.sleep(
            sessions,
            now + 3600,
            "run-2",
            SyncMethod.MI_CLOUD,
        )

        // Idempotent re-ingest: same fingerprints and identity hashes, so a
        // refetch updates the same two rows instead of duplicating either.
        assertEquals(first.map { it.fingerprint }, refetched.map { it.fingerprint })
        assertEquals(
            first.map { RecordIdentity.identityHash("account-a", it) },
            refetched.map { RecordIdentity.identityHash("account-a", it) },
        )
    }

    // Issue #140 reporter day, offsets from local midnight:
    // overnight 00:35-07:36 with stages, daytime nap 12:48-13:31 stageless
    // on the band, so the parser synthesizes one unknown stage (code 0).
    private fun overnightSleep(dayStart: Long) = SleepSession(
        startTime = dayStart + 2_100,
        endTime = dayStart + 27_360,
        inBedStart = dayStart + 2_100,
        inBedEnd = dayStart + 27_360,
        stages = listOf(
            SleepStage(dayStart + 2_100, dayStart + 7_200, 3),
            SleepStage(dayStart + 7_200, dayStart + 14_400, 2),
            SleepStage(dayStart + 14_400, dayStart + 21_600, 4),
            SleepStage(dayStart + 21_600, dayStart + 27_360, 3),
        ),
        tzIn15Min = 32,
    )

    private fun daytimeNap(dayStart: Long) = SleepSession(
        startTime = dayStart + 46_080,
        endTime = dayStart + 48_660,
        inBedStart = dayStart + 46_080,
        inBedEnd = dayStart + 48_660,
        stages = listOf(SleepStage(dayStart + 46_080, dayStart + 48_660, 0)),
        tzIn15Min = 32,
    )
}
