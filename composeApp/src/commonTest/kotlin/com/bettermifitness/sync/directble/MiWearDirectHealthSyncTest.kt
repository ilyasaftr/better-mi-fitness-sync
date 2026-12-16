package com.bettermifitness.sync.directble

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
import com.bettermifitness.sync.health.HealthRecordIds
import com.bettermifitness.sync.health.HealthSampleWriter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class MiWearDirectHealthSyncTest {
    @Test
    fun mapperDeduplicatesMinuteValuesAndMapsAllSupportedHealthModels() {
        val mapped = MiWearDirectHealthMapper.map(previewWithData())
        val bucket = TEST_TIMESTAMP - TEST_TIMESTAMP.mod(15 * 60L)

        assertEquals(1, mapped.steps.size)
        assertEquals(bucket.toString(), mapped.steps.single().date)
        assertEquals(17, mapped.steps.single().steps)
        assertEquals(1, mapped.distance.size)
        assertEquals(11.0, mapped.distance.single().meters)
        assertEquals(1, mapped.activeCalories.size)
        assertEquals(5.0, mapped.activeCalories.single().kilocalories)
        assertEquals(3, mapped.heartRate.size)
        assertEquals(1, mapped.restingHeartRate.size)
        assertEquals(1, mapped.spo2.size)
        assertEquals(1, mapped.temperature.size)
        assertEquals(36.74, mapped.temperature.single().bodyCelsius)
        assertEquals(1, mapped.vo2Max.size)
        assertEquals(45.0, mapped.vo2Max.single().mlPerKgMin)
        assertEquals(1, mapped.sleep.size)
        assertEquals(1, mapped.workouts.size)
        assertEquals(1, mapped.stressSampleCount)

        assertEquals("mifit-steps-$bucket:15m", HealthRecordIds.steps(bucket) + ":15m")
        assertEquals("mifit-dist-$bucket:15m", HealthRecordIds.distance(bucket) + ":15m")
        assertEquals("mifit-kcal-$bucket:15m", HealthRecordIds.activeCalories(bucket) + ":15m")
    }

    @Test
    fun manualSyncUsesSharedWritersAndReportsPerMetricProgress() = runTest {
        val writer = RecordingWriter()
        val progress = mutableListOf<Triple<String, Int, Int>>()
        val result = MiWearDirectHealthSyncer(writer).sync(
            previewWithData(),
            ALL_TEST_METRICS,
        ) { metric, index, total -> progress += Triple(metric, index, total) }
        val metrics = result.metrics.associateBy { it.metric }
        val bucket = TEST_TIMESTAMP - TEST_TIMESTAMP.mod(15 * 60L)

        assertFalse(result.hasFailures)
        assertEquals(12, writer.steps.single().steps)
        assertTrue(writer.steps.single().workoutAdjusted)
        assertEquals(7.0, writer.distance.single().meters)
        assertTrue(writer.distance.single().workoutAdjusted)
        assertEquals(3.0, writer.activeCalories.single().kilocalories)
        assertTrue(writer.activeCalories.single().workoutAdjusted)
        assertEquals(3, writer.heartRate.size)
        assertEquals(1, writer.restingHeartRate.size)
        assertEquals(1, writer.spo2.size)
        assertEquals(1, writer.temperature.size)
        assertEquals(1, writer.vo2Max.size)
        assertEquals(1, writer.sleep.size)
        assertEquals(1, writer.workouts.size)
        assertEquals(1, metrics.getValue("steps").written)
        assertEquals(1, metrics.getValue("stress").unsupported)
        assertEquals("stress", progress.last().first)
        assertEquals(progress.size, progress.last().second)
        assertEquals(progress.size, progress.last().third)
        assertEquals("mifit-steps-$bucket:15m", HealthRecordIds.steps(bucket) + ":15m")
    }

    @Test
    fun directSyncHonorsExistingMetricOptIns() = runTest {
        val writer = RecordingWriter()
        val result = MiWearDirectHealthSyncer(writer).sync(
            previewWithData(),
            setOf("steps"),
        ) { _, _, _ -> }
        val metrics = result.metrics.associateBy { it.metric }

        assertEquals(1, writer.steps.size)
        assertTrue(writer.heartRate.isEmpty())
        assertEquals(3, metrics.getValue("heart-rate").skipped)
        assertEquals(1, metrics.getValue("workouts").skipped)
        assertEquals(1, metrics.getValue("stress").unsupported)
    }

    @Test
    fun incompleteWorkoutWriteIsReportedAsFailure() = runTest {
        val writer = RecordingWriter().apply { workoutsComplete = false }
        val result = MiWearDirectHealthSyncer(writer).sync(
            previewWithData(),
            ALL_TEST_METRICS,
        ) { _, _, _ -> }
        val workouts = result.metrics.single { it.metric == "workouts" }

        assertTrue(result.hasFailures)
        assertEquals(1, workouts.failed)
        assertEquals(0, workouts.unsupported)
    }

    private fun previewWithData(): MiWearActivityPreview {
        val detailsId = MiWearActivityFileId(
            timestampSeconds = TEST_TIMESTAMP,
            timezoneQuarterHours = 4,
            version = 4,
            type = MiWearActivityFileId.TYPE_ACTIVITY,
            subtype = MiWearActivityFileId.SUBTYPE_DAILY,
            detailType = MiWearActivityFileId.DETAIL_DETAILS,
        )
        val duplicateDetailsId = detailsId.copy(timestampSeconds = TEST_TIMESTAMP + 1)
        val summaryId = detailsId.copy(
            version = 5,
            subtype = MiWearActivityFileId.SUBTYPE_DAILY,
            detailType = MiWearActivityFileId.DETAIL_SUMMARY,
        )
        val manualId = detailsId.copy(
            version = 2,
            subtype = MiWearActivityFileId.SUBTYPE_MANUAL,
        )
        val sleepId = detailsId.copy(
            version = 6,
            subtype = MiWearActivityFileId.SUBTYPE_SLEEP,
            detailType = MiWearActivityFileId.DETAIL_SUMMARY,
        )
        val workoutId = MiWearActivityFileId(
            timestampSeconds = TEST_TIMESTAMP,
            timezoneQuarterHours = 4,
            version = 5,
            type = MiWearActivityFileId.TYPE_SPORTS,
            subtype = 0x16,
            detailType = MiWearActivityFileId.DETAIL_SUMMARY,
        )
        val details = MiWearActivityFileRecords(
            fileId = detailsId,
            recordCount = 2,
            minuteSamples = listOf(
                MiWearMinuteSample(TEST_TIMESTAMP, 10, 2, 5, 78, null, null),
                MiWearMinuteSample(TEST_TIMESTAMP + 60, 5, 2, 3, 80, null, null),
            ),
            heartRates = listOf(
                MiWearTimedValue(TEST_TIMESTAMP, 78),
                MiWearTimedValue(TEST_TIMESTAMP + 60, 80),
            ),
        )
        val duplicateDetails = MiWearActivityFileRecords(
            fileId = duplicateDetailsId,
            recordCount = 1,
            minuteSamples = listOf(MiWearMinuteSample(TEST_TIMESTAMP, 12, 3, 8, 79, null, null)),
            heartRates = listOf(MiWearTimedValue(TEST_TIMESTAMP, 79)),
        )
        val summary = MiWearActivityFileRecords(
            fileId = summaryId,
            recordCount = 1,
            dailySummary = MiWearDailySummary(restingHeartRateBpm = 58),
        )
        val manual = MiWearActivityFileRecords(
            fileId = manualId,
            recordCount = 3,
            heartRates = listOf(MiWearTimedValue(TEST_TIMESTAMP + 300, 81)),
            spo2Values = listOf(MiWearTimedValue(TEST_TIMESTAMP + 300, 97)),
            stressValues = listOf(MiWearTimedValue(TEST_TIMESTAMP + 300, 35)),
            temperatureValues = listOf(MiWearTimedValue(TEST_TIMESTAMP + 300, 36.74)),
        )
        val sleepStart = TEST_TIMESTAMP - 8 * 3_600
        val sleep = MiWearActivityFileRecords(
            fileId = sleepId,
            recordCount = 1,
            sleep = MiWearSleepSummary(
                startSeconds = sleepStart,
                endSeconds = TEST_TIMESTAMP,
                totalSleepMinutes = 240,
                deepMinutes = 60,
                lightMinutes = 120,
                remMinutes = 60,
                awakeMinutes = 0,
                stageRecords = 1,
                stages = listOf(MiWearSleepStage(sleepStart, TEST_TIMESTAMP, 2)),
            ),
        )
        val workout = MiWearActivityFileRecords(
            fileId = workoutId,
            recordCount = 1,
            workout = MiWearWorkoutSummary(
                startSeconds = TEST_TIMESTAMP + 10,
                endSeconds = TEST_TIMESTAMP + 600,
                activityType = "outdoor_running",
                distanceMeters = 4.0,
                activeCaloriesKcal = 2.0,
                totalSteps = 5,
                timezoneQuarterHours = 4,
                vo2Max = 45.0,
            ),
        )
        val files = listOf(details, duplicateDetails, summary, manual, sleep, workout)
        val builder = MiWearActivityPreviewBuilder(
            allFileIds = files.map { it.fileId },
            selectedFileIds = files.map { it.fileId },
        )
        files.forEach(builder::addFile)
        return builder.build()
    }

    private class RecordingWriter : HealthSampleWriter {
        var steps = emptyList<StepsRecord>()
        var distance = emptyList<DistanceSample>()
        var activeCalories = emptyList<ActiveCaloriesSample>()
        var heartRate = emptyList<HeartRateSample>()
        var restingHeartRate = emptyList<HeartRateSample>()
        var spo2 = emptyList<SpO2Sample>()
        var temperature = emptyList<TemperatureSample>()
        var vo2Max = emptyList<Vo2MaxSample>()
        var sleep = emptyList<SleepSession>()
        var workouts = emptyList<WorkoutSession>()
        var workoutsComplete = true

        override suspend fun writeHeartRate(samples: List<HeartRateSample>) {
            heartRate = samples
        }

        override suspend fun writeRestingHeartRate(samples: List<HeartRateSample>) {
            restingHeartRate = samples
        }

        override suspend fun writeSleep(sessions: List<SleepSession>) {
            sleep = sessions
        }

        override suspend fun writeSteps(records: List<StepsRecord>) {
            steps = records
        }

        override suspend fun writeDistance(samples: List<DistanceSample>) {
            distance = samples
        }

        override suspend fun writeActiveCalories(samples: List<ActiveCaloriesSample>) {
            activeCalories = samples
        }

        override suspend fun writeSpO2(samples: List<SpO2Sample>) {
            spo2 = samples
        }

        override suspend fun writeWeight(measurements: List<WeightMeasurement>) = Unit

        override suspend fun writeWorkouts(sessions: List<WorkoutSession>): Boolean {
            workouts = sessions
            return workoutsComplete
        }

        override suspend fun writeBloodPressure(samples: List<BloodPressureSample>) = Unit

        override suspend fun writeTemperature(samples: List<TemperatureSample>) {
            temperature = samples
        }

        override suspend fun writeVo2Max(samples: List<Vo2MaxSample>) {
            vo2Max = samples
        }

        override suspend fun writeHrv(samples: List<HrvSample>) = Unit
    }

    private companion object {
        const val TEST_TIMESTAMP = 1_700_000_000L
        val ALL_TEST_METRICS = setOf(
            "steps",
            "distance",
            "active_calories",
            "heart_rate",
            "resting_heart_rate",
            "spo2",
            "temperature",
            "vo2_max",
            "sleep",
            "workouts",
        )
    }
}
