package com.bettermifitness.sync.sync

import com.bettermifitness.sync.data.preferences.CredentialsPort
import com.bettermifitness.sync.data.preferences.SyncPreferencesPort
import com.bettermifitness.sync.data.preferences.SyncSessionPort
import com.bettermifitness.sync.data.repository.HealthSyncRunner
import com.bettermifitness.sync.data.repository.SyncProgress
import com.bettermifitness.sync.data.repository.SyncRunResult
import com.bettermifitness.sync.health.HealthAvailability
import com.bettermifitness.sync.health.HealthPermissionRequester
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex

/**
 * Shared sync policy for UI, background tasks, and Shortcuts.
 * Depends on ISP ports so unit tests inject fakes without DataStore / Health SDKs.
 *
 * **Single-flight:** only one [run] executes at a time. Concurrent callers get
 * [SyncOutcome.AlreadyRunning] immediately (no second Mi API / Health write storm).
 */
class SyncCoordinator(
    private val session: SyncSessionPort,
    private val credentials: CredentialsPort,
    private val syncPreferences: SyncPreferencesPort,
    private val healthAvailability: HealthAvailability,
    private val healthPermissions: HealthPermissionRequester,
    private val repository: HealthSyncRunner,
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

    /** Per-metric progress of the current/last run, from the runner. */
    val syncProgress: StateFlow<SyncProgress>
        get() = repository.syncProgress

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
            val outcome = runInternal(
                rangeDaysOverride = rangeDaysOverride,
                requireAutoSync = requireAutoSync,
                requestHealthPermissions = requestHealthPermissions,
                recordAsBackground = recordAsBackground,
                resetProgress = resetProgress,
                userInitiated = userInitiated,
                expectedUserId = expectedUserId,
            ).outcome
            // Do not clobber last sync prefs when we never started work.
            if (outcome !is SyncOutcome.AlreadyRunning) {
                recordOutcome(outcome, recordAsBackground)
                lastOutcome.value = outcome
                completedOutcomes.tryEmit(CompletedSync(outcome, recordAsBackground))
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
            return HistoryPeriodResult(
                outcome = internal.outcome,
                totalRecords = internal.totalRecords,
                rateLimited = internal.rateLimited,
                retryAfterSeconds = internal.retryAfterSeconds,
            )
        } finally {
            isRunning.value = false
            runMutex.unlock()
        }
    }

    /**
     * Older-data probe for entire-history termination; see HealthSyncRunner.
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
            // Same one-source gate as runInternal, checked under the lock
            // so a method switch while waiting cannot slip a cloud probe
            // into direct-Bluetooth mode.
            check(syncPreferences.syncMethod.first() == SyncMethod.MI_CLOUD) {
                "History sync requires the Mi Cloud sync method"
            }
            return repository.hasHistoryDataBefore(endEpochSeconds, enabled)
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
        // Method gate first: history periods go through the same
        // preflight as regular runs, so a DIRECT_BLE configuration
        // makes zero cloud requests from history too.
        preflightOutcome(userInitiated, requireAutoSync)?.let {
            return InternalRun(it, totalRecords = 0)
        }
        if (expectedUserId != null && session.activeUserIdOrNull != expectedUserId) {
            return InternalRun(SyncOutcome.Skipped, totalRecords = 0)
        }

        // Roll the passport session forward if it has gone stale, before the auto-sync
        // gate: even a run that ends up Skipped (background tick racing a disabled toggle)
        // keeps the passToken rotation chain alive for the next real sync. At most one
        // passport call per day; failures are swallowed here on purpose — the lazy 401
        // refresh inside the repository still owns error reporting.
        session.refreshSessionIfStale()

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
            if (resetProgress) repository.resetProgress()
            val now = Clock.System.now()
            val from = windowFromEpochSeconds
                ?.let { kotlin.time.Instant.fromEpochSeconds(it).toString() }
                ?: now.minus(days.days).toString()
            val to = windowToEpochSeconds
                ?.let { kotlin.time.Instant.fromEpochSeconds(it).toString() }
                ?: now.toString()
            val result = repository.syncAll(
                from = from,
                to = to,
                enabled = enabled,
                expectedUserId = expectedUserId,
                windowBound = windowBound,
            )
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
                )
            } else {
                mapRunResult(result, now.toString(), recordAsBackground, userInitiated, requireAutoSync)
            }
            InternalRun(
                outcome = outcome,
                totalRecords = result.totalRecords,
                rateLimited = result.hadRateLimitFailure,
                retryAfterSeconds = result.rateLimitRetryAfterSeconds,
            )
        } catch (e: CancellationException) {
            throw e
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
     * Method, login, and session gates that must pass before any cloud
     * work. Returns the outcome to stop with, or null to proceed.
     */
    private suspend fun preflightOutcome(
        userInitiated: Boolean,
        requireAutoSync: Boolean,
    ): SyncOutcome? {
        // Exactly one source per user: this coordinator is the Mi Cloud
        // ingest, so it must not run at all when direct Bluetooth is the
        // configured method. Checked before any token read or session
        // refresh so Bluetooth mode makes zero cloud requests. No silent
        // fallback in either direction.
        if (syncPreferences.syncMethod.first() != SyncMethod.MI_CLOUD) {
            return SyncOutcome.Skipped
        }
        val token = credentials.token.first()
        if (token.isNullOrEmpty() || !session.ensureActive()) {
            return notLoggedInOrSkipped(userInitiated, requireAutoSync)
        }
        return null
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
    ): SyncOutcome {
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

    private fun notLoggedInOrSkipped(userInitiated: Boolean, requireAutoSync: Boolean): SyncOutcome {
        return if (userInitiated && !requireAutoSync) {
            SyncOutcome.NotLoggedIn
        } else {
            SyncOutcome.Skipped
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
)

/** runInternal result: outcome, records, and the typed 429 signal. */
private data class InternalRun(
    val outcome: SyncOutcome,
    val totalRecords: Int,
    val rateLimited: Boolean = false,
    val retryAfterSeconds: Long? = null,
)
