package com.bettermifitness.sync.health

import com.bettermifitness.sync.data.api.WorkoutSession
import com.bettermifitness.sync.data.api.WorkoutTimedSample

/**
 * Decides which workouts still need a Health write.
 *
 * A workout is identified by start time + activity type (the sport report
 * carries no stable per-workout id into [WorkoutSession]). Two fingerprints
 * are kept per workout: a summary fingerprint computed before FDS
 * enrichment, so an unchanged workout skips both the file downloads and the
 * Health write, and a content fingerprint of the enriched session that was
 * actually written.
 */
object WorkoutWritePlanner {

    /** Stored state for one workout that was written to Health successfully. */
    data class SyncedEntry(
        val summaryFingerprint: Long,
        val contentFingerprint: Long,
    )

    fun identity(session: WorkoutSession): String =
        "${session.startTime}:${session.activityType}"

    /**
     * Fingerprint of the summary fields plus the cloud HR series attached
     * before enrichment. Changes when Mi updates the workout summary or
     * more cloud HR lands in its window.
     */
    fun summaryFingerprint(session: WorkoutSession): Long = HealthRecordIds.version(
        session.startTime,
        session.endTime,
        session.activityType,
        session.distanceMeters,
        session.caloriesKcal,
        session.avgHeartRateBpm,
        session.maxHeartRateBpm,
        session.minHeartRateBpm,
        session.totalSteps,
        session.avgPaceSecPerKm,
        session.avgCadenceSpm,
        session.trainLoad,
        seriesChecksum(session.heartRateSeries),
    )

    /** Fingerprint of the enriched session as written to Health. */
    fun contentFingerprint(session: WorkoutSession): Long = HealthRecordIds.version(
        WorkoutFormSeries.contentVersion(session),
        seriesChecksum(session.heartRateSeries),
        seriesChecksum(session.paceSeries),
        seriesChecksum(session.cadenceSeries),
        seriesChecksum(session.speedSeries),
        seriesChecksum(session.elevationSeries),
        seriesChecksum(session.strideMetersSeries),
        seriesChecksum(session.powerWattsSeries),
        seriesChecksum(session.recoverHeartRateSeries),
        session.route.size,
        session.route.firstOrNull()?.timeSec,
        session.route.lastOrNull()?.timeSec,
    )

    /** True when [session] matches a previously written workout and can be skipped. */
    fun isUnchanged(session: WorkoutSession, stored: Map<String, SyncedEntry>): Boolean =
        stored[identity(session)]?.summaryFingerprint == summaryFingerprint(session)

    fun entryFor(summarySession: WorkoutSession, writtenSession: WorkoutSession): SyncedEntry =
        SyncedEntry(
            summaryFingerprint = summaryFingerprint(summarySession),
            contentFingerprint = contentFingerprint(writtenSession),
        )

    /**
     * Whether enrichment produced the detail a later sync could still add.
     * A workout whose record file failed to download keeps sparse HR; it is
     * written now but not marked synced, so the next sync retries enrichment
     * instead of skipping a permanently sparse copy.
     */
    fun isEnrichmentComplete(session: WorkoutSession): Boolean {
        if (session.gpsDeviceSid.isNullOrBlank()) return true
        val durationSec = (session.endTime - session.startTime).coerceAtLeast(0)
        if (durationSec == 0L) return true
        // Per-second record HR, or cloud HR at roughly one reading per
        // 15 seconds, means the record file was not needed or arrived.
        return session.heartRateSeries.size * 15L >= durationSec
    }

    /**
     * Indoor workouts have no GPS file on the server; requesting one only
     * pays a guaranteed failure per workout. Proto 8 is free/strength
     * training. Recover HR is not skipped: it can exist indoors.
     */
    fun shouldSkipGpsFile(session: WorkoutSession): Boolean =
        session.gpsProtoType == PROTO_FREE_TRAINING ||
            session.activityType.lowercase() in INDOOR_ACTIVITY_TYPES

    private fun seriesChecksum(series: List<WorkoutTimedSample>): Long {
        var hash = series.size.toLong()
        for (sample in series) {
            hash = hash * 31 + sample.timeSec
            hash = hash * 31 + sample.value.toBits()
        }
        return hash
    }

    private const val PROTO_FREE_TRAINING = 8

    private val INDOOR_ACTIVITY_TYPES = setOf(
        "indoor_running",
        "indoor_walking",
        "walking_machine",
        "indoor_riding",
        "spinning",
        "pool_swimming",
        "rowing_machine",
        "strength_training",
        "weight_lifting",
        "barbell_training",
        "dumbbell_training",
        "dead_lift",
        "core_training",
        "functional_training",
        "physical_training",
        "upper_limb_training",
        "lower_limb_training",
        "back_training",
        "waist_training",
        "abdwheel_training",
        "sit_ups",
        "high_bar",
        "parallel_bars",
        "battle_rope",
        "wall_ball",
        "elliptical_trainer",
        "climb_stairs",
        "climbing_machine",
        "stepper",
        "step_training",
        "indoor_fitness",
        "free_training",
        "cross_fit",
        "high_interval_training",
        "mixed_aerobics",
        "aerobics",
        "group_callisthenics",
        "yoga",
        "pilates",
        "taichi",
        "flexibility_training",
        "stretch",
        "indoor_rock_climbing",
        "indoor_skating",
        "indoor_surfing",
    )
}
