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
    fun homeRowShownWhenRunningStoppedOrFailed() {
        assertTrue(HistoryUiState(status = HistorySyncStatus.RUNNING.name).needsAttention)
        assertTrue(HistoryUiState(status = HistorySyncStatus.STOPPED.name).needsAttention)
        assertTrue(HistoryUiState(status = HistorySyncStatus.FAILED.name).needsAttention)
    }
}
