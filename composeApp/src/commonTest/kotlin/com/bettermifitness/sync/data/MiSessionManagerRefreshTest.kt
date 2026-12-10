package com.bettermifitness.sync.data

import com.bettermifitness.sync.data.preferences.CredentialsPort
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

    @Test
    fun refresh_logoutDuringPassportCall_doesNotResurrectSession() = runTest {
        val port = FakeCredentialsPort(creds("111", "pass-1"))
        lateinit var session: MiSessionManager
        session = MiSessionManager(port) { current ->
            // Logout lands while the passport call is in flight.
            port.stored = null
            session.clear()
            current.copy(serviceToken = "token-new", passToken = "pass-2")
        }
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
        session = MiSessionManager(port) { current ->
            // Another account signs in while the passport call is in flight.
            port.stored = creds("222", "pass-other")
            session.activate(creds("222", "pass-other"))
            current.copy(serviceToken = "token-new", passToken = "pass-2")
        }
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
        session = MiSessionManager(port) { current ->
            // Logout + sign-in of the same account lands mid-refresh: the
            // generation moved, so the stale refresh must not publish.
            session.clear()
            session.activate(creds("111", "pass-1"))
            current.copy(serviceToken = "token-new", passToken = "pass-2")
        }
        session.activate(creds("111", "pass-1"))

        val result = session.refreshSessionDetailed()

        assertTrue(result is SessionRefreshResult.NeedsReLogin)
    }

    @Test
    fun refresh_sameAccountActivationDuringPassportCall_succeeds() = runTest {
        val port = FakeCredentialsPort(creds("111", "pass-1"))
        lateinit var session: MiSessionManager
        session = MiSessionManager(port) { current ->
            session.activate(creds("111", "pass-1"))
            current.copy(serviceToken = "token-new", passToken = "pass-2")
        }
        session.activate(creds("111", "pass-1"))

        val result = session.refreshSessionDetailed()

        assertTrue(result is SessionRefreshResult.Success)
    }

    @Test
    fun refresh_noInterference_savesAndActivates() = runTest {
        val port = FakeCredentialsPort(creds("111", "pass-1"))
        val session = MiSessionManager(port) { current ->
            current.copy(serviceToken = "token-new", passToken = "pass-2")
        }

        val result = session.refreshSessionDetailed()

        assertEquals(SessionRefreshResult.Success, result)
        assertEquals("pass-2", port.stored?.passToken)
        assertTrue(session.isActive)
    }
}
