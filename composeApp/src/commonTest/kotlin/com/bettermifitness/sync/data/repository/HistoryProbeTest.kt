package com.bettermifitness.sync.data.repository

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.sync.Semaphore

/**
 * Probe key mapping: which Mi keys an enabled metric set probes, and
 * which of them are optional (unsupported accounts ignore them).
 * Fetch lambdas are never invoked here.
 */
class HistoryProbeTest {

    private fun specs(enabled: Set<String>) = HistoryProbe(
        apiProvider = { throw AssertionError("spec mapping must not fetch") },
        fetchSemaphore = Semaphore(3),
    ).specs(enabled, endEpochSeconds = 1_700_000_000)
        .map { it.key to it.optional }

    @Test
    fun emptyEnabled_probesNothing() {
        assertEquals(emptyList(), specs(emptySet()))
    }

    @Test
    fun stepsAndDistance_shareStepsKey() {
        assertEquals(listOf("steps" to false), specs(setOf("steps", "distance")))
    }

    @Test
    fun sleepAndHrv_probeSleepKeysWithOptionalOpenKey() {
        assertEquals(
            listOf(
                "sleep" to false,
                "watch_night_sleep" to false,
                "watch_daytime_sleep" to false,
                "com.xiaomi.sleep.health" to true,
            ),
            specs(setOf("sleep", "hrv")),
        )
    }

    @Test
    fun bloodPressure_medicalKeyIsOptional() {
        assertEquals(
            listOf("blood_pressure" to false, "mc_blood_pressure" to true),
            specs(setOf("blood_pressure")),
        )
    }

    @Test
    fun remainingMetrics_mapToTheirFetchKeys() {
        assertEquals(
            listOf(
                "calories" to false,
                "heart_rate" to false,
                "single_heart_rate" to false,
                "resting_heart_rate" to false,
                "spo2" to false,
                "single_spo2" to false,
                "weight" to false,
                "temperature_characteristic" to false,
                "single_temperature" to false,
                "vo2_max" to false,
                "sport_records" to false,
            ),
            specs(
                setOf(
                    "active_calories",
                    "heart_rate",
                    "resting_heart_rate",
                    "spo2",
                    "weight",
                    "temperature",
                    "vo2_max",
                    "workouts",
                ),
            ),
        )
    }
}
