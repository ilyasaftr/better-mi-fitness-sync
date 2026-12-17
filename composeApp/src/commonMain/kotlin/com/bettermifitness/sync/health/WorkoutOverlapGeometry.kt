package com.bettermifitness.sync.health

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
        val merged = mutableListOf<WorkoutExclusionWindow>()
        for (window in raw) {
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
