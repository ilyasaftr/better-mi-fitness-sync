package com.bettermifitness.sync.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.bettermifitness.sync.data.SilentRelogin
import com.bettermifitness.sync.data.secrets.DirectAuthKeyStore
import com.bettermifitness.sync.directble.DirectActivityStore
import com.mifitness.miclient.auth.MiCredentials
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/**
 * Façade over [CredentialsStore] + [SyncPreferences] for call sites that need both
 * (logout). Prefer injecting the focused stores when possible (ISP).
 */
class TokenStore(
    private val dataStore: DataStore<Preferences>,
    val credentials: CredentialsStore = CredentialsStore(dataStore),
    val sync: SyncPreferences = SyncPreferences(dataStore),
    private val silentRelogin: SilentRelogin? = null,
    private val avatarStore: AvatarStore? = null,
    private val directAuthKeys: DirectAuthKeyStore? = null,
    private val directActivityStore: DirectActivityStore? = null,
) {
    val token: Flow<String?> get() = credentials.token
    val miUserId: Flow<String?> get() = credentials.miUserId
    val region: Flow<String?> get() = credentials.region

    val lastSyncTime: Flow<String?> get() = sync.lastSyncTime
    val lastBackgroundSyncTime: Flow<String?> get() = sync.lastBackgroundSyncTime
    val autoSync: Flow<Boolean> get() = sync.autoSync
    val enabledMetrics: Flow<Set<String>> get() = sync.enabledMetrics
    val syncRangeDays: Flow<Int> get() = sync.syncRangeDays

    suspend fun saveCredentials(c: MiCredentials) {
        val previousUserId = credentials.miUserId.first()
        if (credentials.hasPendingLogout() ||
            (previousUserId != null && previousUserId != c.userId)
        ) {
            directActivityStore?.clearAll()
            directAuthKeys?.clearAll()
        }
        credentials.saveCredentials(c) { with(sync) { removeSyncHistory() } }
    }

    suspend fun loadCredentials(): MiCredentials? = credentials.loadCredentials()

    suspend fun updateLastSync(timestamp: String) = sync.updateLastSync(timestamp)

    suspend fun updateLastBackgroundSync(timestamp: String) = sync.updateLastBackgroundSync(timestamp)

    suspend fun setAutoSync(enabled: Boolean) = sync.setAutoSync(enabled)

    suspend fun setMetricEnabled(key: String, enabled: Boolean) =
        sync.setMetricEnabled(key, enabled)

    suspend fun setSyncRangeDays(days: Int) = sync.setSyncRangeDays(days)

    /**
     * Logout / account change (issue #60).
     *
     * Removes only account data: credentials, region, and the previous
     * account's sync history. User settings (enabled metrics, sync range,
     * auto-sync) belong to the phone, not the account, and survive logout
     * and expired auth. The stable device identity also survives so the
     * next sign-in is recognized as the same trusted install instead of a
     * brand-new device (no repeat OTP).
     */
    /**
     * @return true when the account can no longer be restored — either the
     * removal committed, or the durable logout marker did and blocks restore
     * until the removal is retried on the next signed-out start. False only
     * when even the marker write failed and the stored session is still
     * usable; callers must not report logout as complete then.
     */
    suspend fun clear(): Boolean {
        try {
            credentials.markLogoutPending()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        }
        // The saved sign-in password belongs to the account being signed out:
        // remove it before the account removal commits, so an interrupted
        // logout cannot leave the password behind across restarts. If removal
        // fails, the orphaned secret is retried on the next signed-out start
        // (restoreAuth) and replaced or removed by the next manual sign-in.
        try {
            silentRelogin?.forget()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Retried via the signed-out start; see above.
        }
        try {
            directAuthKeys?.clearAll()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The signed-out bootstrap retries the encrypted index cleanup.
        }
        try {
            directActivityStore?.clearAll()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Keep the durable logout marker set until local activity is removed.
            return false
        }
        // One transaction: an interrupted logout can never leave the device
        // signed out but still holding the previous account's sync history.
        // If this write fails, the marker above keeps the retained
        // credentials unrestorable until the retry removes them.
        var attempts = 0
        while (true) {
            try {
                dataStore.edit { prefs ->
                    with(credentials) { prefs.removeCredentials() }
                    with(sync) { prefs.removeSyncHistory() }
                    avatarStore?.let { with(it) { prefs.removeAvatar() } }
                }
                break
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Marker blocks restoration; removal retried on signed-out
                // start. Retry here first so the retained-credentials
                // window stays as small as possible.
                if (++attempts >= 3) break
            }
        }
        return true
    }

    companion object {
        val ALL_METRIC_KEYS: Set<String> get() = SyncPreferences.ALL_METRIC_KEYS
    }
}
