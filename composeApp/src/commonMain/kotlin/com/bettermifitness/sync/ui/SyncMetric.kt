package com.bettermifitness.sync.ui

import com.bettermifitness.sync.sync.MetricKeys

/** A health metric the app can sync (platform-agnostic; UI maps icons separately). */
enum class SyncMetric(
    val key: String,
    val label: String,
) {
    HEART_RATE(MetricKeys.HEART_RATE, "Heart Rate"),
    RESTING_HEART_RATE(MetricKeys.RESTING_HEART_RATE, "Resting Heart Rate"),
    SLEEP(MetricKeys.SLEEP, "Sleep"),
    /** Overnight HRV from sleep payload; 0 samples if the band does not support HRV. */
    HRV(MetricKeys.HRV, "HRV (overnight)"),
    STEPS(MetricKeys.STEPS, "Steps"),
    DISTANCE(MetricKeys.DISTANCE, "Distance"),
    ACTIVE_CALORIES(MetricKeys.ACTIVE_CALORIES, "Active Calories"),
    SPO2(MetricKeys.SPO2, "Blood Oxygen (SpO2)"),
    WEIGHT(MetricKeys.WEIGHT, "Weight & Body Fat"),
    WORKOUTS(MetricKeys.WORKOUTS, "Workouts"),
    BLOOD_PRESSURE(MetricKeys.BLOOD_PRESSURE, "Blood Pressure"),
    TEMPERATURE(MetricKeys.TEMPERATURE, "Body / Skin Temperature"),
    VO2_MAX(MetricKeys.VO2_MAX, "VO2 Max"),
}
