package com.bettermifitness.sync.notifications

import com.bettermifitness.sync.sync.SyncOutcome
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class NotificationPolicyTest {

    private class FakeStore(
        initial: NotificationState = NotificationState(),
    ) : NotificationStatePort {
        var state: NotificationState = initial
        override val notificationsEnabled: Flow<Boolean> =
            MutableStateFlow(initial.enabled)

        override suspend fun loadNotificationState(): NotificationState = state

        override suspend fun saveNotificationState(state: NotificationState) {
            this.state = state
        }

        override suspend fun setNotificationsEnabled(enabled: Boolean) {
            state = state.copy(enabled = enabled)
        }
    }

    private class FakePresenter(var shown: Boolean = true) : NotificationPresenter {
        val kinds = mutableListOf<AppNotificationKind>()

        override suspend fun show(kind: AppNotificationKind): Boolean {
            if (shown) kinds += kind
            return shown
        }
    }

    private var now = 1_700_000_000L

    private fun policy(
        store: FakeStore = FakeStore(),
        presenter: FakePresenter = FakePresenter(),
    ): NotificationPolicy = NotificationPolicy(store, presenter) { now }

    @Test
    fun sessionExpired_alertsOncePerEpisode_andResetsOnRestore() = runTest {
        val presenter = FakePresenter()
        val policy = policy(presenter = presenter)

        policy.onSessionExpired("user-1")
        policy.onSessionExpired("user-1")
        assertEquals(listOf(AppNotificationKind.SESSION_EXPIRED), presenter.kinds)

        policy.onSessionRestored()
        policy.onSessionExpired("user-1")
        assertEquals(2, presenter.kinds.size)
    }

    @Test
    fun sessionExpired_disabledOrNotShown_doesNotMarkEpisode() = runTest {
        val presenter = FakePresenter(shown = false)
        val store = FakeStore()
        val policy = policy(store, presenter)

        policy.onSessionExpired("user-1")
        assertEquals(null, store.state.sessionExpiredNotifiedUserId)

        presenter.shown = true
        policy.onSessionExpired("user-1")
        assertEquals("user-1", store.state.sessionExpiredNotifiedUserId)

        val disabledPresenter = FakePresenter()
        val disabled = policy(
            FakeStore(NotificationState(enabled = false)),
            disabledPresenter,
        )
        disabled.onSessionExpired("user-1")
        assertEquals(emptyList(), disabledPresenter.kinds)
    }

    @Test
    fun syncFailure_alertsAtThreeConsecutiveAutoFailures_oncePerDay() = runTest {
        val presenter = FakePresenter()
        val policy = policy(presenter = presenter)
        val failed = SyncOutcome.Failed("network", retryable = true)

        policy.onSyncOutcome(failed, autoSync = true)
        policy.onSyncOutcome(failed, autoSync = true)
        assertEquals(emptyList(), presenter.kinds)

        policy.onSyncOutcome(failed, autoSync = true)
        assertEquals(listOf(AppNotificationKind.SYNC_FAILED), presenter.kinds)

        // More failures the same day do not re-alert.
        policy.onSyncOutcome(failed, autoSync = true)
        assertEquals(1, presenter.kinds.size)

        now += NotificationPolicy.DAY_SECONDS
        policy.onSyncOutcome(failed, autoSync = true)
        assertEquals(2, presenter.kinds.size)
    }

    @Test
    fun syncFailure_manualAndAuthFailuresNeverCount() = runTest {
        val presenter = FakePresenter()
        val store = FakeStore()
        val policy = policy(store, presenter)
        val failed = SyncOutcome.Failed("network", retryable = true)

        repeat(4) { policy.onSyncOutcome(failed, autoSync = false) }
        repeat(4) {
            policy.onSyncOutcome(failed, autoSync = true, authFailure = true)
        }
        assertEquals(0, store.state.consecutiveAutoSyncFailures)
        assertEquals(emptyList(), presenter.kinds)
    }

    @Test
    fun syncFailure_alertsWhenNoSuccessForADay() = runTest {
        val presenter = FakePresenter()
        val store = FakeStore(
            NotificationState(
                lastAutoSyncSuccessEpochSeconds =
                    now - NotificationPolicy.DAY_SECONDS,
            ),
        )
        val policy = policy(store, presenter)

        policy.onSyncOutcome(
            SyncOutcome.Failed("network", retryable = true),
            autoSync = true,
        )
        assertEquals(listOf(AppNotificationKind.SYNC_FAILED), presenter.kinds)
    }

    @Test
    fun syncSuccess_resetsStreakAndSessionEpisode() = runTest {
        val presenter = FakePresenter()
        val store = FakeStore()
        val policy = policy(store, presenter)
        val failed = SyncOutcome.Failed("network", retryable = true)

        policy.onSessionExpired("user-1")
        policy.onSyncOutcome(failed, autoSync = true)
        policy.onSyncOutcome(failed, autoSync = true)
        policy.onSyncOutcome(SyncOutcome.Success, autoSync = true)

        assertEquals(0, store.state.consecutiveAutoSyncFailures)
        assertEquals(null, store.state.sessionExpiredNotifiedUserId)
        assertEquals(now, store.state.lastAutoSyncSuccessEpochSeconds)

        policy.onSyncOutcome(failed, autoSync = true)
        policy.onSyncOutcome(failed, autoSync = true)
        assertEquals(
            listOf(AppNotificationKind.SESSION_EXPIRED),
            presenter.kinds,
        )
    }
}
