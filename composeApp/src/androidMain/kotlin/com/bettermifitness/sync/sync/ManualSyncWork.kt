package com.bettermifitness.sync.sync

import android.content.Context
import android.os.Build
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.bettermifitness.sync.data.MiSessionManager
import com.bettermifitness.sync.data.preferences.TokenStore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.koin.mp.KoinPlatform

/**
 * One-time user-initiated sync for the launcher shortcut and QS tile.
 * Reuses [MiSyncWorker] (and therefore SyncCoordinator single-flight);
 * KEEP policy makes repeat taps no-ops while a run is queued/running.
 *
 * The request is bound to the account signed in when it was queued: a
 * retryable failure can sit in backoff across a logout/sign-in, and that
 * pending request must not then run against the new account. It also
 * carries the manual-sync epoch, bumped by logout in the credential
 * removal transaction: an enqueue that lands after logout's cancel
 * (the tap was still loading credentials) is rejected by the worker
 * instead of running for the next sign-in, even the same account.
 */
object ManualSyncWork {
    const val UNIQUE_WORK_NAME = "mi_fitness_manual_sync"
    const val WORK_TAG = "mi_fitness_manual_sync_tag"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun enqueue(context: Context, onQueued: (Boolean) -> Unit = {}) {
        val appContext = context.applicationContext
        // Capture the account at tap time when the session is already live,
        // so a sign-in committing during the async credential load below
        // cannot become the account this tap runs against. Cold process
        // (tile tap, session not restored yet) falls back to stored creds.
        val tappedUserId = try {
            KoinPlatform.getKoin().get<MiSessionManager>().activeUserIdOrNull
        } catch (_: Exception) {
            null
        }
        scope.launch {
            val tokenStore = try {
                KoinPlatform.getKoin().get<TokenStore>()
            } catch (_: Exception) {
                null
            }
            // Account + epoch from one snapshot. A live session at tap
            // time must still be the stored account: if logout (or a
            // switch) committed during the load, this tap is stale.
            val binding = try {
                tokenStore?.manualSyncBinding()
            } catch (_: Exception) {
                null
            }
            if (binding == null ||
                (tappedUserId != null && binding.userId != tappedUserId)
            ) {
                onQueued(false)
                return@launch
            }
            val userId = binding.userId
            val builder = OneTimeWorkRequestBuilder<MiSyncWorker>()
                .setInputData(
                    workDataOf(
                        MiSyncWorker.KEY_USER_INITIATED to true,
                        MiSyncWorker.KEY_EXPECTED_USER_ID to userId,
                        MiSyncWorker.KEY_MANUAL_SYNC_EPOCH to binding.epoch,
                    ),
                )
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .addTag(WORK_TAG)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            // Expedited work on API 28-30 runs as a foreground service and
            // WorkManager asks the worker for foreground info (a notification)
            // before doWork; MiSyncWorker has none. API 31+ expedited work
            // needs no foreground info, so only expedite there.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
            // Recheck account + epoch immediately before enqueueing:
            // logout during the load above must not queue work that
            // its cancelAll already ran past. The residual race (logout
            // between this check and the enqueue landing) is closed by
            // the worker's epoch guard.
            val current = try {
                tokenStore?.manualSyncBinding()
            } catch (_: Exception) {
                null
            }
            if (current != binding) {
                onQueued(false)
                return@launch
            }
            // Unique per account: a stale request still in backoff for the
            // previous account must not swallow this account's tap (KEEP).
            WorkManager.getInstance(appContext).enqueueUniqueWork(
                UNIQUE_WORK_NAME + "_" + userId,
                ExistingWorkPolicy.KEEP,
                builder.build(),
            )
            onQueued(true)
        }
    }

    /** Logout ends manual-sync authorization: drop queued/backed-off taps. */
    fun cancelAll(context: Context) {
        WorkManager.getInstance(context.applicationContext).cancelAllWorkByTag(WORK_TAG)
    }
}
