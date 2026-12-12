package com.bettermifitness.sync.health

import com.bettermifitness.sync.data.api.WorkoutSession
import com.bettermifitness.sync.data.api.WorkoutTimedSample
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class WorkoutWritePlannerTest {

    private fun session(
        startTime: Long = 1_700_000_000,
        endTime: Long = startTime + 3600,
        activityType: String = "dumbbell_training",
        caloriesKcal: Double? = 300.0,
        heartRateSeries: List<WorkoutTimedSample> = emptyList(),
        gpsDeviceSid: String? = "sid",
        gpsProtoType: Int? = 8,
        elevationGainM: Double? = null,
        vo2Max: Double? = null,
        avgPowerWatts: Double? = null,
    ) = WorkoutSession(
        startTime = startTime,
        endTime = endTime,
        activityType = activityType,
        caloriesKcal = caloriesKcal,
        heartRateSeries = heartRateSeries,
        gpsDeviceSid = gpsDeviceSid,
        gpsProtoType = gpsProtoType,
        elevationGainM = elevationGainM,
        vo2Max = vo2Max,
        avgPowerWatts = avgPowerWatts,
    )

    @Test
    fun unchangedWorkoutIsSkipped() {
        val workout = session()
        val stored = mapOf(
            WorkoutWritePlanner.identity(workout) to
                WorkoutWritePlanner.entryFor(workout, workout),
        )
        assertTrue(WorkoutWritePlanner.isUnchanged(workout, stored))
    }

    @Test
    fun unknownWorkoutIsNotSkipped() {
        assertFalse(WorkoutWritePlanner.isUnchanged(session(), emptyMap()))
    }

    @Test
    fun summaryChangeInvalidatesSkip() {
        val workout = session()
        val stored = mapOf(
            WorkoutWritePlanner.identity(workout) to
                WorkoutWritePlanner.entryFor(workout, workout),
        )
        val changed = session(caloriesKcal = 350.0)
        assertFalse(WorkoutWritePlanner.isUnchanged(changed, stored))
        assertNotEquals(
            WorkoutWritePlanner.summaryFingerprint(workout),
            WorkoutWritePlanner.summaryFingerprint(changed),
        )
    }

    @Test
    fun cloudHeartRateChangeInvalidatesSkip() {
        val workout = session(
            heartRateSeries = listOf(WorkoutTimedSample(1_700_000_060, 120.0)),
        )
        val stored = mapOf(
            WorkoutWritePlanner.identity(workout) to
                WorkoutWritePlanner.entryFor(workout, workout),
        )
        val denser = session(
            heartRateSeries = listOf(
                WorkoutTimedSample(1_700_000_060, 120.0),
                WorkoutTimedSample(1_700_000_120, 125.0),
            ),
        )
        assertFalse(WorkoutWritePlanner.isUnchanged(denser, stored))
    }

    @Test
    fun contentFingerprintChangesWithSampleValues() {
        val a = session(heartRateSeries = listOf(WorkoutTimedSample(1, 100.0)))
        val b = session(heartRateSeries = listOf(WorkoutTimedSample(1, 101.0)))
        assertNotEquals(
            WorkoutWritePlanner.contentFingerprint(a),
            WorkoutWritePlanner.contentFingerprint(b),
        )
        assertEquals(
            WorkoutWritePlanner.contentFingerprint(a),
            WorkoutWritePlanner.contentFingerprint(a.copy()),
        )
    }

    @Test
    fun cloudHeartRateDensityNeedsMinimumCount() {
        // 300-second workout, 20 cloud samples: one per 15 seconds but
        // under the 60-sample floor, so the record download is still
        // needed and a failure stays retryable.
        assertFalse(
            WorkoutWritePlanner.isCloudHrDense(
                count = 20,
                startTime = 1_700_000_000,
                endTime = 1_700_000_300,
            ),
        )
        assertFalse(
            WorkoutWritePlanner.isCloudHrDense(
                count = 59,
                startTime = 1_700_000_000,
                endTime = 1_700_000_600,
            ),
        )
        assertTrue(
            WorkoutWritePlanner.isCloudHrDense(
                count = 240,
                startTime = 1_700_000_000,
                endTime = 1_700_003_600,
            ),
        )
    }

    @Test
    fun elevationAndVo2MaxChangesInvalidateSkip() {
        val workout = session(elevationGainM = 100.0, vo2Max = 40.0)
        val stored = mapOf(
            WorkoutWritePlanner.identity(workout) to
                WorkoutWritePlanner.entryFor(workout, workout),
        )
        assertFalse(
            WorkoutWritePlanner.isUnchanged(
                session(elevationGainM = 120.0, vo2Max = 40.0),
                stored,
            ),
        )
        assertFalse(
            WorkoutWritePlanner.isUnchanged(
                session(elevationGainM = 100.0, vo2Max = 42.0),
                stored,
            ),
        )
    }

    @Test
    fun powerChangeInvalidatesSkip() {
        val workout = session(avgPowerWatts = 200.0)
        val stored = mapOf(
            WorkoutWritePlanner.identity(workout) to
                WorkoutWritePlanner.entryFor(workout, workout),
        )
        assertFalse(
            WorkoutWritePlanner.isUnchanged(session(avgPowerWatts = 250.0), stored),
        )
    }

    @Test
    fun fdsKeysAppearingInvalidateSkip() {
        // First sync saw a summary-only report (no FDS keys) and
        // marked it; when the keys appear, enrichment must run.
        val summaryOnly = session(gpsDeviceSid = null, gpsProtoType = null)
        val stored = mapOf(
            WorkoutWritePlanner.identity(summaryOnly) to
                WorkoutWritePlanner.entryFor(summaryOnly, summaryOnly),
        )
        assertFalse(WorkoutWritePlanner.isUnchanged(session(), stored))
    }

    @Test
    fun sameStartWorkoutsCollapseToLastWinner() {
        // Destination ids are keyed by start alone: only the last
        // same-start workout can stay in Health, so only it may be
        // planned, written, and marked.
        val first = session(activityType = "outdoor_running")
        val winner = session(activityType = "outdoor_riding")
        val other = session(startTime = 1_700_100_000)
        val deduped = WorkoutWritePlanner.dedupeByDestination(
            listOf(first, other, winner),
        )
        assertEquals(listOf(winner, other), deduped)
    }

    @Test
    fun identityIsDestinationStartAlone() {
        // Marks keyed by start alone: a type change at the same
        // start replaces the mark instead of leaving both, while
        // the fingerprint still detects the change.
        val running = session(activityType = "outdoor_running")
        val cycling = session(activityType = "outdoor_riding")
        assertEquals(
            WorkoutWritePlanner.identity(running),
            WorkoutWritePlanner.identity(cycling),
        )
        assertNotEquals(
            WorkoutWritePlanner.summaryFingerprint(running),
            WorkoutWritePlanner.summaryFingerprint(cycling),
        )
    }

    @Test
    fun ineligibleWorkoutDoesNotDiscardEligibleSameStart() {
        val eligible = session(activityType = "outdoor_running")
        val tooLong = session(
            activityType = "outdoor_riding",
            endTime = 1_700_000_000 + 25 * 3600,
        )
        assertEquals(
            listOf(eligible),
            WorkoutWritePlanner.dedupeByDestination(listOf(eligible, tooLong)),
        )
    }

    @Test
    fun staleSessionSnapshotCannotSkip() {
        // Snapshot captured for one account, successor now active:
        // the old marks must not suppress the successor's import.
        assertFalse(
            WorkoutWritePlanner.isMarkSnapshotCurrent(
                capturedUserId = "old-account",
                activeUserId = "successor-account",
            ),
        )
        // Logout since capture is stale too.
        assertFalse(
            WorkoutWritePlanner.isMarkSnapshotCurrent(
                capturedUserId = "old-account",
                activeUserId = null,
            ),
        )
        // No account at capture, successor signed in meanwhile.
        assertFalse(
            WorkoutWritePlanner.isMarkSnapshotCurrent(
                capturedUserId = null,
                activeUserId = "successor-account",
            ),
        )
        assertTrue(
            WorkoutWritePlanner.isMarkSnapshotCurrent(
                capturedUserId = "same-account",
                activeUserId = "same-account",
            ),
        )
    }

    @Test
    fun sameAccountReloginMakesSnapshotStale() {
        // Logout advances the marks generation; signing back into
        // the same account does not revive the old snapshot.
        assertFalse(
            WorkoutWritePlanner.isMarkSnapshotCurrent(
                capturedUserId = "same-account",
                activeUserId = "same-account",
                capturedGeneration = 3,
                currentGeneration = 4,
            ),
        )
        assertTrue(
            WorkoutWritePlanner.isMarkSnapshotCurrent(
                capturedUserId = "same-account",
                activeUserId = "same-account",
                capturedGeneration = 3,
                currentGeneration = 3,
            ),
        )
    }

    @Test
    fun revisedCloudHeartRateTimestampsChangeFingerprint() {
        // These timestamp pairs cancelled exactly in the old
        // polynomial checksum.
        val start = 1_700_000_000L
        val first = session(
            endTime = start + 1800,
            heartRateSeries = listOf(
                WorkoutTimedSample(start + 10, 100.0),
                WorkoutTimedSample(start + 1010, 100.0),
            ),
        )
        val revised = session(
            endTime = start + 1800,
            heartRateSeries = listOf(
                WorkoutTimedSample(start + 11, 100.0),
                WorkoutTimedSample(start + 49, 100.0),
            ),
        )
        assertNotEquals(
            WorkoutWritePlanner.summaryFingerprint(first),
            WorkoutWritePlanner.summaryFingerprint(revised),
        )
    }

    @Test
    fun millisecondTimestampsAreNotTimeClamped() {
        val now = 1_700_000_000L
        assertFalse(
            WorkoutWritePlanner.isTimeClamped(
                session(
                    startTime = (now - 3600) * 1000,
                    endTime = (now - 1800) * 1000,
                ),
                now,
            ),
        )
    }

    @Test
    fun timeClampedWorkoutIsDetected() {
        val now = 1_700_000_000L
        // Ends 180s in the future: normalization clamps to now + 120.
        assertTrue(
            WorkoutWritePlanner.isTimeClamped(
                session(startTime = now - 3600, endTime = now + 180),
                now,
            ),
        )
        assertTrue(
            WorkoutWritePlanner.isTimeClamped(
                session(startTime = now + 180, endTime = now + 3600),
                now,
            ),
        )
        assertFalse(
            WorkoutWritePlanner.isTimeClamped(
                session(startTime = now - 3600, endTime = now + 60),
                now,
            ),
        )
    }

    @Test
    fun gpsFileSkippedForIndoorWorkoutsOnly() {
        assertTrue(WorkoutWritePlanner.shouldSkipGpsFile(session()))
        assertTrue(
            WorkoutWritePlanner.shouldSkipGpsFile(
                session(activityType = "indoor_running", gpsProtoType = 3),
            ),
        )
        assertFalse(
            WorkoutWritePlanner.shouldSkipGpsFile(
                session(activityType = "outdoor_running", gpsProtoType = 3),
            ),
        )
        assertFalse(
            WorkoutWritePlanner.shouldSkipGpsFile(
                session(activityType = "outdoor_riding", gpsProtoType = 6),
            ),
        )
    }
}
