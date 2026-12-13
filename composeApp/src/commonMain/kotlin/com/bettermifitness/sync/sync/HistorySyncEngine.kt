package com.bettermifitness.sync.sync

import com.bettermifitness.sync.data.preferences.HistoryRangeChoice
import com.bettermifitness.sync.data.preferences.HistorySyncState
import com.bettermifitness.sync.data.preferences.HistorySyncStatus
import com.bettermifitness.sync.data.preferences.HistorySyncStore
import com.bettermifitness.sync.data.preferences.SyncPreferencesPort
import com.bettermifitness.sync.data.preferences.SyncSessionPort
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * One-time history backfill (issue #100): syncs older Mi Fitness data in
 * 30-day periods, newest first, on top of [SyncCoordinator]'s single-flight
 * policy. State is persisted after every period, so stopping, process
 * death, or a failed period can resume where it left off instead of
 * starting over. Regular sync range and auto-sync are untouched.
 */
class HistorySyncEngine(
    private val coordinator: SyncCoordinator,
    private val store: HistorySyncStore,
    private val session: SyncSessionPort,
    private val syncPreferences: SyncPreferencesPort,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    val state: StateFlow<HistorySyncState> = store.historyState.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = HistorySyncState(),
    )

    private var job: Job? = null

    init {
        // A persisted RUNNING with no live job means the process died
        // mid-backfill. Surface it as stopped so the user can resume.
        scope.launch {
            val persisted = store.historyState.first()
            if (persisted.status == HistorySyncStatus.RUNNING && job == null) {
                store.saveHistoryState(persisted.copy(status = HistorySyncStatus.STOPPED))
            }
        }
    }

    val isRunning: Boolean get() = job?.isActive == true

    /** Drops backfill state that belongs to a different account. */
    fun validateAccount() {
        if (isRunning) return
        scope.launch {
            val persisted = store.historyState.first()
            val active = session.activeUserIdOrNull
            if (persisted.userId != null && active != null && persisted.userId != active) {
                store.clearHistoryState()
            }
        }
    }

    fun start(choice: HistoryRangeChoice, customStartEpochSeconds: Long? = null) {
        if (isRunning) return
        job = scope.launch {
            val enabled = syncPreferences.enabledMetrics.first()
            if (enabled.isEmpty()) { job = null; return@launch }
            val now = Clock.System.now().epochSeconds
            val start = HistoryPeriodPlanner.resolveStart(choice, now, customStartEpochSeconds)
            if (choice == HistoryRangeChoice.CUSTOM && start == null) { job = null; return@launch }
            val initial = HistorySyncState(
                status = HistorySyncStatus.RUNNING,
                choice = choice,
                startEpochSeconds = start,
                endEpochSeconds = now,
                cursorEpochSeconds = now,
                currentPeriodStartEpochSeconds = now,
                totalPeriods = start?.let {
                    HistoryPeriodPlanner.totalPeriods(it, now)
                } ?: 0,
                enabledMetrics = enabled,
                userId = session.activeUserIdOrNull,
            )
            store.saveHistoryState(initial)
            runLoop(initial)
        }
    }

    fun resume() {
        if (isRunning) return
        job = scope.launch {
            val persisted = store.historyState.first()
            if (!persisted.canResume) { job = null; return@launch }
            val active = session.activeUserIdOrNull
            if (persisted.userId != null && active != null && persisted.userId != active) {
                store.clearHistoryState()
                job = null
                return@launch
            }
            runLoop(persisted.copy(status = HistorySyncStatus.RUNNING, message = null))
        }
    }

    /** Stops after the current period attempt is cancelled; progress is kept. */
    fun stop() {
        job?.cancel()
    }

    private suspend fun runLoop(initial: HistorySyncState) {
        var current = initial
        coordinator.setHistoryActive(true)
        val loopJob = currentCoroutineContext()[Job]
        job = loopJob
        try {
            store.saveHistoryState(current)
            var firstPeriod = true
            while (true) {
                currentCoroutineContext().ensureActive()
                val mainPeriod = HistoryPeriodPlanner.nextPeriod(
                    current.cursorEpochSeconds,
                    current.startEpochSeconds,
                )
                val entireDone = current.choice == HistoryRangeChoice.ENTIRE &&
                    HistoryPeriodPlanner.shouldStopEntire(
                        current.foundData,
                        current.emptyStreak,
                        current.periodsDone,
                    )
                val retryStart = if (mainPeriod == null || entireDone) {
                    current.failedPeriodStarts.minOrNull()
                } else {
                    null
                }
                val period = when {
                    retryStart != null -> retryStart..minOf(
                        retryStart + HistoryPeriodPlanner.PERIOD_SECONDS,
                        current.endEpochSeconds,
                    )
                    entireDone -> null
                    else -> mainPeriod
                } ?: break

                current = current.copy(
                    status = HistorySyncStatus.RUNNING,
                    currentPeriodStartEpochSeconds = period.first,
                )
                store.saveHistoryState(current)

                // A regular sync may still be finishing when history starts;
                // the gate in SyncCoordinator blocks new ones from here on.
                while (coordinator.isRunning.value) {
                    currentCoroutineContext().ensureActive()
                    delay(250)
                }
                val result = coordinator.runHistoryPeriod(
                    fromEpochSeconds = period.first,
                    toEpochSeconds = period.last,
                    enabled = current.enabledMetrics,
                    expectedUserId = current.userId,
                    requestHealthPermissions = firstPeriod,
                )
                firstPeriod = false
                // Stopped during the period: do not advance the cursor, the
                // period re-runs on resume and writes deduplicate by record id.
                currentCoroutineContext().ensureActive()

                when (val outcome = result.outcome) {
                    SyncOutcome.Success, is SyncOutcome.PartialSuccess -> {
                        val partial = outcome is SyncOutcome.PartialSuccess
                        if (partial && retryStart != null) {
                            // A retry that partially fails again must not
                            // requeue itself forever; halt for manual retry.
                            current = current.copy(
                                status = HistorySyncStatus.FAILED,
                                message = outcome.summary,
                            )
                            store.saveHistoryState(current)
                            return
                        }
                        current = current.copy(
                            cursorEpochSeconds = if (retryStart == null) {
                                period.first
                            } else {
                                current.cursorEpochSeconds
                            },
                            periodsDone = if (retryStart == null) {
                                current.periodsDone + 1
                            } else {
                                current.periodsDone
                            },
                            failedPeriodStarts = when {
                                partial -> current.failedPeriodStarts + period.first
                                retryStart != null ->
                                    current.failedPeriodStarts - retryStart
                                else -> current.failedPeriodStarts
                            },
                            foundData = current.foundData || result.totalRecords > 0,
                            emptyStreak = if (result.totalRecords == 0) {
                                current.emptyStreak + 1
                            } else {
                                0
                            },
                            message = if (partial) outcome.summary else current.message,
                        )
                    }
                    is SyncOutcome.Failed -> {
                        if (!outcome.retryable || retryStart != null) {
                            current = current.copy(
                                status = HistorySyncStatus.FAILED,
                                message = outcome.message,
                            )
                            store.saveHistoryState(current)
                            return
                        }
                        current = current.copy(
                            cursorEpochSeconds = if (retryStart == null) {
                                period.first
                            } else {
                                current.cursorEpochSeconds
                            },
                            periodsDone = if (retryStart == null) {
                                current.periodsDone + 1
                            } else {
                                current.periodsDone
                            },
                            failedPeriodStarts = current.failedPeriodStarts + period.first,
                            message = outcome.message,
                        )
                    }
                    SyncOutcome.NotLoggedIn,
                    SyncOutcome.HealthUnavailable,
                    SyncOutcome.Skipped,
                    -> {
                        current = current.copy(
                            status = HistorySyncStatus.FAILED,
                            message = outcome.userMessage(),
                        )
                        store.saveHistoryState(current)
                        return
                    }
                    SyncOutcome.AlreadyRunning -> delay(500)
                }
                store.saveHistoryState(current)
            }

            val finishedAt = Clock.System.now()
            current = if (current.failedPeriodStarts.isEmpty()) {
                current.copy(
                    status = HistorySyncStatus.COMPLETED,
                    message = null,
                    completedAtEpochSeconds = finishedAt.epochSeconds,
                )
            } else {
                current.copy(status = HistorySyncStatus.FAILED)
            }
            store.saveHistoryState(current)
            if (current.status == HistorySyncStatus.COMPLETED && current.foundData) {
                syncPreferences.updateLastSync(finishedAt.toString())
                syncPreferences.updateLastSyncOutcome(SyncOutcome.STATUS_SUCCESS, null)
            }
        } catch (e: CancellationException) {
            store.saveHistoryState(
                current.copy(status = HistorySyncStatus.STOPPED, message = null),
            )
            throw e
        } finally {
            coordinator.setHistoryActive(false)
            if (job === loopJob) job = null
        }
    }
}
