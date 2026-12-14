package com.bettermifitness.sync.ui.dashboard

import com.bettermifitness.sync.directble.DirectActivityHistory
import kotlin.math.abs
import kotlin.math.roundToInt

enum class BaraEmotion(val key: String) {
    Celebrate("celebrate"),
    Happy("happy"),
    Calm("calm"),
    Sleepy("sleepy"),
    Stressed("stressed"),
    Encourage("encourage"),
    Empty("empty"),
}

data class BaraInsight(
    val emotion: BaraEmotion,
    val headline: String,
    val funFact: String?,
    val analytics: List<String>,
)

/** Honest, data-derived Coach Bara state. No medical claims; estimates are labelled. */
fun coachBaraInsight(history: DirectActivityHistory): BaraInsight {
    if (history.recordCount == 0) {
        return BaraInsight(
            BaraEmotion.Empty,
            "Coach Bara is ready when you are.",
            null,
            emptyList(),
        )
    }
    val steps = history.todaySteps ?: 0
    val stress = history.latestStress
    val sleep = history.latestSleepMinutes
    val heartRate = history.latestHeartRateBpm
    val resting = history.latestRestingHeartRateBpm
    val emotion = when {
        steps >= 10_000 -> BaraEmotion.Celebrate
        stress != null && stress >= 70 -> BaraEmotion.Stressed
        sleep != null && sleep < 360 -> BaraEmotion.Sleepy
        heartRate != null && resting != null && heartRate >= resting + 40 -> BaraEmotion.Happy
        steps in 1..2_999 -> BaraEmotion.Encourage
        sleep != null && sleep >= 420 -> BaraEmotion.Calm
        else -> BaraEmotion.Happy
    }
    val headline = when (emotion) {
        BaraEmotion.Celebrate -> "Goal smashed. Coach Bara is proud."
        BaraEmotion.Stressed -> "Stress looks high. Bara suggests a breather."
        BaraEmotion.Sleepy -> "Short sleep last night. Take today gently."
        BaraEmotion.Encourage -> "Small steps count. Bara believes in you."
        BaraEmotion.Calm -> "Well rested. Bara is calm and ready."
        BaraEmotion.Happy -> "Heart is moving. Bara is cheering."
        BaraEmotion.Empty -> "Coach Bara is ready when you are."
    }
    return BaraInsight(emotion, headline, funFact(history), analytics(history))
}

private fun funFact(history: DirectActivityHistory): String? {
    val distance = history.todayDistanceMeters
    if (distance != null && distance >= 500) {
        val fields = distance / 105.0
        return "Fun fact: today's ${distance / 1000.0} km is about " +
            "${fields.roundToInt()} football fields end to end."
    }
    val sleep = history.latestSleepMinutes
    if (sleep != null && sleep < 480) {
        return "Fun fact: last sleep was ${480 - sleep} min short of 8 hours. " +
            "That is an estimate, not a medical score."
    }
    val steps = history.todaySteps
    if (steps != null && steps > 0) {
        val kcal = history.todayActiveCalories
        return if (kcal != null && kcal > 0) {
            "Fun fact: $steps steps and $kcal active kcal logged today."
        } else {
            "Fun fact: $steps steps is roughly ${(steps * 0.0008 * 10).roundToInt() / 10.0} km " +
                "for an average stride. Estimate only."
        }
    }
    return null
}

private fun analytics(history: DirectActivityHistory): List<String> {
    val out = mutableListOf<String>()
    val days = history.dailySeries
    val last7 = days.takeLast(7).mapNotNull { it.steps }
    val prev7 = days.dropLast(7).takeLast(7).mapNotNull { it.steps }
    if (last7.isNotEmpty()) {
        val avg = last7.average().roundToInt()
        out += "7-day step average: $avg per day."
        if (prev7.isNotEmpty() && prev7.average() > 0) {
            val pct = ((avg - prev7.average()) / prev7.average() * 100).roundToInt()
            out += "Steps ${if (pct >= 0) "up" else "down"} ${abs(pct)}% vs the previous 7 days."
        }
        val best = days.takeLast(7).maxByOrNull { it.steps ?: 0 }
        if (best?.steps != null) out += "Best recent day: ${best.steps} steps on ${best.date}."
    }
    val sleeps = days.takeLast(7).mapNotNull { it.sleepMinutes }
    if (sleeps.size >= 3) {
        val avg = sleeps.average().roundToInt()
        val spread = (sleeps.max() - sleeps.min())
        out += "Sleep average ${avg / 60}h ${avg % 60}m over ${sleeps.size} nights; " +
            "range ${spread / 60}h ${spread % 60}m."
    }
    val restingSeries = days.takeLast(7).mapNotNull { it.restingHeartRateBpm }
    if (restingSeries.size >= 3) {
        val delta = restingSeries.last() - restingSeries.first()
        out += "Resting HR ${if (delta <= 0) "down" else "up"} ${abs(delta)} bpm across recent days."
    }
    val stress = history.latestStress
    if (stress != null) {
        out += when {
            stress >= 70 -> "Latest stress $stress is in the high band your band reports."
            stress >= 40 -> "Latest stress $stress is in the medium band your band reports."
            else -> "Latest stress $stress is in the low band your band reports."
        }
    }
    return out.take(4)
}
