package com.bettermifitness.sync.health

import com.bettermifitness.sync.data.api.DistanceSample
import com.bettermifitness.sync.data.api.HeartRateSample
import com.bettermifitness.sync.data.api.WorkoutTimedSample
import com.bettermifitness.sync.data.api.StepsRecord
import com.bettermifitness.sync.data.api.WorkoutSession
import com.bettermifitness.sync.data.localstore.CloudRecordMapper
import com.bettermifitness.sync.data.parse.MiFitnessParsers
import com.bettermifitness.sync.data.parse.RawFitnessEntry
import com.bettermifitness.sync.sync.SyncMethod
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Issue #106 geometry: background pieces and workout summaries of the
 * same Health type never overlap. Minute rows inside a workout window
 * are dropped before bucketing; remaining pieces keep true bounds and
 * values, with no subtraction or prorating.
 *
 * There is no Android instrumentation harness in this repo (no
 * androidTest source set), so the Health Connect aggregation
 * reproducer is a unit-level simulation of the priority-slice
 * algorithm here; on-device aggregation remains a manual check.
 */
class WorkoutOverlapGeometryTest {

    private val base = 1_699_999_200L // 15-minute aligned

    private fun workout(
        start: Long,
        end: Long,
        activityType: String = "running",
        steps: Int? = null,
        meters: Double? = null,
        kcal: Double? = null,
    ) = WorkoutSession(
        startTime = start,
        endTime = end,
        activityType = activityType,
        totalSteps = steps,
        distanceMeters = meters,
        caloriesKcal = kcal,
    )

    private fun minute(
        time: Long,
        steps: Int = 10,
        meters: Double = 100.0,
        kcal: Double = 2.0,
    ) = RawFitnessEntry(
        value = """{"time":$time,"steps":$steps,"distance":$meters,"calories":$kcal}""",
    )

    private fun windows(
        workouts: List<WorkoutSession>,
        metric: BackgroundActivityMetric,
        platform: HealthPlatformKind = HealthPlatformKind.HEALTH_CONNECT,
    ) = WorkoutOverlapGeometry.windows(workouts, metric, platform)

    @Test
    fun minuteBoundaries_intersectingMinutesDropped_touchingKept() {
        val entries = listOf(
            minute(base + 240, steps = 10),
            minute(base + 270, steps = 100),
            minute(base + 300, steps = 100),
            minute(base + 540, steps = 100),
            minute(base + 570, steps = 100),
            minute(base + 600, steps = 20),
        )
        val out = MiFitnessParsers.parseHourlySteps(
            entries,
            listOf(WorkoutExclusionWindow(base + 300, base + 600)),
        )
        assertEquals(2, out.size)
        assertEquals((base + 240).toString(), out[0].date)
        assertEquals(base + 299, out[0].endTime)
        assertEquals(10, out[0].steps)
        assertEquals((base + 600).toString(), out[1].date)
        assertEquals(base + 659, out[1].endTime)
        assertEquals(20, out[1].steps)
        assertTrue(out.all { it.workoutAdjusted })
    }

    @Test
    fun workoutCrossingBuckets_piecesKeepTrueBoundsAndValues() {
        val entries = (0 until 30).map { minute(base + it * 60L) }
        val session = workout(
            base + 300, base + 1_200, steps = 150, meters = 1_500.0, kcal = 30.0,
        )
        val steps = MiFitnessParsers.parseHourlySteps(
            entries, windows(listOf(session), BackgroundActivityMetric.STEPS),
        )
        assertEquals(2, steps.size)
        assertEquals(base.toString(), steps[0].date)
        assertEquals(base + 299, steps[0].endTime)
        assertEquals(50, steps[0].steps)
        assertEquals((base + 1_200).toString(), steps[1].date)
        assertEquals(base + 1_799, steps[1].endTime)
        assertEquals(100, steps[1].steps)
        // Background pieces + workout summary = original minute total.
        assertEquals(300, steps.sumOf { it.steps } + 150)
        assertTrue(steps.none {
            it.date.toLong() < base + 1_200 && (it.endTime ?: 0) >= base + 300
        })

        val distance = MiFitnessParsers.parseHourlyDistanceFromSteps(
            entries, windows(listOf(session), BackgroundActivityMetric.DISTANCE),
        )
        assertEquals(listOf(500.0, 1_000.0), distance.map { it.meters })
        val calories = MiFitnessParsers.parseHourlyActiveCalories(
            entries,
            windows(listOf(session), BackgroundActivityMetric.ACTIVE_CALORIES),
        )
        assertEquals(listOf(10.0, 20.0), calories.map { it.kilocalories })
    }

    @Test
    fun untouchedBucket_keepsLegacyBoundsAndIdentity() {
        val entries = listOf(minute(base), minute(base + 60))
        val out = MiFitnessParsers.parseHourlySteps(entries, emptyList())
        assertEquals(1, out.size)
        assertEquals(base.toString(), out[0].date)
        assertEquals(base + 899, out[0].endTime)
        assertFalse(out[0].workoutAdjusted)
        val mapped = CloudRecordMapper.steps(
            out, base + 3_600, null, source = SyncMethod.MI_CLOUD,
        ).single()
        assertEquals("mifit-steps-$base:15m", mapped.fingerprint)
    }

    @Test
    fun sparseTouchedBucket_piecesSplitAtGaps() {
        val entries = listOf(
            minute(base, steps = 10),
            minute(base + 840, steps = 20),
        )
        val out = MiFitnessParsers.parseHourlySteps(
            entries,
            listOf(WorkoutExclusionWindow(base + 300, base + 600)),
        )
        assertEquals(2, out.size)
        assertEquals(base + 59, out[0].endTime)
        assertEquals((base + 840).toString(), out[1].date)
        assertEquals(base + 899, out[1].endTime)
    }

    @Test
    fun fullyCoveredBucket_producesNoPiece() {
        val entries = listOf(minute(base + 300), minute(base + 360))
        val out = MiFitnessParsers.parseHourlySteps(
            entries,
            listOf(WorkoutExclusionWindow(base, base + 900)),
        )
        assertTrue(out.isEmpty())
    }

    @Test
    fun workoutWithoutSummary_doesNotCarveBackground() {
        val session = workout(base + 300, base + 600)
        assertTrue(windows(listOf(session), BackgroundActivityMetric.STEPS).isEmpty())
        assertTrue(
            windows(listOf(session), BackgroundActivityMetric.DISTANCE).isEmpty(),
        )
        assertTrue(
            windows(listOf(session), BackgroundActivityMetric.ACTIVE_CALORIES)
                .isEmpty(),
        )
    }

    @Test
    fun cyclingSwimming_healthKitDistanceAndStepsNotCarved() {
        for (activity in listOf("outdoor_riding", "pool_swimming")) {
            val session = workout(
                base + 300, base + 600,
                activityType = activity, steps = 100, meters = 1_000.0, kcal = 50.0,
            )
            // HealthKit: workout distance is cycling/swimming type and
            // no step count is written, so walking/running background
            // must stay whole; calories share the type on both.
            assertTrue(
                windows(
                    listOf(session), BackgroundActivityMetric.DISTANCE,
                    HealthPlatformKind.HEALTH_KIT,
                ).isEmpty(),
                activity,
            )
            assertTrue(
                windows(
                    listOf(session), BackgroundActivityMetric.STEPS,
                    HealthPlatformKind.HEALTH_KIT,
                ).isEmpty(),
                activity,
            )
            assertEquals(
                1,
                windows(
                    listOf(session), BackgroundActivityMetric.ACTIVE_CALORIES,
                    HealthPlatformKind.HEALTH_KIT,
                ).size,
                activity,
            )
            // Health Connect: one distance/steps type for every sport.
            assertEquals(
                1,
                windows(listOf(session), BackgroundActivityMetric.DISTANCE).size,
                activity,
            )
            assertEquals(
                1,
                windows(listOf(session), BackgroundActivityMetric.STEPS).size,
                activity,
            )
        }
        // iOS total stays correct: background bucket keeps its value.
        val entries = (0 until 15).map { minute(base + it * 60L) }
        val cycling = workout(
            base + 300, base + 600,
            activityType = "outdoor_riding", meters = 1_000.0,
        )
        val distance = MiFitnessParsers.parseHourlyDistanceFromSteps(
            entries,
            windows(
                listOf(cycling), BackgroundActivityMetric.DISTANCE,
                HealthPlatformKind.HEALTH_KIT,
            ),
        )
        assertEquals(1, distance.size)
        assertEquals(1_500.0, distance.single().meters, 1e-9)
        assertFalse(distance.single().workoutAdjusted)
    }

    @Test
    fun normalize_piecesSharingStartKeepSeparateBounds() {
        val distance = HealthDataNormalizer.normalizeDistance(
            listOf(
                DistanceSample(base, base + 299, 100.0, workoutAdjusted = true),
                DistanceSample(base, base + 899, 300.0),
            ),
            nowEpochSeconds = base + 3_600,
        )
        assertEquals(2, distance.size)
        val steps = HealthDataNormalizer.normalizeSteps(
            listOf(
                StepsRecord(base.toString(), 100, endTime = base + 299,
                    workoutAdjusted = true),
                StepsRecord(base.toString(), 300, endTime = base + 899),
            ),
            nowEpochSeconds = base + 3_600,
        )
        assertEquals(2, steps.size)
    }

    @Test
    fun pieceIdentity_deterministicFromBounds() {
        val piece = CloudRecordMapper.steps(
            listOf(
                StepsRecord(base.toString(), 50, endTime = base + 299,
                    workoutAdjusted = true),
            ),
            base + 3_600, null, source = SyncMethod.MI_CLOUD,
        ).single()
        assertEquals("mifit-steps-$base-${base + 299}:piece", piece.fingerprint)
        assertEquals(piece.fingerprint, CloudRecordMapper.externalId(piece))
        val candidates = CloudRecordMapper.deleteCandidateIds(piece)
        assertTrue(piece.fingerprint in candidates)
        assertFalse(candidates.any { it.endsWith(":15m") })
        val tombstone = CloudRecordMapper.legacyActivityTombstone(
            CloudRecordMapper.METRIC_STEPS, base, base + 3_600, null,
            SyncMethod.MI_CLOUD,
        )
        assertEquals("mifit-steps-$base:15m", tombstone.fingerprint)
        assertEquals(null, tombstone.value)
    }

    /** One record in the aggregation simulation; end is exclusive. */
    private class AggRecord(
        val start: Long,
        val end: Long,
        val value: Double,
        val lastModified: Int,
    )

    /**
     * Health Connect priority aggregation, simplified to one app:
     * slice at every record boundary, each slice counts the covering
     * record with the newest last-modified time, prorated by duration.
     */
    private fun aggregate(
        records: List<AggRecord>,
        from: Long,
        to: Long,
    ): Double {
        val boundaries = mutableSetOf(from, to)
        for (record in records) {
            boundaries += record.start.coerceIn(from, to)
            boundaries += record.end.coerceIn(from, to)
        }
        val points = boundaries.sorted()
        var total = 0.0
        for (i in 0 until points.size - 1) {
            val sliceStart = points[i]
            val sliceEnd = points[i + 1]
            if (sliceEnd <= sliceStart) continue
            val winner = records
                .filter { it.start <= sliceStart && it.end >= sliceEnd }
                .maxByOrNull { it.lastModified } ?: continue
            total += winner.value * (sliceEnd - sliceStart).toDouble() /
                (winner.end - winner.start).toDouble()
        }
        return total
    }

    @Test
    fun aggregationReproducer_bothInsertionOrders() {
        // Issue #106 example: workout 00:05-00:25 = 2000 m, background
        // buckets 100 m and 200 m after subtraction, bounds unchanged.
        val oldBuckets = listOf(
            AggRecord(base, base + 899, 100.0, 0),
            AggRecord(base + 900, base + 1_799, 200.0, 0),
        )
        val workoutRecord = AggRecord(base + 300, base + 1_500, 2_000.0, 0)
        fun ordered(records: List<AggRecord>) =
            records.mapIndexed { index, record ->
                AggRecord(record.start, record.end, record.value, index)
            }
        val bucketsLast = aggregate(
            ordered(listOf(workoutRecord) + oldBuckets), base, base + 1_800,
        )
        assertTrue(abs(bucketsLast - 301.67) < 0.01, "was $bucketsLast")
        val workoutLast = aggregate(
            ordered(oldBuckets + workoutRecord), base, base + 1_800,
        )
        assertTrue(workoutLast < 2_300.0, "was $workoutLast")

        // New geometry from the same minutes: pieces outside the
        // workout plus the full workout summary, either order.
        val entries = (0 until 30).map { index ->
            val meters = when (index) {
                in 0 until 5 -> 20.0
                in 5 until 25 -> 100.0
                else -> 40.0
            }
            minute(base + index * 60L, meters = meters)
        }
        val session = workout(base + 300, base + 1_500, meters = 2_000.0)
        val pieces = MiFitnessParsers.parseHourlyDistanceFromSteps(
            entries, windows(listOf(session), BackgroundActivityMetric.DISTANCE),
        )
        assertEquals(2, pieces.size)
        val pieceRecords = pieces.map {
            AggRecord(it.startTime, it.endTime, it.meters, 0)
        }
        for (records in listOf(
            ordered(listOf(workoutRecord) + pieceRecords),
            ordered(pieceRecords + workoutRecord),
        )) {
            val total = aggregate(records, base, base + 1_800)
            assertTrue(abs(total - 2_300.0) < 0.01, "was $total")
        }
    }

    @Test
    fun heartRateWindow_isSeriesSpanNotWholeWorkout() {
        val session = workout(base, base + 1_800).copy(
            heartRateSeries = listOf(
                WorkoutTimedSample(base + 300, 140.0),
                WorkoutTimedSample(base + 900, 150.0),
                WorkoutTimedSample(base + 1_500, 145.0),
            ),
        )
        val windows = WorkoutOverlapGeometry.heartRateWindows(
            listOf(session),
            HealthPlatformKind.HEALTH_CONNECT,
        )
        assertEquals(1, windows.size)
        // Series span inclusive at both ends; background samples in
        // the uncovered head and tail of the workout stay.
        assertTrue(windows.single().contains(base + 300))
        assertTrue(windows.single().contains(base + 1_500))
        assertFalse(windows.single().contains(base + 299))
        assertFalse(windows.single().contains(base + 1_501))
        assertFalse(windows.single().contains(base + 60))
    }

    @Test
    fun heartRateWindow_singleSampleWritesOnlyOnHealthKit() {
        val session = workout(base, base + 1_800).copy(
            heartRateSeries = listOf(WorkoutTimedSample(base + 300, 140.0)),
        )
        // Health Connect writes no workout heart-rate record under
        // two samples, so nothing is carved there; HealthKit writes
        // the single sample, so the background copy must go.
        assertTrue(
            WorkoutOverlapGeometry.heartRateWindows(
                listOf(session),
                HealthPlatformKind.HEALTH_CONNECT,
            ).isEmpty(),
        )
        assertEquals(
            1,
            WorkoutOverlapGeometry.heartRateWindows(
                listOf(session),
                HealthPlatformKind.HEALTH_KIT,
            ).size,
        )
        val noSeries = workout(base, base + 1_800)
        assertTrue(
            WorkoutOverlapGeometry.heartRateWindows(
                listOf(noSeries),
                HealthPlatformKind.HEALTH_KIT,
            ).isEmpty(),
        )
    }

    @Test
    fun cloudHeartRateWindow_predictsAttachedSeries() {
        val session = workout(base + 300, base + 1_500)
        val samples = listOf(
            HeartRateSample(base + 240, 70),
            HeartRateSample(base + 300, 140),
            HeartRateSample(base + 900, 150),
            HeartRateSample(base + 1_500, 145),
            HeartRateSample(base + 1_560, 72),
        )
        val windows = WorkoutOverlapGeometry.cloudHeartRateWindows(
            listOf(session),
            samples,
            HealthPlatformKind.HEALTH_CONNECT,
        )
        assertEquals(1, windows.size)
        assertTrue(windows.single().contains(base + 300))
        assertTrue(windows.single().contains(base + 1_500))
        assertFalse(windows.single().contains(base + 240))
        assertFalse(windows.single().contains(base + 1_560))

        // One cloud sample in the workout never becomes a Health
        // Connect workout heart-rate record, so no carve.
        val sparse = WorkoutOverlapGeometry.cloudHeartRateWindows(
            listOf(session),
            listOf(HeartRateSample(base + 300, 140)),
            HealthPlatformKind.HEALTH_CONNECT,
        )
        assertTrue(sparse.isEmpty())
    }

    @Test
    fun heartRateWindows_overlappingWorkoutsMerge() {
        val first = workout(base, base + 900).copy(
            heartRateSeries = listOf(
                WorkoutTimedSample(base + 60, 140.0),
                WorkoutTimedSample(base + 720, 150.0),
            ),
        )
        val second = workout(base + 600, base + 1_500).copy(
            heartRateSeries = listOf(
                WorkoutTimedSample(base + 660, 145.0),
                WorkoutTimedSample(base + 1_200, 148.0),
            ),
        )
        val windows = WorkoutOverlapGeometry.heartRateWindows(
            listOf(second, first),
            HealthPlatformKind.HEALTH_CONNECT,
        )
        assertEquals(1, windows.size)
        assertEquals(base + 60, windows.single().startSec)
        assertEquals(base + 1_201, windows.single().endSec)
    }
}
