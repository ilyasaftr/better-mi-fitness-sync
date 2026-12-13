package com.bettermifitness.sync.health

import com.bettermifitness.sync.data.api.WeightMeasurement
import com.bettermifitness.sync.data.api.muscleValuesForMi
import kotlin.math.abs

data class TimedHealthValue<T>(
    val timestampSec: Long,
    val value: T,
    val selfWritten: Boolean = false,
)

object WeightCompositionMatcher {
    const val WINDOW_SECONDS = 5 * 60L

    /** External samples win; self-written samples can mark completed backfills when no external value exists. */
    fun <T> nearest(
        weightTimestampSec: Long,
        candidates: List<TimedHealthValue<T>>,
        includeSelfWritten: Boolean = false,
    ): T? {
        val inWindow = candidates.filter {
            abs(it.timestampSec - weightTimestampSec) <= WINDOW_SECONDS
        }
        val external = inWindow.filterNot { it.selfWritten }
        val eligible = when {
            external.isNotEmpty() -> external
            includeSelfWritten -> inWindow
            else -> return null
        }
        return eligible.minWithOrNull(
            compareBy<TimedHealthValue<T>>(
                { abs(it.timestampSec - weightTimestampSec) },
                { it.timestampSec },
            ),
        )
        ?.value
    }
}

enum class WeightCompositionField {
    BODY_FAT_PERCENT,
    BMI,
    LEAN_BODY_MASS,
    BODY_WATER_MASS,
    BONE_MASS,
    BASAL_METABOLISM,
}

enum class WeightSyncDirection {
    NONE,
    HEALTH_TO_MI,
    MI_TO_HEALTH,
}

object WeightCompositionSync {
    const val SAME_MEASUREMENT_WINDOW_SECONDS = 60L
    const val WEIGHT_TOLERANCE_KG = 0.05

    private val allFields = WeightCompositionField.entries.toSet()

    fun direction(
        mi: WeightMeasurement?,
        health: WeightMeasurement?,
        supportedFields: Set<WeightCompositionField> = allFields,
    ): WeightSyncDirection {
        if (mi == null) {
            return if (health == null) WeightSyncDirection.NONE else WeightSyncDirection.HEALTH_TO_MI
        }
        if (health == null) return WeightSyncDirection.MI_TO_HEALTH

        val deltaSec = health.timestamp - mi.timestamp
        val sameWeight = abs(health.weightKg - mi.weightKg) < WEIGHT_TOLERANCE_KG
        if (abs(deltaSec) < SAME_MEASUREMENT_WINDOW_SECONDS && sameWeight) {
            return when {
                hasHealthCompositionDifference(mi, health, supportedFields) ->
                    WeightSyncDirection.HEALTH_TO_MI
                // Same measurement already in Mi with lean mass but no muscle
                // values (uploaded before muscle derivation existed): upload
                // once so Mi's Muscle diagram fills in. After that Mi carries
                // muscle_rate and this no longer triggers, so no sync loop.
                WeightCompositionField.LEAN_BODY_MASS in supportedFields &&
                    mi.muscleMassKg == null && mi.musclePercent == null &&
                    health.muscleValuesForMi() != null ->
                    WeightSyncDirection.HEALTH_TO_MI
                hasMiCompositionDifference(mi, health, supportedFields) ->
                    WeightSyncDirection.MI_TO_HEALTH
                else -> WeightSyncDirection.NONE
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
        // A real muscle value already in Mi (e.g. from a Mi scale) must
        // survive the merge; health stores do not carry muscle, so the
        // upload derivation only fills it when Mi has none.
        muscleMassKg = mi.muscleMassKg ?: health.muscleMassKg,
        musclePercent = mi.musclePercent ?: health.musclePercent,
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
        supportedFields: Set<WeightCompositionField>,
    ): Boolean =
        WeightCompositionField.BODY_FAT_PERCENT in supportedFields &&
            differs(health.bodyFatPercent, mi.bodyFatPercent, 0.1) ||
            WeightCompositionField.BMI in supportedFields &&
            differs(health.bmi, mi.bmi, 0.1) ||
            WeightCompositionField.LEAN_BODY_MASS in supportedFields &&
            differs(health.leanBodyMassKg, mi.leanBodyMassKg, 0.05) ||
            WeightCompositionField.BODY_WATER_MASS in supportedFields &&
            differs(health.bodyWaterMassKg, mi.bodyWaterMassKg, 0.05) ||
            WeightCompositionField.BONE_MASS in supportedFields &&
            differs(health.boneMassKg, mi.boneMassKg, 0.05) ||
            WeightCompositionField.BASAL_METABOLISM in supportedFields &&
            differs(health.basalMetabolismKcal, mi.basalMetabolismKcal, 1.0)

    private fun hasMiCompositionDifference(
        mi: WeightMeasurement,
        health: WeightMeasurement,
        supportedFields: Set<WeightCompositionField>,
    ): Boolean =
        WeightCompositionField.BODY_FAT_PERCENT in supportedFields &&
            differs(mi.bodyFatPercent, health.bodyFatPercent, 0.1) ||
            WeightCompositionField.BMI in supportedFields &&
            differs(mi.bmi, health.bmi, 0.1) ||
            WeightCompositionField.LEAN_BODY_MASS in supportedFields &&
            differs(mi.leanBodyMassKg, health.leanBodyMassKg, 0.05) ||
            WeightCompositionField.BODY_WATER_MASS in supportedFields &&
            differs(mi.bodyWaterMassKg, health.bodyWaterMassKg, 0.05) ||
            WeightCompositionField.BONE_MASS in supportedFields &&
            differs(mi.boneMassKg, health.boneMassKg, 0.05) ||
            WeightCompositionField.BASAL_METABOLISM in supportedFields &&
            differs(mi.basalMetabolismKcal, health.basalMetabolismKcal, 1.0)

    private fun differs(sourceValue: Double?, targetValue: Double?, tolerance: Double): Boolean =
        sourceValue != null && (targetValue == null || abs(sourceValue - targetValue) > tolerance)
}
