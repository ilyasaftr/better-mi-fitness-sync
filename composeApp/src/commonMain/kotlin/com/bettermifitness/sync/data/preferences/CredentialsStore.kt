package com.bettermifitness.sync.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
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
        dataStore.edit {
            if (it[LOGOUT_PENDING_KEY] == true) {
                it.removeCredentials()
                it.onPendingLogoutCleanup()
            }
            it.writeCredentials(credentials)
            it.remove(LOGOUT_PENDING_KEY)
        }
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
        dataStore.edit { preferences ->
            if (preferences[LOGOUT_PENDING_KEY] != true &&
                preferences[MI_USER_ID_KEY] == expected.userId &&
                preferences[PASS_TOKEN_KEY] == expected.passToken
            ) {
                preferences.writeCredentials(refreshed)
                saved = true
            }
        }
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

    private fun MutablePreferences.writeCredentials(credentials: MiCredentials) {
        // Every persist is either a fresh login or a completed passport refresh, i.e. the
        // moment Xiaomi last rotated our passToken. Stamped so the sync policy can roll
        // the session forward before the server retires the token we now hold.
        this[SESSION_REFRESHED_AT_KEY] = Clock.System.now().epochSeconds.toString()
        this[TOKEN_KEY] = credentials.serviceToken
        this[MI_USER_ID_KEY] = credentials.userId
        this[SSECURITY_KEY] = credentials.ssecurity
        this[PASS_TOKEN_KEY] = credentials.passToken
        // Device identity is stable across logins; never blank it from legacy creds.
        if (this[DEVICE_ID_KEY].isNullOrBlank() && credentials.deviceId.isNotBlank()) {
            this[DEVICE_ID_KEY] = credentials.deviceId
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

    private suspend fun resolveDeviceId(candidateDeviceId: String? = null): String =
        deviceIdMutex.withLock {
            val preferences = dataStore.data.first()
            val stored = preferences[DEVICE_ID_KEY]?.takeIf { it.isNotBlank() }
            val platformResolutionPending =
                stored != null && preferences[DEVICE_ID_PENDING_PLATFORM_KEY] == true
            if (stored != null && platformResolutionPending && preferences.hasRestorableSession()) {
                // Do not change the ID underneath a Xiaomi session; reconcile only safe copies.
                reconcileProvisionalDeviceIdForActiveSession(stored)
                return@withLock stored
            }
            if (stored != null && !platformResolutionPending) {
                // Existing IDs remain authoritative; this also restores legacy iOS IDs to Keychain.
                savePlatformDeviceIdBestEffort(stored)
                return@withLock stored
            }

            when (val platformResult = platformDeviceIdStore.loadStableDeviceId()) {
                is PlatformDeviceIdResult.Available -> {
                    val stable = platformResult.deviceId.takeIf { it.isNotBlank() }
                    if (stable != null) {
                        persistResolvedDeviceId(stable, platformResolutionPending = false)
                        stable
                    } else {
                        val fallback = stored
                            ?: candidateDeviceId?.takeIf { it.isNotBlank() }
                            ?: PassportAuthUtils.generateDeviceId()
                        persistAndMirrorFallback(fallback)
                        fallback
                    }
                }
                PlatformDeviceIdResult.Missing -> {
                    val fallback = stored
                        ?: candidateDeviceId?.takeIf { it.isNotBlank() }
                        ?: PassportAuthUtils.generateDeviceId()
                    persistAndMirrorFallback(fallback)
                    fallback
                }
                PlatformDeviceIdResult.Unavailable -> {
                    val fallback = stored
                        ?: candidateDeviceId?.takeIf { it.isNotBlank() }
                        ?: PassportAuthUtils.generateDeviceId()
                    // A temporary Keychain read error must not make this fallback authoritative:
                    // retry the platform on the next resolution before mirroring or replacing it.
                    persistResolvedDeviceId(fallback, platformResolutionPending = true)
                    fallback
                }
            }
        }

    private fun Preferences.hasRestorableSession(): Boolean =
        this[LOGOUT_PENDING_KEY] != true &&
            this[TOKEN_KEY]?.isNotBlank() == true &&
            this[MI_USER_ID_KEY]?.isNotBlank() == true &&
            this[SSECURITY_KEY]?.isNotBlank() == true

    private suspend fun reconcileProvisionalDeviceIdForActiveSession(deviceId: String) {
        val platformResult = try {
            platformDeviceIdStore.loadStableDeviceId()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        }
        when (platformResult) {
            is PlatformDeviceIdResult.Available -> {
                val stable = platformResult.deviceId.takeIf { it.isNotBlank() }
                when {
                    stable == deviceId ->
                        persistResolvedDeviceId(deviceId, platformResolutionPending = false)
                    stable == null -> persistAndMirrorFallback(deviceId)
                }
            }
            PlatformDeviceIdResult.Missing -> persistAndMirrorFallback(deviceId)
            PlatformDeviceIdResult.Unavailable -> Unit
        }
    }

    private suspend fun persistAndMirrorFallback(deviceId: String) {
        persistResolvedDeviceId(deviceId, platformResolutionPending = true)
        if (savePlatformDeviceIdBestEffort(deviceId)) {
            persistResolvedDeviceId(deviceId, platformResolutionPending = false)
        }
    }

    private suspend fun persistResolvedDeviceId(deviceId: String, platformResolutionPending: Boolean) {
        dataStore.edit { preferences ->
            preferences[DEVICE_ID_KEY] = deviceId
            if (platformResolutionPending) {
                preferences[DEVICE_ID_PENDING_PLATFORM_KEY] = true
            } else {
                preferences.remove(DEVICE_ID_PENDING_PLATFORM_KEY)
            }
        }
    }

    private suspend fun savePlatformDeviceIdBestEffort(deviceId: String): Boolean =
        try {
            platformDeviceIdStore.saveDeviceId(deviceId)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // DataStore remains usable; a later ensure retries the platform backfill.
            false
        }

    /** Mirrors established IDs and retries platform resolution for provisional fallbacks. */
    suspend fun backfillPlatformDeviceIdIfPresent() {
        val (stored, platformResolutionPending) = try {
            val preferences = dataStore.data.first()
            preferences[DEVICE_ID_KEY]?.takeIf { it.isNotBlank() } to
                (preferences[DEVICE_ID_PENDING_PLATFORM_KEY] == true)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        }
        if (stored == null) return
        if (platformResolutionPending) {
            try {
                resolveDeviceId()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return
            }
            return
        }
        savePlatformDeviceIdBestEffort(stored)
    }

    /** Current stored device identity, or empty when never generated. */
    override suspend fun loadDeviceId(): String = dataStore.data.first()[DEVICE_ID_KEY] ?: ""

    /** Uses a trusted browser ID only when neither DataStore nor the platform has an ID. */
    suspend fun restoreDeviceId(deviceId: String): String = resolveDeviceId(deviceId)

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
        private val DEVICE_ID_PENDING_PLATFORM_KEY =
            booleanPreferencesKey("device_id_pending_platform") // fallback is not yet confirmed on platform
        private val C_USER_ID_KEY = stringPreferencesKey("c_user_id")
        private val SESSION_REFRESHED_AT_KEY = stringPreferencesKey("session_refreshed_at")
        private val LOGOUT_PENDING_KEY = booleanPreferencesKey("logout_pending")
    }
}
