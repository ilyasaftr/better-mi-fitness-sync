package com.bettermifitness.sync.directble

import com.bettermifitness.sync.data.api.ActiveCaloriesSample
import com.bettermifitness.sync.data.api.DistanceSample
import com.bettermifitness.sync.data.api.HeartRateSample
import com.bettermifitness.sync.data.api.SleepSession
import com.bettermifitness.sync.data.api.SleepStage
import com.bettermifitness.sync.data.api.SpO2Sample
import com.bettermifitness.sync.data.api.StepsRecord
import com.bettermifitness.sync.data.api.TemperatureSample
import com.bettermifitness.sync.data.api.Vo2MaxSample
import com.bettermifitness.sync.data.api.WorkoutSession
import com.bettermifitness.sync.health.HealthDataNormalizer
import com.bettermifitness.sync.health.HealthSampleWriter
import kotlinx.coroutines.CancellationException

internal data class MiWearDirectHealthData(
    val steps: List<StepsRecord>,
    val distance: List<DistanceSample>,
    val activeCalories: List<ActiveCaloriesSample>,
    val heartRate: List<HeartRateSample>,
    val restingHeartRate: List<HeartRateSample>,
    val spo2: List<SpO2Sample>,
    val temperature: List<TemperatureSample>,
    val vo2Max: List<Vo2MaxSample>,
    val sleep: List<SleepSession>,
    val workouts: List<WorkoutSession>,
    val stressValues: List<MiWearTimedValue<Int>>,
) {
    val stressSampleCount: Int get() = stressValues.size
}

internal object MiWearDirectHealthMapper {
    private data class MinuteSource(
        val sample: MiWearMinuteSample,
        val timezoneQuarterHours: Int,
        val fileTimestamp: Long,
    )

    fun map(preview: MiWearActivityPreview): MiWearDirectHealthData {
        val minuteSources = linkedMapOf<Long, MinuteSource>()
        val heartRateByTime = linkedMapOf<Long, HeartRateSample>()
        val spo2ByTime = linkedMapOf<Long, SpO2Sample>()
        val restingByTime = linkedMapOf<Long, HeartRateSample>()
        val temperatureByTime = linkedMapOf<Long, TemperatureSample>()
        val vo2MaxByTime = linkedMapOf<Long, Vo2MaxSample>()
        val sleepsByStart = linkedMapOf<Long, Pair<MiWearSleepSummary, Int>>()
        val workouts = mutableListOf<WorkoutSession>()
        val stresses = linkedMapOf<Long, Int>()

        preview.parsedFiles.forEach { file ->
            val timezone = file.fileId.timezoneQuarterHours
            file.minuteSamples.forEach { sample ->
                val source = MinuteSource(sample, timezone, file.fileId.timestampSeconds)
                val current = minuteSources[sample.timestampSeconds]
                minuteSources[sample.timestampSeconds] =
                    if (current == null) source else mergeMinuteSources(current, source)
            }
            file.heartRates.forEach { sample ->
                heartRateByTime[sample.timestampSeconds] =
                    HeartRateSample(sample.timestampSeconds, sample.value, timezone)
            }
            file.spo2Values.forEach { sample ->
                spo2ByTime[sample.timestampSeconds] =
                    SpO2Sample(sample.timestampSeconds, sample.value, timezone)
            }
            file.dailySummary?.restingHeartRateBpm?.let { bpm ->
                restingByTime[file.fileId.timestampSeconds] =
                    HeartRateSample(file.fileId.timestampSeconds, bpm, timezone)
            }
            file.stressValues.forEach { sample -> stresses[sample.timestampSeconds] = sample.value }
            file.temperatureValues.forEach { sample ->
                temperatureByTime[sample.timestampSeconds] = TemperatureSample(
                    timestamp = sample.timestampSeconds,
                    bodyCelsius = sample.value,
                    tzIn15Min = timezone,
                )
            }
            file.sleep?.let { sleep ->
                val old = sleepsByStart[sleep.startSeconds]
                sleepsByStart[sleep.startSeconds] = if (old == null) {
                    sleep to timezone
                } else {
                    mergeSleep(old, sleep, timezone)
                }
            }
            file.workout?.let { workout ->
                workouts += workout.toHealthWorkout()
                workout.vo2Max?.let { vo2 ->
                    vo2MaxByTime[workout.endSeconds] = Vo2MaxSample(
                        timestamp = workout.endSeconds,
                        mlPerKgMin = vo2,
                        tzIn15Min = workout.timezoneQuarterHours,
                    )
                }
            }
        }

        val stepBuckets = mutableMapOf<Long, Int>()
        val distanceBuckets = mutableMapOf<Long, Double>()
        val calorieBuckets = mutableMapOf<Long, Double>()
        val timezoneByBucket = mutableMapOf<Long, Int>()
        minuteSources.entries.sortedBy { it.key }.forEach { (timestamp, source) ->
            val bucket = timestamp - timestamp.mod(SECONDS_PER_HEALTH_BUCKET)
            source.sample.steps?.takeIf { it > 0 }?.let {
                stepBuckets[bucket] = (stepBuckets[bucket] ?: 0) + it
            }
            source.sample.distanceMeters?.takeIf { it > 0 }?.let {
                distanceBuckets[bucket] = (distanceBuckets[bucket] ?: 0.0) + it
            }
            source.sample.activeCaloriesKcal?.takeIf { it > 0 }?.let {
                calorieBuckets[bucket] = (calorieBuckets[bucket] ?: 0.0) + it
            }
            if (bucket !in timezoneByBucket) timezoneByBucket[bucket] = source.timezoneQuarterHours
        }

        val steps = stepBuckets.map { (start, count) ->
            StepsRecord(
                date = start.toString(),
                steps = count,
                tzIn15Min = timezoneByBucket[start],
                endTime = start + SECONDS_PER_HEALTH_BUCKET - 1,
            )
        }.sortedBy { it.date.toLong() }
        val distance = distanceBuckets.map { (start, meters) ->
            DistanceSample(
                startTime = start,
                endTime = start + SECONDS_PER_HEALTH_BUCKET - 1,
                meters = meters,
                tzIn15Min = timezoneByBucket[start],
            )
        }.sortedBy { it.startTime }
        val activeCalories = calorieBuckets.map { (start, kilocalories) ->
            ActiveCaloriesSample(
                startTime = start,
                endTime = start + SECONDS_PER_HEALTH_BUCKET - 1,
                kilocalories = kilocalories,
                tzIn15Min = timezoneByBucket[start],
            )
        }.sortedBy { it.startTime }
        val sleep = sleepsByStart.values.map { (summary, timezone) ->
            SleepSession(
                startTime = summary.startSeconds,
                endTime = summary.endSeconds,
                inBedStart = summary.startSeconds,
                inBedEnd = summary.endSeconds,
                stages = summary.stages.map { stage ->
                    SleepStage(stage.startSeconds, stage.endSeconds, stage.stage)
                },
                tzIn15Min = timezone,
            )
        }

        return MiWearDirectHealthData(
            steps = steps,
            distance = distance,
            activeCalories = activeCalories,
            heartRate = heartRateByTime.values.sortedBy { it.timestamp },
            restingHeartRate = restingByTime.values.sortedBy { it.timestamp },
            spo2 = spo2ByTime.values.sortedBy { it.timestamp },
            temperature = temperatureByTime.values.sortedBy { it.timestamp },
            vo2Max = vo2MaxByTime.values.sortedBy { it.timestamp },
            sleep = sleep,
            workouts = workouts,
            stressValues = stresses.map { (timestamp, value) -> MiWearTimedValue(timestamp, value) },
        )
    }

    private fun mergeMinuteSources(current: MinuteSource, incoming: MinuteSource): MinuteSource {
        val preferred = if (
            incoming.fileTimestamp > current.fileTimestamp ||
            (incoming.fileTimestamp == current.fileTimestamp &&
                incoming.timezoneQuarterHours != current.timezoneQuarterHours)
        ) {
            incoming
        } else {
            current
        }
        val first = current.sample
        val second = incoming.sample
        return preferred.copy(
            sample = MiWearMinuteSample(
                timestampSeconds = first.timestampSeconds,
                steps = maxNullable(first.steps, second.steps),
                activeCaloriesKcal = maxNullable(first.activeCaloriesKcal, second.activeCaloriesKcal),
                distanceMeters = maxNullable(first.distanceMeters, second.distanceMeters),
                heartRate = second.heartRate ?: first.heartRate,
                spo2 = second.spo2 ?: first.spo2,
                stress = second.stress ?: first.stress,
                activityLevel = second.activityLevel ?: first.activityLevel,
                activityType = second.activityType ?: first.activityType,
            ),
        )
    }

    private fun maxNullable(first: Int?, second: Int?): Int? = when {
        first == null -> second
        second == null -> first
        else -> maxOf(first, second)
    }

    private fun mergeSleep(
        current: Pair<MiWearSleepSummary, Int>,
        incoming: MiWearSleepSummary,
        incomingTimezone: Int,
    ): Pair<MiWearSleepSummary, Int> {
        val currentSummary = current.first
        val useIncoming = incoming.stages.size > currentSummary.stages.size ||
            (incoming.stages.size == currentSummary.stages.size && incoming.endSeconds > currentSummary.endSeconds)
        val preferred = if (useIncoming) incoming else currentSummary
        val stagesByStartAndType = linkedMapOf<Pair<Long, Int>, MiWearSleepStage>()
        (currentSummary.stages + incoming.stages).forEach { stage ->
            val key = stage.startSeconds to stage.stage
            val existing = stagesByStartAndType[key]
            if (existing == null || stage.endSeconds > existing.endSeconds) {
                stagesByStartAndType[key] = stage
            }
        }
        val mergedStages = stagesByStartAndType.values.sortedBy { it.startSeconds }
        return preferred.copy(
            startSeconds = minOf(currentSummary.startSeconds, incoming.startSeconds),
            endSeconds = maxOf(currentSummary.endSeconds, incoming.endSeconds),
            stageRecords = maxOf(currentSummary.stageRecords, incoming.stageRecords),
            stages = mergedStages.ifEmpty { preferred.stages },
        ) to if (useIncoming) incomingTimezone else current.second
    }

    private fun MiWearWorkoutSummary.toHealthWorkout() = WorkoutSession(
        startTime = startSeconds,
        endTime = endSeconds,
        activityType = activityType,
        distanceMeters = distanceMeters,
        caloriesKcal = activeCaloriesKcal ?: totalCaloriesKcal,
        avgHeartRateBpm = averageHeartRateBpm,
        maxHeartRateBpm = maximumHeartRateBpm,
        minHeartRateBpm = minimumHeartRateBpm,
        totalSteps = totalSteps,
        avgPaceSecPerKm = averagePaceSecondsPerKm,
        maxPaceSecPerKm = maximumPaceSecondsPerKm,
        minPaceSecPerKm = minimumPaceSecondsPerKm,
        avgCadenceSpm = averageCadenceSpm?.toDouble(),
        maxCadenceSpm = maximumCadenceSpm?.toDouble(),
        maxSpeedMps = maximumSpeedMetersPerSecond,
        hrZoneExtremeSec = zoneExtremeSeconds,
        hrZoneAnaerobicSec = zoneAnaerobicSeconds,
        hrZoneAerobicSec = zoneAerobicSeconds,
        hrZoneFatBurnSec = zoneFatBurnSeconds,
        hrZoneWarmupSec = zoneWarmUpSeconds,
        trainEffect = averageTrainingEffect,
        trainLoad = trainingLoad,
        recoverMinutes = recoveryHours?.times(60),
        vo2Max = vo2Max,
        tzIn15Min = timezoneQuarterHours,
    )

    private const val SECONDS_PER_HEALTH_BUCKET = 15 * 60L
}

internal data class DirectHealthMetricResult(
    val metric: String,
    val candidates: Int,
    val written: Int,
    val failed: Int,
    val skipped: Int = 0,
    val unsupported: Int = 0,
)

internal data class DirectHealthSyncResult(
    val metrics: List<DirectHealthMetricResult>,
) {
    val hasFailures: Boolean get() = metrics.any { it.failed > 0 }

    fun summaryLines(): List<String> = metrics.map { result ->
        "health-write metric=${result.metric} candidates=${result.candidates} " +
            "written=${result.written} failed=${result.failed} skipped=${result.skipped} " +
            "unsupported=${result.unsupported}"
    }

    fun summaryText(): String = summaryLines().joinToString("\n")
}

internal class MiWearDirectHealthSyncer(
    private val writer: HealthSampleWriter,
) {
    suspend fun sync(
        preview: MiWearActivityPreview,
        enabledMetrics: Set<String>,
        onProgress: (metric: String, index: Int, total: Int) -> Unit,
    ): DirectHealthSyncResult = sync(
        mapped = MiWearDirectHealthMapper.map(preview),
        enabledMetrics = enabledMetrics,
        onProgress = onProgress,
    )

    suspend fun sync(
        mapped: MiWearDirectHealthData,
        enabledMetrics: Set<String>,
        onProgress: (metric: String, index: Int, total: Int) -> Unit,
    ): DirectHealthSyncResult {
        val workouts = HealthDataNormalizer.normalizeWorkouts(mapped.workouts)
        val steps = HealthDataNormalizer.normalizeSteps(
            HealthDataNormalizer.subtractWorkoutSteps(mapped.steps, workouts),
        )
        val distance = HealthDataNormalizer.normalizeDistance(
            HealthDataNormalizer.subtractWorkoutDistance(mapped.distance, workouts),
        )
        val calories = HealthDataNormalizer.normalizeActiveCalories(
            HealthDataNormalizer.subtractWorkoutCalories(mapped.activeCalories, workouts),
        )
        val heartRate = HealthDataNormalizer.normalizeHeartRate(mapped.heartRate)
        val restingHeartRate = HealthDataNormalizer.normalizeHeartRate(mapped.restingHeartRate)
        val spo2 = HealthDataNormalizer.normalizeSpO2(mapped.spo2)
        val temperature = HealthDataNormalizer.normalizeTemperature(mapped.temperature)
        val vo2Max = HealthDataNormalizer.normalizeVo2Max(mapped.vo2Max)
        val sleep = HealthDataNormalizer.normalizeSleep(mapped.sleep)
        val operations = listOf(
            WriteOperation("steps", "steps", steps.size) { writer.writeSteps(steps); true },
            WriteOperation("distance", "distance", distance.size) { writer.writeDistance(distance); true },
            WriteOperation(
                "active-calories",
                "active_calories",
                calories.size,
            ) { writer.writeActiveCalories(calories); true },
            WriteOperation("heart-rate", "heart_rate", heartRate.size) { writer.writeHeartRate(heartRate); true },
            WriteOperation(
                "resting-heart-rate",
                "resting_heart_rate",
                restingHeartRate.size,
            ) { writer.writeRestingHeartRate(restingHeartRate); true },
            WriteOperation("spo2", "spo2", spo2.size) { writer.writeSpO2(spo2); true },
            WriteOperation("temperature", "temperature", temperature.size) {
                writer.writeTemperature(temperature)
                true
            },
            WriteOperation("vo2-max", "vo2_max", vo2Max.size) { writer.writeVo2Max(vo2Max); true },
            WriteOperation("sleep", "sleep", sleep.size) { writer.writeSleep(sleep); true },
            WriteOperation("workouts", "workouts", workouts.size) { writer.writeWorkouts(workouts) },
        )
        val results = mutableListOf<DirectHealthMetricResult>()
        operations.forEachIndexed { index, operation ->
            onProgress(operation.metric, index + 1, operations.size + 1)
            if (operation.candidates == 0 || operation.preferenceKey !in enabledMetrics) {
                val skipped = operation.candidates.takeIf { operation.preferenceKey !in enabledMetrics } ?: 0
                results += DirectHealthMetricResult(
                    metric = operation.metric,
                    candidates = operation.candidates,
                    written = 0,
                    failed = 0,
                    skipped = skipped,
                )
                return@forEachIndexed
            }
            try {
                val complete = operation.write()
                results += if (complete) {
                    DirectHealthMetricResult(operation.metric, operation.candidates, operation.candidates, 0)
                } else {
                    DirectHealthMetricResult(operation.metric, operation.candidates, 0, operation.candidates)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                results += DirectHealthMetricResult(operation.metric, operation.candidates, 0, operation.candidates)
            }
        }
        onProgress("stress", operations.size + 1, operations.size + 1)
        results += DirectHealthMetricResult(
            metric = "stress",
            candidates = mapped.stressSampleCount,
            written = 0,
            failed = 0,
            unsupported = mapped.stressSampleCount,
        )
        return DirectHealthSyncResult(results)
    }

    private data class WriteOperation(
        val metric: String,
        val preferenceKey: String,
        val candidates: Int,
        val write: suspend () -> Boolean,
    )
}
