package com.bettermifitness.sync.data

import com.bettermifitness.sync.data.preferences.CredentialsPort
import com.mifitness.miclient.auth.MiAuthException
import com.mifitness.miclient.auth.MiCredentials
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Issue #60 follow-up: a refresh that was in flight during logout / account
 * switch must not resurrect the signed-out session — with auto-sync now
 * preserved across logout, a resurrected session would resume automatic
 * health imports without a sign-in.
 */
class MiSessionManagerRefreshTest {

    private class FakeCredentialsPort(
        initial: MiCredentials?,
    ) : CredentialsPort {
        var stored: MiCredentials? = initial
        override val token: Flow<String?> = MutableStateFlow(initial?.serviceToken)

        override suspend fun loadCredentials(): MiCredentials? = stored

        override suspend fun saveCredentials(credentials: MiCredentials) {
            stored = credentials
        }

        override suspend fun savePassTokenIfCurrent(
            userId: String,
            expectedPassToken: String,
            passToken: String,
        ): Boolean {
            val current = stored ?: return false
            if (current.userId != userId || current.passToken != expectedPassToken) return false
            stored = current.copy(passToken = passToken)
            return true
        }
    }

    private class FakeSilentRelogin(
        private val result: MiCredentials?,
        private val failure: Exception? = null,
    ) : SilentReloginPort {
        var calls = 0
        override suspend fun attempt(deviceId: String): MiCredentials? {
            calls++
            failure?.let { throw it }
            return result
        }
    }

    private fun creds(userId: String, passToken: String) = MiCredentials(
        userId = userId,
        ssecurity = "ssecurity-$userId",
        serviceToken = "token-$userId",
        passToken = passToken,
        deviceId = "device-abc",
        region = "sg",
        cUserId = "c-$userId",
    )

    private fun session() = MiSessionManager(
        credentialsStore = FakeCredentialsPort(null),
        refreshWithPassToken = { current, _ -> current },
    )

    @Test
    fun bindSession_logoutAndSameAccountRelogin_fenceTheOldBinding() {
        val session = session()
        // Nothing to bind while signed out.
        assertNull(session.bindSession(null))
        assertNull(session.bindSession("111"))

        session.activate(creds("111", "pass-1"))
        val bound = session.bindSession(null)!!
        assertEquals("111", bound.userId)
        assertTrue(session.isSessionCurrent(bound))
        // A run queued for another account cannot bind this session.
        assertNull(session.bindSession("222"))

        // Logout fences the binding...
        session.clear()
        assertFalse(session.isSessionCurrent(bound))

        // ...and a same-account re-login is a new generation, so the
        // pre-logout binding stays fenced while a fresh bind works.
        session.activate(creds("111", "pass-2"))
        assertFalse(session.isSessionCurrent(bound))
        val rebound = session.bindSession("111")!!
        assertTrue(session.isSessionCurrent(rebound))
    }

    @Test
    fun bindSession_sameAccountRefresh_keepsBindingCurrent() {
        val session = session()
        session.activate(creds("111", "pass-1"))
        val bound = session.bindSession("111")!!

        // Passport refresh / restore re-activates the same account:
        // a run bound before it must keep writing.
        session.activate(creds("111", "pass-2"))
        assertTrue(session.isSessionCurrent(bound))
    }

    @Test
    fun bindSession_accountSwitch_fencesTheOldBinding() {
        val session = session()
        session.activate(creds("111", "pass-1"))
        val bound = session.bindSession("111")!!

        session.activate(creds("222", "pass-other"))
        assertFalse(session.isSessionCurrent(bound))
        assertEquals("222", session.bindSession(null)?.userId)
    }

    @Test
    fun logClearsOnLogoutAndAccountSwitchButNotSameAccountRefresh() {
        var clears = 0
        val session = MiSessionManager(
            credentialsStore = FakeCredentialsPort(null),
            refreshWithPassToken = { current, _ -> current },
            clearLog = { clears++ },
        )
        // First sign-in and same-account re-activation keep the log.
        session.activate(creds("111", "pass-1"))
        session.activate(creds("111", "pass-2"))
        assertEquals(0, clears)
        // Account switch clears the previous account's lines.
        session.activate(creds("222", "pass-other"))
        assertEquals(1, clears)
        // Logout clears too.
        session.clear()
        assertEquals(2, clears)
    }

    @Test
    fun refresh_logoutDuringPassportCall_doesNotResurrectSession() = runTest {
        val port = FakeCredentialsPort(creds("111", "pass-1"))
        lateinit var session: MiSessionManager
        session = MiSessionManager(
            credentialsStore = port,
            refreshWithPassToken = { current, _ ->
                // Logout lands while the passport call is in flight.
                port.stored = null
                session.clear()
                current.copy(serviceToken = "token-new", passToken = "pass-2")
            },
        )
        session.activate(creds("111", "pass-1"))

        val result = session.refreshSessionDetailed()

        assertTrue(result is SessionRefreshResult.NeedsReLogin)
        assertNull(port.stored)
        assertFalse(session.isActive)
    }

    @Test
    fun refresh_accountSwitchDuringPassportCall_keepsNewAccount() = runTest {
        val port = FakeCredentialsPort(creds("111", "pass-1"))
        lateinit var session: MiSessionManager
        session = MiSessionManager(
            credentialsStore = port,
            refreshWithPassToken = { current, _ ->
                // Another account signs in while the passport call is in flight.
                port.stored = creds("222", "pass-other")
                session.activate(creds("222", "pass-other"))
                current.copy(serviceToken = "token-new", passToken = "pass-2")
            },
        )
        session.activate(creds("111", "pass-1"))

        val result = session.refreshSessionDetailed()

        assertTrue(result is SessionRefreshResult.NeedsReLogin)
        assertEquals("222", port.stored?.userId)
        assertEquals("pass-other", port.stored?.passToken)
    }

    @Test
    fun refresh_sessionTouchedDuringPassportCall_rejectsPublication() = runTest {
        val port = FakeCredentialsPort(creds("111", "pass-1"))
        lateinit var session: MiSessionManager
        session = MiSessionManager(
            credentialsStore = port,
            refreshWithPassToken = { current, _ ->
                // Logout + sign-in of the same account lands mid-refresh: the
                // generation moved, so the stale refresh must not publish.
                session.clear()
                session.activate(creds("111", "pass-1"))
                current.copy(serviceToken = "token-new", passToken = "pass-2")
            },
        )
        session.activate(creds("111", "pass-1"))

        val result = session.refreshSessionDetailed()

        assertTrue(result is SessionRefreshResult.NeedsReLogin)
    }

    @Test
    fun refresh_sameAccountActivationDuringPassportCall_succeeds() = runTest {
        val port = FakeCredentialsPort(creds("111", "pass-1"))
        lateinit var session: MiSessionManager
        session = MiSessionManager(
            credentialsStore = port,
            refreshWithPassToken = { current, _ ->
                session.activate(creds("111", "pass-1"))
                current.copy(serviceToken = "token-new", passToken = "pass-2")
            },
        )
        session.activate(creds("111", "pass-1"))

        val result = session.refreshSessionDetailed()

        assertTrue(result is SessionRefreshResult.Success)
    }

    @Test
    fun refresh_noInterference_savesAndActivates() = runTest {
        val port = FakeCredentialsPort(creds("111", "pass-1"))
        val session = MiSessionManager(
            credentialsStore = port,
            refreshWithPassToken = { current, _ ->
                current.copy(serviceToken = "token-new", passToken = "pass-2")
            },
        )

        val result = session.refreshSessionDetailed()

        assertEquals(SessionRefreshResult.Success, result)
        assertEquals("pass-2", port.stored?.passToken)
        assertTrue(session.isActive)
    }

    @Test
    fun rotatedPassToken_survivesLaterFailure() = runTest {
        val port = FakeCredentialsPort(creds("111", "pass-1"))
        val session = MiSessionManager(
            credentialsStore = port,
            refreshWithPassToken = { _, onRotated ->
                onRotated("pass-2")
                throw MiAuthException("STS down", kind = MiAuthException.Kind.StsFailed)
            },
        )

        val result = session.refreshSessionDetailed()

        assertTrue(result is SessionRefreshResult.TransientFailure)
        // The retired token is gone from the server, so the rotated one must be on disk.
        assertEquals("pass-2", port.stored?.passToken)
    }

    @Test
    fun rotatedPassTokenTwice_storesLatestValue() = runTest {
        val port = FakeCredentialsPort(creds("111", "pass-1"))
        val session = MiSessionManager(
            credentialsStore = port,
            refreshWithPassToken = { current, onRotated ->
                onRotated("pass-2")
                onRotated("pass-3")
                current.copy(serviceToken = "token-new", passToken = "pass-3")
            },
        )

        val result = session.refreshSessionDetailed()

        assertEquals(SessionRefreshResult.Success, result)
        assertEquals("pass-3", port.stored?.passToken)
    }

    @Test
    fun invalidPassToken_silentReloginRecovers() = runTest {
        val port = FakeCredentialsPort(creds("111", "pass-1"))
        val relogin = FakeSilentRelogin(creds("111", "pass-login"))
        val session = MiSessionManager(
            credentialsStore = port,
            refreshWithPassToken = { _, _ ->
                throw MiAuthException("rejected", kind = MiAuthException.Kind.InvalidCredential)
            },
            silentRelogin = relogin,
        )

        val result = session.refreshSessionDetailed()

        assertEquals(SessionRefreshResult.Success, result)
        assertEquals(1, relogin.calls)
        assertEquals("pass-login", port.stored?.passToken)
        assertTrue(session.isActive)
    }

    @Test
    fun invalidPassToken_reloginUnavailable_needsReLogin() = runTest {
        val port = FakeCredentialsPort(creds("111", "pass-1"))
        val relogin = FakeSilentRelogin(null)
        val session = MiSessionManager(
            credentialsStore = port,
            refreshWithPassToken = { _, _ ->
                throw MiAuthException("rejected", kind = MiAuthException.Kind.InvalidCredential)
            },
            silentRelogin = relogin,
        )

        val result = session.refreshSessionDetailed()

        assertTrue(result is SessionRefreshResult.NeedsReLogin)
        assertEquals(1, relogin.calls)
        assertEquals("pass-1", port.stored?.passToken)
    }

    @Test
    fun invalidPassToken_silentReloginFailure_isTransientFailure() = runTest {
        val port = FakeCredentialsPort(creds("111", "pass-1"))
        val relogin = FakeSilentRelogin(null, failure = IllegalStateException("bookkeeping write failed"))
        val session = MiSessionManager(
            credentialsStore = port,
            refreshWithPassToken = { _, _ ->
                throw MiAuthException("rejected", kind = MiAuthException.Kind.InvalidCredential)
            },
            silentRelogin = relogin,
        )

        // Recovery runs inside the refresh catch handler; its failure must
        // come back as a result, not escape refreshSessionDetailed().
        val result = session.refreshSessionDetailed()

        assertTrue(result is SessionRefreshResult.TransientFailure)
        assertEquals(1, relogin.calls)
    }

    @Test
    fun silentRelogin_forDifferentAccount_isRejected() = runTest {
        val port = FakeCredentialsPort(creds("111", "pass-1"))
        val session = MiSessionManager(
            credentialsStore = port,
            refreshWithPassToken = { _, _ ->
                throw MiAuthException("rejected", kind = MiAuthException.Kind.InvalidCredential)
            },
            silentRelogin = FakeSilentRelogin(creds("222", "pass-other")),
        )

        val result = session.refreshSessionDetailed()

        assertTrue(result is SessionRefreshResult.NeedsReLogin)
        assertEquals("111", port.stored?.userId)
    }

    @Test
    fun transientFailure_doesNotTriggerSilentRelogin() = runTest {
        val port = FakeCredentialsPort(creds("111", "pass-1"))
        val relogin = FakeSilentRelogin(creds("111", "pass-login"))
        val session = MiSessionManager(
            credentialsStore = port,
            refreshWithPassToken = { _, _ ->
                throw MiAuthException("STS down", kind = MiAuthException.Kind.StsFailed)
            },
            silentRelogin = relogin,
        )

        val result = session.refreshSessionDetailed()

        assertTrue(result is SessionRefreshResult.TransientFailure)
        assertEquals(0, relogin.calls)
    }
}
