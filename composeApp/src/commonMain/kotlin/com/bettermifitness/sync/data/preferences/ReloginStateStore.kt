package com.bettermifitness.sync.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.bettermifitness.sync.data.ReloginStatePort
import kotlinx.coroutines.flow.first

/** DataStore-backed silent re-login bookkeeping. The password itself lives in [SecretStore]. */
class ReloginStateStore(
    private val dataStore: DataStore<Preferences>,
) : ReloginStatePort {
    override suspend fun lastAttemptEpochSeconds(): Long? =
        dataStore.data.first()[LAST_ATTEMPT_KEY]?.toLongOrNull()

    override suspend fun recordAttempt(epochSeconds: Long) {
        dataStore.edit { it[LAST_ATTEMPT_KEY] = epochSeconds.toString() }
    }

    override suspend fun isBlocked(): Boolean = dataStore.data.first()[BLOCKED_KEY] == true

    override suspend fun setBlocked(blocked: Boolean) {
        dataStore.edit { it[BLOCKED_KEY] = blocked }
    }

    override suspend fun reset() {
        dataStore.edit {
            it.remove(LAST_ATTEMPT_KEY)
            it.remove(BLOCKED_KEY)
        }
    }

    companion object {
        private val LAST_ATTEMPT_KEY = stringPreferencesKey("silent_relogin_last_attempt")
        private val BLOCKED_KEY = booleanPreferencesKey("silent_relogin_blocked")
    }
}
