package com.bettermifitness.sync.data.repository

import com.bettermifitness.sync.data.repository.HealthRepository.Companion.SleepFetchKind
import com.bettermifitness.sync.data.repository.HealthRepository.Companion.SleepFetchStep
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Sleep fetch coverage (issue #140): legacy watch keys must be fetched
 * by time in normal sync too, not only from latest, so a daytime nap
 * that exists only under `watch_daytime_sleep` cannot be crowded out
 * of the latest rows. History periods keep skipping latest.
 */
class SleepFetchPlanTest {

    @Test
    fun normalSync_fetchesWatchKeysByTimeAndLatest() {
        assertEquals(
            listOf(
                SleepFetchStep(
                    SleepFetchKind.LATEST,
                    listOf("sleep", "watch_night_sleep", "watch_daytime_sleep"),
                ),
                SleepFetchStep(SleepFetchKind.BY_TIME, listOf("sleep")),
                SleepFetchStep(
                    SleepFetchKind.GUARDED_BY_TIME,
                    listOf("watch_night_sleep", "watch_daytime_sleep"),
                ),
                SleepFetchStep(SleepFetchKind.GUARDED_LATEST, listOf("com.xiaomi.sleep.health")),
                SleepFetchStep(SleepFetchKind.GUARDED_BY_TIME, listOf("com.xiaomi.sleep.health")),
            ),
            HealthRepository.sleepFetchPlan(windowBound = false),
        )
    }

    @Test
    fun historySync_fetchesWatchKeysByTimeWithoutLatest() {
        assertEquals(
            listOf(
                SleepFetchStep(SleepFetchKind.BY_TIME, listOf("sleep")),
                SleepFetchStep(
                    SleepFetchKind.GUARDED_BY_TIME,
                    listOf("watch_night_sleep", "watch_daytime_sleep"),
                ),
                SleepFetchStep(SleepFetchKind.GUARDED_BY_TIME, listOf("com.xiaomi.sleep.health")),
            ),
            HealthRepository.sleepFetchPlan(windowBound = true),
        )
    }
}
