package com.bettermifitness.sync.ui

import com.bettermifitness.sync.data.preferences.HistorySyncStatus
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HistoryUiStateTest {
    @Test
    fun homeRowHiddenWhenIdleOrCompleted() {
        assertFalse(HistoryUiState(status = HistorySyncStatus.IDLE.name).needsAttention)
        assertFalse(HistoryUiState(status = HistorySyncStatus.COMPLETED.name).needsAttention)
    }

    @Test
    fun syncCardHiddenDuringStandardSyncWhenCompleted() {
        val completed = HistoryUiState(
            status = HistorySyncStatus.COMPLETED.name,
            foundData = false,
        )
        // Stale completed result must not leak into standard sync,
        // nor reappear after it.
        assertFalse(completed.showsProgressCard(standardSyncing = true, completedThisSession = true))
        assertFalse(completed.showsProgressCard(standardSyncing = false, completedThisSession = false))
        assertFalse(HistoryUiState().showsProgressCard(standardSyncing = false, completedThisSession = true))
        // Transient completion in the same session still shows.
        assertTrue(completed.showsProgressCard(standardSyncing = false, completedThisSession = true))
    }

    @Test
    fun syncCardShownWhenRunningStoppedOrFailed() {
        for (status in listOf(
            HistorySyncStatus.RUNNING,
            HistorySyncStatus.STOPPED,
            HistorySyncStatus.FAILED,
        )) {
            assertTrue(
                HistoryUiState(status = status.name)
                    .showsProgressCard(standardSyncing = false, completedThisSession = false),
            )
        }
    }

    @Test
    fun needOlderEntryOnlyAfterStandardSyncDoneAndNeverAfterHistoryRun() {
        fun entry(
            state: HistoryUiState,
            syncing: Boolean = false,
            done: Boolean = true,
            metrics: Boolean = true,
        ) = state.showsNeedOlderEntry(
            standardSyncing = syncing,
            standardSyncDone = done,
            hasMetrics = metrics,
        )
        // Standard sync finished all-done, history never completed.
        assertTrue(entry(HistoryUiState()))
        // Not before or during standard sync.
        assertFalse(entry(HistoryUiState(), done = false))
        assertFalse(entry(HistoryUiState(), syncing = true))
        assertFalse(entry(HistoryUiState(), metrics = false))
        // Any completed older-history run suppresses it for good,
        // whatever range was chosen.
        for (choice in listOf("ENTIRE", "DAYS_90", "YEAR_1", "CUSTOM")) {
            assertFalse(
                entry(
                    HistoryUiState(
                        status = HistorySyncStatus.COMPLETED.name,
                        choice = choice,
                    ),
                ),
            )
        }
        // Never in history mode.
        for (status in listOf(
            HistorySyncStatus.RUNNING,
            HistorySyncStatus.STOPPED,
            HistorySyncStatus.FAILED,
        )) {
            assertFalse(entry(HistoryUiState(status = status.name)))
        }
    }

    @Test
    fun historySubtitleFollowsHistoryModeAndTransientCompletion() {
        // History mode always names the history range.
        for (status in listOf(
            HistorySyncStatus.RUNNING,
            HistorySyncStatus.STOPPED,
            HistorySyncStatus.FAILED,
        )) {
            assertTrue(
                HistoryUiState(status = status.name)
                    .showsHistorySubtitle(completedThisSession = false),
            )
        }
        // Transient completion keeps the history range; a completed
        // run from an earlier session does not leak into standard sync.
        val completed = HistoryUiState(status = HistorySyncStatus.COMPLETED.name)
        assertTrue(completed.showsHistorySubtitle(completedThisSession = true))
        assertFalse(completed.showsHistorySubtitle(completedThisSession = false))
        assertFalse(HistoryUiState().showsHistorySubtitle(completedThisSession = true))
    }

    @Test
    fun homeRowShownWhenRunningStoppedOrFailed() {
        assertTrue(HistoryUiState(status = HistorySyncStatus.RUNNING.name).needsAttention)
        assertTrue(HistoryUiState(status = HistorySyncStatus.STOPPED.name).needsAttention)
        assertTrue(HistoryUiState(status = HistorySyncStatus.FAILED.name).needsAttention)
    }
}
