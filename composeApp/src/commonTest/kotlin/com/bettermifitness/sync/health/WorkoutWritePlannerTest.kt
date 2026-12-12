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
        activityType: String = "dumbbell_training",
        caloriesKcal: Double? = 300.0,
        heartRateSeries: List<WorkoutTimedSample> = emptyList(),
        gpsDeviceSid: String? = "sid",
        gpsProtoType: Int? = 8,
    ) = WorkoutSession(
        startTime = startTime,
        endTime = startTime + 3600,
        activityType = activityType,
        caloriesKcal = caloriesKcal,
        heartRateSeries = heartRateSeries,
        gpsDeviceSid = gpsDeviceSid,
        gpsProtoType = gpsProtoType,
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
    fun sparseEnrichmentIsNotMarkedComplete() {
        // One hour, only cloud HR once a minute: record file likely failed.
        val sparse = session(
            heartRateSeries = (0 until 60).map {
                WorkoutTimedSample(1_700_000_000 + it * 60L, 120.0)
            },
        )
        assertFalse(WorkoutWritePlanner.isEnrichmentComplete(sparse))

        val dense = session(
            heartRateSeries = (0 until 3600).map {
                WorkoutTimedSample(1_700_000_000L + it, 120.0)
            },
        )
        assertTrue(WorkoutWritePlanner.isEnrichmentComplete(dense))
        assertTrue(
            WorkoutWritePlanner.isEnrichmentComplete(session(gpsDeviceSid = null)),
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
