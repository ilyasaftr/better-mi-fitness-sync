package com.bettermifitness.sync.health

import com.bettermifitness.sync.data.api.WeightMeasurement
import kotlin.math.abs

data class TimedHealthValue<T>(
    val timestampSec: Long,
    val value: T,
    val selfWritten: Boolean = false,
)

object WeightCompositionMatcher {
    const val WINDOW_SECONDS = 5 * 60L

    fun <T> nearest(
        weightTimestampSec: Long,
        candidates: List<TimedHealthValue<T>>,
    ): T? = candidates.asSequence()
        .filterNot { it.selfWritten }
        .filter { abs(it.timestampSec - weightTimestampSec) <= WINDOW_SECONDS }
        .minWithOrNull(
            compareBy<TimedHealthValue<T>>(
                { abs(it.timestampSec - weightTimestampSec) },
                { it.timestampSec },
            ),
        )
        ?.value
}

enum class WeightSyncDirection {
    NONE,
    HEALTH_TO_MI,
    MI_TO_HEALTH,
}

object WeightCompositionSync {
    const val SAME_MEASUREMENT_WINDOW_SECONDS = 60L
    const val WEIGHT_TOLERANCE_KG = 0.05

    fun direction(
        mi: WeightMeasurement?,
        health: WeightMeasurement?,
    ): WeightSyncDirection {
        if (mi == null) {
            return if (health == null) WeightSyncDirection.NONE else WeightSyncDirection.HEALTH_TO_MI
        }
        if (health == null) return WeightSyncDirection.MI_TO_HEALTH

        val deltaSec = health.timestamp - mi.timestamp
        val sameWeight = abs(health.weightKg - mi.weightKg) < WEIGHT_TOLERANCE_KG
        if (abs(deltaSec) < SAME_MEASUREMENT_WINDOW_SECONDS && sameWeight) {
            return if (hasHealthCompositionDifference(mi, health)) {
                WeightSyncDirection.HEALTH_TO_MI
            } else {
                WeightSyncDirection.NONE
            }
        }

        return when {
            deltaSec > SAME_MEASUREMENT_WINDOW_SECONDS -> WeightSyncDirection.HEALTH_TO_MI
            deltaSec < -SAME_MEASUREMENT_WINDOW_SECONDS -> WeightSyncDirection.MI_TO_HEALTH
            health.timestamp > mi.timestamp -> WeightSyncDirection.HEALTH_TO_MI
            mi.timestamp > health.timestamp -> WeightSyncDirection.MI_TO_HEALTH
            else -> WeightSyncDirection.NONE
        }
    }

    fun sameMeasurement(mi: WeightMeasurement, health: WeightMeasurement): Boolean =
        abs(health.timestamp - mi.timestamp) < SAME_MEASUREMENT_WINDOW_SECONDS &&
            abs(health.weightKg - mi.weightKg) < WEIGHT_TOLERANCE_KG

    fun mergeHealthCompositionIntoMi(
        mi: WeightMeasurement,
        health: WeightMeasurement,
    ): WeightMeasurement = mi.copy(
        bodyFatPercent = health.bodyFatPercent ?: mi.bodyFatPercent,
        bmi = health.bmi ?: mi.bmi,
        leanBodyMassKg = health.leanBodyMassKg ?: mi.leanBodyMassKg,
        bodyWaterMassKg = health.bodyWaterMassKg ?: mi.bodyWaterMassKg,
        bodyWaterPercent = health.bodyWaterPercent ?: mi.bodyWaterPercent,
        muscleMassKg = health.muscleMassKg ?: mi.muscleMassKg,
        musclePercent = health.musclePercent ?: mi.musclePercent,
        boneMassKg = health.boneMassKg ?: mi.boneMassKg,
        basalMetabolismKcal = health.basalMetabolismKcal ?: mi.basalMetabolismKcal,
        visceralFat = health.visceralFat ?: mi.visceralFat,
        proteinPercent = health.proteinPercent ?: mi.proteinPercent,
        proteinMassKg = health.proteinMassKg ?: mi.proteinMassKg,
        fatMassKg = health.fatMassKg ?: mi.fatMassKg,
    )

    private fun hasHealthCompositionDifference(
        mi: WeightMeasurement,
        health: WeightMeasurement,
    ): Boolean =
        differs(health.bodyFatPercent, mi.bodyFatPercent, 0.1) ||
            differs(health.bmi, mi.bmi, 0.1) ||
            differs(health.leanBodyMassKg, mi.leanBodyMassKg, 0.05) ||
            differs(health.bodyWaterMassKg, mi.bodyWaterMassKg, 0.05) ||
            differs(health.bodyWaterPercent, mi.bodyWaterPercent, 0.1) ||
            differs(health.boneMassKg, mi.boneMassKg, 0.05) ||
            differs(health.basalMetabolismKcal, mi.basalMetabolismKcal, 1.0) ||
            differs(health.fatMassKg, mi.fatMassKg, 0.05)

    private fun differs(healthValue: Double?, miValue: Double?, tolerance: Double): Boolean =
        healthValue != null && (miValue == null || abs(healthValue - miValue) > tolerance)
}
