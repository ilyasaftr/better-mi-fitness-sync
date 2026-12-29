package com.bettermifitness.sync.sync

import com.bettermifitness.sync.data.preferences.HistoryRangeChoice
import com.bettermifitness.sync.data.preferences.HistorySyncState
import com.bettermifitness.sync.data.preferences.HistorySyncStatus
import com.bettermifitness.sync.data.preferences.HistorySyncStore
import com.bettermifitness.sync.data.preferences.SyncPreferencesPort
import com.bettermifitness.sync.diagnostics.AppLog
import com.bettermifitness.sync.diagnostics.LogCategory
import com.bettermifitness.sync.data.preferences.SyncSessionPort
import com.mifitness.miclient.api.MiApiException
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
    private val rateLimitDelay: suspend (Long) -> Unit = { delay(it) },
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
                store.saveHistoryState(
                    persisted.copy(status = HistorySyncStatus.STOPPED, interrupted = true),
                )
            }
        }
    }

    val isRunning: Boolean get() = job?.isActive == true

    /**
     * Foreground auto-sync must not immediately re-run after a backfill:
     * turning the screen off and back on after completion otherwise
     * looks like the history sync started over. Also true while running.
     */
    suspend fun shouldSkipForegroundAutoSync(): Boolean {
        if (isRunning) return true
        val persisted = store.historyState.first()
        if (persisted.status == HistorySyncStatus.RUNNING) return true
        if (persisted.status != HistorySyncStatus.COMPLETED) return false
        val ageSeconds = Clock.System.now().epochSeconds -
            persisted.completedAtEpochSeconds
        return persisted.completedAtEpochSeconds > 0L &&
            ageSeconds in 0 until FOREGROUND_AUTO_SYNC_QUIET_SECONDS
    }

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

    fun start(
        choice: HistoryRangeChoice,
        customStartEpochSeconds: Long? = null,
        customEndEpochSeconds: Long? = null,
    ) {
        if (isRunning) return
        stopInterrupted = false
        job = scope.launch {
            if (!isCloudMethod()) { job = null; return@launch }
            val enabled = syncPreferences.enabledMetrics.first()
            if (enabled.isEmpty()) { job = null; return@launch }
            val now = Clock.System.now().epochSeconds
            val start = HistoryPeriodPlanner.resolveStart(choice, now, customStartEpochSeconds)
            if (choice == HistoryRangeChoice.CUSTOM && start == null) { job = null; return@launch }
            val end = HistoryPeriodPlanner.resolveEnd(
                choice,
                now,
                start,
                customEndEpochSeconds,
            )
            val initial = HistorySyncState(
                status = HistorySyncStatus.RUNNING,
                choice = choice,
                startEpochSeconds = start,
                endEpochSeconds = end,
                cursorEpochSeconds = end,
                currentPeriodStartEpochSeconds = end,
                totalPeriods = start?.let {
                    HistoryPeriodPlanner.totalPeriods(it, end)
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
        stopInterrupted = false
        job = scope.launch {
            if (!isCloudMethod()) { job = null; return@launch }
            val persisted = store.historyState.first()
            if (!persisted.canResume) { job = null; return@launch }
            val active = session.activeUserIdOrNull
            if (persisted.userId != null && active != null && persisted.userId != active) {
                store.clearHistoryState()
                job = null
                return@launch
            }
            runLoop(
                persisted.copy(
                    status = HistorySyncStatus.RUNNING,
                    message = null,
                    interrupted = false,
                ),
            )
        }
    }

    /**
     * Stops after the current period attempt is cancelled; progress is kept.
     * [interrupted] marks a system stop (foreground-service timeout, worker
     * cancellation) so Android may auto-resume; a user stop never does.
     */
    fun stop(interrupted: Boolean = false) {
        stopInterrupted = interrupted
        val active = job
        if (active != null) {
            active.cancel()
            return
        }
        // No live job (process restarted): still record the stop so a
        // persisted RUNNING/interrupted state cannot auto-resume later.
        scope.launch {
            val persisted = store.historyState.first()
            if (persisted.status == HistorySyncStatus.RUNNING || persisted.interrupted) {
                store.saveHistoryState(
                    persisted.copy(
                        status = HistorySyncStatus.STOPPED,
                        interrupted = interrupted,
                    ),
                )
            }
        }
    }

    private var stopInterrupted: Boolean = false

    /** Health-quota waits spent in the current run; capped per run. */
    private var quotaWaitsThisRun: Int = 0

    private suspend fun runLoop(initial: HistorySyncState) {
        quotaWaitsThisRun = 0
        var current = initial
        coordinator.setHistoryActive(true)
        val loopJob = currentCoroutineContext()[Job]
        job = loopJob
        try {
            store.saveHistoryState(current)
            var firstPeriod = true
            // Entire history has no period cap. After the first empty
            // period of a streak, probe the server the way the official
            // full pull does (no start bound): if nothing older exists
            // for any enabled metric, history is exhausted. If older
            // data exists, it is older than this empty period too, so
            // the streak continues without probing again until data
            // reappears. A probe failure fails the run for manual
            // resume instead of falsely completing.
            var probedEmptyStreak = -1
            var entireExhausted = false
            while (true) {
                currentCoroutineContext().ensureActive()
                val mainPeriod = HistoryPeriodPlanner.nextPeriod(
                    current.cursorEpochSeconds,
                    current.startEpochSeconds,
                )
                if (current.choice == HistoryRangeChoice.ENTIRE &&
                    current.emptyStreak > 0 &&
                    current.emptyStreak != probedEmptyStreak &&
                    !entireExhausted
                ) {
                    probedEmptyStreak = current.emptyStreak
                    entireExhausted = try {
                        !probeWithRateLimitRetry(
                            endEpochSeconds = current.cursorEpochSeconds,
                            enabled = current.enabledMetrics,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        current = current.copy(
                            status = HistorySyncStatus.FAILED,
                            message = e.message ?: "History check failed",
                        )
                        store.saveHistoryState(current)
                        return
                    }
                }
                val entireDone = current.choice == HistoryRangeChoice.ENTIRE &&
                    entireExhausted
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
                val result = runPeriodWithRateLimitRetry(
                    period = period,
                    enabled = current.enabledMetrics,
                    expectedUserId = current.userId,
                    requestHealthPermissions = firstPeriod,
                    onQuotaWait = { retryAfterMs ->
                        current = current.copy(
                            status = HistorySyncStatus.RUNNING,
                            message = "Waiting for Health Connect quota " +
                                "(" + ((retryAfterMs + 59_999) / 60_000) + " min)",
                        )
                        store.saveHistoryState(current)
                    },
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
                            // A retry re-syncs records the partial first
                            // pass already counted; only first passes add.
                            recordsSynced = if (retryStart == null) {
                                current.recordsSynced + result.totalRecords
                            } else {
                                current.recordsSynced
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
                        if (outcome.quotaRetryAfterMs != null) {
                            // Quota waits exhausted for this run: end
                            // resumable without advancing the cursor or
                            // failing the period. Records stay PENDING
                            // and resume re-runs this period.
                            current = current.copy(
                                status = HistorySyncStatus.FAILED,
                                message = "Health Connect quota exceeded. " +
                                    "Resume to continue where it stopped.",
                            )
                            store.saveHistoryState(current)
                            return
                        }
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
                current.copy(
                    status = HistorySyncStatus.STOPPED,
                    message = null,
                    interrupted = stopInterrupted,
                ),
            )
            throw e
        } finally {
            coordinator.setHistoryActive(false)
            if (job === loopJob) job = null
        }
    }

    /**
     * Exactly one source per user: history is a Mi Cloud backfill, so
     * start/resume are no-ops in direct-Bluetooth mode (persisted
     * state is kept, so switching back can still resume). The
     * coordinator preflight is the second layer for periods/probe.
     */
    private suspend fun isCloudMethod(): Boolean {
        val cloud = syncPreferences.syncMethod.first() == SyncMethod.MI_CLOUD
        if (!cloud) {
            AppLog.info(LogCategory.HISTORY,
                "history-sync skipped: sync method is not MI_CLOUD",
            )
        }
        return cloud
    }

    /**
     * One history period, waiting out HTTP 429 in place with bounded
     * exponential backoff (Retry-After honored). Records already
     * ingested by the rate-limited attempt stay in the local store
     * and deduplicate on the retry, and pending Health writes were
     * already checkpointed per metric, so no progress is lost. After
     * [RateLimitBackoff.MAX_RETRIES] the outcome returns as-is and
     * the failed-period retry remains the backstop.
     */
    private suspend fun runPeriodWithRateLimitRetry(
        period: LongRange,
        enabled: Set<String>,
        expectedUserId: String?,
        requestHealthPermissions: Boolean,
        onQuotaWait: suspend (Long) -> Unit = {},
    ): HistoryPeriodResult {
        var attempt = 0
        while (true) {
            val result = coordinator.runHistoryPeriod(
                fromEpochSeconds = period.first,
                toEpochSeconds = period.last,
                enabled = enabled,
                expectedUserId = expectedUserId,
                requestHealthPermissions = requestHealthPermissions && attempt == 0,
            )
            val quotaRetryAfterMs = result.quotaRetryAfterMs
            if (quotaRetryAfterMs != null) {
                // Health quota: pause in place and resume the same
                // period from pending state. The delay is
                // cancellable, so stop() interrupts the wait
                // immediately. Capped per run so a daily-quota
                // exhaustion ends the run resumable instead of
                // waiting forever.
                if (quotaWaitsThisRun >= MAX_QUOTA_WAITS_PER_RUN) {
                    return result
                }
                quotaWaitsThisRun++
                AppLog.warn(LogCategory.HISTORY,
                    "history-quota period=" + period.first +
                        " wait=" + quotaWaitsThisRun + "/" +
                        MAX_QUOTA_WAITS_PER_RUN +
                        " delayMs=" + quotaRetryAfterMs,
                )
                onQuotaWait(quotaRetryAfterMs)
                rateLimitDelay(quotaRetryAfterMs)
                currentCoroutineContext().ensureActive()
                continue
            }
            if (!result.rateLimited || attempt >= RateLimitBackoff.MAX_RETRIES) {
                return result
            }
            val delayMillis = RateLimitBackoff.delayMillis(
                attempt,
                result.retryAfterSeconds,
            )
            AppLog.warn(LogCategory.HISTORY,
                "history-rate-limit period=${period.first} attempt=${attempt + 1} " +
                    "delayMs=$delayMillis retryAfterSeconds=${result.retryAfterSeconds}",
            )
            rateLimitDelay(delayMillis)
            currentCoroutineContext().ensureActive()
            attempt++
        }
    }

    /** Older-data probe with the same bounded 429 wait-and-retry. */
    private suspend fun probeWithRateLimitRetry(
        endEpochSeconds: Long,
        enabled: Set<String>,
    ): Boolean {
        var attempt = 0
        while (true) {
            try {
                return coordinator.hasHistoryDataBefore(endEpochSeconds, enabled)
            } catch (e: MiApiException.RateLimited) {
                if (attempt >= RateLimitBackoff.MAX_RETRIES) throw e
                val delayMillis = RateLimitBackoff.delayMillis(
                    attempt,
                    e.retryAfterSeconds,
                )
                AppLog.warn(LogCategory.HISTORY,
                    "history-rate-limit probe before=$endEpochSeconds " +
                        "attempt=${attempt + 1} delayMs=$delayMillis " +
                        "retryAfterSeconds=${e.retryAfterSeconds}",
                )
                rateLimitDelay(delayMillis)
                currentCoroutineContext().ensureActive()
                attempt++
            }
        }
    }

    companion object {
        const val FOREGROUND_AUTO_SYNC_QUIET_SECONDS: Long = 60L * 60L

        /**
         * Health-quota waits allowed in one history run. The
         * backoff ladder tops out at 15 minutes, so this bounds a
         * run to roughly an hour of quota waiting before it ends
         * resumable with periods still pending.
         */
        const val MAX_QUOTA_WAITS_PER_RUN: Int = 8
    }
}
