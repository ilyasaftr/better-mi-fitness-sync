package com.bettermifitness.sync.data

import com.bettermifitness.sync.data.api.MiDirectApi
import com.bettermifitness.sync.data.preferences.CredentialsPort
import com.bettermifitness.sync.data.preferences.SyncSessionPort
import com.bettermifitness.sync.diagnostics.AppLog
import com.bettermifitness.sync.platform.SessionLock
import com.mifitness.miclient.api.MiDataClient
import com.mifitness.miclient.auth.MiAuthException
import com.bettermifitness.sync.notifications.NotificationPolicy
import com.bettermifitness.sync.notifications.notifyQuietly
import com.mifitness.miclient.auth.MiCredentials
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Holds the current Mi session (authenticated API client).
 * Can re-mint serviceToken via [refreshSession] using the stored passToken (APK force-refresh).
 */
class MiSessionManager(
    private val credentialsStore: CredentialsPort,
    private val refreshWithPassToken: suspend (MiCredentials, suspend (String) -> Unit) -> MiCredentials,
    private val silentRelogin: SilentReloginPort? = null,
    private val fetchAvatarIcon: suspend (MiCredentials, suspend (String) -> Unit) -> String? =
        { _, _ -> null },
    private val notifications: NotificationPolicy? = null,
    // Log lines can carry the previous account's sync state, so the
    // buffer and persisted ring clear on logout and account switch.
    private val clearLog: () -> Unit = { AppLog.clear() },
) : SyncSessionPort {
    private var dataClient: MiDataClient? = null
    private var directApi: MiDirectApi? = null
    private val refreshMutex = Mutex()

    /**
     * Bumped when the session identity changes: logout ([clear]), a
     * different account signing in, or any sign-in after logout (so a
     * same-account re-login is a new generation). A same-account
     * re-activation (passport refresh, restore) does not bump it, so
     * work bound to the session survives a refresh. A refresh captures
     * it before the passport call and must not publish its result if
     * logout or a new sign-in replaced the session meanwhile (#60);
     * a sync run binds it so its writes fence on logout (#71).
     */
    private var sessionGeneration = 0L
    private var activeUserId: String? = null

    /** Serializes activate/clear/refresh-publication (see [SessionLock]). */
    private val sessionLock = SessionLock()

    /** The active API client. Throws if not logged in. */
    val api: MiDirectApi
        get() = directApi ?: throw IllegalStateException("Not logged in — call activate() first")

    val isActive: Boolean get() = directApi != null

    override val activeUserIdOrNull: String?
        get() = sessionLock.withLock { activeUserId }

    /** API client bound to [userId], or null if that account is not active. */
    fun apiFor(userId: String): MiDirectApi? = sessionLock.withLock {
        if (activeUserId == userId) directApi else null
    }

    /**
     * Atomically captures the active account, its client, and the
     * session generation for one sync run (issue #71). [expectedUserId]
     * names the account the run was queued for; null binds whoever is
     * active now. Returns null when that account is not the active
     * session, so the caller skips instead of running unbound.
     */
    fun bindSession(expectedUserId: String?): BoundMiSession? = sessionLock.withLock {
        val userId = expectedUserId ?: activeUserId ?: return@withLock null
        if (activeUserId != userId) return@withLock null
        directApi?.let { BoundMiSession(userId, it, sessionGeneration) }
    }

    /**
     * True while [bound] is still the live session: same account and
     * same generation. Logout, an account switch, and a same-account
     * logout/sign-in cycle all make it false; a same-account refresh
     * keeps it true.
     */
    fun isSessionCurrent(bound: BoundMiSession): Boolean = sessionLock.withLock {
        activeUserId == bound.userId && sessionGeneration == bound.generation
    }

    /** Activates the session with fresh credentials (called after login). */
    fun activate(credentials: MiCredentials) {
        sessionLock.withLock { activateLocked(credentials) }
    }

    private fun activateLocked(credentials: MiCredentials) {
        // Same-account re-activation (restore/ensureActive) must not
        // invalidate an in-flight refresh; only clear() or a different
        // account signing in bumps the generation.
        if (activeUserId != null && activeUserId != credentials.userId) {
            clearLog()
        }
        if (activeUserId != credentials.userId) sessionGeneration++
        activeUserId = credentials.userId
        dataClient?.close()
        dataClient = MiDataClient(credentials)
        directApi = MiDirectApi(dataClient!!)
    }

    /** Clears the session (called on logout). */
    fun clear() {
        sessionLock.withLock {
            sessionGeneration++
            activeUserId = null
            dataClient?.close()
            dataClient = null
            directApi = null
            clearLog()
        }
    }

    /**
     * Ensures an in-memory session exists from persisted credentials.
     * @return false if there are no saved credentials
     */
    override suspend fun ensureActive(): Boolean {
        if (isActive) return true
        val generationAtStart = sessionLock.withLock { sessionGeneration }
        val creds = credentialsStore.loadCredentials() ?: return false
        if (creds.serviceToken.isBlank() || creds.userId.isBlank() || creds.ssecurity.isBlank()) {
            return false
        }
        // Logout / new sign-in during the load must not be undone by
        // activating credentials read before it.
        return sessionLock.withLock {
            when {
                isActive -> true
                sessionGeneration != generationAtStart -> false
                else -> {
                    activateLocked(creds)
                    true
                }
            }
        }
    }

    /**
     * Rebuilds the in-memory client from persisted credentials (e.g. after region change).
     * @return false if not signed in
     */
    suspend fun reloadFromStore(): Boolean = refreshMutex.withLock {
        var expectedUserId: String? = null
        repeat(3) {
            val generationAtStart = sessionLock.withLock { sessionGeneration }
            val creds = credentialsStore.loadCredentials() ?: return@withLock false
            // Logout / account replacement during a retry must not activate
            // a different account's credentials through this reload.
            if (expectedUserId != null && creds.userId != expectedUserId) return@withLock false
            expectedUserId = creds.userId
            val activated = sessionLock.withLock {
                if (sessionGeneration != generationAtStart) {
                    false
                } else {
                    activateLocked(creds)
                    true
                }
            }
            if (activated) return@withLock true
            // Same-session refresh published during the load; re-read the
            // stored credentials (with the discovered region) and retry.
        }
        false
    }

    /**
     * Mi Account avatar icon URL for the active account, or null. Serialized
     * with session refresh because the passportapi exchange rotates the
     * passToken; each rotation is persisted immediately.
     */
    suspend fun fetchAvatarIconUrl(): String? = refreshMutex.withLock {
        val current = credentialsStore.loadCredentials() ?: return@withLock null
        if (activeUserIdOrNull != current.userId) return@withLock null
        var storedPass = current.passToken
        fetchAvatarIcon(current) { rotated ->
            if (credentialsStore.savePassTokenIfCurrent(current.userId, storedPass, rotated)) {
                storedPass = rotated
            }
        }
    }

    /**
     * Uses passToken to obtain a new serviceToken, persists it, and re-activates the client.
     * Serialized so concurrent metric failures do not stampede passport (APK update lock).
     */
    suspend fun refreshSessionDetailed(): SessionRefreshResult {
        val userId = activeUserIdOrNull ?: credentialsStore.loadCredentials()?.userId
        val result = refreshSessionDetailedLocked()
        // Definitive death alerts once per episode; transient failures
        // and signed-out races never alert. Success resets the episode.
        when {
            result.isSuccess -> notifications.notifyQuietly { onSessionRestored() }
            result is SessionRefreshResult.NeedsVerification ->
                notifications.notifyQuietly { onSessionExpired(userId) }
            result is SessionRefreshResult.NeedsReLogin && result.definitive ->
                notifications.notifyQuietly { onSessionExpired(userId) }
            else -> Unit
        }
        return result
    }

    private suspend fun refreshSessionDetailedLocked(): SessionRefreshResult = refreshMutex.withLock {
        val current = credentialsStore.loadCredentials()
            ?: return@withLock SessionRefreshResult.NeedsReLogin("No saved credentials")
        if (current.passToken.isBlank()) {
            return@withLock SessionRefreshResult.NeedsReLogin(
                "No passToken saved — sign in again to stay connected across days",
                definitive = true,
            )
        }
        if (current.deviceId.isBlank()) {
            return@withLock SessionRefreshResult.NeedsReLogin(
                "No deviceId saved — sign in again",
                definitive = true,
            )
        }

        val generationAtStart = sessionGeneration
        // The passToken rotates during the refresh. Track the last value we stored so every
        // conditional save compares against what is actually on disk.
        var storedPass = current.passToken
        return@withLock try {
            val refreshed = refreshWithPassToken(current) { rotated ->
                if (credentialsStore.savePassTokenIfCurrent(current.userId, storedPass, rotated)) {
                    storedPass = rotated
                }
            }
            publish(current.copy(passToken = storedPass), refreshed, generationAtStart)
        } catch (e: MiAuthException) {
            when (e.kind) {
                MiAuthException.Kind.MissingPassToken,
                MiAuthException.Kind.InvalidCredential,
                -> silentReloginOrNeedsReLogin(current.copy(passToken = storedPass), generationAtStart, e)
                MiAuthException.Kind.MissingDeviceId,
                -> SessionRefreshResult.NeedsReLogin(
                    e.message ?: "Sign in again",
                    definitive = true,
                )
                MiAuthException.Kind.NeedsVerification ->
                    SessionRefreshResult.NeedsVerification(
                        reason = e.message ?: "Xiaomi requires re-verification",
                        notificationUrl = e.notificationUrl,
                    )
                MiAuthException.Kind.StsFailed,
                MiAuthException.Kind.Generic,
                -> SessionRefreshResult.TransientFailure(e.message ?: "Session refresh failed")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SessionRefreshResult.TransientFailure(
                e.message?.takeIf { it.isNotBlank() } ?: (e::class.simpleName ?: "Refresh error"),
            )
        }
    }

    /**
     * Persists [fresh] and activates it. Logout / account switch during the passport call wins:
     * never resurrect the signed-out session (issue #60). The conditional save is atomic against
     * the store clear, and the generation check stops re-activating the client after session.clear().
     */
    private suspend fun publish(
        expected: MiCredentials,
        fresh: MiCredentials,
        generationAtStart: Long,
    ): SessionRefreshResult {
        if (!credentialsStore.saveCredentialsIfCurrent(expected, fresh)) return signedOutDuringRefresh()
        val stored = credentialsStore.loadCredentials()
        // Generation check + activation are atomic with clear() and login activate():
        // if logout or a new sign-in landed at any point during the refresh, this result is
        // rejected instead of reactivating the signed-out account's client.
        val published = sessionLock.withLock {
            if (sessionGeneration != generationAtStart) {
                false
            } else {
                activateLocked(stored ?: fresh)
                true
            }
        }
        return if (published) SessionRefreshResult.Success else signedOutDuringRefresh()
    }

    /** Saved passToken was rejected: sign in again with the saved password, if one is allowed. */
    private suspend fun silentReloginOrNeedsReLogin(
        expected: MiCredentials,
        generationAtStart: Long,
        cause: MiAuthException,
    ): SessionRefreshResult = try {
        when (val outcome = silentRelogin?.attemptOutcome(expected.deviceId)
            ?: SilentReloginOutcome.Unavailable) {
            is SilentReloginOutcome.Success -> {
                val fresh = outcome.credentials
                if (fresh.userId != expected.userId) {
                    SessionRefreshResult.NeedsReLogin(
                        cause.message ?: "Sign in again",
                        definitive = true,
                    )
                } else {
                    publish(expected, fresh, generationAtStart)
                }
            }
            // A network glitch during silent re-login says nothing about
            // the session itself; report it as retryable, never as an
            // expired-session alert.
            SilentReloginOutcome.TransientFailure ->
                SessionRefreshResult.TransientFailure(
                    "Could not renew session — try again",
                )
            SilentReloginOutcome.Unavailable,
            SilentReloginOutcome.DefinitiveRefusal,
            -> SessionRefreshResult.NeedsReLogin(
                cause.message ?: "Sign in again",
                definitive = true,
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Recovery runs inside the refresh catch handler, so a failure here (for
        // example the attempt bookkeeping write) has no sibling handler to land
        // in. Report it as a refresh result instead of escaping the caller.
        SessionRefreshResult.TransientFailure(
            e.message?.takeIf { it.isNotBlank() } ?: (e::class.simpleName ?: "Refresh error"),
        )
    }

    private fun signedOutDuringRefresh() = SessionRefreshResult.NeedsReLogin(
        "Signed out while refreshing — sign in again",
    )

    /**
     * @return true if refresh succeeded
     */
    suspend fun refreshSession(): Boolean = refreshSessionDetailed().isSuccess

    /**
     * Keeps the passToken rotation chain alive on installs that rarely hit a 401.
     *
     * Xiaomi hands back a rotated passToken on every `serviceLogin` and retires the previous
     * one shortly after. Lazy 401-only refresh is enough while the app syncs often, but a
     * long-valid serviceToken means no refresh happens at all — and by the time one is needed
     * the stored passToken can already be dead (code 70016 → forced re-login).
     *
     * Runs at most once per [PROACTIVE_REFRESH_AFTER]. Failures are swallowed on purpose:
     * this is opportunistic, and the lazy path still reports real problems to the user.
     */
    override suspend fun refreshSessionIfStale() {
        val stale = isSessionStale(
            lastRefreshEpochSeconds = credentialsStore.lastSessionRefreshEpochSeconds(),
            nowEpochSeconds = Clock.System.now().epochSeconds,
        )
        if (!stale) return

        val current = credentialsStore.loadCredentials() ?: return
        if (current.passToken.isBlank() || current.deviceId.isBlank()) return

        refreshSessionDetailed()
    }

    companion object {
        /**
         * How long a session may go unrefreshed before we roll it forward.
         * Well inside Xiaomi's retirement window for a superseded passToken.
         */
        val PROACTIVE_REFRESH_AFTER: Duration = 1.days

        /**
         * Whether the passport session should be re-minted.
         *
         * A missing stamp counts as stale: credentials were stored by a build without the
         * key, so the rotation chain has never been exercised and should start now.
         * A stamp in the future means the device clock moved backwards — refresh instead of
         * waiting out a bogus interval that could outlive the passToken.
         */
        fun isSessionStale(
            lastRefreshEpochSeconds: Long?,
            nowEpochSeconds: Long,
            maxAge: Duration = PROACTIVE_REFRESH_AFTER,
        ): Boolean {
            val age = lastRefreshEpochSeconds?.let { nowEpochSeconds - it } ?: return true
            return age < 0 || age >= maxAge.inWholeSeconds
        }
    }
}

/**
 * One sync run's binding to the session it started under: the account,
 * the client captured at bind time, and the session generation.
 * Fetches may resolve a fresher same-account client after a refresh,
 * but writes fence on [MiSessionManager.isSessionCurrent] so a run
 * that outlives logout (or a same-account re-login) cannot land
 * Health writes, ingests, or uploads for the signed-out session.
 */
class BoundMiSession internal constructor(
    val userId: String,
    val api: MiDirectApi,
    internal val generation: Long,
)
