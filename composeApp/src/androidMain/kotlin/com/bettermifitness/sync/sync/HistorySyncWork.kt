package com.bettermifitness.sync.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.bettermifitness.sync.data.preferences.HistorySyncState
import com.bettermifitness.sync.data.preferences.HistorySyncStatus
import com.bettermifitness.sync.di.initKoin
import com.bettermifitness.sync.i18n.L10n
import com.bettermifitness.sync.ui.components.historyPeriodLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext
import org.koin.mp.KoinPlatform

/**
 * Android foreground priority for the history backfill (issue #100).
 *
 * The shared [HistorySyncEngine] owns the work; this layer only keeps the
 * process alive and visible while it runs: a long-running WorkManager
 * worker promoted to a `dataSync` foreground service with an ongoing
 * progress notification. On Android 16 the notification requests
 * promotion, so it renders as a Live Update (lock screen + status chip);
 * older versions show the same ongoing notification.
 *
 * If the process dies mid-backfill, WorkManager restarts the worker and
 * it resumes the engine from the persisted cursor. A user stop is never
 * auto-resumed: only states marked interrupted resume on restart.
 */
object HistorySyncWork {
    const val UNIQUE_WORK_NAME = "mi_fitness_history_sync"
    const val ACTION_STOP = "com.bettermifitness.sync.HISTORY_SYNC_STOP"
    const val NOTIFICATION_ID = 4201
    const val RESULT_NOTIFICATION_ID = 4202
    const val CHANNEL_ID = "history_sync"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var observing = false

    /**
     * Watches engine state for the life of the process and enqueues the
     * foreground worker whenever a backfill is running (or was
     * interrupted by process death and still needs to resume).
     */
    fun observe(context: Context) {
        if (observing) return
        observing = true
        val appContext = context.applicationContext
        scope.launch {
            val engine = KoinPlatform.getKoin().get<HistorySyncEngine>()
            engine.state.collect { state ->
                if (state.status == HistorySyncStatus.RUNNING || state.interrupted) {
                    enqueue(appContext)
                }
            }
        }
    }

    fun enqueue(context: Context) {
        val request = OneTimeWorkRequestBuilder<HistorySyncWorker>().build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            UNIQUE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request,
        )
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context.applicationContext)
            .cancelUniqueWork(UNIQUE_WORK_NAME)
    }

    internal fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    L10n.text(L10n.historyNotificationChannel),
                    // Above MIN so Android 16 may promote it to a Live
                    // Update; LOW keeps it silent.
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
    }

    internal fun progressNotification(context: Context, state: HistorySyncState): Notification {
        ensureChannel(context)
        val period = historyPeriodLabel(state.currentPeriodStartEpochSeconds)
        val periods = if (state.totalPeriods > 0) {
            L10n.textFmt(
                L10n.historyPeriodsDoneTotal,
                state.periodsDone,
                state.totalPeriods,
            )
        } else {
            L10n.textFmt(L10n.historyPeriodsDone, state.periodsDone)
        }
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(smallIcon(context))
            .setContentTitle(L10n.text(L10n.historySyncing))
            .setContentText(
                "${L10n.textFmt(L10n.historyNowSyncing, period)} · $periods · " +
                    L10n.textFmt(L10n.syncRecords, state.recordsSynced.toInt()),
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openAppIntent(context))
            .addAction(0, L10n.text(L10n.historyStop), stopIntent(context))
            // Android 16 Live Update: promoted ongoing notification with
            // a status-bar chip. No-op on older versions.
            .setRequestPromotedOngoing(true)
            .setShortCriticalText(period)
        if (state.totalPeriods > 0) {
            val percent = (state.periodsDone * 100 / state.totalPeriods).coerceIn(0, 100)
            builder.setStyle(
                NotificationCompat.ProgressStyle().setProgress(percent),
            )
            builder.setProgress(100, percent, false)
        } else {
            // Entire history has no known total; never fake a percentage.
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    internal fun resultNotification(context: Context, state: HistorySyncState) {
        ensureChannel(context)
        val done = state.status == HistorySyncStatus.COMPLETED
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(smallIcon(context))
            .setContentTitle(
                L10n.text(if (done) L10n.historyFinishedTitle else L10n.historyFailedTitle),
            )
            .setContentText(
                L10n.text(
                    if (done) {
                        L10n.historyNotificationDone
                    } else {
                        L10n.historyNotificationFailed
                    },
                ),
            )
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context))
            .build()
        try {
            NotificationManagerCompat.from(context)
                .notify(RESULT_NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // Notification permission denied; the in-app card still reports.
        }
    }

    private fun smallIcon(context: Context): Int {
        val monochrome = context.resources.getIdentifier(
            "ic_launcher_monochrome",
            "drawable",
            context.packageName,
        )
        return if (monochrome != 0) monochrome else context.applicationInfo.icon
    }

    private fun openAppIntent(context: Context): PendingIntent? {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: return null
        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun stopIntent(context: Context): PendingIntent {
        val intent = Intent(ACTION_STOP).setPackage(context.packageName)
        return PendingIntent.getBroadcast(
            context,
            1,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

/** Notification Stop action: a user stop, so it never auto-resumes. */
class HistorySyncStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != HistorySyncWork.ACTION_STOP) return
        try {
            KoinPlatform.getKoin().get<HistorySyncEngine>().stop()
        } catch (e: Exception) {
            Log.w(TAG, "history stop failed", e)
        }
        HistorySyncWork.cancel(context)
    }

    private companion object {
        const val TAG = "HistorySyncStop"
    }
}

class HistorySyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun getForegroundInfo(): ForegroundInfo =
        foregroundInfo(HistorySyncState(status = HistorySyncStatus.RUNNING))

    override suspend fun doWork(): Result {
        ensureKoin()
        val engine = KoinPlatform.getKoin().get<HistorySyncEngine>()
        var terminal: HistorySyncState? = null
        return try {
            // Promote first so the process is protected before any work.
            setForeground(foregroundInfo(engine.state.value))

            // Restart after process death: resume only an interrupted run.
            // A fresh enqueue already has the engine running in-process.
            val persisted = engine.state.first {
                it.status != HistorySyncStatus.IDLE || engine.isRunning
            }
            if (!engine.isRunning &&
                (persisted.status == HistorySyncStatus.RUNNING || persisted.interrupted)
            ) {
                engine.resume()
            }

            engine.state
                .distinctUntilChangedBy {
                    listOf(it.status, it.periodsDone, it.currentPeriodStartEpochSeconds)
                }
                .collect { state ->
                    when (state.status) {
                        HistorySyncStatus.RUNNING ->
                            setForeground(foregroundInfo(state))
                        HistorySyncStatus.COMPLETED,
                        HistorySyncStatus.FAILED,
                        -> {
                            terminal = state
                            throw TerminalState()
                        }
                        HistorySyncStatus.STOPPED -> {
                            // Interrupted stops are resumed by the next
                            // worker run; a user stop ends this worker.
                            if (!state.interrupted) throw TerminalState()
                        }
                        HistorySyncStatus.IDLE -> throw TerminalState()
                    }
                }
            Result.success()
        } catch (_: TerminalState) {
            terminal?.let { HistorySyncWork.resultNotification(applicationContext, it) }
            Result.success()
        } catch (e: CancellationException) {
            // Foreground-service timeout or system stop: mark interrupted
            // so the next worker run (or the user) can resume.
            if (engine.isRunning) engine.stop(interrupted = true)
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "history foreground worker failed", e)
            Result.retry()
        }
    }

    private class TerminalState : Exception()

    private fun foregroundInfo(state: HistorySyncState): ForegroundInfo {
        val notification = HistorySyncWork.progressNotification(applicationContext, state)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                HistorySyncWork.NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(HistorySyncWork.NOTIFICATION_ID, notification)
        }
    }

    private fun ensureKoin() {
        if (GlobalContext.getOrNull() == null) {
            com.bettermifitness.sync.di.provideAndroidContext(applicationContext)
            initKoin()
        }
    }

    private companion object {
        const val TAG = "HistorySyncWorker"
    }
}
