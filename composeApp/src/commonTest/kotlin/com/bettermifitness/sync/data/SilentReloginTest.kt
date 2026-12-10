package com.bettermifitness.sync.data

import com.bettermifitness.sync.data.secrets.SecretStore
import com.mifitness.miclient.auth.MiAuthException
import com.mifitness.miclient.auth.MiCredentials
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SilentReloginTest {

    private class MapSecretStore : SecretStore {
        val values = mutableMapOf<String, String>()
        var failPut = false
        var failRemove = false
        override suspend fun put(key: String, value: String) {
            if (failPut) throw IllegalStateException("secret store unavailable")
            values[key] = value
        }

        override suspend fun get(key: String): String? = values[key]
        override suspend fun remove(key: String) {
            if (failRemove) throw IllegalStateException("secret removal failed")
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
    fun forgetDeletionFailure_attemptSendsNothing() = runTest {
        val h = Harness(success)
        h.relogin.remember("user@example.com", "secret")
        h.secrets.failRemove = true
        assertFailsWith<IllegalStateException> { h.relogin.forget() }

        // The record is still readable, but logout revoked it: a refresh
        // that loaded the account earlier must not send the password now,
        // and the durable block survives a restart.
        assertNull(h.relogin.attempt("device-abc"))
        assertEquals(0, h.loginCalls)
        assertTrue(h.state.blocked)
    }

    @Test
    fun clockMovesBackwards_doesNotBypassCooldown() = runTest {
        val h = Harness(success)
        h.relogin.remember("user@example.com", "secret")
        h.relogin.attempt("device-abc")

        h.now -= 60 * 60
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
    fun remember_secretStoreFailure_neverThrowsAndLeavesNoPair() = runTest {
        val h = Harness(success)
        h.relogin.remember("old@example.com", "old-secret")

        // Saving the password is optional: a store failure must not abort the
        // manual sign-in, and must not leave the old pair (or half a new one)
        // for a later attempt to send.
        h.secrets.failPut = true
        h.relogin.remember("new@example.com", "new-secret")

        assertTrue(h.secrets.values.isEmpty())
        assertNull(h.relogin.attempt("device-abc"))
        assertEquals(0, h.loginCalls)
    }

    @Test
    fun remember_replacesPairAsOneRecord() = runTest {
        var seen: Pair<String, String>? = null
        val h = Harness { email, password, _ ->
            seen = email to password
            credentials()
        }
        h.relogin.remember("old@example.com", "old-secret")
        h.relogin.remember("new@example.com", "new-secret")

        assertEquals(1, h.secrets.values.size)
        assertTrue(h.relogin.attempt("device-abc") != null)
        assertEquals("new@example.com" to "new-secret", seen)
    }

    @Test
    fun forgetDuringAttempt_cancelsLoginAndDoesNotBlock() = runTest {
        val started = CompletableDeferred<Unit>()
        val h = Harness { _, _, _ ->
            started.complete(Unit)
            CompletableDeferred<MiCredentials>().await()
        }
        h.relogin.remember("user@example.com", "secret")

        val attempt = async { h.relogin.attempt("device-abc") }
        started.await()
        h.relogin.forget()

        assertNull(attempt.await())
        assertFalse(h.state.blocked)
        assertTrue(h.secrets.values.isEmpty())
        assertEquals(1, h.loginCalls)
    }

    @Test
    fun newSignInDuringAttempt_staleRefusalDoesNotBlockOrThrottleNewPair() = runTest {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var seen: Pair<String, String>? = null
        var first = true
        val h = Harness { email, password, _ ->
            if (first) {
                first = false
                started.complete(Unit)
                gate.await()
                throw MiAuthException("wrong password", kind = MiAuthException.Kind.InvalidCredential)
            }
            seen = email to password
            credentials()
        }
        h.relogin.remember("old@example.com", "old-secret")

        val attempt = async { h.relogin.attempt("device-abc") }
        started.await()
        // A manual sign-in replaces the pair while the old attempt is in flight.
        h.relogin.remember("new@example.com", "new-secret")
        gate.complete(Unit)

        assertNull(attempt.await())
        assertFalse(h.state.blocked)
        // The new pair is tried immediately: no stale block, no 6-hour throttle
        // left behind by the replaced attempt.
        assertTrue(h.relogin.attempt("device-abc") != null)
        assertEquals("new@example.com" to "new-secret", seen)
    }

    @Test
    fun forget_secretRemovalFailure_throws() = runTest {
        val h = Harness(success)
        h.relogin.remember("user@example.com", "secret")
        h.secrets.failRemove = true

        assertFailsWith<IllegalStateException> { h.relogin.forget() }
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
