package com.bettermifitness.sync.sync

import com.bettermifitness.sync.data.preferences.HistoryRangeChoice

/**
 * Pure period math for history backfill: 30-day windows, newest first, so
 * an interrupted run still leaves the most useful recent history synced
 * and resume only needs a cursor.
 */
object HistoryPeriodPlanner {
    const val PERIOD_DAYS: Long = 30L
    const val PERIOD_SECONDS: Long = PERIOD_DAYS * 24L * 60L * 60L

    // No empty-streak or period cap: entire history ends the way the
    // official Mi Fitness full pull ends, when the server has no older
    // data left (see HistorySyncEngine's older-data probe), not after an
    // arbitrary number of empty periods.

    /** Start epoch for a choice, or null for entire history (discovered by empty periods). */
    fun resolveStart(
        choice: HistoryRangeChoice,
        nowEpochSeconds: Long,
        customStartEpochSeconds: Long?,
    ): Long? = when (choice) {
        HistoryRangeChoice.ENTIRE -> null
        HistoryRangeChoice.DAYS_90 -> nowEpochSeconds - 90L * 24L * 60L * 60L
        HistoryRangeChoice.YEAR_1 -> nowEpochSeconds - 365L * 24L * 60L * 60L
        HistoryRangeChoice.CUSTOM -> customStartEpochSeconds
            ?.coerceAtMost(nowEpochSeconds)
    }

    /**
     * End epoch for a choice. Only CUSTOM can end in the past; it is
     * clamped to now and kept after [startEpochSeconds] so an inverted
     * From/To pair still syncs a valid range instead of nothing.
     */
    fun resolveEnd(
        choice: HistoryRangeChoice,
        nowEpochSeconds: Long,
        startEpochSeconds: Long?,
        customEndEpochSeconds: Long?,
    ): Long {
        if (choice != HistoryRangeChoice.CUSTOM) return nowEpochSeconds
        val end = (customEndEpochSeconds ?: nowEpochSeconds)
            .coerceAtMost(nowEpochSeconds)
        val start = startEpochSeconds ?: return end
        return maxOf(end, start + 1L)
    }

    fun totalPeriods(startEpochSeconds: Long, endEpochSeconds: Long): Int {
        if (endEpochSeconds <= startEpochSeconds) return 0
        val span = endEpochSeconds - startEpochSeconds
        return ((span + PERIOD_SECONDS - 1L) / PERIOD_SECONDS).toInt()
    }

    /**
     * Next period ending at [cursorEpochSeconds], or null when the cursor
     * reached [startEpochSeconds]. For entire history ([startEpochSeconds]
     * null) there is always a next period; the engine's older-data probe
     * ends the run when the server has nothing older.
     */
    fun nextPeriod(
        cursorEpochSeconds: Long,
        startEpochSeconds: Long?,
    ): LongRange? {
        if (startEpochSeconds != null && cursorEpochSeconds <= startEpochSeconds) return null
        val periodStart = maxOf(
            cursorEpochSeconds - PERIOD_SECONDS,
            startEpochSeconds ?: Long.MIN_VALUE,
        )
        return periodStart..cursorEpochSeconds
    }

}
