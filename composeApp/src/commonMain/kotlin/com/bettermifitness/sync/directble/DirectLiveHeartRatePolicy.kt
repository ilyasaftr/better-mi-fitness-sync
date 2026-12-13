package com.bettermifitness.sync.directble

import com.bettermifitness.sync.data.api.HeartRateSample
import com.bettermifitness.sync.health.HealthDataNormalizer

internal object DirectLiveHeartRatePolicy {
    const val HEALTH_SAMPLE_WINDOW_SECONDS = 60L

    fun healthSamples(samples: List<MiWearLiveSample>): List<HeartRateSample> {
        val byMinute = linkedMapOf<Long, HeartRateSample>()
        samples.sortedBy(MiWearLiveSample::receivedAtEpochMillis).forEach { sample ->
            val timestamp = sample.receivedAtEpochMillis / MILLIS_PER_SECOND
            val bpm = sample.heartRateBpm ?: return@forEach
            if (bpm !in MIN_PLAUSIBLE_HEART_RATE..MAX_PLAUSIBLE_HEART_RATE) return@forEach
            if (!HealthDataNormalizer.isPlausibleEpochSeconds(timestamp)) return@forEach
            // Daily cloud HR and platform writers share minute-based stable record IDs.
            val minute = timestamp - timestamp.mod(HEALTH_SAMPLE_WINDOW_SECONDS)
            byMinute[minute] = HeartRateSample(timestamp = minute, bpm = bpm)
        }
        return byMinute.values.sortedBy(HeartRateSample::timestamp)
    }

    private const val MILLIS_PER_SECOND = 1_000L
    private const val MIN_PLAUSIBLE_HEART_RATE = 30
    private const val MAX_PLAUSIBLE_HEART_RATE = 240
}

internal object DirectLiveStreamPolicy {
    const val LOW_BATTERY_WARNING_PERCENT = 15
    const val MIN_DURATION_MILLIS = 1_000L
    const val MAX_DURATION_MILLIS = 120_000L

    fun requiresBatteryConfirmation(percent: Int): Boolean =
        percent <= LOW_BATTERY_WARNING_PERCENT

    fun boundedDuration(requestedMillis: Long): Long =
        requestedMillis.coerceIn(MIN_DURATION_MILLIS, MAX_DURATION_MILLIS)
}
