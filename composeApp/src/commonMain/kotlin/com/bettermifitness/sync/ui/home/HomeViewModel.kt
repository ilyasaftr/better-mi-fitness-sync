package com.bettermifitness.sync.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bettermifitness.sync.AutoSyncPlatform
import com.bettermifitness.sync.i18n.L10n
import com.bettermifitness.sync.data.MiSessionManager
import com.bettermifitness.sync.data.api.MeResponse
import com.bettermifitness.sync.data.preferences.AvatarStore
import com.bettermifitness.sync.data.preferences.SyncPreferences
import com.bettermifitness.sync.data.preferences.TokenStore
import com.bettermifitness.sync.data.preferences.UserPrefsSnapshot
import com.bettermifitness.sync.health.HealthAvailability
import com.bettermifitness.sync.health.HealthPermissionRequester
import com.bettermifitness.sync.health.HealthReadiness
import com.bettermifitness.sync.sync.CompletedSync
import com.bettermifitness.sync.sync.HistorySyncEngine
import com.bettermifitness.sync.sync.SyncCoordinator
import com.bettermifitness.sync.ui.HistoryUiState
import com.bettermifitness.sync.ui.toUiState
import com.bettermifitness.sync.sync.SyncOutcomeLabels
import com.bettermifitness.sync.ui.SyncMetric
import com.bettermifitness.sync.util.RelativeTime
import com.mifitness.miclient.api.MiApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsBytes
import kotlinx.coroutines.launch

data class HomeUiState(
    val profile: MeResponse? = null,
    /** Cached avatar image (base64), null falls back to the letter avatar. */
    val avatarImageBase64: String? = null,
    val profileError: String? = null,
    /** False until the first hot-snapshot emission — screens hold skeleton. */
    val prefsReady: Boolean = false,
    val lastSyncLabel: String = L10n.text(L10n.homeNever),
    val lastSyncStatusTitle: String = L10n.text(L10n.outcomeNotSynced),
    val lastSyncDetail: String = L10n.text(L10n.outcomeIdleDetail),
    val lastSyncIsError: Boolean = false,
    val lastSyncIsWarning: Boolean = false,
    val lastBackgroundLabel: String = L10n.text(L10n.homeNever),
    val lastBackgroundDetail: String = L10n.text(L10n.outcomeIdleDetail),
    val lastBackgroundIsError: Boolean = false,
    /** Empty until prefs load — do not assume all metrics on. */
    val enabledMetricsCount: Int = 0,
    val totalMetricsCount: Int = SyncMetric.entries.size,
    val rangeDays: Int = 7,
    val autoSync: Boolean = false,
    val canSync: Boolean = false,
    val isSyncing: Boolean = false,
    val healthServiceName: String = "",
    val healthReady: Boolean = true,
    val healthStatusTitle: String = "",
    val healthStatusDetail: String = "",
    val healthNeedsAction: Boolean = false,
    val healthWeightReadMissing: Boolean = false,
    val loggedOut: Boolean = false,
    val history: HistoryUiState = HistoryUiState(),
)

class HomeViewModel(
    private val session: MiSessionManager,
    private val tokenStore: TokenStore,
    private val healthAvailability: HealthAvailability,
    private val healthPermissions: HealthPermissionRequester,
    private val syncCoordinator: SyncCoordinator,
    private val avatarStore: AvatarStore,
    syncPreferences: SyncPreferences,
    private val historyEngine: HistorySyncEngine,
) : ViewModel() {
    /** Finished runs from any entry point, for transient Home feedback. */
    val completedOutcomes: SharedFlow<CompletedSync> = syncCoordinator.completedOutcomes

    /** Hot snapshot: single DataStore subscription, shared with all screens. */
    private val prefsSnapshot: StateFlow<UserPrefsSnapshot> = syncPreferences.snapshot

    private val profileState = MutableStateFlow<MeResponse?>(null)
    private val avatarState = MutableStateFlow<String?>(null)
    private val profileErrorState = MutableStateFlow<String?>(null)
    private val loggedOutState = MutableStateFlow(false)
    private val healthState = MutableStateFlow(
        HealthReadiness(
            available = true,
            permissionsGranted = true,
            serviceName = healthAvailability.healthServiceName(),
            hint = null,
        ),
    )

    private val lastSyncPrefs = combine(
        tokenStore.sync.lastSyncTime,
        tokenStore.sync.lastSyncStatus,
        tokenStore.sync.lastSyncMessage,
    ) { time, status, message ->
        Triple(time, status, message)
    }

    private val lastBgPrefs = combine(
        tokenStore.sync.lastBackgroundSyncTime,
        tokenStore.sync.lastBackgroundSyncStatus,
        tokenStore.sync.lastBackgroundSyncMessage,
    ) { time, status, message ->
        Triple(time, status, message)
    }

    /** Stable config from the hot snapshot; volatile status from outcome prefs. */
    private val prefs = combine(lastSyncPrefs, lastBgPrefs, prefsSnapshot) { lastSync, lastBg, snap ->
        PrefsSnapshot(
            ready = snap.ready,
            lastSync = lastSync.first,
            lastSyncStatus = lastSync.second,
            lastSyncMessage = lastSync.third,
            lastBg = lastBg.first,
            lastBgStatus = lastBg.second,
            lastBgMessage = lastBg.third,
            enabled = snap.enabledMetrics,
            rangeDays = snap.syncRangeDays,
            autoSync = snap.autoSync,
        )
    }

    val uiState: StateFlow<HomeUiState> = combine(
        combine(profileState, profileErrorState, prefs, loggedOutState, healthState) {
                profile, profileError, prefsSnap, loggedOut, health ->
            HomeUiState(
                profile = profile,
                profileError = profileError,
                prefsReady = prefsSnap.ready,
                lastSyncLabel = RelativeTime.format(prefsSnap.lastSync),
                lastSyncStatusTitle = SyncOutcomeLabels.title(prefsSnap.lastSyncStatus),
                lastSyncDetail = SyncOutcomeLabels.detail(
                    prefsSnap.lastSyncStatus,
                    prefsSnap.lastSyncMessage,
                ),
                lastSyncIsError = SyncOutcomeLabels.isError(prefsSnap.lastSyncStatus),
                lastSyncIsWarning = SyncOutcomeLabels.isWarning(prefsSnap.lastSyncStatus),
                lastBackgroundLabel = RelativeTime.format(prefsSnap.lastBg),
                lastBackgroundDetail = SyncOutcomeLabels.detail(
                    prefsSnap.lastBgStatus,
                    prefsSnap.lastBgMessage,
                ),
                lastBackgroundIsError = SyncOutcomeLabels.isError(prefsSnap.lastBgStatus),
                enabledMetricsCount = prefsSnap.enabled.size,
                totalMetricsCount = SyncMetric.entries.size,
                rangeDays = prefsSnap.rangeDays,
                autoSync = prefsSnap.autoSync,
                canSync = prefsSnap.enabled.isNotEmpty(),
                healthServiceName = health.serviceName,
                healthReady = health.isReady,
                healthStatusTitle = health.statusTitle,
                healthStatusDetail = health.statusDetail,
                healthNeedsAction = !health.isReady,
                healthWeightReadMissing = health.weightReadPermissionsMissing,
                loggedOut = loggedOut,
            )
        },
        syncCoordinator.isRunning,
        avatarState,
        historyEngine.state,
    ) { base, running, avatar, history ->
        base.copy(
            isSyncing = running,
            avatarImageBase64 = avatar,
            history = history.toUiState(),
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = HomeUiState(
            healthServiceName = healthAvailability.healthServiceName(),
            isSyncing = syncCoordinator.isRunning.value,
        ),
    )

    init {
        historyEngine.validateAccount()
        loadProfile()
        loadAvatar()
        refreshHealthReadiness()
    }

    fun loadProfile() {
        viewModelScope.launch {
            if (!session.isActive) {
                profileErrorState.value = L10n.text(L10n.homeSignedIn)
                return@launch
            }
            try {
                profileState.value = session.api.getMe()
                profileErrorState.value = null
            } catch (e: MiApiException.AuthExpired) {
                val refresh = session.refreshSessionDetailed()
                if (refresh.isSuccess) {
                    try {
                        profileState.value = session.api.getMe()
                        profileErrorState.value = null
                        return@launch
                    } catch (retry: Exception) {
                        profileErrorState.value = retry.message ?: L10n.text(L10n.homeSignedIn)
                        return@launch
                    }
                }
                profileErrorState.value = refresh.userMessage
            } catch (e: Exception) {
                profileErrorState.value = e.message ?: L10n.text(L10n.homeSignedIn)
            }
        }
    }

    /**
     * Avatar from cache first; the mi-img CDN is only requested when the
     * cached image is missing or older than a week. An empty icon or a
     * failed fetch is negative-cached for a day so accounts without an
     * avatar do not re-mint passport tokens on every launch. Any failure
     * keeps the letter avatar (or the stale cached image, if one exists).
     */
    fun loadAvatar() {
        viewModelScope.launch {
            val userId = session.activeUserIdOrNull ?: return@launch
            val now = kotlin.time.Clock.System.now().epochSeconds
            try {
                val cached = avatarStore.load()?.takeIf { it.userId == userId }
                if (cached != null) avatarState.value = cached.imageBase64
                if (cached != null && cached.isFresh(now)) return@launch
                val negative = avatarStore.loadNegative()?.takeIf { it.userId == userId }
                if (negative != null && negative.isFresh(now)) return@launch
                val iconUrl = session.fetchAvatarIconUrl()
                if (iconUrl == null) {
                    avatarStore.saveNegativeIfActive(userId, now) {
                        session.activeUserIdOrNull
                    }
                    return@launch
                }
                if (session.activeUserIdOrNull != userId) return@launch
                val bytes = downloadAvatar(iconUrl)
                if (bytes == null || !AvatarStore.isSupportedImage(bytes)) {
                    // Not an image (CDN error page, truncated body): never
                    // cache it as the avatar; retry tomorrow at earliest.
                    avatarStore.saveNegativeIfActive(userId, now) {
                        session.activeUserIdOrNull
                    }
                    return@launch
                }
                val encoded = kotlin.io.encoding.Base64.encode(bytes)
                // Re-check the account immediately before saving: a logout
                // or account switch during the download discards the image.
                val saved = avatarStore.saveIfActive(
                    AvatarStore.Cached(userId, iconUrl, encoded, now),
                ) { session.activeUserIdOrNull }
                if (saved && session.activeUserIdOrNull == userId) {
                    avatarState.value = encoded
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Letter avatar fallback; negative-cache so a persistently
                // failing fetch is retried at most daily.
                try {
                    avatarStore.saveNegativeIfActive(userId, now) {
                        session.activeUserIdOrNull
                    }
                } catch (_: Exception) {
                    // Best effort only; the letter avatar already shows.
                }
            }
        }
    }

    private suspend fun downloadAvatar(url: String): ByteArray? {
        val client = com.mifitness.miclient.createPlatformHttpClient()
        return try {
            val response = client.get(url)
            if (response.status.value !in 200..299) return null
            val bytes = response.bodyAsBytes()
            bytes.takeIf { it.isNotEmpty() && it.size <= MAX_AVATAR_BYTES }
        } finally {
            client.close()
        }
    }

    fun refreshHealthReadiness() {
        viewModelScope.launch {
            try {
                healthState.value = healthAvailability.readiness()
            } catch (_: Exception) {
                healthState.value = HealthReadiness(
                    available = false,
                    permissionsGranted = false,
                    serviceName = healthAvailability.healthServiceName(),
                    hint = L10n.text(L10n.healthStatusCheckFailed),
                )
            }
        }
    }

    /**
     * “Allow access”: show the Health permission sheet when possible;
     * if still not granted (or sheet won’t show again), open system Settings / Health Connect.
     */
    fun openHealthService() {
        viewModelScope.launch {
            try {
                healthPermissions.requestPermissions()
            } catch (_: Exception) {
                // User denied or request failed — fall through to Settings / HC.
            }
            if (!healthAvailability.hasWritePermissions()) {
                healthAvailability.openHealthService()
            }
            refreshHealthReadiness()
        }
    }

    /**
     * Starts a user foreground sync if none is running (single-flight).
     * Call when Home CTA is tapped, then navigate to Sync to observe progress.
     */
    fun startSyncIfIdle() {
        viewModelScope.launch {
            if (syncCoordinator.isRunning.value || historyEngine.isRunning) return@launch
            syncCoordinator.run(
                requestHealthPermissions = true,
                resetProgress = true,
                userInitiated = true,
            )
        }
    }

    fun logout() {
        historyEngine.stop()
        viewModelScope.launch {
            var committed = false
            try {
                committed = tokenStore.clear()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Treated as not committed below.
            } finally {
                // In-memory revocation never depends on store cleanup.
                session.clear()
            }
            if (committed) {
                AutoSyncPlatform.cancelManualSync()
                loggedOutState.value = true
            } else {
                // Stored credentials are still restorable: stay signed in
                // and let the user retry instead of reporting a logout
                // that a later restore would silently undo.
                profileErrorState.value = L10n.text(L10n.settingsLogOutFailed)
            }
        }
    }

    fun consumeLoggedOut() {
        loggedOutState.value = false
    }

    private data class PrefsSnapshot(
        val ready: Boolean,
        val lastSync: String?,
        val lastSyncStatus: String?,
        val lastSyncMessage: String?,
        val lastBg: String?,
        val lastBgStatus: String?,
        val lastBgMessage: String?,
        val enabled: Set<String>,
        val rangeDays: Int,
        val autoSync: Boolean,
    )
}

private const val MAX_AVATAR_BYTES = 512 * 1024
