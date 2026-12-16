package com.bettermifitness.sync.ui

import com.bettermifitness.sync.data.preferences.HistorySyncStatus
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.datetime.LocalDate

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

    @Test
    fun completionWordingNamesSyncedScope() {
        fun wording(choice: String, found: Boolean) = HistoryUiState(
            status = HistorySyncStatus.COMPLETED.name,
            choice = choice,
            foundData = found,
        ).completionWording
        assertEquals(
            HistoryCompletionWording.ENTIRE_SYNCED, wording("ENTIRE", true),
        )
        assertEquals(
            HistoryCompletionWording.NO_OLDER_HISTORY, wording("ENTIRE", false),
        )
        for (choice in listOf("CUSTOM", "DAYS_90", "YEAR_1")) {
            assertEquals(HistoryCompletionWording.FINISHED, wording(choice, true))
            // A bounded run never claims no older history exists.
            assertEquals(
                HistoryCompletionWording.NO_NEW_DATA_IN_RANGE,
                wording(choice, false),
            )
        }
    }

    @Test
    fun rowDetailSelectionByStateAndScope() {
        assertEquals(HistoryRowDetail.NEVER_RUN, HistoryUiState().rowDetail)
        assertEquals(
            HistoryRowDetail.RUNNING,
            HistoryUiState(status = HistorySyncStatus.RUNNING.name).rowDetail,
        )
        assertEquals(
            HistoryRowDetail.STOPPED,
            HistoryUiState(status = HistorySyncStatus.STOPPED.name).rowDetail,
        )
        assertEquals(
            HistoryRowDetail.FAILED_RETRY,
            HistoryUiState(
                status = HistorySyncStatus.FAILED.name, failedCount = 2,
            ).rowDetail,
        )
        assertEquals(
            HistoryRowDetail.FAILED,
            HistoryUiState(status = HistorySyncStatus.FAILED.name).rowDetail,
        )
        fun completed(choice: String, found: Boolean) = HistoryUiState(
            status = HistorySyncStatus.COMPLETED.name,
            choice = choice,
            foundData = found,
        ).rowDetail
        assertEquals(HistoryRowDetail.COMPLETED_ENTIRE, completed("ENTIRE", true))
        assertEquals(
            HistoryRowDetail.COMPLETED_NO_OLDER, completed("ENTIRE", false),
        )
        assertEquals(HistoryRowDetail.COMPLETED_CUSTOM, completed("CUSTOM", true))
        assertEquals(HistoryRowDetail.COMPLETED_CUSTOM, completed("CUSTOM", false))
        for (choice in listOf("DAYS_90", "YEAR_1")) {
            assertEquals(HistoryRowDetail.COMPLETED_BOUNDED, completed(choice, true))
            assertEquals(HistoryRowDetail.COMPLETED_BOUNDED, completed(choice, false))
        }
    }

    @Test
    fun primaryActionByState() {
        fun action(status: HistorySyncStatus, failed: Int = 0) =
            HistoryUiState(status = status.name, failedCount = failed).primaryAction
        assertEquals(HistoryPrimaryAction.STOP, action(HistorySyncStatus.RUNNING))
        assertEquals(HistoryPrimaryAction.STOP, action(HistorySyncStatus.RUNNING, failed = 2))
        assertEquals(HistoryPrimaryAction.RESUME, action(HistorySyncStatus.STOPPED))
        assertEquals(HistoryPrimaryAction.RETRY, action(HistorySyncStatus.STOPPED, failed = 1))
        assertEquals(HistoryPrimaryAction.RESUME, action(HistorySyncStatus.FAILED))
        assertEquals(HistoryPrimaryAction.RETRY, action(HistorySyncStatus.FAILED, failed = 3))
        assertEquals(HistoryPrimaryAction.SYNC, action(HistorySyncStatus.IDLE))
        assertEquals(HistoryPrimaryAction.SYNC, action(HistorySyncStatus.COMPLETED))
        assertEquals(HistoryPrimaryAction.SYNC, HistoryUiStates.idle.primaryAction)
    }

    @Test
    fun primaryEnabledMatrix() {
        fun enabled(
            state: HistoryUiState,
            syncing: Boolean,
            health: Boolean,
            metrics: Boolean,
        ) = state.primaryEnabled(
            standardSyncing = syncing,
            healthAvailable = health,
            hasMetrics = metrics,
        )
        val running = HistoryUiState(status = HistorySyncStatus.RUNNING.name)
        val resume = HistoryUiState(status = HistorySyncStatus.STOPPED.name)
        val retry = HistoryUiState(
            status = HistorySyncStatus.FAILED.name, failedCount = 1,
        )
        val sync = HistoryUiState()
        for (syncing in listOf(false, true)) {
            for (health in listOf(false, true)) {
                for (metrics in listOf(false, true)) {
                    // Stop is always tappable.
                    assertTrue(enabled(running, syncing, health, metrics))
                    // Resume/retry need health + metrics, ignore standard sync.
                    assertEquals(health && metrics, enabled(resume, syncing, health, metrics))
                    assertEquals(health && metrics, enabled(retry, syncing, health, metrics))
                    // Standard sync additionally needs no run in flight.
                    assertEquals(
                        health && metrics && !syncing,
                        enabled(sync, syncing, health, metrics),
                    )
                }
            }
        }
    }

    @Test
    fun compactRangeLabelBySpan() {
        assertEquals(
            "1–16 Dec 2026",
            compactHistoryRangeLabel(LocalDate(2026, 12, 1), LocalDate(2026, 12, 16)),
        )
        assertEquals(
            "28 Nov–16 Dec 2026",
            compactHistoryRangeLabel(LocalDate(2026, 11, 28), LocalDate(2026, 12, 16)),
        )
        assertEquals(
            "28 Nov 2025–16 Dec 2026",
            compactHistoryRangeLabel(LocalDate(2025, 11, 28), LocalDate(2026, 12, 16)),
        )
        assertEquals(
            "16 Dec 2026",
            compactHistoryRangeLabel(LocalDate(2026, 12, 16), LocalDate(2026, 12, 16)),
        )
    }
}
