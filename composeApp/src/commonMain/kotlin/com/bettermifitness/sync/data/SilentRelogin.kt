package com.bettermifitness.sync.data

import com.bettermifitness.sync.data.secrets.SecretStore
import com.mifitness.miclient.auth.MiAuthException
import com.mifitness.miclient.auth.MiCredentials
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Fallback used by session refresh when the saved passToken has been rejected. */
interface SilentReloginPort {
    /** Returns fresh credentials, or null when silent sign-in is unavailable or blocked. */
    suspend fun attempt(deviceId: String): MiCredentials?

    /**
     * [attempt] with the failure classified, so a transient network
     * failure during silent re-login is not reported as a dead session.
     */
    suspend fun attemptOutcome(deviceId: String): SilentReloginOutcome =
        attempt(deviceId)?.let { SilentReloginOutcome.Success(it) }
            ?: SilentReloginOutcome.Unavailable
}

/** Classified silent re-login result. */
sealed class SilentReloginOutcome {
    data class Success(val credentials: MiCredentials) : SilentReloginOutcome()

    /** No saved pair, blocked, revoked, or inside the attempt cooldown. */
    data object Unavailable : SilentReloginOutcome()

    /** Xiaomi refused the saved pair (wrong password or a challenge). */
    data object DefinitiveRefusal : SilentReloginOutcome()

    /** Network or server glitch; a later attempt may succeed. */
    data object TransientFailure : SilentReloginOutcome()
}

/** Persisted bookkeeping for silent re-login (not secret). */
interface ReloginStatePort {
    suspend fun lastAttemptEpochSeconds(): Long?
    suspend fun recordAttempt(epochSeconds: Long)
    suspend fun isBlocked(): Boolean
    suspend fun setBlocked(blocked: Boolean)
    suspend fun reset()
}

/**
 * Silent re-login: when Xiaomi rejects the saved passToken (code 70016), sign in again with the
 * password the user typed at their last manual sign-in.
 *
 * Guardrails, because password attempts can lock the account:
 * - Only runs for a password that was saved by a manual sign-in.
 * - Blocked after a definitive refusal (wrong password, too many attempts, or a challenge that
 *   needs a person). The block lifts only on the next manual sign-in.
 * - At most one attempt per [MIN_INTERVAL]; transient errors (network) just wait for the next try.
 *
 * The email+password pair is stored as one secret record, so an interrupted or failed write can
 * never leave a new email paired with a previous account's password. Every manual sign-in and
 * logout bumps [generation] and cancels an in-flight attempt: a request (or a refusal) belonging
 * to the previous sign-in must not send the old password after logout, and must not block or
 * throttle the credentials that replaced it.
 */
class SilentRelogin(
    private val secrets: SecretStore,
    private val state: ReloginStatePort,
    private val login: suspend (email: String, password: String, deviceId: String) -> MiCredentials,
    private val nowEpochSeconds: () -> Long = { Clock.System.now().epochSeconds },
) : SilentReloginPort {

    /** Serializes remember/forget against an attempt's bookkeeping (not its network call). */
    private val mutex = Mutex()
    private var generation = 0L
    private var activeLogin: Deferred<MiCredentials>? = null

    /**
     * Set by forget(), cleared by the next manual sign-in's remember().
     * Blocks attempts even when secret deletion failed and the record is
     * still readable, so a refresh that loaded the account before logout
     * cannot send the retained password after local revocation.
     */
    private var revoked = false

    private class SavedLogin(val email: String, val password: String)

    private class PreparedAttempt(
        val generation: Long,
        val email: String,
        val password: String,
    )

    /**
     * Called after a successful manual sign-in. Clears any earlier block.
     *
     * Best-effort: saving the password is optional, so a secret-store failure must never abort
     * the sign-in that just succeeded. On failure every saved key is removed, leaving no pair
     * that a later attempt could send.
     */
    suspend fun remember(email: String, password: String) {
        mutex.withLock {
            generation++
            activeLogin?.cancel()
            try {
                secrets.put(KEY_CREDENTIALS, encode(email, password))
                // Drop the split keys an earlier build may have written.
                secrets.remove(KEY_EMAIL)
                secrets.remove(KEY_PASSWORD)
                // Only a safely stored pair lifts the revocation; a failed
                // capture may leave the previous account's record readable.
                revoked = false
                resetStateQuietly()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                revoked = true
                removeAllQuietly()
                // Durable block too: the in-memory latch dies with the
                // process, a readable stale record must not outlive it.
                blockQuietly()
            }
        }
    }

    /**
     * Called on logout. Removes the saved password and verifies it is gone.
     *
     * Throws when removal fails or a value is still readable afterwards, so the caller knows
     * cleanup is still owed (it is retried on the next signed-out start).
     */
    suspend fun forget() {
        mutex.withLock {
            revoked = true
            generation++
            activeLogin?.cancel()
            var failure: Exception? = null
            for (key in ALL_KEYS) {
                try {
                    secrets.remove(key)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (failure == null) failure = e
                }
            }
            for (key in ALL_KEYS) {
                val remaining = try {
                    secrets.get(key)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (failure == null) failure = e
                    null
                }
                if (remaining != null && failure == null) {
                    failure = IllegalStateException("Saved sign-in secret could not be removed")
                }
            }
            if (failure == null) {
                try {
                    state.reset()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failure = e
                }
            }
            if (failure != null) {
                // A record may still be readable: block attempts durably so
                // a restart cannot send the previous account's password
                // against a successor session. remember() clears the block.
                blockQuietly()
            }
            failure?.let { throw it }
        }
    }

    override suspend fun attempt(deviceId: String): MiCredentials? =
        (attemptOutcome(deviceId) as? SilentReloginOutcome.Success)?.credentials

    override suspend fun attemptOutcome(deviceId: String): SilentReloginOutcome {
        if (deviceId.isBlank()) return SilentReloginOutcome.Unavailable
        val prepared = mutex.withLock {
            if (revoked) return SilentReloginOutcome.Unavailable
            if (state.isBlocked()) return SilentReloginOutcome.Unavailable
            val now = nowEpochSeconds()
            val last = state.lastAttemptEpochSeconds()
            // A wall clock that moved behind the recorded attempt must not
            // bypass the cooldown and allow an immediate password retry.
            if (last != null && now - last < MIN_INTERVAL.inWholeSeconds) {
                return SilentReloginOutcome.Unavailable
            }
            val saved = secrets.get(KEY_CREDENTIALS)?.let(::decode)
                ?: return SilentReloginOutcome.Unavailable
            state.recordAttempt(now)
            PreparedAttempt(generation, saved.email, saved.password)
        }

        return supervisorScope {
            // Lazy: the request must not start until it is registered as the active
            // login, so a logout or new sign-in landing first can stop it unsent.
            val deferred = async(start = CoroutineStart.LAZY) {
                login(prepared.email, prepared.password, deviceId)
            }
            val registered = mutex.withLock {
                if (generation == prepared.generation) {
                    activeLogin = deferred
                    true
                } else {
                    false
                }
            }
            if (!registered) {
                deferred.cancel()
                return@supervisorScope SilentReloginOutcome.Unavailable
            }
            deferred.start()
            try {
                val credentials = deferred.await()
                // A logout or new sign-in during the request owns the session now.
                when {
                    generation != prepared.generation ->
                        SilentReloginOutcome.Unavailable
                    credentials.passToken.isBlank() ->
                        SilentReloginOutcome.DefinitiveRefusal
                    else -> SilentReloginOutcome.Success(credentials)
                }
            } catch (e: CancellationException) {
                // Cancelled by remember/forget: the attempt simply no longer applies.
                if (generation != prepared.generation) {
                    SilentReloginOutcome.Unavailable
                } else {
                    throw e
                }
            } catch (e: MiAuthException) {
                // A challenge needs a person, and an InvalidCredential answer is a wrong password
                // or Xiaomi's "too many attempts" limit: stop until the user signs in again.
                // Only when this attempt still owns the saved credentials — a refusal for a
                // replaced pair must not block the new one.
                if (e.kind == MiAuthException.Kind.NeedsVerification ||
                    e.kind == MiAuthException.Kind.InvalidCredential
                ) {
                    mutex.withLock {
                        if (generation == prepared.generation) state.setBlocked(true)
                    }
                    SilentReloginOutcome.DefinitiveRefusal
                } else {
                    SilentReloginOutcome.TransientFailure
                }
            } catch (_: Exception) {
                SilentReloginOutcome.TransientFailure
            } finally {
                withContext(NonCancellable) {
                    mutex.withLock {
                        if (activeLogin === deferred) activeLogin = null
                    }
                }
            }
        }
    }

    private suspend fun removeAllQuietly() {
        for (key in ALL_KEYS) {
            try {
                secrets.remove(key)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Best-effort cleanup; the next remember/forget/startup retry removes the rest.
            }
        }
    }

    private suspend fun blockQuietly() {
        try {
            state.setBlocked(true)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // In-memory revocation still applies for this process.
        }
    }

    private suspend fun resetStateQuietly() {
        try {
            state.reset()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A stale block only disables silent re-login until the next manual sign-in;
            // it must not fail the sign-in that just succeeded.
        }
    }

    private fun encode(email: String, password: String): String =
        "${email.length}\n$email$password"

    private fun decode(value: String): SavedLogin? {
        val separator = value.indexOf('\n')
        if (separator <= 0) return null
        val emailLength = value.substring(0, separator).toIntOrNull() ?: return null
        val emailStart = separator + 1
        if (emailLength < 0 || emailStart + emailLength > value.length) return null
        val email = value.substring(emailStart, emailStart + emailLength)
        val password = value.substring(emailStart + emailLength)
        if (email.isBlank() || password.isBlank()) return null
        return SavedLogin(email, password)
    }

    companion object {
        val MIN_INTERVAL = 6.hours
        private const val KEY_CREDENTIALS = "saved_login_credentials"
        private const val KEY_EMAIL = "saved_login_email"
        private const val KEY_PASSWORD = "saved_login_password"
        private val ALL_KEYS = listOf(KEY_CREDENTIALS, KEY_EMAIL, KEY_PASSWORD)
    }
}
