package com.bettermifitness.sync.health

import androidx.health.connect.client.records.ExerciseRouteResult
import androidx.health.connect.client.records.ExerciseSessionRecord
import com.bettermifitness.sync.data.api.WorkoutRoutePoint
import com.bettermifitness.sync.data.api.WorkoutSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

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
    fun insufficientInRangePointsStillWriteTheSession() {
        assertIs<ExerciseRouteResult.NoData>(exercise(workout(-1, 4, 10)).exerciseRouteResult)
        assertIs<ExerciseRouteResult.NoData>(exercise(workout(-1, 10)).exerciseRouteResult)
    }
}
