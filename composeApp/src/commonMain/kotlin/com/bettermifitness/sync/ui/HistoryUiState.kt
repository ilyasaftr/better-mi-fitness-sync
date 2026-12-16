package com.bettermifitness.sync.ui

import com.bettermifitness.sync.data.preferences.HistorySyncState
import com.bettermifitness.sync.data.preferences.HistorySyncStatus

/**
 * Primitive history-backfill state shared by Android Compose and iOS
 * SwiftUI, so both platforms render the same row, sheet and progress card
 * from the same values. Dates stay as epoch seconds; each platform
 * formats them with its localized date formatter.
 */
data class HistoryUiState(
    val status: String = HistorySyncStatus.IDLE.name,
    val choice: String = "ENTIRE",
    val periodsDone: Int = 0,
    /** 0 when unknown (entire history). */
    val totalPeriods: Int = 0,
    val currentPeriodStartEpochSeconds: Long = 0L,
    val cursorEpochSeconds: Long = 0L,
    val startEpochSeconds: Long = 0L,
    val endEpochSeconds: Long = 0L,
    val completedAtEpochSeconds: Long = 0L,
    val foundData: Boolean = false,
    val failedCount: Int = 0,
    val message: String? = null,
) {
    val isRunning: Boolean get() = status == HistorySyncStatus.RUNNING.name
    val canResume: Boolean
        get() = status == HistorySyncStatus.STOPPED.name ||
            status == HistorySyncStatus.FAILED.name
    val isCompleted: Boolean get() = status == HistorySyncStatus.COMPLETED.name
    val isIdle: Boolean get() = status == HistorySyncStatus.IDLE.name
    /** Home shows the history row only in these states; idle and
     * completed stay hidden so Activity remains a clean status card. */
    val needsAttention: Boolean get() = isRunning || canResume

    /** Persisted signal that an older-history run finished, any range
     * choice. Only the last run is retained, so this is the signal
     * that the user has already come through the older-history way. */
    val hasCompletedHistoryRun: Boolean
        get() = isCompleted

    /**
     * Sync screen history card: only in history mode. Running, stopped
     * and failed always show; a completed result shows only transiently
     * in the session where that run finished, never during or after a
     * later standard sync.
     */
    fun showsProgressCard(
        standardSyncing: Boolean,
        completedThisSession: Boolean,
    ): Boolean = needsAttention ||
        (isCompleted && completedThisSession && !standardSyncing)

    /** History range subtitle follows the same rule as the card. */
    fun showsHistorySubtitle(completedThisSession: Boolean): Boolean =
        needsAttention || (isCompleted && completedThisSession)

    /**
     * "Need older data" prompt: only once a standard sync has finished
     * with every metric done, never before or during it, never in
     * history mode, and never again after any older-history run has
     * completed. The Sync options entry stays available regardless.
     */
    fun showsNeedOlderEntry(
        standardSyncing: Boolean,
        standardSyncDone: Boolean,
        hasMetrics: Boolean,
    ): Boolean = !needsAttention && !standardSyncing && standardSyncDone &&
        hasMetrics && !hasCompletedHistoryRun
}

fun HistorySyncState.toUiState(): HistoryUiState = HistoryUiState(
    status = status.name,
    choice = choice.name,
    periodsDone = periodsDone,
    totalPeriods = totalPeriods,
    currentPeriodStartEpochSeconds = currentPeriodStartEpochSeconds,
    cursorEpochSeconds = cursorEpochSeconds,
    startEpochSeconds = startEpochSeconds ?: 0L,
    endEpochSeconds = endEpochSeconds,
    completedAtEpochSeconds = completedAtEpochSeconds,
    foundData = foundData,
    failedCount = failedPeriodStarts.size,
    message = message,
)
