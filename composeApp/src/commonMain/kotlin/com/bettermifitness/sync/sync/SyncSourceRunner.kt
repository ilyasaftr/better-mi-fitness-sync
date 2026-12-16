package com.bettermifitness.sync.sync

import com.bettermifitness.sync.data.repository.SyncProgress
import com.bettermifitness.sync.data.repository.SyncRunResult
import kotlinx.coroutines.flow.StateFlow

/** One sync-source run: the window, metrics, and account binding. */
data class SyncSourceRequest(
    val from: String,
    val to: String,
    val enabled: Set<String>,
    val expectedUserId: String? = null,
    val windowBound: Boolean = false,
)

/** Outcome of one [SyncSourceRunner.run] call. */
sealed interface SyncSourceRunResult {
    /** The source ran; [result] is its per-metric aggregate. */
    data class Completed(val result: SyncRunResult) : SyncSourceRunResult

    /** The source did not run (for example the direct-BLE stub). */
    data object Skipped : SyncSourceRunResult
}

/**
 * Port for one configured sync source ([SyncMethod]). Exactly one
 * source runs per user, so [SyncCoordinator] dispatches to the runner
 * registered for the configured method and never falls back to the
 * other source. Source-specific gates (Mi Cloud login, the direct-BLE
 * stub) live behind [preflight] so a source that must not run stops
 * before any generic gate, health prompt, or other-source work.
 */
interface SyncSourceRunner {
    val method: SyncMethod

    /** Per-metric progress of the current/last run of this source. */
    val syncProgress: StateFlow<SyncProgress>

    /**
     * Source gate checked before anything else in a run. Returns the
     * outcome to stop with, or null to proceed with the generic
     * coordinator policy (auto-sync, health, enabled metrics).
     */
    suspend fun preflight(
        userInitiated: Boolean,
        requireAutoSync: Boolean,
    ): SyncOutcome? = null

    /**
     * Source session upkeep once the run is bound to its account,
     * before the auto-sync gate. Mi Cloud rolls its passport session
     * forward here; sources without a session keep the no-op.
     */
    suspend fun refreshSessionIfStale() = Unit

    suspend fun run(request: SyncSourceRequest): SyncSourceRunResult

    /**
     * True when this source holds enabled-metric data older than
     * [endEpochSeconds]. Only Mi Cloud supports the history probe;
     * other sources keep the default and the coordinator's history
     * gate stops them before this is reached.
     */
    suspend fun hasHistoryDataBefore(
        endEpochSeconds: Long,
        enabled: Set<String>,
    ): Boolean = false

    fun resetProgress() = Unit
}
