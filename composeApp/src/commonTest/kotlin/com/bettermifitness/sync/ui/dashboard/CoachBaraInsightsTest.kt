package com.bettermifitness.sync.ui.dashboard

import com.bettermifitness.sync.directble.DirectActivityHistory
import com.bettermifitness.sync.directble.DirectMetricDay
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CoachBaraInsightsTest {
    @Test
    fun emptyDataIsEmptyEmotion() {
        assertEquals(BaraEmotion.Empty, coachBaraInsight(DirectActivityHistory()).emotion)
    }

    @Test
    fun goalReachedCelebratesWithFunFact() {
        val insight = coachBaraInsight(
            DirectActivityHistory(
                recordCount = 10,
                todaySteps = 12_000,
                todayDistanceMeters = 8_400,
            ),
        )
        assertEquals(BaraEmotion.Celebrate, insight.emotion)
        assertTrue(insight.funFact!!.contains("football fields"))
    }

    @Test
    fun highStressAndShortSleep() {
        assertEquals(
            BaraEmotion.Stressed,
            coachBaraInsight(
                DirectActivityHistory(recordCount = 5, todaySteps = 5_000, latestStress = 85),
            ).emotion,
        )
        assertEquals(
            BaraEmotion.Sleepy,
            coachBaraInsight(
                DirectActivityHistory(recordCount = 5, todaySteps = 5_000, latestSleepMinutes = 300),
            ).emotion,
        )
    }

    @Test
    fun analyticsFromSeries() {
        val days = (1..14).map { day ->
            DirectMetricDay(
                date = "2026-12-${day.toString().padStart(2, '0')}",
                steps = if (day <= 7) 5_000 else 7_500,
                sleepMinutes = 420,
                restingHeartRateBpm = 60,
            )
        }
        val insight = coachBaraInsight(
            DirectActivityHistory(recordCount = 100, todaySteps = 7_500, dailySeries = days),
        )
        assertTrue(insight.analytics.any { it.contains("7-day step average") })
        assertTrue(insight.analytics.any { it.contains("up 50%") })
    }

    @Test
    fun widgetConfigToggleReorderEncodeDecode() {
        var config = TodayWidgetConfig()
        config = config.toggled(TodayWidget.Stress, visible = false)
        assertTrue(!config.isVisible(TodayWidget.Stress))
        config = config.moved(TodayWidget.WeekChart, -1)
        val decoded = TodayWidget.decode(TodayWidget.encode(config.visibleInOrder))
        assertEquals(config.visibleInOrder, decoded)
        assertEquals(TodayWidget.defaults, TodayWidget.decode(null))
        assertEquals(TodayWidget.defaults, TodayWidget.decode("bogus"))
    }
}
