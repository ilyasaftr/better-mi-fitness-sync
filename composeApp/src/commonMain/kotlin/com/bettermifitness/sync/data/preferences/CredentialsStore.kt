package com.bettermifitness.sync.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.mifitness.miclient.auth.MiCredentials
import com.mifitness.miclient.auth.MiRegion
import com.mifitness.miclient.auth.PassportAuthUtils
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Persisted Mi Account credentials and session identity (SRP: auth storage only).
 */
class CredentialsStore(
    private val dataStore: DataStore<Preferences>,
    private val platformDeviceIdStore: PlatformDeviceIdStore = NoPlatformDeviceIdStore,
) : CredentialsPort {
    private val deviceIdMutex = Mutex()

    override val token: Flow<String?> = dataStore.data.map {
        if (it[LOGOUT_PENDING_KEY] == true) null else it[TOKEN_KEY]
    }

    val miUserId: Flow<String?> = dataStore.data.map {
        if (it[LOGOUT_PENDING_KEY] == true) null else it[MI_USER_ID_KEY]
    }

    /** Effective region used by the API client (after discovery or STS provisional). */
    val region: Flow<String?> = dataStore.data.map { prefs ->
        MiRegion.normalizeCode(prefs[REGION_KEY] ?: prefs[LOGIN_REGION_KEY])
    }

    val loginRegion: Flow<String?> = dataStore.data.map { it[LOGIN_REGION_KEY] }

    val regionDiscoverySource: Flow<String?> =
        dataStore.data.map { it[REGION_DISCOVERY_SOURCE_KEY] }

    val regionLatestEpoch: Flow<String?> =
        dataStore.data.map { it[REGION_LATEST_EPOCH_KEY] }

    override suspend fun saveCredentials(credentials: MiCredentials) =
        saveCredentials(credentials) {}

    /**
     * A fresh manual sign-in supersedes any pending logout. If one is
     * pending, its cleanup (previous account data + [onPendingLogoutCleanup],
     * i.e. sync history) finishes in the same edit, before the new
     * credentials land and the marker clears — the new account never
     * inherits the previous account's history. Phone settings and the
     * trusted device ID are preserved.
     */
    suspend fun saveCredentials(
        credentials: MiCredentials,
        onPendingLogoutCleanup: MutablePreferences.() -> Unit,
    ) {
        var deviceIdToMirror: String? = null
        dataStore.edit {
            if (it[LOGOUT_PENDING_KEY] == true) {
                it.removeCredentials()
                it.onPendingLogoutCleanup()
            }
            it.writeCredentials(credentials, promoteAuthenticatedDeviceId = true)
            it.remove(LOGOUT_PENDING_KEY)
            deviceIdToMirror = it[DEVICE_ID_KEY]
        }
        deviceIdToMirror?.let { savePlatformDeviceIdBestEffort(it) }
    }

    /**
     * Durable logout intent, written before anything is removed. While it is
     * set, stored credentials are invisible to restore/refresh, so a logout
     * whose removal write then fails still cannot resurrect the session; the
     * removal is retried on the next signed-out start.
     */
    suspend fun markLogoutPending() {
        dataStore.edit { it[LOGOUT_PENDING_KEY] = true }
    }

    /**
     * Atomic compare-and-save for session refresh: the check and the write
     * happen in one DataStore edit, so a logout or account switch that
     * lands while the passport call is in flight cannot be overwritten by
     * the refreshed credentials (issue #60).
     */
    override suspend fun saveCredentialsIfCurrent(
        expected: MiCredentials,
        refreshed: MiCredentials,
    ): Boolean {
        var saved = false
        var deviceIdToMirror: String? = null
        dataStore.edit { preferences ->
            if (preferences[LOGOUT_PENDING_KEY] != true &&
                preferences[MI_USER_ID_KEY] == expected.userId &&
                preferences[PASS_TOKEN_KEY] == expected.passToken
            ) {
                preferences.writeCredentials(refreshed, promoteAuthenticatedDeviceId = false)
                deviceIdToMirror = preferences[DEVICE_ID_KEY]
                saved = true
            }
        }
        if (saved) deviceIdToMirror?.let { savePlatformDeviceIdBestEffort(it) }
        return saved
    }

    override suspend fun savePassTokenIfCurrent(
        userId: String,
        expectedPassToken: String,
        passToken: String,
    ): Boolean {
        var saved = false
        dataStore.edit { preferences ->
            if (preferences[LOGOUT_PENDING_KEY] != true &&
                preferences[MI_USER_ID_KEY] == userId &&
                preferences[PASS_TOKEN_KEY] == expectedPassToken
            ) {
                preferences[PASS_TOKEN_KEY] = passToken
                saved = true
            }
        }
        return saved
    }

    private fun MutablePreferences.writeCredentials(
        credentials: MiCredentials,
        promoteAuthenticatedDeviceId: Boolean,
    ) {
        // Every persist is either a fresh login or a completed passport refresh, i.e. the
        // moment Xiaomi last rotated our passToken. Stamped so the sync policy can roll
        // the session forward before the server retires the token we now hold.
        this[SESSION_REFRESHED_AT_KEY] = Clock.System.now().epochSeconds.toString()
        this[TOKEN_KEY] = credentials.serviceToken
        this[MI_USER_ID_KEY] = credentials.userId
        this[SSECURITY_KEY] = credentials.ssecurity
        this[PASS_TOKEN_KEY] = credentials.passToken
        // Fresh auth promotes the exact ID Xiaomi accepted; refresh keeps the established ID.
        if (credentials.deviceId.isNotBlank() &&
            (promoteAuthenticatedDeviceId || this[DEVICE_ID_KEY].isNullOrBlank())
        ) {
            this[DEVICE_ID_KEY] = credentials.deviceId
        }
        if (!this[DEVICE_ID_KEY].isNullOrBlank()) {
            remove(DEVICE_ID_PENDING_AUTH_KEY)
        }
        if (credentials.cUserId.isNotBlank()) {
            this[C_USER_ID_KEY] = credentials.cUserId
        } else {
            remove(C_USER_ID_KEY)
        }

        val loginFromSts = MiRegion.normalizeCode(credentials.region)
        this[LOGIN_REGION_KEY] = loginFromSts
        // Provisional until discovery; keep existing discovered region if still signed-in refresh
        // with same tokens would re-run discovery on login only.
        if (this[REGION_KEY].isNullOrBlank()) {
            this[REGION_KEY] = loginFromSts
        }
        // Drop legacy manual mode key if present
        remove(REGION_MODE_KEY)
    }

    override suspend fun loadCredentials(): MiCredentials? {
        val prefs = dataStore.data.first()
        if (prefs[LOGOUT_PENDING_KEY] == true) return null
        val serviceToken = prefs[TOKEN_KEY] ?: return null
        val userId = prefs[MI_USER_ID_KEY] ?: return null
        val ssecurity = prefs[SSECURITY_KEY] ?: return null
        // passToken may be blank on legacy installs; still load for in-memory API until re-login.
        val passToken = prefs[PASS_TOKEN_KEY] ?: ""
        val deviceId = prefs[DEVICE_ID_KEY] ?: ""
        val cUserId = prefs[C_USER_ID_KEY] ?: ""
        val effective = MiRegion.normalizeCode(
            prefs[REGION_KEY] ?: prefs[LOGIN_REGION_KEY],
        )
        return MiCredentials(
            userId = userId,
            ssecurity = ssecurity,
            serviceToken = serviceToken,
            passToken = passToken,
            deviceId = deviceId,
            region = effective,
            cUserId = cUserId,
        )
    }

    override suspend fun lastSessionRefreshEpochSeconds(): Long? =
        dataStore.data.first()[SESSION_REFRESHED_AT_KEY]?.toLongOrNull()

    /**
     * Stable device identity Xiaomi uses to decide whether email+password needs OTP.
     * Generated once and reused for every login, OTP, browser URL, and refresh,
     * mirroring the official app's cached hashed device id. Never blank after return.
     */
    override suspend fun ensureDeviceId(): String = resolveDeviceId()

    private suspend fun resolveDeviceId(): String =
        deviceIdMutex.withLock {
            val preferences = dataStore.data.first()
            val stored = preferences[DEVICE_ID_KEY]?.takeIf { it.isNotBlank() }
            if (stored != null) {
                if (preferences[DEVICE_ID_PENDING_AUTH_KEY] == true) {
                    if (preferences.hasRestorableSession()) {
                        promoteStoredDeviceIdBestEffort(stored)
                    }
                    // Never re-resolve an ID already selected for an auth flow.
                    return@withLock stored
                }
                savePlatformDeviceIdBestEffort(stored)
                return@withLock stored
            }

            val platformDeviceId = when (val result = platformDeviceIdStore.loadStableDeviceId()) {
                is PlatformDeviceIdResult.Available -> result.deviceId.takeIf { it.isNotBlank() }
                PlatformDeviceIdResult.Missing,
                PlatformDeviceIdResult.Unavailable -> null
            }
            val deviceId = platformDeviceId ?: PassportAuthUtils.generateDeviceId()
            persistResolvedDeviceId(
                deviceId,
                authenticationPending = platformDeviceId == null,
            )
            deviceId
        }

    private fun Preferences.hasRestorableSession(): Boolean =
        this[LOGOUT_PENDING_KEY] != true &&
            this[TOKEN_KEY]?.isNotBlank() == true &&
            this[MI_USER_ID_KEY]?.isNotBlank() == true &&
            this[SSECURITY_KEY]?.isNotBlank() == true

    private suspend fun promoteStoredDeviceIdBestEffort(deviceId: String) {
        try {
            dataStore.edit { preferences ->
                if (preferences[DEVICE_ID_KEY] == deviceId && preferences.hasRestorableSession()) {
                    preferences.remove(DEVICE_ID_PENDING_AUTH_KEY)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The credentialed DataStore ID remains usable; retry promotion on a later restore.
        }
        savePlatformDeviceIdBestEffort(deviceId)
    }

    private suspend fun persistResolvedDeviceId(deviceId: String, authenticationPending: Boolean) {
        dataStore.edit { preferences ->
            preferences[DEVICE_ID_KEY] = deviceId
            if (authenticationPending) {
                preferences[DEVICE_ID_PENDING_AUTH_KEY] = true
            } else {
                preferences.remove(DEVICE_ID_PENDING_AUTH_KEY)
            }
        }
    }

    private suspend fun savePlatformDeviceIdBestEffort(deviceId: String) {
        try {
            platformDeviceIdStore.saveDeviceId(deviceId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // DataStore remains usable; a later ensure retries the platform backfill.
        }
    }

    /** Mirrors established IDs; selected fallbacks are promoted only with successful credentials. */
    suspend fun backfillPlatformDeviceIdIfPresent() {
        val preferences = try {
            dataStore.data.first()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        }
        val stored = preferences[DEVICE_ID_KEY]?.takeIf { it.isNotBlank() }
        if (stored == null) return
        if (preferences[DEVICE_ID_PENDING_AUTH_KEY] == true) {
            if (preferences.hasRestorableSession()) promoteStoredDeviceIdBestEffort(stored)
            return
        }
        savePlatformDeviceIdBestEffort(stored)
    }

    /** Current stored device identity, or empty when never generated. */
    override suspend fun loadDeviceId(): String = dataStore.data.first()[DEVICE_ID_KEY] ?: ""

    /**
     * Adopts the ID from Xiaomi's completed browser trust redirect, even when
     * it differs from the locally derived or previously stored ID. Persist it
     * as established (not pending auth) before password login because the
     * browser redirect is already the trust grant; OTP/captcha retries keep it.
     */
    suspend fun adoptBrowserTrustedDeviceId(deviceId: String) {
        require(deviceId.isNotBlank()) { "A browser-trusted device ID must not be blank." }
        deviceIdMutex.withLock {
            persistResolvedDeviceId(deviceId, authenticationPending = false)
            savePlatformDeviceIdBestEffort(deviceId)
        }
    }

    /**
     * Persist auto-discovery winner and metadata for Settings.
     */
    suspend fun setDiscoveredRegion(result: MiRegion.DiscoveryResult) {
        dataStore.edit { preferences ->
            preferences[REGION_KEY] = MiRegion.normalizeCode(result.region)
            preferences[REGION_DISCOVERY_SOURCE_KEY] = result.source.name
            if (result.latestEpochSec != null) {
                preferences[REGION_LATEST_EPOCH_KEY] = result.latestEpochSec.toString()
            } else {
                preferences.remove(REGION_LATEST_EPOCH_KEY)
            }
            preferences.remove(REGION_MODE_KEY)
        }
    }

    /**
     * Persistent manual-sync epoch (issue #71). Bumped in the same
     * DataStore transaction that removes credentials on logout, so a
     * queued tile/shortcut sync captured before logout can never run
     * after it, not even after a same-account re-login. Starts at 0
     * on installs that predate the key.
     */
    suspend fun manualSyncEpoch(): Long =
        dataStore.data.first()[MANUAL_SYNC_EPOCH_KEY] ?: 0L

    /**
     * Account + epoch from one DataStore snapshot, or null when no
     * session is stored (signed out, or logout is pending). Manual
     * sync enqueue captures this and rechecks it before queueing.
     */
    suspend fun manualSyncBinding(): ManualSyncBinding? {
        val prefs = dataStore.data.first()
        if (prefs[LOGOUT_PENDING_KEY] == true) return null
        val userId = prefs[MI_USER_ID_KEY]?.takeIf { it.isNotBlank() } ?: return null
        return ManualSyncBinding(userId, prefs[MANUAL_SYNC_EPOCH_KEY] ?: 0L)
    }

    /** Clears session credentials but keeps the stable device identity. */
    suspend fun clearCredentials() {
        dataStore.edit { it.removeCredentials() }
    }

    /**
     * Removes every credential key from [this] edit, keeping the stable
     * device identity. Lets logout remove credentials and sync history in
     * one DataStore transaction (issue #60).
     */
    internal fun MutablePreferences.removeCredentials() {
        // Same transaction as the credential removal: manual-sync
        // work queued for the outgoing session is stale from the
        // moment logout commits (issue #71).
        this[MANUAL_SYNC_EPOCH_KEY] = (this[MANUAL_SYNC_EPOCH_KEY] ?: 0L) + 1L
        remove(LOGOUT_PENDING_KEY)
        remove(TOKEN_KEY)
        remove(MI_USER_ID_KEY)
        remove(REGION_KEY)
        remove(REGION_MODE_KEY)
        remove(LOGIN_REGION_KEY)
        remove(REGION_DISCOVERY_SOURCE_KEY)
        remove(REGION_LATEST_EPOCH_KEY)
        remove(SSECURITY_KEY)
        remove(PASS_TOKEN_KEY)
        remove(C_USER_ID_KEY)
        remove(SESSION_REFRESHED_AT_KEY)
    }

    companion object {
        private val TOKEN_KEY = stringPreferencesKey("bearer_token")
        private val MI_USER_ID_KEY = stringPreferencesKey("mi_user_id")
        private val REGION_KEY = stringPreferencesKey("region")
        private val REGION_MODE_KEY = stringPreferencesKey("region_mode") // legacy
        private val LOGIN_REGION_KEY = stringPreferencesKey("login_region")
        private val REGION_DISCOVERY_SOURCE_KEY = stringPreferencesKey("region_discovery_source")
        private val REGION_LATEST_EPOCH_KEY = stringPreferencesKey("region_latest_epoch")
        private val SSECURITY_KEY = stringPreferencesKey("ssecurity")
        private val PASS_TOKEN_KEY = stringPreferencesKey("pass_token")
        private val DEVICE_ID_KEY = stringPreferencesKey("device_id")
        private val DEVICE_ID_PENDING_AUTH_KEY =
            booleanPreferencesKey("device_id_pending_platform") // persisted key retained for upgrades
        private val C_USER_ID_KEY = stringPreferencesKey("c_user_id")
        private val SESSION_REFRESHED_AT_KEY = stringPreferencesKey("session_refreshed_at")
        private val LOGOUT_PENDING_KEY = booleanPreferencesKey("logout_pending")
        private val MANUAL_SYNC_EPOCH_KEY = longPreferencesKey("manual_sync_epoch")
    }
}

/** Account a manual sync was queued for, plus the epoch it was queued under. */
data class ManualSyncBinding(
    val userId: String,
    val epoch: Long,
)

/**
 * Epoch guard for queued manual sync: work captured before a logout
 * (older epoch) or without an epoch at all (queued by a build that
 * predates it) must not run against the current session.
 */
fun isManualSyncEpochCurrent(capturedEpoch: Long?, currentEpoch: Long): Boolean =
    capturedEpoch != null && capturedEpoch == currentEpoch
