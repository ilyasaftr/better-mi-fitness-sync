package com.bettermifitness.sync.health

import com.bettermifitness.sync.data.api.HeartRateSample
import com.bettermifitness.sync.data.api.WorkoutSession

/** Background interval metrics that also have per-workout summary records. */
enum class BackgroundActivityMetric {
    STEPS,
    DISTANCE,
    ACTIVE_CALORIES,
}

/**
 * Which Health types workout summaries land in. Health Connect has one
 * distance/steps type for every sport; HealthKit splits cycling and
 * swimming distance (and writes no step count for those families), so a
 * window that must be carved out of the background on Android must not
 * be carved out of walking/running distance on iOS.
 */
enum class HealthPlatformKind {
    HEALTH_CONNECT,
    HEALTH_KIT,
}

expect fun healthPlatformKind(): HealthPlatformKind

/** Half-open workout window [startSec, endSec) excluded from background. */
data class WorkoutExclusionWindow(
    val startSec: Long,
    val endSec: Long,
) {
    fun intersects(start: Long, endExclusive: Long): Boolean =
        start < endSec && endExclusive > startSec

    fun contains(timestampSec: Long): Boolean =
        timestampSec >= startSec && timestampSec < endSec
}

/**
 * Geometry for issue #106: background activity and workout summaries of
 * the same Health type must never overlap, because Health Connect
 * aggregation picks one record per time slice and an overlapping
 * background bucket masks the workout (and vice versa).
 *
 * The fix is at ingest, where per-minute rows still exist: minute rows
 * intersecting a workout window are dropped before bucketing, and the
 * remaining minutes become background pieces with true bounds. Values
 * are never subtracted or prorated; the workout keeps its full-interval
 * summary record. See the invariant checklist in [HealthDataNormalizer].
 */
object WorkoutOverlapGeometry {

    const val BUCKET_SEC = 900L
    const val MINUTE_SEC = 60L

    /**
     * Merged exclusion windows for [metric]: only workouts that actually
     * write a summary record of the same Health type as the background
     * stream carve minutes out. A workout without a step total, for
     * example, must not delete background steps.
     */
    fun windows(
        workouts: List<WorkoutSession>,
        metric: BackgroundActivityMetric,
        platform: HealthPlatformKind = healthPlatformKind(),
    ): List<WorkoutExclusionWindow> {
        val raw = HealthDataNormalizer.normalizeWorkouts(workouts)
            .filter { writesSummary(it, metric, platform) }
            .map { WorkoutExclusionWindow(it.startTime, it.endTime) }
            .sortedBy { it.startSec }
        return merge(raw)
    }

    /**
     * Windows where a workout writes its own heart-rate series, so
     * background heart-rate samples inside them would double-weight
     * the same period in Health aggregation: the workout series is
     * usually the cloud heart-rate stream attached to the workout, or
     * a denser device series over the same minutes. The window is
     * the series span [first, last] inclusive, not the whole workout:
     * background samples in a gap the series does not cover are the
     * only measurement there and stay. Health Connect writes no
     * workout heart-rate record for a series under two samples;
     * HealthKit writes every sample, so the threshold differs.
     */
    fun heartRateWindows(
        workouts: List<WorkoutSession>,
        platform: HealthPlatformKind = healthPlatformKind(),
    ): List<WorkoutExclusionWindow> = merge(
        HealthDataNormalizer.normalizeWorkouts(workouts).mapNotNull { workout ->
            seriesWindow(
                workout.heartRateSeries.map { it.timeSec },
                platform,
            )
        },
    )

    /**
     * The same windows predicted at heart-rate ingest from the
     * fetched sport records, whose heart-rate series is not known
     * yet: a workout with at least the platform threshold of cloud
     * samples in its span gets those samples attached as its series
     * (see WorkoutSyncer), so background samples in that span are
     * carved before they are ever written. A denser device series
     * arriving through enrichment is reconciled against the stored
     * workout after the run instead.
     */
    fun cloudHeartRateWindows(
        workouts: List<WorkoutSession>,
        heartRateSamples: List<HeartRateSample>,
        platform: HealthPlatformKind = healthPlatformKind(),
    ): List<WorkoutExclusionWindow> {
        val samples = HealthDataNormalizer.normalizeHeartRate(heartRateSamples)
        return merge(
            HealthDataNormalizer.normalizeWorkouts(workouts).mapNotNull { workout ->
                seriesWindow(
                    samples
                        .filter {
                            it.timestamp in workout.startTime..workout.endTime &&
                                it.bpm in 30..250
                        }
                        .map { it.timestamp },
                    platform,
                )
            },
        )
    }

    private fun seriesWindow(
        timestamps: List<Long>,
        platform: HealthPlatformKind,
    ): WorkoutExclusionWindow? {
        val distinct = timestamps.distinct().sorted()
        val minimum = if (platform == HealthPlatformKind.HEALTH_CONNECT) 2 else 1
        if (distinct.size < minimum) return null
        return WorkoutExclusionWindow(distinct.first(), distinct.last() + 1)
    }

    private fun merge(
        raw: List<WorkoutExclusionWindow>,
    ): List<WorkoutExclusionWindow> {
        val merged = mutableListOf<WorkoutExclusionWindow>()
        for (window in raw.sortedBy { it.startSec }) {
            val last = merged.lastOrNull()
            if (last != null && window.startSec <= last.endSec) {
                merged[merged.lastIndex] = last.copy(endSec = maxOf(last.endSec, window.endSec))
            } else {
                merged += window
            }
        }
        return merged
    }

    private fun writesSummary(
        workout: WorkoutSession,
        metric: BackgroundActivityMetric,
        platform: HealthPlatformKind,
    ): Boolean {
        val family = WorkoutMetricFamilies.classify(workout.activityType)
        return when (metric) {
            BackgroundActivityMetric.STEPS ->
                (workout.totalSteps ?: 0) > 0 &&
                    (platform == HealthPlatformKind.HEALTH_CONNECT ||
                        family == WorkoutMetricFamily.RUNNING ||
                        family == WorkoutMetricFamily.WALKING ||
                        family == WorkoutMetricFamily.OTHER)
            BackgroundActivityMetric.DISTANCE ->
                (workout.distanceMeters ?: 0.0) > 0.0 &&
                    (platform == HealthPlatformKind.HEALTH_CONNECT ||
                        (family != WorkoutMetricFamily.CYCLING &&
                            family != WorkoutMetricFamily.SWIMMING))
            BackgroundActivityMetric.ACTIVE_CALORIES ->
                (workout.caloriesKcal ?: 0.0) > 0.0
        }
    }

    /** 15-minute bucket starts intersected by [windows] inside a range. */
    fun affectedBucketStarts(
        windows: List<WorkoutExclusionWindow>,
        rangeStartSec: Long,
        rangeEndExclusiveSec: Long,
    ): List<Long> {
        val buckets = mutableSetOf<Long>()
        for (window in windows) {
            val first = maxOf(window.startSec, rangeStartSec)
            val last = minOf(window.endSec, rangeEndExclusiveSec) - 1
            if (last < first) continue
            var bucket = first - first.mod(BUCKET_SEC)
            while (bucket <= last) {
                buckets += bucket
                bucket += BUCKET_SEC
            }
        }
        return buckets.sorted()
    }

    fun bucketStart(epochSec: Long): Long = epochSec - epochSec.mod(BUCKET_SEC)
}
