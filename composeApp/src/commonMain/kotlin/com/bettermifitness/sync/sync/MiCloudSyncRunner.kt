package com.bettermifitness.sync.sync

import com.bettermifitness.sync.data.preferences.CredentialsPort
import com.bettermifitness.sync.data.preferences.SyncSessionPort
import com.bettermifitness.sync.data.repository.HealthSyncRunner
import com.bettermifitness.sync.data.repository.SyncProgress
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

/**
 * Mi Cloud [SyncSourceRunner]: wraps the existing [HealthSyncRunner]
 * repository path unchanged. The login gate and passport-session
 * upkeep that used to sit in [SyncCoordinator] live here because they
 * are Mi Cloud concerns; the coordinator keeps the generic policy.
 * [method] is threaded into the repository as the record/run source,
 * so stored provenance stays [SyncMethod.MI_CLOUD] exactly as before.
 */
class MiCloudSyncRunner(
    private val session: SyncSessionPort,
    private val credentials: CredentialsPort,
    private val repository: HealthSyncRunner,
) : SyncSourceRunner {
    override val method: SyncMethod = SyncMethod.MI_CLOUD

    override val syncProgress: StateFlow<SyncProgress>
        get() = repository.syncProgress

    override suspend fun preflight(
        userInitiated: Boolean,
        requireAutoSync: Boolean,
    ): SyncOutcome? {
        // Checked before any session refresh so a signed-out run makes
        // no cloud requests beyond the token read.
        val token = credentials.token.first()
        if (token.isNullOrEmpty() || !session.ensureActive()) {
            return if (userInitiated && !requireAutoSync) {
                SyncOutcome.NotLoggedIn
            } else {
                SyncOutcome.Skipped
            }
        }
        return null
    }

    override suspend fun refreshSessionIfStale() {
        session.refreshSessionIfStale()
    }

    override suspend fun run(request: SyncSourceRequest): SyncSourceRunResult =
        SyncSourceRunResult.Completed(
            repository.syncAll(
                from = request.from,
                to = request.to,
                enabled = request.enabled,
                expectedUserId = request.expectedUserId,
                windowBound = request.windowBound,
                source = method,
            ),
        )

    override suspend fun hasHistoryDataBefore(
        endEpochSeconds: Long,
        enabled: Set<String>,
    ): Boolean = repository.hasHistoryDataBefore(endEpochSeconds, enabled)

    override fun resetProgress() {
        repository.resetProgress()
    }
}
