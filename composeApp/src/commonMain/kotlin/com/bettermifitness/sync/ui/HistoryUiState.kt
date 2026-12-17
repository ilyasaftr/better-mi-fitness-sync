package com.bettermifitness.sync.ui

import com.bettermifitness.sync.data.preferences.HistorySyncState
import com.bettermifitness.sync.data.preferences.HistorySyncStatus
import kotlinx.datetime.LocalDate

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
    val recordsSynced: Long = 0L,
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

    /** The one primary CTA decision both platforms render. */
    val primaryAction: HistoryPrimaryAction
        get() = when {
            isRunning -> HistoryPrimaryAction.STOP
            canResume && failedCount > 0 -> HistoryPrimaryAction.RETRY
            canResume -> HistoryPrimaryAction.RESUME
            else -> HistoryPrimaryAction.SYNC
        }

    /**
     * Whether the primary CTA is enabled. Stopping is always allowed;
     * resume/retry ignore a standard sync (history owns the CTA then);
     * a standard sync needs health, metrics and no run in flight.
     */
    fun primaryEnabled(
        standardSyncing: Boolean,
        healthAvailable: Boolean,
        hasMetrics: Boolean,
    ): Boolean = when (primaryAction) {
        HistoryPrimaryAction.STOP -> true
        HistoryPrimaryAction.RESUME,
        HistoryPrimaryAction.RETRY -> healthAvailable && hasMetrics
        HistoryPrimaryAction.SYNC ->
            healthAvailable && hasMetrics && !standardSyncing
    }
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
     * Completion wording must name the scope actually synced: only an
     * entire-history run may claim history as a whole, and only it may
     * say no older history exists. A bounded run that found nothing
     * new (empty range, or everything already synced and deduped)
     * says exactly that.
     */
    val completionWording: HistoryCompletionWording
        get() = when {
            choice == "ENTIRE" && foundData ->
                HistoryCompletionWording.ENTIRE_SYNCED
            choice == "ENTIRE" -> HistoryCompletionWording.NO_OLDER_HISTORY
            foundData -> HistoryCompletionWording.FINISHED
            else -> HistoryCompletionWording.NO_NEW_DATA_IN_RANGE
        }

    /** Settings row subtitle selection; the row title is always the
     * feature name, state lives here with its scope. */
    val rowDetail: HistoryRowDetail
        get() = when {
            isRunning -> HistoryRowDetail.RUNNING
            status == HistorySyncStatus.STOPPED.name -> HistoryRowDetail.STOPPED
            status == HistorySyncStatus.FAILED.name && failedCount > 0 ->
                HistoryRowDetail.FAILED_RETRY
            status == HistorySyncStatus.FAILED.name -> HistoryRowDetail.FAILED
            isCompleted && choice == "ENTIRE" && foundData ->
                HistoryRowDetail.COMPLETED_ENTIRE
            isCompleted && choice == "ENTIRE" ->
                HistoryRowDetail.COMPLETED_NO_OLDER
            isCompleted && choice == "CUSTOM" ->
                HistoryRowDetail.COMPLETED_CUSTOM
            isCompleted -> HistoryRowDetail.COMPLETED_BOUNDED
            else -> HistoryRowDetail.NEVER_RUN
        }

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

enum class HistoryPrimaryAction {
    STOP,
    RESUME,
    RETRY,
    SYNC,
}

/** Shared starting values; iOS reads [idle] instead of constructing. */
object HistoryUiStates {
    val idle = HistoryUiState()
}

fun HistorySyncState.toUiState(): HistoryUiState = HistoryUiState(
    status = status.name,
    choice = choice.name,
    periodsDone = periodsDone,
    totalPeriods = totalPeriods,
    recordsSynced = recordsSynced,
    currentPeriodStartEpochSeconds = currentPeriodStartEpochSeconds,
    cursorEpochSeconds = cursorEpochSeconds,
    startEpochSeconds = startEpochSeconds ?: 0L,
    endEpochSeconds = endEpochSeconds,
    completedAtEpochSeconds = completedAtEpochSeconds,
    foundData = foundData,
    failedCount = failedPeriodStarts.size,
    message = message,
)

enum class HistoryCompletionWording {
    ENTIRE_SYNCED,
    NO_OLDER_HISTORY,
    FINISHED,
    NO_NEW_DATA_IN_RANGE,
}

enum class HistoryRowDetail {
    NEVER_RUN,
    RUNNING,
    STOPPED,
    FAILED_RETRY,
    FAILED,
    COMPLETED_ENTIRE,
    COMPLETED_NO_OLDER,
    COMPLETED_CUSTOM,
    COMPLETED_BOUNDED,
}

/**
 * Compact one-line range for the Settings row subtitle:
 * "1–16 Dec 2026", "28 Nov–16 Dec 2026", "28 Nov 2025–16 Dec 2026",
 * single day "16 Dec 2026". Month abbreviations match the existing
 * Android date labels; iOS mirrors this with its localized formatter.
 */
fun compactHistoryRangeLabel(start: LocalDate, end: LocalDate): String {
    fun month(date: LocalDate) =
        date.month.name.take(3).lowercase().replaceFirstChar { it.uppercase() }
    return when {
        start == end -> "${start.day} ${month(start)} ${start.year}"
        start.year == end.year && start.month == end.month ->
            "${start.day}–${end.day} ${month(end)} ${end.year}"
        start.year == end.year ->
            "${start.day} ${month(start)}–${end.day} ${month(end)} ${end.year}"
        else ->
            "${start.day} ${month(start)} ${start.year}–" +
                "${end.day} ${month(end)} ${end.year}"
    }
}
