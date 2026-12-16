package com.bettermifitness.sync.data.repository

import com.bettermifitness.sync.sync.SyncMethod
import kotlinx.coroutines.flow.StateFlow

/**
 * ISP: multi-metric sync orchestration (fetch → write → progress).
 * [HealthRepository] is the production implementation; tests use fakes.
 */
interface HealthSyncRunner {
    val syncProgress: StateFlow<SyncProgress>

    /**
     * @param windowBound when true, only data inside [from]..[to] is fetched
     * and written. History backfill periods use this so latest-only
     * fallbacks (which always return recent data) do not rewrite the
     * same recent records for every older period.
     * @param source the configured sync method dispatching this run;
     * recorded as provenance on ingested records and sync-run rows.
     */
    suspend fun syncAll(
        from: String,
        to: String,
        enabled: Set<String>,
        expectedUserId: String? = null,
        windowBound: Boolean = false,
        source: SyncMethod,
    ): SyncRunResult

    /**
     * True when Mi cloud holds any enabled-metric data older than
     * [endEpochSeconds]. Entire-history backfill uses this as its stop
     * condition, mirroring the official app's full pull (no start bound,
     * server cursor decides when history is exhausted).
     */
    suspend fun hasHistoryDataBefore(
        endEpochSeconds: Long,
        enabled: Set<String>,
    ): Boolean = true

    fun resetProgress()
}
