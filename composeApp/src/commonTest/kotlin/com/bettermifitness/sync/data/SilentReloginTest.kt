package com.bettermifitness.sync.data

import com.bettermifitness.sync.data.secrets.SecretStore
import com.mifitness.miclient.auth.MiAuthException
import com.mifitness.miclient.auth.MiCredentials
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SilentReloginTest {

    private class MapSecretStore : SecretStore {
        val values = mutableMapOf<String, String>()
        override suspend fun put(key: String, value: String) {
            values[key] = value
        }

        override suspend fun get(key: String): String? = values[key]
        override suspend fun remove(key: String) {
            values.remove(key)
        }
    }

    private class MemoryState : ReloginStatePort {
        var last: Long? = null
        var blocked = false
        override suspend fun lastAttemptEpochSeconds(): Long? = last
        override suspend fun recordAttempt(epochSeconds: Long) {
            last = epochSeconds
        }

        override suspend fun isBlocked(): Boolean = blocked
        override suspend fun setBlocked(blocked: Boolean) {
            this.blocked = blocked
        }

        override suspend fun reset() {
            last = null
            blocked = false
        }
    }

    private class Harness(
        var behavior: suspend (String, String, String) -> MiCredentials,
    ) {
        val secrets = MapSecretStore()
        val state = MemoryState()
        var now = 1_000_000L
        var loginCalls = 0
        val relogin = SilentRelogin(
            secrets = secrets,
            state = state,
            login = { email, password, deviceId ->
                loginCalls++
                behavior(email, password, deviceId)
            },
            nowEpochSeconds = { now },
        )
    }

    private fun credentials(passToken: String = "pass-login") = MiCredentials(
        userId = "111",
        ssecurity = "ssecurity",
        serviceToken = "token-new",
        passToken = passToken,
        deviceId = "device-abc",
        region = "sg",
    )

    private val success: suspend (String, String, String) -> MiCredentials = { _, _, _ -> credentials() }

    @Test
    fun noSavedLogin_neverCallsXiaomi() = runTest {
        val h = Harness(success)

        assertNull(h.relogin.attempt("device-abc"))
        assertEquals(0, h.loginCalls)
    }

    @Test
    fun savedLogin_signsInAndRecordsAttempt() = runTest {
        val h = Harness(success)
        h.relogin.remember("user@example.com", "secret")

        val result = h.relogin.attempt("device-abc")

        assertEquals("pass-login", result?.passToken)
        assertEquals(1, h.loginCalls)
        assertEquals(h.now, h.state.last)
    }

    @Test
    fun withinSixHours_doesNotRetry() = runTest {
        val h = Harness(success)
        h.relogin.remember("user@example.com", "secret")
        h.relogin.attempt("device-abc")

        h.now += 60 * 60
        assertNull(h.relogin.attempt("device-abc"))
        assertEquals(1, h.loginCalls)
    }

    @Test
    fun afterSixHours_retries() = runTest {
        val h = Harness(success)
        h.relogin.remember("user@example.com", "secret")
        h.relogin.attempt("device-abc")

        h.now += 7 * 60 * 60
        assertTrue(h.relogin.attempt("device-abc") != null)
        assertEquals(2, h.loginCalls)
    }

    @Test
    fun wrongPassword_blocksUntilManualSignIn() = runTest {
        val h = Harness { _, _, _ ->
            throw MiAuthException("wrong password", kind = MiAuthException.Kind.InvalidCredential)
        }
        h.relogin.remember("user@example.com", "bad")

        assertNull(h.relogin.attempt("device-abc"))
        assertTrue(h.state.blocked)

        h.now += 24 * 60 * 60
        assertNull(h.relogin.attempt("device-abc"))
        assertEquals(1, h.loginCalls)

        // A new manual sign-in clears the block.
        h.behavior = success
        h.relogin.remember("user@example.com", "good")
        assertTrue(h.relogin.attempt("device-abc") != null)
        assertEquals(2, h.loginCalls)
    }

    @Test
    fun verificationChallenge_blocks() = runTest {
        val h = Harness { _, _, _ ->
            throw MiAuthException("needs code", kind = MiAuthException.Kind.NeedsVerification)
        }
        h.relogin.remember("user@example.com", "secret")

        assertNull(h.relogin.attempt("device-abc"))
        assertTrue(h.state.blocked)
    }

    @Test
    fun networkFailure_doesNotBlock() = runTest {
        var online = false
        val h = Harness { _, _, _ ->
            if (!online) throw IllegalStateException("offline")
            credentials()
        }
        h.relogin.remember("user@example.com", "secret")

        assertNull(h.relogin.attempt("device-abc"))
        assertTrue(!h.state.blocked)

        online = true
        h.now += 7 * 60 * 60
        assertTrue(h.relogin.attempt("device-abc") != null)
    }

    @Test
    fun emptyPassToken_isNotAUsableSession() = runTest {
        val h = Harness { _, _, _ -> credentials(passToken = "") }
        h.relogin.remember("user@example.com", "secret")

        assertNull(h.relogin.attempt("device-abc"))
    }

    @Test
    fun forget_removesPasswordAndBlocksFutureAttempts() = runTest {
        val h = Harness(success)
        h.relogin.remember("user@example.com", "secret")

        h.relogin.forget()

        assertNull(h.relogin.attempt("device-abc"))
        assertEquals(0, h.loginCalls)
        assertTrue(h.secrets.values.isEmpty())
    }
}
