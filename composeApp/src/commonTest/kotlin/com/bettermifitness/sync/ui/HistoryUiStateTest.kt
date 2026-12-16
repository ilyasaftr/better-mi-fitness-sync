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
    fun needOlderEntrySuppressedAfterEntireHistoryCompletes() {
        assertTrue(HistoryUiState().showsNeedOlderEntry(standardSyncing = false, hasMetrics = true))
        assertFalse(
            HistoryUiState(status = HistorySyncStatus.COMPLETED.name, choice = "ENTIRE")
                .showsNeedOlderEntry(standardSyncing = false, hasMetrics = true),
        )
        // A completed custom-range run does not suppress the entry.
        assertTrue(
            HistoryUiState(status = HistorySyncStatus.COMPLETED.name, choice = "CUSTOM")
                .showsNeedOlderEntry(standardSyncing = false, hasMetrics = true),
        )
        assertFalse(HistoryUiState().showsNeedOlderEntry(standardSyncing = true, hasMetrics = true))
        assertFalse(HistoryUiState().showsNeedOlderEntry(standardSyncing = false, hasMetrics = false))
    }

    @Test
    fun homeRowShownWhenRunningStoppedOrFailed() {
        assertTrue(HistoryUiState(status = HistorySyncStatus.RUNNING.name).needsAttention)
        assertTrue(HistoryUiState(status = HistorySyncStatus.STOPPED.name).needsAttention)
        assertTrue(HistoryUiState(status = HistorySyncStatus.FAILED.name).needsAttention)
    }
}
