package com.bettermifitness.sync.directble

internal object DirectLiveStreamPolicy {
    const val LOW_BATTERY_WARNING_PERCENT = 15
    const val MIN_DURATION_MILLIS = 1_000L
    const val MAX_DURATION_MILLIS = 120_000L

    fun requiresBatteryConfirmation(percent: Int): Boolean =
        percent <= LOW_BATTERY_WARNING_PERCENT

    fun boundedDuration(requestedMillis: Long): Long =
        requestedMillis.coerceIn(MIN_DURATION_MILLIS, MAX_DURATION_MILLIS)
}
