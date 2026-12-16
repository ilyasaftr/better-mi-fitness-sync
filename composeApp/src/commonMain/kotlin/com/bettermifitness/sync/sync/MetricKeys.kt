package com.bettermifitness.sync.sync

/**
 * Single source for sync metric keys (persisted in preferences and the
 * local store, so values must never change) plus the companion store
 * metrics a sync metric splits into (blood pressure, temperature).
 * Existing `METRIC_*` / `ALL_METRIC_KEYS` names alias these.
 */
object MetricKeys {
    const val HEART_RATE = "heart_rate"
    const val RESTING_HEART_RATE = "resting_heart_rate"
    const val SLEEP = "sleep"
    const val HRV = "hrv"
    const val STEPS = "steps"
    const val DISTANCE = "distance"
    const val ACTIVE_CALORIES = "active_calories"
    const val SPO2 = "spo2"
    const val WEIGHT = "weight"
    const val WORKOUTS = "workouts"
    const val BLOOD_PRESSURE = "blood_pressure"
    const val TEMPERATURE = "temperature"
    const val VO2_MAX = "vo2_max"

    // Companion store metrics (not user-toggleable sync metrics).
    const val BLOOD_PRESSURE_SYSTOLIC = "blood_pressure_systolic"
    const val BLOOD_PRESSURE_DIASTOLIC = "blood_pressure_diastolic"
    const val BLOOD_PRESSURE_PULSE = "blood_pressure_pulse"
    const val BODY_TEMPERATURE = "body_temperature"
    const val SKIN_TEMPERATURE = "skin_temperature"

    val ALL: Set<String> = setOf(
        HEART_RATE,
        RESTING_HEART_RATE,
        SLEEP,
        HRV,
        STEPS,
        DISTANCE,
        ACTIVE_CALORIES,
        SPO2,
        WEIGHT,
        WORKOUTS,
        BLOOD_PRESSURE,
        TEMPERATURE,
        VO2_MAX,
    )
}
