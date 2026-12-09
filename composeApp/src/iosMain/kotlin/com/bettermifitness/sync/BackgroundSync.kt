package com.bettermifitness.sync

import com.bettermifitness.sync.data.MiSessionManager
import com.bettermifitness.sync.sync.SyncCoordinator
import com.bettermifitness.sync.sync.SyncOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koin.mp.KoinPlatform

/**
 * iOS bridge for BGTaskScheduler and App Intents.
 * Delegates policy to common [SyncCoordinator]; keeps single-flight + status strings stable for Swift.
 */
object BackgroundSync {
    const val STATUS_SUCCESS = SyncOutcome.STATUS_SUCCESS
    const val STATUS_PARTIAL_SUCCESS = SyncOutcome.STATUS_PARTIAL_SUCCESS
    const val STATUS_SKIPPED = SyncOutcome.STATUS_SKIPPED
    const val STATUS_NOT_LOGGED_IN = SyncOutcome.STATUS_NOT_LOGGED_IN
    const val STATUS_HEALTH_UNAVAILABLE = SyncOutcome.STATUS_HEALTH_UNAVAILABLE
    const val STATUS_CANCELLED = SyncOutcome.STATUS_CANCELLED
    const val STATUS_FAILED = SyncOutcome.STATUS_FAILED
    const val STATUS_ALREADY_RUNNING = SyncOutcome.STATUS_ALREADY_RUNNING

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val mutex = Mutex()
    private var nextTaskId: Int = 0
    private var backgroundWaiterJob: Job? = null
    private var backgroundWaiterId: Int = 0
    private var producerJob: Job? = null
    private var producerOwnerId: Int = 0
    private var inFlight: CompletableDeferred<String>? = null

    /**
     * Cancels the data sync only. The session keepalive is deliberately not
     * cancelled: interrupting it after Passport rotated the passToken but
     * before the save would discard the replacement credential. The Swift
     * expiration gate prevents an expired task from enqueueing new sync work.
     */
    /** Cancels only the work owned by the expiring OS task [taskId]. */
    fun cancel(taskId: Int) {
        if (backgroundWaiterId == taskId) backgroundWaiterJob?.cancel()
        if (producerOwnerId == taskId) producerJob?.cancel()
    }

    /** Returns the task id Swift passes to [cancel] on expiration. */
    fun runOpportunisticBackgroundSync(completion: (String) -> Unit): Int =
        enqueue(
            rangeDaysOverride = 1,
            requireAutoSync = true,
            requestHealthPermissions = false,
            recordAsBackground = true,
            userInitiated = false,
            completion = completion,
        )
    }

    fun runUserInitiatedSync(completion: (String) -> Unit) {
        enqueue(
            rangeDaysOverride = 0,
            requireAutoSync = false,
            requestHealthPermissions = false,
            recordAsBackground = false,
            userInitiated = true,
            completion = completion,
        )
    }

    fun runForegroundAutoSync(completion: (String) -> Unit) {
        enqueue(
            rangeDaysOverride = 0,
            requireAutoSync = true,
            requestHealthPermissions = true,
            recordAsBackground = false,
            userInitiated = false,
            completion = completion,
        )
    }

    fun runAutoSync(completion: (Boolean) -> Unit) {
        runForegroundAutoSync { status ->
            completion(status == STATUS_SUCCESS || status == STATUS_SKIPPED)
        }
    }

    /**
     * Session keepalive for BGTaskScheduler ticks: rolls the passport session forward
     * when stale and syncs nothing. Called from Swift handlers before the data sync so
     * the login survives weeks without a sync, even with auto-sync off.
     */
    fun runSessionRefresh(completion: (String) -> Unit) {
        scope.launch {
            val status = try {
                doInitKoin()
                val session = KoinPlatform.getKoin().get<MiSessionManager>()
                if (!session.ensureActive()) {
                    STATUS_NOT_LOGGED_IN
                } else {
                    session.refreshSessionIfStale()
                    STATUS_SUCCESS
                }
            } catch (_: CancellationException) {
                STATUS_CANCELLED
            } catch (_: Exception) {
                STATUS_FAILED
            }
            completion(status)
        }
    }

    private fun enqueue(
        rangeDaysOverride: Int,
        requireAutoSync: Boolean,
        requestHealthPermissions: Boolean,
        recordAsBackground: Boolean,
        userInitiated: Boolean,
        completion: (String) -> Unit,
    ): Int {
        val taskId = ++nextTaskId
        // Assign before returning so an expiration cancel() racing this
        // enqueue always finds the job. Completion is claimed exactly once
        // so cancellation before the body starts still delivers a result.
        val delivered = CompletableDeferred<Unit>()
        fun deliver(status: String) {
            if (delivered.complete(Unit)) completion(status)
        }
        val job = scope.launch {
            val status = try {
                joinOrStart(
                    taskId = taskId,
                    rangeDaysOverride = rangeDaysOverride,
                    requireAutoSync = requireAutoSync,
                    requestHealthPermissions = requestHealthPermissions,
                    recordAsBackground = recordAsBackground,
                    userInitiated = userInitiated,
                )
            } catch (_: CancellationException) {
                STATUS_CANCELLED
            } catch (_: Exception) {
                STATUS_FAILED
            }
            deliver(status)
        }
        if (recordAsBackground) {
            backgroundWaiterJob = job
            backgroundWaiterId = taskId
        }
        job.invokeOnCompletion { cause ->
            if (cause is CancellationException) deliver(STATUS_CANCELLED)
        }
        return taskId
    }

    private suspend fun joinOrStart(
        taskId: Int,
        rangeDaysOverride: Int,
        requireAutoSync: Boolean,
        requestHealthPermissions: Boolean,
        recordAsBackground: Boolean,
        userInitiated: Boolean,
    ): String {
        val deferred: CompletableDeferred<String> = mutex.withLock {
            val existing = inFlight
            if (existing != null) {
                return@withLock existing
            }
            val created = CompletableDeferred<String>()
            inFlight = created
            producerOwnerId = if (recordAsBackground) taskId else 0
            producerJob = scope.launch {
                val result = try {
                    doSyncWork(
                        rangeDaysOverride = rangeDaysOverride,
                        requireAutoSync = requireAutoSync,
                        requestHealthPermissions = requestHealthPermissions,
                        recordAsBackground = recordAsBackground,
                        userInitiated = userInitiated,
                    )
                } catch (_: CancellationException) {
                    STATUS_CANCELLED
                } catch (_: Exception) {
                    STATUS_FAILED
                }
                created.complete(result)
                mutex.withLock {
                    if (inFlight === created) {
                        inFlight = null
                        producerJob = null
                        producerOwnerId = 0
                    }
                }
            }
            created
        }
        return deferred.await()
    }

    private suspend fun doSyncWork(
        rangeDaysOverride: Int,
        requireAutoSync: Boolean,
        requestHealthPermissions: Boolean,
        recordAsBackground: Boolean,
        userInitiated: Boolean,
    ): String {
        doInitKoin()
        val coordinator = KoinPlatform.getKoin().get<SyncCoordinator>()
        return coordinator.run(
            rangeDaysOverride = rangeDaysOverride,
            requireAutoSync = requireAutoSync,
            requestHealthPermissions = requestHealthPermissions,
            recordAsBackground = recordAsBackground,
            resetProgress = false,
            userInitiated = userInitiated,
        ).toStatusCode()
    }
}
