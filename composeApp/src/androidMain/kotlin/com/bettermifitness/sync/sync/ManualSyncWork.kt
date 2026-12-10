package com.bettermifitness.sync.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

/**
 * One-time user-initiated sync for the launcher shortcut and QS tile.
 * Reuses [MiSyncWorker] (and therefore SyncCoordinator single-flight);
 * KEEP policy makes repeat taps no-ops while a run is queued/running.
 */
object ManualSyncWork {
    const val UNIQUE_WORK_NAME = "mi_fitness_manual_sync"

    fun enqueue(context: Context) {
        val request = OneTimeWorkRequestBuilder<MiSyncWorker>()
            .setInputData(workDataOf(MiSyncWorker.KEY_USER_INITIATED to true))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            UNIQUE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request,
        )
    }
}
