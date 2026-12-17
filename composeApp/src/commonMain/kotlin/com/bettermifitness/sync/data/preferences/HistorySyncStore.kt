package com.bettermifitness.sync.data.preferences

import kotlinx.coroutines.flow.Flow

/** Range the user picked for a one-time history backfill. */
enum class HistoryRangeChoice {
    ENTIRE,
    DAYS_90,
    YEAR_1,
    CUSTOM,
    ;

    companion object {
        fun fromName(name: String?): HistoryRangeChoice =
            entries.firstOrNull { it.name == name } ?: ENTIRE
    }
}

enum class HistorySyncStatus {
    IDLE,
    RUNNING,
    STOPPED,
    FAILED,
    COMPLETED,
}

/**
 * Persisted state of a one-time history backfill (issue #100).
 *
 * Periods run newest to oldest in 30-day windows. [cursorEpochSeconds] is
 * the end of the next period to sync; everything newer than the cursor is
 * done. [startEpochSeconds] is null for [HistoryRangeChoice.ENTIRE], where
 * the end is discovered by empty periods instead of a known date.
 * [failedPeriodStarts] holds period start epochs that partially failed and
 * still need a retry after the main cursor reaches the start.
 */
data class HistorySyncState(
    val status: HistorySyncStatus = HistorySyncStatus.IDLE,
    val choice: HistoryRangeChoice = HistoryRangeChoice.ENTIRE,
    val startEpochSeconds: Long? = null,
    val endEpochSeconds: Long = 0L,
    val cursorEpochSeconds: Long = 0L,
    val currentPeriodStartEpochSeconds: Long = 0L,
    val periodsDone: Int = 0,
    /** 0 when unknown (entire history). */
    val totalPeriods: Int = 0,
    /** Records synced by finished periods of this run (Live Activity / notification). */
    val recordsSynced: Long = 0L,
    val failedPeriodStarts: Set<Long> = emptySet(),
    val enabledMetrics: Set<String> = emptySet(),
    val userId: String? = null,
    val foundData: Boolean = false,
    val emptyStreak: Int = 0,
    val message: String? = null,
    val completedAtEpochSeconds: Long = 0L,
    /**
     * True when a run stopped because the process or foreground service
     * died, not because the user tapped Stop. Android's worker uses this
     * to auto-resume after a restart without overriding a user stop.
     */
    val interrupted: Boolean = false,
) {
    val isRunning: Boolean get() = status == HistorySyncStatus.RUNNING
    val canResume: Boolean
        get() = status == HistorySyncStatus.STOPPED || status == HistorySyncStatus.FAILED
}

/** ISP: persistence for [HistorySyncState]. Implemented by [SyncPreferences]. */
interface HistorySyncStore {
    val historyState: Flow<HistorySyncState>
    suspend fun saveHistoryState(state: HistorySyncState)
    suspend fun clearHistoryState()
}
