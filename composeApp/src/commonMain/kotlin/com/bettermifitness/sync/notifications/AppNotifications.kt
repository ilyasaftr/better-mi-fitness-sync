package com.bettermifitness.sync.notifications

import com.bettermifitness.sync.sync.SyncOutcome
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Local notifications the app may post. No success notifications, by design. */
enum class AppNotificationKind {
    SESSION_EXPIRED,
    SYNC_FAILED,
    ;

    /** Stable tap-routing destination shared by Android intents and iOS userInfo. */
    val destination: String
        get() = when (this) {
            SESSION_EXPIRED -> DESTINATION_LOGIN
            SYNC_FAILED -> DESTINATION_SYNC
        }

    companion object {
        const val DESTINATION_LOGIN = "login"
        const val DESTINATION_SYNC = "sync"
    }
}

/**
 * Platform presenter: posts one local notification if OS permission allows
 * it and the app is not already in the foreground (the in-app UI is the
 * report then). Returns false when nothing was shown, so the policy does
 * not mark an episode as notified and a later attempt can still alert.
 */
interface NotificationPresenter {
    suspend fun show(kind: AppNotificationKind): Boolean
}

/** Persisted notification bookkeeping (not secret). */
data class NotificationState(
    val enabled: Boolean = true,
    /** Account already alerted for the current session-expired episode. */
    val sessionExpiredNotifiedUserId: String? = null,
    val consecutiveAutoSyncFailures: Int = 0,
    /** First failure of the current streak; 0 when there is no streak. */
    val failureStreakStartedEpochSeconds: Long = 0L,
    val lastAutoSyncSuccessEpochSeconds: Long = 0L,
    val lastSyncFailureNotifiedEpochSeconds: Long = 0L,
)

interface NotificationStatePort {
    val notificationsEnabled: Flow<Boolean>
    suspend fun loadNotificationState(): NotificationState
    suspend fun saveNotificationState(state: NotificationState)
    suspend fun setNotificationsEnabled(enabled: Boolean)
}

/**
 * When local notifications fire. All decisions live here so Android and
 * iOS behave identically; platform code only presents.
 *
 * - Session expired: once per episode, only on definitive session death
 *   (callers classify; transient refresh failures never reach here). A
 *   successful login, session refresh, or sync resets the episode.
 * - Sync failure: repeated auto-sync failures only, never manual runs.
 *   Fires at [FAILURE_THRESHOLD] consecutive failures, or when a failure
 *   lands at least a day after the last auto-sync success (or after the
 *   streak itself is a day old, for sparse background schedules). At
 *   most once per day. Any successful sync resets the streak.
 */
class NotificationPolicy(
    private val store: NotificationStatePort,
    private val presenter: NotificationPresenter,
    private val nowEpochSeconds: () -> Long = { Clock.System.now().epochSeconds },
) {
    private val mutex = Mutex()

    /** Definitive session death for [userId]; alerts once per episode. */
    suspend fun onSessionExpired(userId: String?) {
        if (userId.isNullOrBlank()) return
        mutex.withLock {
            val state = store.loadNotificationState()
            if (!state.enabled) return
            if (state.sessionExpiredNotifiedUserId == userId) return
            if (presenter.show(AppNotificationKind.SESSION_EXPIRED)) {
                store.saveNotificationState(
                    state.copy(sessionExpiredNotifiedUserId = userId),
                )
            }
        }
    }

    /**
     * A successful login or session refresh: the next session death is a
     * new episode and may alert again.
     */
    suspend fun onSessionRestored() {
        mutex.withLock {
            val state = store.loadNotificationState()
            if (state.sessionExpiredNotifiedUserId != null) {
                store.saveNotificationState(
                    state.copy(sessionExpiredNotifiedUserId = null),
                )
            }
        }
    }

    /**
     * Records one finished sync run. [autoSync] is false for manual,
     * tile, and shortcut runs, which never alert. [authFailure] runs are
     * covered by the session-expired alert and never double-alert here.
     */
    suspend fun onSyncOutcome(
        outcome: SyncOutcome,
        autoSync: Boolean,
        authFailure: Boolean = false,
    ) {
        mutex.withLock {
            val state = store.loadNotificationState()
            val now = nowEpochSeconds()
            when (outcome) {
                SyncOutcome.Success, is SyncOutcome.PartialSuccess -> {
                    val cleared = state.copy(
                        sessionExpiredNotifiedUserId = null,
                        consecutiveAutoSyncFailures = 0,
                        failureStreakStartedEpochSeconds = 0L,
                        lastAutoSyncSuccessEpochSeconds =
                            if (autoSync) now else state.lastAutoSyncSuccessEpochSeconds,
                    )
                    if (cleared != state) store.saveNotificationState(cleared)
                }
                is SyncOutcome.Failed, SyncOutcome.HealthUnavailable -> {
                    if (!autoSync || authFailure) return
                    val streak = state.consecutiveAutoSyncFailures + 1
                    val streakStarted = if (state.consecutiveAutoSyncFailures == 0) {
                        now
                    } else {
                        state.failureStreakStartedEpochSeconds
                    }
                    var next = state.copy(
                        consecutiveAutoSyncFailures = streak,
                        failureStreakStartedEpochSeconds = streakStarted,
                    )
                    if (state.enabled && shouldAlertSyncFailure(next, now)) {
                        if (presenter.show(AppNotificationKind.SYNC_FAILED)) {
                            next = next.copy(lastSyncFailureNotifiedEpochSeconds = now)
                        }
                    }
                    store.saveNotificationState(next)
                }
                // Skipped / AlreadyRunning / NotLoggedIn ran no sync work
                // (or are the session-expired path): neither a failure
                // streak nor a success.
                else -> Unit
            }
        }
    }

    private fun shouldAlertSyncFailure(state: NotificationState, now: Long): Boolean {
        val lastNotified = state.lastSyncFailureNotifiedEpochSeconds
        if (lastNotified > 0L && now - lastNotified < DAY_SECONDS) return false
        if (state.consecutiveAutoSyncFailures >= FAILURE_THRESHOLD) return true
        val lastSuccess = state.lastAutoSyncSuccessEpochSeconds
        if (lastSuccess > 0L && now - lastSuccess >= DAY_SECONDS) return true
        val streakStarted = state.failureStreakStartedEpochSeconds
        return streakStarted > 0L && now - streakStarted >= DAY_SECONDS
    }

    companion object {
        const val FAILURE_THRESHOLD = 3
        const val DAY_SECONDS = 24L * 60L * 60L
    }
}

/**
 * Notification bookkeeping must never fail the sync or refresh that
 * triggered it; only cancellation propagates.
 */
internal suspend fun NotificationPolicy?.notifyQuietly(block: suspend NotificationPolicy.() -> Unit) {
    val policy = this ?: return
    try {
        policy.block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Best-effort alerting; the in-app status still reports the run.
    }
}
