package com.bettermifitness.sync.ui

/** Blocking banner shown on Home, in priority order. */
enum class HomeHealthBanner {
    /** Health unavailable or write access missing: sync cannot run. */
    NEEDS_ACTION,

    /**
     * Write access is fine but weight body-composition read access is
     * missing, so composition values silently stay behind. Non-blocking.
     */
    WEIGHT_READ_MISSING,

    /** No metrics selected: sync would do nothing. */
    NOTHING_SELECTED,
}

/**
 * Single banner decision shared by Android and iOS Home so the two
 * platforms cannot drift (iOS previously never showed the
 * weight-read-missing banner because its hand-copied snapshot struct
 * dropped the field).
 */
fun homeHealthBanner(
    healthNeedsAction: Boolean,
    healthWeightReadMissing: Boolean,
    enabledMetricsCount: Int,
): HomeHealthBanner? = when {
    healthNeedsAction -> HomeHealthBanner.NEEDS_ACTION
    healthWeightReadMissing -> HomeHealthBanner.WEIGHT_READ_MISSING
    enabledMetricsCount == 0 -> HomeHealthBanner.NOTHING_SELECTED
    else -> null
}
