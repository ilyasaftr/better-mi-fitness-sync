package com.bettermifitness.sync.sync

import com.bettermifitness.sync.data.preferences.SyncPreferencesPort
import com.bettermifitness.sync.data.preferences.SyncSessionPort
import com.bettermifitness.sync.data.repository.SyncProgress
import com.bettermifitness.sync.data.repository.SyncRunResult
import com.bettermifitness.sync.health.HealthAvailability
import com.bettermifitness.sync.health.HealthPermissionRequester
import com.bettermifitness.sync.notifications.NotificationPolicy
import com.bettermifitness.sync.notifications.notifyQuietly
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import com.bettermifitness.sync.health.HealthQuotaExceededException

/**
 * Shared sync policy for UI, background tasks, and Shortcuts.
 * Depends on ISP ports so unit tests inject fakes without DataStore / Health SDKs.
 *
 * **Dispatch:** exactly one source per user, so each run goes to the
 * [SyncSourceRunner] registered in [runners] for the configured
 * [SyncMethod] and never falls back to the other source. The runner
 * owns its source gate (Mi Cloud login, direct-BLE stub); this
 * coordinator owns the generic policy around it.
 *
 * **Single-flight:** only one [run] executes at a time. Concurrent callers get
 * [SyncOutcome.AlreadyRunning] immediately (no second Mi API / Health write storm).
 */
class SyncCoordinator(
    private val session: SyncSessionPort,
    private val syncPreferences: SyncPreferencesPort,
    private val healthAvailability: HealthAvailability,
    private val healthPermissions: HealthPermissionRequester,
    private val runners: Map<SyncMethod, SyncSourceRunner>,
    private val notifications: NotificationPolicy? = null,
) {
    private val runMutex = Mutex()

    /**
     * True while a history backfill owns sync. Regular manual, auto and
     * tile runs report [SyncOutcome.AlreadyRunning] instead of interleaving
     * between history periods and overwriting their progress.
     */
    val historyActive: StateFlow<Boolean>
        field = MutableStateFlow(false)

    fun setHistoryActive(active: Boolean) {
        historyActive.value = active
    }
    /** True while a [run] holds the single-flight lock (including permission prompts). */
    val isRunning: StateFlow<Boolean>
        field = MutableStateFlow(false)

    private val emptyProgress = MutableStateFlow(SyncProgress())

    /**
     * Per-metric progress of the current/last run. Mi Cloud is the
     * only runner that writes progress today (the direct-BLE stub
     * never runs), so its flow is the observable in both modes,
     * exactly as when the repository was injected directly.
     */
    val syncProgress: StateFlow<SyncProgress>
        get() = runners[SyncMethod.MI_CLOUD]?.syncProgress ?: emptyProgress

    /** Last finished outcome (not [SyncOutcome.AlreadyRunning]). */
    val lastOutcome: StateFlow<SyncOutcome?>
        field = MutableStateFlow(null)

    /**
     * Every finished run, whoever started it (Home, Sync, background).
     * Screens collect this for transient feedback so a run started on one
     * screen still reports on the screen the user is looking at, and a
     * background result is never confused with the previous foreground one.
     */
    val completedOutcomes: SharedFlow<CompletedSync>
        field = MutableSharedFlow(extraBufferCapacity = 16)

    /**
     * @param rangeDaysOverride when > 0, overrides user range (e.g. BG 1-day refresh)
     * @param requireAutoSync when true, no-ops unless auto-sync is enabled
     * @param requestHealthPermissions when true, may show permission UI (foreground)
     * @param recordAsBackground when true, updates last background sync timestamp
     * @param resetProgress when true, clears per-metric progress (UI path)
     * @param userInitiated when true, missing login → [SyncOutcome.NotLoggedIn] instead of Skipped
     */
    suspend fun run(
        rangeDaysOverride: Int = 0,
        requireAutoSync: Boolean = false,
        requestHealthPermissions: Boolean = true,
        recordAsBackground: Boolean = false,
        resetProgress: Boolean = false,
        userInitiated: Boolean = true,
        expectedUserId: String? = null,
        waitForLock: Boolean = false,
        fromHistory: Boolean = false,
    ): SyncOutcome {
        if (historyActive.value && !fromHistory) return SyncOutcome.AlreadyRunning
        // Tile/shortcut work waits its turn: dropping it as AlreadyRunning
        // would silently lose the tap when a 1-day background run (or a
        // stale-account retry) happens to hold the lock.
        if (waitForLock) {
            runMutex.lock()
        } else if (!runMutex.tryLock()) {
            return SyncOutcome.AlreadyRunning
        }
        isRunning.value = true
        try {
            val internal = runInternal(
                rangeDaysOverride = rangeDaysOverride,
                requireAutoSync = requireAutoSync,
                requestHealthPermissions = requestHealthPermissions,
                recordAsBackground = recordAsBackground,
                resetProgress = resetProgress,
                userInitiated = userInitiated,
                expectedUserId = expectedUserId,
            )
            val outcome = internal.outcome
            // Do not clobber last sync prefs when we never started work.
            if (outcome !is SyncOutcome.AlreadyRunning) {
                recordOutcome(outcome, recordAsBackground)
                lastOutcome.value = outcome
                completedOutcomes.tryEmit(CompletedSync(outcome, recordAsBackground))
                notifyOutcome(
                    internal = internal,
                    autoSync = requireAutoSync && !userInitiated,
                )
            }
            return outcome
        } finally {
            isRunning.value = false
            runMutex.unlock()
        }
    }

    /**
     * One window-bound history period. Does not stamp last-sync or emit a
     * completion per period; the history engine records the whole run.
     */
    suspend fun runHistoryPeriod(
        fromEpochSeconds: Long,
        toEpochSeconds: Long,
        enabled: Set<String>,
        expectedUserId: String?,
        requestHealthPermissions: Boolean,
    ): HistoryPeriodResult {
        if (!runMutex.tryLock()) {
            return HistoryPeriodResult(SyncOutcome.AlreadyRunning, totalRecords = 0)
        }
        isRunning.value = true
        try {
            val internal = runInternal(
                rangeDaysOverride = 0,
                requireAutoSync = false,
                requestHealthPermissions = requestHealthPermissions,
                recordAsBackground = false,
                resetProgress = false,
                userInitiated = true,
                expectedUserId = expectedUserId,
                windowFromEpochSeconds = fromEpochSeconds,
                windowToEpochSeconds = toEpochSeconds,
                enabledOverride = enabled,
                windowBound = true,
            )
            // History is user-started, so no failure-streak alerts; a
            // definitively dead session still alerts once per episode.
            if (internal.definitiveAuthFailure &&
                internal.outcome !is SyncOutcome.Skipped
            ) {
                notifications.notifyQuietly {
                    onSessionExpired(internal.boundAccountId)
                }
            } else if (internal.outcome is SyncOutcome.Success ||
                internal.outcome is SyncOutcome.PartialSuccess
            ) {
                notifications.notifyQuietly { onSessionRestored() }
            }
            return HistoryPeriodResult(
                outcome = internal.outcome,
                totalRecords = internal.totalRecords,
                rateLimited = internal.rateLimited,
                retryAfterSeconds = internal.retryAfterSeconds,
                quotaRetryAfterMs = (internal.outcome as? SyncOutcome.Failed)
                    ?.quotaRetryAfterMs,
            )
        } finally {
            isRunning.value = false
            runMutex.unlock()
        }
    }

    /**
     * Older-data probe for entire-history termination; see
     * [SyncSourceRunner.hasHistoryDataBefore].
     *
     * Waits for the single-flight lock like a tile run does: the probe is
     * a cloud request against the same session and fetch budget as a
     * sync run, so it must never interleave with one. Must not be called
     * from inside [runInternal] (or anything it calls), which already
     * holds the lock; that would deadlock waiting for itself.
     */
    suspend fun hasHistoryDataBefore(
        endEpochSeconds: Long,
        enabled: Set<String>,
    ): Boolean {
        runMutex.lock()
        try {
            // History is a Mi Cloud backfill: same one-source gate as
            // runInternal, checked under the lock so a method switch
            // while waiting cannot slip a cloud probe into
            // direct-Bluetooth mode.
            val method = syncPreferences.syncMethod.first()
            check(method == SyncMethod.MI_CLOUD) {
                "History sync requires the Mi Cloud sync method"
            }
            val runner = checkNotNull(runners[method]) {
                "No sync runner registered for $method"
            }
            return runner.hasHistoryDataBefore(endEpochSeconds, enabled)
        } finally {
            runMutex.unlock()
        }
    }

    private suspend fun runInternal(
        rangeDaysOverride: Int,
        requireAutoSync: Boolean,
        requestHealthPermissions: Boolean,
        recordAsBackground: Boolean,
        resetProgress: Boolean,
        userInitiated: Boolean,
        expectedUserId: String?,
        windowFromEpochSeconds: Long? = null,
        windowToEpochSeconds: Long? = null,
        enabledOverride: Set<String>? = null,
        windowBound: Boolean = false,
    ): InternalRun {
        // Dispatch first: the configured method's runner owns its
        // source gate, checked before any generic gate so a
        // DIRECT_BLE configuration makes zero cloud requests (regular
        // runs and history periods alike) and a signed-out Mi Cloud
        // run stops before session refresh.
        val (runner, stopOutcome) = dispatchRunner(userInitiated, requireAutoSync)
        if (runner == null || stopOutcome != null) {
            return InternalRun(stopOutcome ?: SyncOutcome.Skipped, totalRecords = 0)
        }
        if (expectedUserId != null && session.activeUserIdOrNull != expectedUserId) {
            return InternalRun(SyncOutcome.Skipped, totalRecords = 0)
        }
        // Account this run binds to, for the mid-run change check
        // below. The repository also reports a generation-level
        // change (same-account re-login) via the result.
        val boundAccountId = expectedUserId ?: session.activeUserIdOrNull

        // Roll the passport session forward if it has gone stale, before the auto-sync
        // gate: even a run that ends up Skipped (background tick racing a disabled toggle)
        // keeps the passToken rotation chain alive for the next real sync. At most one
        // passport call per day; failures are swallowed here on purpose — the lazy 401
        // refresh inside the repository still owns error reporting.
        runner.refreshSessionIfStale()

        if (requireAutoSync && !syncPreferences.autoSync.first()) {
            return InternalRun(SyncOutcome.Skipped, totalRecords = 0)
        }

        if (!healthAvailability.isAvailable()) {
            return InternalRun(SyncOutcome.HealthUnavailable, totalRecords = 0)
        }

        if (requestHealthPermissions) {
            try {
                healthPermissions.requestPermissions()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return SyncOutcome.Failed(
                    message = e.message ?: "Health permissions denied",
                    retryable = false,
                ).let { InternalRun(it, totalRecords = 0) }
            }
        }

        val enabled = enabledOverride ?: syncPreferences.enabledMetrics.first()
        if (enabled.isEmpty()) {
            return InternalRun(SyncOutcome.Skipped, totalRecords = 0)
        }

        val days = if (rangeDaysOverride > 0) {
            rangeDaysOverride
        } else {
            syncPreferences.syncRangeDays.first()
        }

        return try {
            if (resetProgress) runner.resetProgress()
            val now = Clock.System.now()
            val from = windowFromEpochSeconds
                ?.let { kotlin.time.Instant.fromEpochSeconds(it).toString() }
                ?: now.minus(days.days).toString()
            val to = windowToEpochSeconds
                ?.let { kotlin.time.Instant.fromEpochSeconds(it).toString() }
                ?: now.toString()
            val result = when (
                val sourceResult = runner.run(
                    SyncSourceRequest(
                        from = from,
                        to = to,
                        enabled = enabled,
                        expectedUserId = expectedUserId,
                        windowBound = windowBound,
                    ),
                )
            ) {
                is SyncSourceRunResult.Completed -> sourceResult.result
                SyncSourceRunResult.Skipped ->
                    return InternalRun(SyncOutcome.Skipped, totalRecords = 0)
            }
            // History periods do not stamp last-sync per period; the
            // engine stamps once when the whole backfill finishes.
            val outcome = if (windowBound) {
                mapRunResult(
                    result,
                    now.toString(),
                    recordAsBackground = false,
                    userInitiated = userInitiated,
                    requireAutoSync = requireAutoSync,
                    stampLastSync = false,
                    boundAccountId = boundAccountId,
                )
            } else {
                mapRunResult(
                    result,
                    now.toString(),
                    recordAsBackground,
                    userInitiated,
                    requireAutoSync,
                    boundAccountId = boundAccountId,
                )
            }
            InternalRun(
                outcome = outcome,
                // A session-changed run reports no records: history
                // must not advance on a fenced period.
                totalRecords = if (outcome is SyncOutcome.Skipped) 0 else result.totalRecords,
                rateLimited = result.hadRateLimitFailure,
                retryAfterSeconds = result.rateLimitRetryAfterSeconds,
                authFailure = result.hadAuthFailure,
                definitiveAuthFailure = result.hadDefinitiveAuthFailure,
                boundAccountId = boundAccountId,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: HealthQuotaExceededException) {
            // Quota is retryable-later, never a record failure:
            // records stay PENDING in the store. History pauses and
            // resumes in place; background work retries with
            // WorkManager backoff.
            InternalRun(
                SyncOutcome.Failed(
                    message = "Health Connect quota exceeded",
                    retryable = true,
                    quotaRetryAfterMs = e.retryAfterMs,
                ),
                totalRecords = 0,
            )
        } catch (e: Exception) {
            InternalRun(
                SyncOutcome.Failed(
                    message = e.message,
                    retryable = true,
                ),
                totalRecords = 0,
            )
        }
    }

    /**
     * The runner registered for the configured method plus its
     * preflight stop outcome, if any. No runner registered means
     * Skipped, never the other source.
     */
    private suspend fun dispatchRunner(
        userInitiated: Boolean,
        requireAutoSync: Boolean,
    ): Pair<SyncSourceRunner?, SyncOutcome?> {
        val runner = runners[syncPreferences.syncMethod.first()]
            ?: return null to SyncOutcome.Skipped
        return runner to runner.preflight(userInitiated, requireAutoSync)
    }

    private suspend fun notifyOutcome(internal: InternalRun, autoSync: Boolean) {
        if (internal.definitiveAuthFailure &&
            internal.outcome !is SyncOutcome.Skipped
        ) {
            notifications.notifyQuietly { onSessionExpired(internal.boundAccountId) }
        }
        notifications.notifyQuietly {
            onSyncOutcome(
                outcome = internal.outcome,
                autoSync = autoSync,
                authFailure = internal.authFailure,
            )
        }
    }

    private suspend fun recordOutcome(outcome: SyncOutcome, recordAsBackground: Boolean) {
        // Skipped means no work ran (auto-sync off, nothing enabled) — leave the last
        // real result alone instead of stamping it over with "nothing to do".
        if (outcome is SyncOutcome.Skipped) return
        val status = outcome.toStatusCode()
        val message = outcome.userMessage()
        if (recordAsBackground) {
            syncPreferences.updateLastBackgroundSyncOutcome(status, message)
            syncPreferences.updateLastBackgroundSync(Clock.System.now().toString())
        } else {
            syncPreferences.updateLastSyncOutcome(status, message)
        }
    }

    private suspend fun mapRunResult(
        result: SyncRunResult,
        now: String,
        recordAsBackground: Boolean,
        userInitiated: Boolean,
        requireAutoSync: Boolean,
        stampLastSync: Boolean = true,
        boundAccountId: String? = null,
    ): SyncOutcome {
        // Logout / account switch / same-account re-login landed
        // mid-run (issue #71): whatever already succeeded, the run is
        // a clean Skipped. No last-sync stamp (checked before the
        // stamp below), no outcome record, no background retry for
        // the signed-out session.
        if (result.sessionChanged ||
            (boundAccountId != null && session.activeUserIdOrNull != boundAccountId)
        ) {
            return SyncOutcome.Skipped
        }
        if (result.isEmpty) return SyncOutcome.Skipped
        if (stampLastSync && result.succeeded > 0) {
            syncPreferences.updateLastSync(now)
            if (recordAsBackground) {
                syncPreferences.updateLastBackgroundSync(now)
            }
        }

        return when {
            result.isFullSuccess -> SyncOutcome.Success
            result.isPartialSuccess -> SyncOutcome.PartialSuccess(
                succeeded = result.succeeded,
                failed = result.failed,
                summary = result.summary(),
            )
            result.isTotalFailure && result.hadAuthFailure ->
                if (userInitiated && !requireAutoSync) {
                    SyncOutcome.NotLoggedIn
                } else {
                    SyncOutcome.Failed(
                        message = result.summary(),
                        retryable = false,
                    )
                }
            result.isTotalFailure -> SyncOutcome.Failed(
                message = result.summary(),
                retryable = result.hadRetryableFailure,
            )
            else -> SyncOutcome.Failed(result.summary(), retryable = result.hadRetryableFailure)
        }
    }

}

sealed class SyncOutcome {
    data object Success : SyncOutcome()

    data class PartialSuccess(
        val succeeded: Int,
        val failed: Int,
        val summary: String,
    ) : SyncOutcome()

    data object Skipped : SyncOutcome()
    data object NotLoggedIn : SyncOutcome()
    data object HealthUnavailable : SyncOutcome()
    /** Another [SyncCoordinator.run] is already in flight — do not start a second one. */
    data object AlreadyRunning : SyncOutcome()

    data class Failed(
        val message: String?,
        val retryable: Boolean = true,
        /** Set when the failure is health-platform quota exhaustion. */
        val quotaRetryAfterMs: Long? = null,
    ) : SyncOutcome()

    fun shouldRetryBackground(): Boolean = when (this) {
        is Failed -> retryable
        else -> false
    }

    fun toStatusCode(): String = when (this) {
        Success -> STATUS_SUCCESS
        is PartialSuccess -> STATUS_PARTIAL_SUCCESS
        Skipped -> STATUS_SKIPPED
        NotLoggedIn -> STATUS_NOT_LOGGED_IN
        HealthUnavailable -> STATUS_HEALTH_UNAVAILABLE
        AlreadyRunning -> STATUS_ALREADY_RUNNING
        is Failed -> STATUS_FAILED
    }

    companion object {
        const val STATUS_SUCCESS = "success"
        const val STATUS_PARTIAL_SUCCESS = "partial_success"
        const val STATUS_SKIPPED = "skipped"
        const val STATUS_NOT_LOGGED_IN = "not_logged_in"
        const val STATUS_HEALTH_UNAVAILABLE = "health_unavailable"
        const val STATUS_CANCELLED = "cancelled"
        const val STATUS_FAILED = "failed"
        const val STATUS_ALREADY_RUNNING = "already_running"
    }
}

/** A finished sync run and whether it was recorded as a background run. */
data class CompletedSync(
    val outcome: SyncOutcome,
    val recordAsBackground: Boolean,
)

/** Result of one history period: outcome plus records written in that window. */
data class HistoryPeriodResult(
    val outcome: SyncOutcome,
    val totalRecords: Int,
    /** A metric hit HTTP 429; the history engine waits and retries. */
    val rateLimited: Boolean = false,
    val retryAfterSeconds: Long? = null,
    /** Health quota exhausted; the history engine pauses and resumes. */
    val quotaRetryAfterMs: Long? = null,
)

/** runInternal result: outcome, records, and the typed 429 signal. */
private data class InternalRun(
    val outcome: SyncOutcome,
    val totalRecords: Int,
    val rateLimited: Boolean = false,
    val retryAfterSeconds: Long? = null,
    val authFailure: Boolean = false,
    val definitiveAuthFailure: Boolean = false,
    val boundAccountId: String? = null,
)
