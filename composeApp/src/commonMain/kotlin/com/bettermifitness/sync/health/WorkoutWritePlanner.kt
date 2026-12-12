package com.bettermifitness.sync.health

import com.bettermifitness.sync.data.api.WorkoutSession
import com.bettermifitness.sync.data.api.WorkoutTimedSample

/**
 * Decides which workouts still need a Health write.
 *
 * A workout is identified by its normalized start time alone, matching
 * the destination ids in Health Connect and HealthKit (the sport report
 * carries no stable per-workout id into [WorkoutSession]); activity type
 * stays in the fingerprint so a type change still triggers replacement.
 * Two fingerprints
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
        HealthDataNormalizer.toEpochSeconds(session.startTime).toString()

    /**
     * Collapses workouts that share a destination identity.
     *
     * Health Connect client ids and HealthKit sync identifiers for
     * workouts are keyed by start time alone, and the platform
     * writers normalize a batch by start (last wins). Writing
     * same-start workouts one by one would bypass that: the second
     * replacement displaces the first in Health, yet both would
     * receive synced marks and be skipped forever. Select the
     * same winner the batch normalization would (last by
     * normalized start) before planning, so only the workout that
     * can actually stay in Health is written and marked.
     */
    fun dedupeByDestination(sessions: List<WorkoutSession>): List<WorkoutSession> {
        val byStart = LinkedHashMap<Long, WorkoutSession>(sessions.size)
        val nowSec = HealthTimePolicy.nowEpochSeconds()
        for (session in sessions) {
            // Apply the platform normalization eligibility rules
            // before selecting the winner: an ineligible later
            // workout (over 24 hours, or not yet started) must not
            // discard an eligible earlier one at the same start.
            val start = HealthDataNormalizer.toEpochSeconds(session.startTime)
            val end = HealthDataNormalizer.toEpochSeconds(session.endTime)
            val clamped = HealthTimePolicy.clampInterval(start, end, nowSec)
                ?: continue
            if (clamped.second - clamped.first > MAX_WORKOUT_DURATION_SEC) continue
            byStart[start] = session
        }
        return byStart.values.sortedBy { it.startTime }
    }

    /** Matches the platform normalization cap on workout length. */
    private const val MAX_WORKOUT_DURATION_SEC = 24 * 3600L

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
        session.maxPaceSecPerKm,
        session.minPaceSecPerKm,
        session.avgCadenceSpm,
        session.maxCadenceSpm,
        session.maxSpeedMps,
        session.avgStrideCm,
        session.avgPowerWatts,
        session.maxPowerWatts,
        session.avgGroundContactMs,
        session.avgVerticalOscillationCm,
        session.hrZoneWarmupSec,
        session.hrZoneFatBurnSec,
        session.hrZoneAerobicSec,
        session.hrZoneAnaerobicSec,
        session.hrZoneExtremeSec,
        session.trainEffect,
        session.trainLoad,
        session.recoverMinutes,
        session.tzIn15Min,
        session.elevationGainM,
        session.elevationLossM,
        session.maxElevationM,
        session.minElevationM,
        session.avgElevationM,
        session.vo2Max,
        // FDS lookup keys: a report that gains them later (version
        // 0 -> >0) must retry enrichment instead of staying skipped
        // as a summary-only write.
        session.gpsDeviceSid,
        session.gpsTimestampSec,
        session.gpsTzIn15Min,
        session.gpsProtoType,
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

    /**
     * True only when a synced-mark snapshot captured for
     * [capturedUserId] still belongs to the active session.
     * Marks may suppress an import (skip) only for the account
     * they were captured from: if logout or a successor sign-in
     * changed the session since capture, the snapshot is stale
     * and must not skip the successor's workouts, even though
     * the generation check would reject new mark mutations.
     */
    fun isMarkSnapshotCurrent(capturedUserId: String?, activeUserId: String?): Boolean =
        capturedUserId == activeUserId

    /**
     * As above, plus the marks generation: logout advances it
     * when clearing marks, so a same-account sign-out/sign-in
     * during a run also makes the captured snapshot stale even
     * though the user id matches again.
     */
    fun isMarkSnapshotCurrent(
        capturedUserId: String?,
        activeUserId: String?,
        capturedGeneration: Long,
        currentGeneration: Long,
    ): Boolean =
        capturedUserId == activeUserId && capturedGeneration == currentGeneration

    /** True when [session] matches a previously written workout and can be skipped. */
    fun isUnchanged(session: WorkoutSession, stored: Map<String, SyncedEntry>): Boolean =
        stored[identity(session)]?.summaryFingerprint == summaryFingerprint(session)

    fun entryFor(summarySession: WorkoutSession, writtenSession: WorkoutSession): SyncedEntry =
        SyncedEntry(
            summaryFingerprint = summaryFingerprint(summarySession),
            contentFingerprint = contentFingerprint(writtenSession),
        )

    /**
     * Cloud HR counts as dense enough to skip the per-second record
     * download: at least [DENSE_CLOUD_HR_SERIES] readings and roughly
     * one reading per [DENSE_CLOUD_HR_INTERVAL_SEC] seconds. This is
     * the single condition both the download decision and the
     * completeness check use, so a failed record download for a
     * workout under the threshold stays retryable instead of being
     * marked synced with sparse HR.
     */
    fun isCloudHrDense(count: Int, startTime: Long, endTime: Long): Boolean {
        val durationSec = (endTime - startTime).coerceAtLeast(0)
        return count >= DENSE_CLOUD_HR_SERIES &&
            count * DENSE_CLOUD_HR_INTERVAL_SEC >= durationSec
    }

    /**
     * True when platform normalization would clamp or drop this
     * session's interval at [nowSec] (end beyond the clock-skew
     * allowance, or start still in the future). Such a write stores a
     * shortened interval, so the workout must not be marked synced;
     * a later sync rewrites it in full once time catches up.
     */
    fun isTimeClamped(session: WorkoutSession, nowSec: Long): Boolean {
        val maxAllowed = nowSec + HealthTimePolicy.CLOCK_SKEW_SECONDS
        // Writers normalize millisecond timestamps to epoch
        // seconds; compare in the same unit or every
        // millisecond-timestamped workout looks clamped and is
        // rewritten on each sync.
        val start = HealthDataNormalizer.toEpochSeconds(session.startTime)
        val end = HealthDataNormalizer.toEpochSeconds(session.endTime)
        return start > maxAllowed || end > maxAllowed
    }

    /** Cloud HR needs at least this many readings before it can count as dense. */
    const val DENSE_CLOUD_HR_SERIES = 60

    /** Cloud HR counts as dense at one reading per this many seconds of workout. */
    const val DENSE_CLOUD_HR_INTERVAL_SEC = 15L

    /**
     * Indoor workouts have no GPS file on the server; requesting one only
     * pays a guaranteed failure per workout. Proto 8 is free/strength
     * training. Recover HR is not skipped: it can exist indoors.
     */
    fun shouldSkipGpsFile(session: WorkoutSession): Boolean =
        session.gpsProtoType == PROTO_FREE_TRAINING ||
            session.activityType.lowercase() in INDOOR_ACTIVITY_TYPES

    private fun seriesChecksum(series: List<WorkoutTimedSample>): Long {
        // FNV-1a style mixing: the previous polynomial checksum
        // let timestamp revisions cancel out exactly, so changed
        // cloud HR could keep the same fingerprint and be skipped.
        var hash = 0xcbf29ce484222325uL
        val prime = 0x100000001b3uL
        fun mix(value: Long) {
            var v = value.toULong()
            repeat(8) {
                hash = hash xor (v and 0xFFuL)
                hash *= prime
                v = v shr 8
            }
        }
        mix(series.size.toLong())
        for (sample in series) {
            mix(sample.timeSec)
            mix(sample.value.toBits().toLong())
        }
        return (hash and 0x7FFFFFFFFFFFFFFFuL).toLong()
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
