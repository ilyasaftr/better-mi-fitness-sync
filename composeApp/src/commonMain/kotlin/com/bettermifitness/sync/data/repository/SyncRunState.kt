package com.bettermifitness.sync.data.repository

import com.bettermifitness.sync.data.SessionRefreshResult
import com.bettermifitness.sync.data.api.MiDirectApi
import com.bettermifitness.sync.sync.SyncMethod
import com.mifitness.miclient.api.MiApiException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Ingest counters for one sync run, for the sync-run log row. */
internal class RunLogContext(
    val id: String,
    val accountId: String,
    val method: SyncMethod,
    val startedAtSeconds: Long,
) {
    val mutex = Mutex()
    var inserted = 0
    var duplicates = 0
    var corrected = 0
    var written = 0
    var failed = 0
}

/**
 * Failure classification for one sync run: which metric failures were
 * terminal auth, rate-limit, or retryable, plus the last refresh
 * outcome that explains an auth failure to the user. Parallel metrics
 * record concurrently, so every field is guarded by [mutex]; readers
 * take a [Snapshot] once the run has finished fanning out.
 */
internal class RunFailureTracker {
    data class Snapshot(
        val retryableFlags: List<Boolean>,
        val authFailure: Boolean,
        val definitiveAuthFailure: Boolean,
        val rateLimitFailure: Boolean,
        val rateLimitRetryAfterSeconds: Long?,
    )

    private val mutex = Mutex()
    private var sawAuthFailure = false
    private var sawDefinitiveAuthFailure = false
    private var sawRateLimitFailure = false
    private var rateLimitRetryAfterSeconds: Long? = null
    private var lastRefreshUserMessage: String? = null
    private var lastRefreshRetryable: Boolean = false
    private val retryableFailures = mutableListOf<Boolean>()

    suspend fun snapshot(): Snapshot = mutex.withLock {
        Snapshot(
            retryableFlags = retryableFailures.toList(),
            authFailure = sawAuthFailure,
            definitiveAuthFailure = sawDefinitiveAuthFailure,
            rateLimitFailure = sawRateLimitFailure,
            rateLimitRetryAfterSeconds = rateLimitRetryAfterSeconds,
        )
    }

    /** A successful refresh clears any earlier refresh explanation. */
    suspend fun clearRefreshOutcome() {
        mutex.withLock {
            lastRefreshUserMessage = null
            lastRefreshRetryable = false
        }
    }

    /**
     * A 401 that survives a successful refresh: the renewed session is
     * still rejected, so the session is definitively dead.
     */
    suspend fun markDefinitiveAuthFailure() {
        mutex.withLock { sawDefinitiveAuthFailure = true }
    }

    suspend fun noteRefreshOutcome(refresh: SessionRefreshResult) {
        val message = if (refresh is SessionRefreshResult.NeedsVerification) {
            // Include verification URL so UI can open Xiaomi WebView directly,
            // matching Mi Fitness behavior where 70016 shows “Verify” link.
            val url = refresh.notificationUrl?.takeIf { it.isNotBlank() }
            if (url != null) "${refresh.reason} — Verify at: $url" else refresh.userMessage
        } else {
            refresh.userMessage
        }
        val retryable = refresh is SessionRefreshResult.TransientFailure
        val definitive = refresh is SessionRefreshResult.NeedsVerification ||
            (refresh is SessionRefreshResult.NeedsReLogin && refresh.definitive)
        mutex.withLock {
            lastRefreshUserMessage = message
            lastRefreshRetryable = retryable
            if (definitive) sawDefinitiveAuthFailure = true
        }
    }

    suspend fun recordFailure(e: Exception) {
        mutex.withLock {
            when (e) {
                is MiApiException.AuthExpired -> {
                    sawAuthFailure = true
                    retryableFailures += lastRefreshRetryable
                }
                is MiApiException.RateLimited -> {
                    sawRateLimitFailure = true
                    val retryAfter = e.retryAfterSeconds
                    if (retryAfter != null) {
                        rateLimitRetryAfterSeconds = maxOf(
                            rateLimitRetryAfterSeconds ?: 0L,
                            retryAfter,
                        )
                    }
                    retryableFailures += true
                }
                is MiApiException -> retryableFailures += e.isRetryable
                else -> retryableFailures += true
            }
        }
    }

    suspend fun friendlyMessage(e: Exception): String {
        val refreshMessage = mutex.withLock { lastRefreshUserMessage }
        return when (e) {
            is MiApiException.AuthExpired ->
                refreshMessage
                    ?: e.message?.takeIf { it.isNotBlank() }
                    ?: "Session expired — sign in again"
            is MiApiException.Network ->
                e.message?.takeIf { it.isNotBlank() } ?: "Network error"
            is MiApiException.RateLimited ->
                "Mi cloud rate limited — try again later"
            is MiApiException.Server ->
                e.message?.takeIf { it.isNotBlank() } ?: "Mi cloud error (${e.httpOrBusinessCode})"
            is MiApiException.Unexpected ->
                e.message?.takeIf { it.isNotBlank() } ?: "Unexpected Mi API error"
            else -> e.message ?: e::class.simpleName ?: "Unknown error"
        }
    }
}

/**
 * Runs a metric block, healing an expired session once per sync run.
 *
 * Every metric that observes [MiApiException.AuthExpired] joins the same
 * shared refresh: on success each of them retries exactly once against
 * the renewed session instead of only the first failure recovering while
 * the rest report auth errors. A non-success refresh rethrows the
 * original auth failure; cancellation is never converted or recorded.
 */
internal class AuthRetryExecutor(
    private val sharedRefresh: SharedAuthRefresh,
    private val failures: RunFailureTracker,
) {
    suspend fun execute(block: suspend () -> Int): Int {
        return try {
            block()
        } catch (e: MiApiException.AuthExpired) {
            // Do not mark sawAuthFailure yet: if refresh succeeds and the
            // retry fails for a retryable reason, the run must stay
            // retryable. recordFailure marks terminal auth failures.
            when (val refresh = sharedRefresh.refreshOnce()) {
                SessionRefreshResult.Success -> {
                    failures.clearRefreshOutcome()
                    try {
                        block()
                    } catch (retryError: MiApiException.AuthExpired) {
                        failures.markDefinitiveAuthFailure()
                        throw retryError
                    }
                }
                else -> {
                    failures.noteRefreshOutcome(refresh)
                    throw e
                }
            }
        }
    }
}

/**
 * Everything that belongs to one sync run and nothing else: the
 * dispatching [source], the bound account and its client, the shared
 * auth refresh, failure tracking, and the sync-run log counters. A fresh instance per run replaces the
 * mutable singleton fields the repository used to reset by hand, so a
 * contended or successor run can never observe another run's state.
 *
 * [api] resolves per access through [resolveApi] so a same-account
 * refresh (which replaces the client) is picked up by retries; on
 * account mismatch the resolver keeps the captured [boundApi] rather
 * than falling back to the successor account.
 */
internal class SyncRunState(
    val source: SyncMethod,
    val boundUserId: String?,
    val boundApi: MiDirectApi?,
    private val resolveApi: () -> MiDirectApi,
    sharedRefresh: SharedAuthRefresh,
    private val sessionCurrent: () -> Boolean = { true },
) {
    val api: MiDirectApi
        get() = resolveApi()

    /** True while the session this run bound to is still the live one. */
    val isSessionCurrent: Boolean
        get() = sessionCurrent()

    /**
     * Write fence (issue #71): throws [SessionChangedDuringSyncException]
     * when logout, an account switch, or a same-account re-login has
     * replaced the bound session, so the caller stops before storing,
     * writing, or uploading anything for the signed-out session.
     */
    fun requireSessionCurrent() {
        if (!isSessionCurrent) throw SessionChangedDuringSyncException()
    }

    val failures = RunFailureTracker()
    val authRetry = AuthRetryExecutor(sharedRefresh, failures)

    /** Set by the run owner only when the run has an account to log against. */
    var logContext: RunLogContext? = null
}

/**
 * The bound session ended mid-run (logout, account switch, or a
 * same-account re-login). A clean stop, not a metric failure: the
 * metric reports Skipped, records already ingested stay pending
 * under their account for the next same-account sign-in, and the
 * coordinator maps the run to Skipped without a last-sync stamp.
 */
internal class SessionChangedDuringSyncException :
    Exception("Account changed during sync")
