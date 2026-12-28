package com.bettermifitness.sync.health

import androidx.health.connect.client.records.ExerciseRouteResult
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import com.bettermifitness.sync.data.api.WorkoutRoutePoint
import com.bettermifitness.sync.data.api.WorkoutSession
import com.bettermifitness.sync.data.api.WorkoutTimedSample
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AndroidWorkoutRecordFactoryTest {
    private val start = 1_700_000_000L
    private fun workout(vararg seconds: Int) = WorkoutSession(
        startTime = start,
        endTime = start + 10,
        activityType = "running",
        route = seconds.map { WorkoutRoutePoint(start + it, 30.0, 20.0) },
    )

    private fun exercise(session: WorkoutSession) = AndroidWorkoutRecordFactory()
        .buildRecords(session).filterIsInstance<ExerciseSessionRecord>().single()

    @Test
    fun trimOnlyForHealthConnectAndKeepOriginalTimes() {
        val session = workout(-2, 0, 4, 9, 10, 13)
        val result = assertIs<ExerciseRouteResult.Data>(exercise(session).exerciseRouteResult)
        assertEquals(listOf(0L, 4L, 9L), result.exerciseRoute.route.map { it.time.epochSecond - start })
        assertEquals(6, session.route.size)
    }

    @Test
    fun longSeriesSplitIntoBoundedWindowRecords() {
        // Two hours of per-second HR: one record holding all 7,200
        // samples risks TransactionTooLargeException on insert.
        val session = WorkoutSession(
            startTime = start,
            endTime = start + 7_200,
            activityType = "running",
            heartRateSeries = (0 until 7_200).map {
                WorkoutTimedSample(start + it, 150.0)
            },
        )
        val hr = AndroidWorkoutRecordFactory().buildRecords(session)
            .filterIsInstance<HeartRateRecord>()
        assertTrue(hr.size > 1)
        assertTrue(hr.all { it.samples.size <= 300 })
        assertEquals(7_200, hr.sumOf { it.samples.size })
        // Deterministic window IDs, unique per window.
        val ids = hr.map { it.metadata.clientRecordId }
        assertEquals(ids.size, ids.distinct().size)
        assertTrue(ids.all { it!!.contains(":hr:") })
    }

    @Test
    fun longRouteIsCappedKeepingFirstAndLast() {
        val session = WorkoutSession(
            startTime = start,
            endTime = start + 20_000,
            activityType = "running",
            route = (0 until 20_000).map {
                WorkoutRoutePoint(start + it, 30.0, 20.0)
            },
        )
        val result = assertIs<ExerciseRouteResult.Data>(
            exercise(session).exerciseRouteResult,
        )
        val route = result.exerciseRoute.route
        assertTrue(route.size <= AndroidWorkoutRecordFactory.MAX_ROUTE_POINTS)
        assertEquals(start, route.first().time.epochSecond)
        assertEquals(start + 19_999, route.last().time.epochSecond)
    }

    @Test
    fun staleIdsCoverLegacyAndWindowSeriesRecords() {
        val session = WorkoutSession(
            startTime = start,
            endTime = start + 7_200,
            activityType = "running",
        )
        val stale = AndroidWorkoutRecordFactory().staleRecordIds(session)
        val hrIds = stale.getValue(HeartRateRecord::class)
        // Legacy single-record ID plus every window in the span.
        assertTrue(hrIds.any { it.endsWith(":hr") })
        assertTrue(hrIds.count { it.contains(":hr:") } >= 24)
    }

    @Test
    fun insufficientInRangePointsStillWriteTheSession() {
        assertIs<ExerciseRouteResult.NoData>(exercise(workout(-1, 4, 10)).exerciseRouteResult)
        assertIs<ExerciseRouteResult.NoData>(exercise(workout(-1, 10)).exerciseRouteResult)
    }
}
