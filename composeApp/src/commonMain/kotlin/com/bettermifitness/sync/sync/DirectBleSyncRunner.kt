package com.bettermifitness.sync.sync

import com.bettermifitness.sync.data.repository.SyncProgress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Direct-Bluetooth [SyncSourceRunner] stub. There is no BLE ingest
 * yet and no method-picker UI, so a [SyncMethod.DIRECT_BLE]
 * configuration skips every run: [preflight] stops the run before any
 * generic gate or Mi Cloud work (exactly one source per user, no
 * silent fallback in either direction), and [run] reports
 * [SyncSourceRunResult.Skipped] if reached directly. History backfill
 * stays a no-op in this mode via the history engine's method gate.
 */
class DirectBleSyncRunner : SyncSourceRunner {
    override val method: SyncMethod = SyncMethod.DIRECT_BLE

    private val progress = MutableStateFlow(SyncProgress())
    override val syncProgress: StateFlow<SyncProgress> = progress.asStateFlow()

    override suspend fun preflight(
        userInitiated: Boolean,
        requireAutoSync: Boolean,
    ): SyncOutcome = SyncOutcome.Skipped

    override suspend fun run(request: SyncSourceRequest): SyncSourceRunResult =
        SyncSourceRunResult.Skipped
}
