package com.bettermifitness.sync.data

import com.bettermifitness.sync.data.secrets.SecretStore
import com.mifitness.miclient.auth.MiAuthException
import com.mifitness.miclient.auth.MiCredentials
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.CancellationException

/** Fallback used by session refresh when the saved passToken has been rejected. */
interface SilentReloginPort {
    /** Returns fresh credentials, or null when silent sign-in is unavailable or blocked. */
    suspend fun attempt(deviceId: String): MiCredentials?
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
 */
class SilentRelogin(
    private val secrets: SecretStore,
    private val state: ReloginStatePort,
    private val login: suspend (email: String, password: String, deviceId: String) -> MiCredentials,
    private val nowEpochSeconds: () -> Long = { Clock.System.now().epochSeconds },
) : SilentReloginPort {

    /** Called after a successful manual sign-in. Clears any earlier block. */
    suspend fun remember(email: String, password: String) {
        secrets.put(KEY_EMAIL, email)
        secrets.put(KEY_PASSWORD, password)
        state.reset()
    }

    /** Called on logout. Removes the saved password. */
    suspend fun forget() {
        secrets.remove(KEY_EMAIL)
        secrets.remove(KEY_PASSWORD)
        state.reset()
    }

    override suspend fun attempt(deviceId: String): MiCredentials? {
        if (state.isBlocked()) return null
        val now = nowEpochSeconds()
        val last = state.lastAttemptEpochSeconds()
        if (last != null && now - last in 0 until MIN_INTERVAL.inWholeSeconds) return null
        val email = secrets.get(KEY_EMAIL) ?: return null
        val password = secrets.get(KEY_PASSWORD) ?: return null
        if (deviceId.isBlank()) return null

        state.recordAttempt(now)
        return try {
            login(email, password, deviceId).takeIf { it.passToken.isNotBlank() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: MiAuthException) {
            // A challenge needs a person, and an InvalidCredential answer is a wrong password
            // or Xiaomi's "too many attempts" limit: stop until the user signs in again.
            if (e.kind == MiAuthException.Kind.NeedsVerification ||
                e.kind == MiAuthException.Kind.InvalidCredential
            ) {
                state.setBlocked(true)
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        val MIN_INTERVAL = 6.hours
        private const val KEY_EMAIL = "saved_login_email"
        private const val KEY_PASSWORD = "saved_login_password"
    }
}
