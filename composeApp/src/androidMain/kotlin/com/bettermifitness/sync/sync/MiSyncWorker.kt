package com.bettermifitness.sync.sync

import android.content.Context
import com.bettermifitness.sync.diagnostics.AppLog
import com.bettermifitness.sync.diagnostics.LogCategory
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.bettermifitness.sync.data.MiSessionManager
import com.bettermifitness.sync.data.preferences.TokenStore
import com.bettermifitness.sync.data.preferences.isManualSyncEpochCurrent
import com.bettermifitness.sync.di.initKoin
import org.koin.core.context.GlobalContext
import org.koin.mp.KoinPlatform

/**
 * Opportunistic background sync (WorkManager).
 * Mirrors iOS BGAppRefresh: last **1 day**, requires Auto-sync ON, no permission UI.
 *
 * Retry policy:
 * - Success / partial success / skipped / not logged in / health unavailable → [Result.success]
 * - Transient [SyncOutcome.Failed] → [Result.retry] (WorkManager exponential backoff).
 *   Health quota exhaustion is a retryable Failed, so it retries on
 *   the same backoff instead of being swallowed as partial success;
 *   records stay PENDING in the store meanwhile.
 * - Non-retryable failures (auth without refresh, permanent) → [Result.failure]
 */
class MiSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        if (inputData.getBoolean(KEY_REFRESH_ONLY, false)) {
            return doSessionRefresh()
        }
        // User-initiated one-time sync (launcher shortcut / QS tile): full
        // configured range, no auto-sync requirement, recorded as manual.
        val userInitiated = inputData.getBoolean(KEY_USER_INITIATED, false)
        val expectedUserId = inputData.getString(KEY_EXPECTED_USER_ID)
        // Manual work queued before account binding existed (or without an
        // account) must not run against whoever is signed in now.
        if (userInitiated && expectedUserId.isNullOrBlank()) {
            return Result.failure()
        }
        return try {
            ensureKoin()
            if (userInitiated) {
                // Epoch guard (issue #71): manual work queued before a
                // logout, or by a build without epochs, is a clean
                // skip. It must not run for the next sign-in, even
                // when the same account signed back in.
                val capturedEpoch = inputData
                    .getLong(KEY_MANUAL_SYNC_EPOCH, MISSING_EPOCH)
                    .takeIf { it >= 0L }
                val currentEpoch = KoinPlatform.getKoin()
                    .get<TokenStore>()
                    .manualSyncEpoch()
                if (!isManualSyncEpochCurrent(capturedEpoch, currentEpoch)) {
                    AppLog.info(LogCategory.BACKGROUND, "manual sync skipped: stale epoch")
                    return Result.success()
                }
            }
            val coordinator = KoinPlatform.getKoin().get<SyncCoordinator>()
            val outcome = coordinator.run(
                rangeDaysOverride = if (userInitiated) 0 else 1,
                requireAutoSync = !userInitiated,
                requestHealthPermissions = false,
                recordAsBackground = !userInitiated,
                resetProgress = false,
                userInitiated = userInitiated,
                expectedUserId = if (userInitiated) expectedUserId else null,
                waitForLock = userInitiated,
            )
            AppLog.info(LogCategory.BACKGROUND, "background sync finished: $outcome")
            when (outcome) {
                SyncOutcome.Success,
                // Partial success without quota: remaining failures
                // are per-record and retry on the next scheduled run.
                is SyncOutcome.PartialSuccess,
                SyncOutcome.Skipped,
                SyncOutcome.HealthUnavailable,
                // Another path owns the run; do not queue retries that stack more work.
                SyncOutcome.AlreadyRunning,
                -> Result.success()
                // A dead session is a real failure, not a healthy no-op: report it so
                // WorkManager bookkeeping (and any observers) see it instead of success.
                // The next periodic tick still runs, so a later sign-in recovers on its own.
                SyncOutcome.NotLoggedIn,
                is SyncOutcome.Failed,
                -> if (outcome is SyncOutcome.Failed && outcome.shouldRetryBackground()) {
                    Result.retry()
                } else {
                    Result.failure()
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.error(LogCategory.BACKGROUND, "background sync error", e)
            Result.retry()
        }
    }

    /**
     * Session keepalive tick: rolls the passport session forward when stale and does
     * nothing else. Scheduled independently of the auto-sync toggle so the passToken
     * rotation chain survives weeks without a data sync. Opportunistic by design —
     * any failure just waits for the next tick, hence always success.
     */
    private suspend fun doSessionRefresh(): Result {
        return try {
            ensureKoin()
            val session = KoinPlatform.getKoin().get<MiSessionManager>()
            if (session.ensureActive()) {
                session.refreshSessionIfStale()
            }
            AppLog.info(LogCategory.BACKGROUND, "background session refresh finished")
            Result.success()
        } catch (e: Exception) {
            AppLog.warn(LogCategory.BACKGROUND, "background session refresh error", e)
            Result.success()
        }
    }

    private fun ensureKoin() {
        if (GlobalContext.getOrNull() == null) {
            // Application should have started Koin; defensive for edge process starts.
            com.bettermifitness.sync.di.provideAndroidContext(applicationContext)
            initKoin()
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "mi_fitness_auto_sync"
        const val UNIQUE_REFRESH_NAME = "mi_fitness_session_refresh"
        const val KEY_REFRESH_ONLY = "refresh_only"
        const val KEY_USER_INITIATED = "user_initiated"
        const val KEY_EXPECTED_USER_ID = "expected_user_id"
        const val KEY_MANUAL_SYNC_EPOCH = "manual_sync_epoch"
        private const val MISSING_EPOCH = -1L
    }
}
