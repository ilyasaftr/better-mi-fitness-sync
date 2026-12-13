package com.bettermifitness.sync.data.repository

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
     */
    suspend fun syncAll(
        from: String,
        to: String,
        enabled: Set<String>,
        expectedUserId: String? = null,
        windowBound: Boolean = false,
    ): SyncRunResult

    fun resetProgress()
}
