package com.bettermifitness.sync.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bettermifitness.sync.i18n.L10n
import com.bettermifitness.sync.AutoSyncPlatform
import com.bettermifitness.sync.DirectAutoSyncPlatform
import com.bettermifitness.sync.data.MiSessionManager
import com.bettermifitness.sync.data.preferences.DirectActivityAckPolicy
import com.bettermifitness.sync.data.preferences.SyncPreferences
import com.bettermifitness.sync.data.preferences.TokenStore
import com.bettermifitness.sync.data.secrets.DirectAuthKeyStore
import com.bettermifitness.sync.data.preferences.UserPrefsSnapshot
import com.bettermifitness.sync.directble.DirectBleActivityProtocolException
import com.bettermifitness.sync.directble.DirectAutoSyncRunner
import com.bettermifitness.sync.directble.DirectAutoSyncPolicy
import com.bettermifitness.sync.directble.DirectBleAuthenticationException
import com.bettermifitness.sync.directble.DirectBleConnector
import com.bettermifitness.sync.directble.DirectBleDeviceNotFoundException
import com.bettermifitness.sync.directble.DirectBleException
import com.bettermifitness.sync.directble.DirectBleProgress
import com.bettermifitness.sync.directble.DirectBleTarget
import com.bettermifitness.sync.directble.DirectBleTimeoutException
import com.bettermifitness.sync.health.HealthAvailability
import com.bettermifitness.sync.health.HealthPermissionRequester
import com.bettermifitness.sync.health.HealthReadiness
import com.bettermifitness.sync.health.HealthSampleWriter
import com.bettermifitness.sync.directble.MiWearActivityPreview
import com.bettermifitness.sync.directble.MiWearDirectHealthSyncer
import com.bettermifitness.sync.sync.SyncOutcomeLabels
import com.bettermifitness.sync.util.RelativeTime
import com.mifitness.miclient.api.MiPairedDevice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.time.Clock

data class SettingsUiState(
    /**
     * Real enabled set from DataStore once [prefsReady] is true.
     * Do **not** default to all-on — that flashes wrong toggles before prefs load.
     */
    val enabledMetrics: Set<String> = emptySet(),
    /** False until the first DataStore emission for metrics / range / auto-sync. */
    val prefsReady: Boolean = false,
    val rangeDays: Int = 7,
    val autoSync: Boolean = false,
    val dynamicColor: Boolean = false,
    val lastBackgroundSyncLabel: String = L10n.text(L10n.homeNever),
    val lastBackgroundStatusTitle: String = L10n.text(L10n.outcomeNotSynced),
    val lastBackgroundDetail: String = L10n.text(L10n.outcomeIdleDetail),
    val lastBackgroundIsError: Boolean = false,
    val lastSyncLabel: String = L10n.text(L10n.homeNever),
    val lastSyncStatusTitle: String = L10n.text(L10n.outcomeNotSynced),
    val lastSyncDetail: String = L10n.text(L10n.outcomeIdleDetail),
    val lastSyncIsError: Boolean = false,
    val lastSyncIsWarning: Boolean = false,
    val canTestBgRefresh: Boolean = false,
    val bgTestStatus: String? = null,
    val bgTestRunning: Boolean = false,
    val showShortcutsHelp: Boolean = false,
    val showBackgroundRefreshDetails: Boolean = true,
    val healthServiceName: String = "",
    val healthStatusTitle: String = "",
    val healthStatusDetail: String = "",
    val healthNeedsAction: Boolean = false,
    val loggedOut: Boolean = false,
    val logoutError: String? = null,
    val directDevices: List<DirectDeviceSummary> = emptyList(),
    val directDevicesLoading: Boolean = false,
    val directBusy: Boolean = false,
    val directStatusText: String = "",
    val directConnectedDeviceId: String? = null,
    val directBatteryLevel: Int? = null,
    val directError: String? = null,
    val directActivitySummary: String? = null,
    val directDebugLog: List<String> = emptyList(),
    val directHealthSyncStatus: String? = null,
    val directHealthSyncSummary: String? = null,
    val directAutoSyncEnabled: Boolean = false,
    val directAcknowledgementPolicy: DirectActivityAckPolicy = DirectActivityAckPolicy.NEVER,
    val directAcknowledgementPolicyKey: String = DirectActivityAckPolicy.NEVER.storageKey,
    val directSelectedDeviceId: String? = null,
    val directLastSyncLabel: String = L10n.text(L10n.homeNever),
    val directLastSyncStatus: String? = null,
    val directLastSyncSummary: String? = null,
    val directAutoSyncRunning: Boolean = false,
    val directAutoSyncProgress: String? = null,
    val directAutoSyncNextState: String = "",
)

data class DirectDeviceSummary(
    val deviceId: String,
    val name: String,
    val model: String,
)

internal fun SettingsUiState.withPreferences(snapshot: UserPrefsSnapshot): SettingsUiState = copy(
    enabledMetrics = snapshot.enabledMetrics,
    prefsReady = snapshot.ready,
    rangeDays = snapshot.syncRangeDays,
    autoSync = snapshot.autoSync,
    dynamicColor = snapshot.dynamicColor,
)

// One screen state aggregates account, cloud-sync, Health, and direct-BLE controls.
@Suppress("LargeClass")
class SettingsViewModel internal constructor(
    private val syncPreferences: SyncPreferences,
    private val healthAvailability: HealthAvailability,
    private val healthPermissions: HealthPermissionRequester,
    private val healthWriter: HealthSampleWriter,
    private val tokenStore: TokenStore,
    private val session: MiSessionManager,
    private val directAuthKeys: DirectAuthKeyStore,
    private val directBleConnector: DirectBleConnector,
    private val directAutoSyncRunner: DirectAutoSyncRunner,
) : ViewModel() {

    /** Hot snapshot: single DataStore subscription, shared with all screens. */
    private val prefsSnapshot: StateFlow<UserPrefsSnapshot> = syncPreferences.snapshot

    private val showShortcutsHelp = AutoSyncPlatform.supportsShortcutsHelp()
    private var directTargets: Map<String, DirectBleTarget> = emptyMap()
    private var directActivityPreview: MiWearActivityPreview? = null
    private var directConnectJob: Job? = null

    private val localState = MutableStateFlow(
        LocalSettingsState(
            canTestBgRefresh = AutoSyncPlatform.supportsOpportunisticRefreshTest(),
            loggedOut = false,
        ),
    )
    private val healthState = MutableStateFlow(
        HealthReadiness(
            available = true,
            permissionsGranted = true,
            serviceName = healthAvailability.healthServiceName(),
            hint = null,
        ),
    )

    private val lastSyncBundle = combine(
        syncPreferences.lastSyncTime,
        syncPreferences.lastSyncStatus,
        syncPreferences.lastSyncMessage,
    ) { t, s, m -> Triple(t, s, m) }

    private val lastBgBundle = combine(
        syncPreferences.lastBackgroundSyncTime,
        syncPreferences.lastBackgroundSyncStatus,
        syncPreferences.lastBackgroundSyncMessage,
    ) { t, s, m -> Triple(t, s, m) }

    private val configBundle = combine(
        prefsSnapshot,
    ) { snaps ->
        val snap = snaps[0]
        ConfigBundle(
            enabledMetrics = snap.enabledMetrics,
            rangeDays = snap.syncRangeDays,
            autoSync = snap.autoSync,
            dynamicColor = snap.dynamicColor,
        ) to snap.ready
    }

    private data class ConfigBundle(
        val enabledMetrics: Set<String>,
        val rangeDays: Int,
        val autoSync: Boolean,
        val dynamicColor: Boolean,
    )

    private val baseUiState = combine(
        configBundle,
        lastSyncBundle,
        lastBgBundle,
        localState,
        healthState,
    ) { config, lastSync, lastBg, local, health ->
        SettingsUiState(
            enabledMetrics = config.first.enabledMetrics,
            prefsReady = config.second,
            rangeDays = config.first.rangeDays,
            autoSync = config.first.autoSync,
            dynamicColor = config.first.dynamicColor,
            lastBackgroundSyncLabel = RelativeTime.format(lastBg.first),
            lastBackgroundStatusTitle = SyncOutcomeLabels.title(lastBg.second),
            lastBackgroundDetail = SyncOutcomeLabels.detail(lastBg.second, lastBg.third),
            lastBackgroundIsError = SyncOutcomeLabels.isError(lastBg.second),
            lastSyncLabel = RelativeTime.format(lastSync.first),
            lastSyncStatusTitle = SyncOutcomeLabels.title(lastSync.second),
            lastSyncDetail = SyncOutcomeLabels.detail(lastSync.second, lastSync.third),
            lastSyncIsError = SyncOutcomeLabels.isError(lastSync.second),
            lastSyncIsWarning = SyncOutcomeLabels.isWarning(lastSync.second),
            canTestBgRefresh = local.canTestBgRefresh,
            bgTestStatus = local.bgTestStatus,
            bgTestRunning = local.bgTestRunning,
            showShortcutsHelp = showShortcutsHelp,
            showBackgroundRefreshDetails = true,
            healthServiceName = health.serviceName,
            healthStatusTitle = health.statusTitle,
            healthStatusDetail = health.statusDetail,
            healthNeedsAction = !health.isReady,
            loggedOut = local.loggedOut,
            logoutError = local.logoutError,
            directDevices = local.directDevices,
            directDevicesLoading = local.directDevicesLoading,
            directBusy = local.directBusy,
            directStatusText = local.directStatusText,
            directConnectedDeviceId = local.directConnectedDeviceId,
            directBatteryLevel = local.directBatteryLevel,
            directError = local.directError,
            directActivitySummary = local.directActivitySummary,
            directDebugLog = local.directDebugLog,
            directHealthSyncStatus = local.directHealthSyncStatus,
            directHealthSyncSummary = local.directHealthSyncSummary,
        )
    }

    val uiState: StateFlow<SettingsUiState> = combine(
        baseUiState,
        syncPreferences.directAutoSyncSettings,
    ) { state, direct ->
        state.copy(
            directDebugLog = (direct.diagnosticLog + state.directDebugLog).takeLast(MAX_DIRECT_LOG_ENTRIES),
            directAutoSyncEnabled = direct.enabled,
            directAcknowledgementPolicy = direct.acknowledgementPolicy,
            directAcknowledgementPolicyKey = direct.acknowledgementPolicy.storageKey,
            directSelectedDeviceId = direct.selectedDeviceId,
            directLastSyncLabel = RelativeTime.format(direct.lastSyncTime),
            directLastSyncStatus = direct.lastSyncStatus,
            directLastSyncSummary = direct.lastSyncSummary,
            directAutoSyncRunning = direct.running,
            directAutoSyncProgress = direct.progress,
            directAutoSyncNextState = DirectAutoSyncPlatform.nextStateLabel(
                direct.enabled,
                direct.selectedDeviceId != null,
            ),
        )
    }.stateIn(
        scope = viewModelScope,
        // Eager so prefs load as soon as Settings opens (avoids all-on placeholder flash).
        started = SharingStarted.Eagerly,
        // Seed from the hot snapshot so the config cards render settled on
        // open instead of a loading card being replaced and pushing the
        // rest of the screen down. The placeholder only shows on a true
        // cold start, before the first DataStore emission.
        initialValue = SettingsUiState(
            lastSyncLabel = RelativeTime.format(prefsSnapshot.value.lastSyncTime),
            lastBackgroundSyncLabel = RelativeTime.format(prefsSnapshot.value.lastBackgroundSyncTime),
            canTestBgRefresh = localState.value.canTestBgRefresh,
            showShortcutsHelp = showShortcutsHelp,
            healthServiceName = healthAvailability.healthServiceName(),
            directStatusText = L10n.text(L10n.settingsDirectIdle),
        ).withPreferences(prefsSnapshot.value),
    )

    init {
        refreshHealth()
        refreshDirectDevices()
    }

    fun refreshDirectDevices() {
        if (localState.value.directDevicesLoading) return
        directActivityPreview = null
        localState.update {
            it.copy(
                directDevicesLoading = true,
                directError = null,
                directConnectedDeviceId = null,
                directBatteryLevel = null,
                directStatusText = L10n.text(L10n.settingsDirectIdle),
                directActivitySummary = null,
                directHealthSyncStatus = null,
                directHealthSyncSummary = null,
            )
        }
        viewModelScope.launch {
            try {
                if (!session.ensureActive()) {
                    directTargets = emptyMap()
                    localState.update {
                        it.copy(
                            directDevices = emptyList(),
                            directDevicesLoading = false,
                            directStatusText = L10n.text(L10n.settingsDirectIdle),
                        )
                    }
                    return@launch
                }
                val accountId = session.activeUserIdOrNull ?: return@launch
                val api = session.apiFor(accountId) ?: return@launch
                val devices = api.getPairedDevices()
                try {
                    if (session.activeUserIdOrNull != accountId) return@launch

                    val region = tokenStore.loadCredentials()
                        ?.takeIf { it.userId == accountId }
                        ?.region
                        ?.takeIf { it.length == 2 && it.all { character -> character.isLetter() } }
                        ?.uppercase()
                        ?: "CN"
                    val targets = devices.associate { device ->
                        device.deviceId to device.toDirectTarget(region)
                    }
                    devices.forEach { device ->
                        val authKey = device.copyAuthKey()
                        try {
                            directAuthKeys.put(accountId, device.deviceId, authKey) {
                                session.activeUserIdOrNull == accountId
                            }
                        } finally {
                            authKey.fill(0)
                        }
                    }
                    if (session.activeUserIdOrNull != accountId) return@launch
                    directTargets = targets
                    localState.update {
                        it.copy(
                            directDevices = devices.map { it.toSummary() },
                            directDevicesLoading = false,
                            directError = null,
                        )
                    }
                } finally {
                    devices.forEach { it.clearAuthKey() }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                directTargets = emptyMap()
                localState.update {
                    it.copy(
                        directDevices = emptyList(),
                        directDevicesLoading = false,
                        directError = L10n.text(L10n.settingsDirectLoadFailed),
                    )
                }
            } finally {
                if (localState.value.directDevicesLoading) {
                    localState.update { it.copy(directDevicesLoading = false) }
                }
            }
        }
    }

    fun connectDirectDevice(deviceId: String) {
        runDirectBleAction(deviceId, fetchActivity = false)
    }

    fun fetchDirectActivityData(deviceId: String) {
        runDirectBleAction(deviceId, fetchActivity = true)
    }

    fun syncDirectActivityToHealth() {
        if (localState.value.directBusy) return
        val preview = directActivityPreview ?: return
        localState.update {
            it.copy(
                directBusy = true,
                directError = null,
                directHealthSyncStatus = L10n.text(L10n.settingsDirectHealthSyncing),
                directHealthSyncSummary = null,
            )
        }
        appendDirectDebugLog("health sync requested manual=true background-auto-sync=separate-opt-in")
        directConnectJob = viewModelScope.launch {
            try {
                val enabledMetrics = uiState.value.enabledMetrics
                appendDirectDebugLog(
                    "health sync enabled-metrics=${enabledMetrics.sorted().joinToString().ifBlank { "none" }}",
                )
                if (enabledMetrics.isEmpty()) {
                    val result = MiWearDirectHealthSyncer(healthWriter).sync(
                        preview,
                        enabledMetrics,
                    ) { metric, index, total ->
                        val progress = "${L10n.text(L10n.settingsDirectHealthSyncing)} $metric ($index/$total)"
                        localState.update {
                            it.copy(
                                directStatusText = progress,
                                directHealthSyncStatus = progress,
                            )
                        }
                    }
                    result.summaryLines().forEach(::appendDirectDebugLog)
                    localState.update {
                        it.copy(
                            directStatusText = L10n.text(L10n.settingsDirectConnected),
                            directHealthSyncStatus = L10n.text(L10n.settingsDirectHealthSyncComplete),
                            directHealthSyncSummary = result.summaryText(),
                        )
                    }
                    return@launch
                }
                var readiness = healthAvailability.readiness()
                healthState.value = readiness
                if (!readiness.available) {
                    appendDirectDebugLog("health sync blocked code=health_service_unavailable")
                    localState.update { it.copy(directHealthSyncStatus = readiness.statusDetail) }
                    return@launch
                }
                if (!readiness.permissionsGranted) {
                    appendDirectDebugLog("health permissions requested for explicit direct sync")
                    healthPermissions.requestPermissions()
                    readiness = healthAvailability.readiness()
                    healthState.value = readiness
                }
                if (!readiness.isReady) {
                    appendDirectDebugLog("health sync blocked code=health_permissions_incomplete")
                    localState.update {
                        it.copy(directHealthSyncStatus = readiness.statusDetail)
                    }
                    return@launch
                }

                val result = MiWearDirectHealthSyncer(healthWriter).sync(
                    preview,
                    enabledMetrics,
                ) { metric, index, total ->
                    val progress = "${L10n.text(L10n.settingsDirectHealthSyncing)} $metric ($index/$total)"
                    localState.update {
                        it.copy(
                            directStatusText = progress,
                            directHealthSyncStatus = progress,
                        )
                    }
                }
                result.summaryLines().forEach(::appendDirectDebugLog)
                acknowledgeDirectActivityFiles(preview, result)
                localState.update {
                    it.copy(
                        directStatusText = L10n.text(L10n.settingsDirectConnected),
                        directHealthSyncStatus = L10n.text(
                            if (result.hasFailures) {
                                L10n.settingsDirectHealthSyncFailed
                            } else {
                                L10n.settingsDirectHealthSyncComplete
                            },
                        ),
                        directHealthSyncSummary = result.summaryText(),
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                appendDirectDebugLog("health sync failed code=health_writer_failure")
                localState.update {
                    it.copy(
                        directStatusText = L10n.text(L10n.settingsDirectConnected),
                        directHealthSyncStatus = L10n.text(L10n.settingsDirectHealthSyncFailed),
                        directHealthSyncSummary = "health-write failed before metric results were available",
                    )
                }
            } finally {
                directConnectJob = null
                if (localState.value.directBusy) {
                    localState.update { it.copy(directBusy = false) }
                }
            }
        }
    }

    fun setDirectAutoSync(enabled: Boolean) {
        if (localState.value.directBusy) return
        viewModelScope.launch {
            if (enabled) {
                val selected = syncPreferences.directAutoSyncSettings.value.selectedDeviceId
                if (selected == null) {
                    localState.update {
                        it.copy(directError = L10n.text(L10n.settingsDirectAutoSyncSelectDevice))
                    }
                    return@launch
                }
                val readiness = healthAvailability.readiness()
                healthState.value = readiness
                if (!readiness.isReady) {
                    localState.update { it.copy(directError = readiness.statusDetail) }
                    return@launch
                }
            }
            if (!enabled) directAutoSyncRunner.cancelActive()
            syncPreferences.setDirectAutoSync(enabled)
            DirectAutoSyncPlatform.configure(enabled)
            appendDirectDebugLog("direct auto-sync enabled=$enabled")
            if (enabled) {
                directAutoSyncRunner.run("settings-enabled", ignoreCooldown = true)
            }
        }
    }

    fun setDirectAcknowledgementPolicy(policy: DirectActivityAckPolicy) {
        viewModelScope.launch {
            syncPreferences.setDirectAcknowledgementPolicy(policy)
            appendDirectDebugLog("direct app-file-ack policy=${policy.storageKey}")
        }
    }

    fun setDirectAcknowledgementPolicyKey(policyKey: String) {
        setDirectAcknowledgementPolicy(
            DirectActivityAckPolicy.fromStorageKey(policyKey),
        )
    }

    private fun runDirectBleAction(deviceId: String, fetchActivity: Boolean) {
        if (localState.value.directBusy) return
        val target = directTargets[deviceId] ?: run {
            localState.update { it.copy(directError = L10n.text(L10n.settingsDirectLoadFailed)) }
            return
        }
        val accountId = session.activeUserIdOrNull ?: return
        directActivityPreview = null
        localState.update {
            it.copy(
                directBusy = true,
                directError = null,
                directBatteryLevel = if (fetchActivity) it.directBatteryLevel else null,
                directConnectedDeviceId = if (fetchActivity) it.directConnectedDeviceId else null,
                directActivitySummary = null,
                directDebugLog = if (fetchActivity) it.directDebugLog else emptyList(),
                directStatusText = L10n.text(L10n.settingsDirectSearching),
                directHealthSyncStatus = null,
                directHealthSyncSummary = null,
            )
        }
        appendDirectDebugLog(if (fetchActivity) "activity fetch requested" else "connection requested")
        directConnectJob = viewModelScope.launch {
            var authKey: ByteArray? = null
            try {
                syncPreferences.setSelectedDirectDevice(deviceId)
                if (session.activeUserIdOrNull != accountId) return@launch
                val key = directAuthKeys.get(accountId, deviceId)
                    ?: error("Missing saved wearable key")
                authKey = key
                val onProgress: (DirectBleProgress) -> Unit = { progress ->
                    localState.update { it.copy(directStatusText = progress.localizedStatus()) }
                }
                if (fetchActivity) {
                    val result = directBleConnector.connectAndFetchActivity(
                        target = target,
                        authKey = key,
                        onProgress = onProgress,
                        onLog = ::appendDirectDebugLog,
                        keepConnectionAlive =
                            syncPreferences.directAutoSyncSettings.value.enabled &&
                                DirectAutoSyncPlatform.shouldKeepConnectionAlive(),
                    )
                    if (session.activeUserIdOrNull != accountId) return@launch
                    directActivityPreview = result.preview
                    val previewText = result.preview.displayLines().joinToString("\n")
                    localState.update {
                        it.copy(
                            directBusy = false,
                            directStatusText = L10n.text(L10n.settingsDirectConnected),
                            directConnectedDeviceId = deviceId,
                            directBatteryLevel = result.batteryPercent,
                            directActivitySummary = previewText,
                        )
                    }
                } else {
                    val battery = directBleConnector.connectAndReadBattery(
                        target = target,
                        authKey = key,
                        onProgress = onProgress,
                        onLog = ::appendDirectDebugLog,
                        keepConnectionAlive =
                            syncPreferences.directAutoSyncSettings.value.enabled &&
                                DirectAutoSyncPlatform.shouldKeepConnectionAlive(),
                    )
                    if (session.activeUserIdOrNull != accountId) return@launch
                    localState.update {
                        it.copy(
                            directBusy = false,
                            directStatusText = L10n.text(L10n.settingsDirectConnected),
                            directConnectedDeviceId = deviceId,
                            directBatteryLevel = battery,
                        )
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                appendDirectDebugLog(safeDirectErrorLine(error))
                localState.update {
                    it.copy(
                        directBusy = false,
                        directStatusText = L10n.text(L10n.settingsDirectIdle),
                        directError = directErrorText(error),
                    )
                }
            } finally {
                authKey?.fill(0)
                directConnectJob = null
                if (localState.value.directBusy) {
                    localState.update { it.copy(directBusy = false) }
                }
            }
        }
    }

    private suspend fun acknowledgeDirectActivityFiles(
        preview: MiWearActivityPreview,
        result: com.bettermifitness.sync.directble.DirectHealthSyncResult,
    ) {
        val settings = syncPreferences.directAutoSyncSettings.value
        if (settings.acknowledgementPolicy != DirectActivityAckPolicy.AFTER_SUCCESSFUL_HEALTH_WRITE) {
            return
        }
        val fileIds = DirectAutoSyncPolicy.acknowledgementFileIds(
            preview = preview,
            result = result,
            nowEpochSeconds = Clock.System.now().epochSeconds,
        )
        if (fileIds.isEmpty()) {
            appendDirectDebugLog(
                "activity app-file-ack withheld reason=write-incomplete-or-unsupported-or-file-not-settled",
            )
            return
        }
        val deviceId = localState.value.directConnectedDeviceId
        val target = deviceId?.let(directTargets::get)
        val accountId = session.activeUserIdOrNull
        val authKey = if (deviceId != null && accountId != null) {
            directAuthKeys.get(accountId, deviceId)
        } else {
            null
        }
        if (target == null || authKey == null) {
            authKey?.fill(0)
            appendDirectDebugLog("activity app-file-ack withheld reason=paired-device-context-unavailable")
            return
        }
        try {
            directBleConnector.acknowledgeActivityFiles(
                target = target,
                authKey = authKey,
                fileIds = fileIds,
                onLog = ::appendDirectDebugLog,
                keepConnectionAlive =
                    settings.enabled && DirectAutoSyncPlatform.shouldKeepConnectionAlive(),
            )
            appendDirectDebugLog(
                "activity app-file-ack transport-delivered=${fileIds.size};band-deletion-unconfirmed",
            )
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            appendDirectDebugLog("activity app-file-ack failed code=acknowledgement_transport")
        } finally {
            authKey.fill(0)
        }
    }

    private fun appendDirectDebugLog(message: String) {
        val line = "${Clock.System.now()} ${message.take(MAX_DIRECT_LOG_MESSAGE_CHARS)}"
        localState.update { current ->
            current.copy(directDebugLog = (current.directDebugLog + line).takeLast(MAX_DIRECT_LOG_ENTRIES))
        }
    }

    private fun safeDirectErrorLine(error: Exception): String {
        val code = when (error) {
            is DirectBleActivityProtocolException -> error.code
            is DirectBleTimeoutException -> "timeout"
            is DirectBleDeviceNotFoundException -> "device_not_found"
            is DirectBleAuthenticationException -> "authentication_failed"
            is DirectBleException -> error.kind.name.lowercase()
            else -> "unexpected_error"
        }
        val diagnostics = (error as? DirectBleException)?.diagnostics
        return diagnostics?.let {
            "error code=$code stage=${it.stage} retrieved-connected=${it.retrievedConnectedCount} " +
                "scan-found=${it.scanFoundCount} central-state=${it.centralState} auth-step=${it.authStep}"
        } ?: "error code=$code"
    }

    private fun directErrorText(error: Exception): String {
        val message = when (error) {
            is DirectBleDeviceNotFoundException -> L10n.settingsDirectNotFound
            is DirectBleAuthenticationException -> L10n.settingsDirectAuthFailed
            is DirectBleTimeoutException -> L10n.settingsDirectTimeout
            else -> L10n.settingsDirectConnectFailed
        }
        val diagnostics = (error as? DirectBleException)?.diagnostics
        return diagnostics?.let {
            "${L10n.text(message)}\n${L10n.textFmt(
                L10n.settingsDirectDiagnostic,
                it.stage,
                it.retrievedConnectedCount,
                it.scanFoundCount,
                it.centralState,
                it.authStep,
                it.authResponseType?.let { type -> "$type/${it.authResponseSubtype ?: "unknown"}" } ?: "none",
            )}"
        } ?: L10n.text(message)
    }

    fun directBluetoothPermissionDenied() {
        appendDirectDebugLog("error code=bluetooth_permission_denied")
        localState.update { it.copy(directError = L10n.text(L10n.settingsDirectPermission)) }
    }

    fun refreshHealth() {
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

    fun openHealthService() {
        viewModelScope.launch {
            try {
                healthPermissions.requestPermissions()
            } catch (_: Exception) {
                // Denied / failed — open Settings or Health Connect below.
            }
            if (!healthAvailability.hasWritePermissions()) {
                healthAvailability.openHealthService()
            }
            refreshHealth()
        }
    }

    fun setMetricEnabled(key: String, enabled: Boolean) {
        viewModelScope.launch {
            syncPreferences.setMetricEnabled(key, enabled)
        }
    }

    fun setSyncRangeDays(days: Int) {
        viewModelScope.launch {
            syncPreferences.setSyncRangeDays(days)
        }
    }

    fun setDynamicColor(enabled: Boolean) {
        viewModelScope.launch {
            syncPreferences.setDynamicColor(enabled)
        }
    }

    fun setAutoSync(enabled: Boolean) {
        viewModelScope.launch {
            syncPreferences.setAutoSync(enabled)
            if (enabled) {
                AutoSyncPlatform.scheduleBackgroundRefresh()
            } else {
                AutoSyncPlatform.cancelBackgroundRefresh()
                // Staying logged in must not depend on the data-sync toggle.
                AutoSyncPlatform.scheduleSessionRefresh()
            }
        }
    }

    fun runBackgroundRefreshTest() {
        if (localState.value.bgTestRunning) return
        if (!uiState.value.autoSync) return

        localState.update {
            it.copy(bgTestRunning = true, bgTestStatus = L10n.text(L10n.settingsRunningRefresh))
        }
        AutoSyncPlatform.runOpportunisticRefreshTest { status ->
            viewModelScope.launch {
                localState.update {
                    it.copy(
                        bgTestRunning = false,
                        bgTestStatus = mapBgTestStatus(status),
                    )
                }
            }
        }
    }

    fun logout() {
        directAutoSyncRunner.cancelActive()
        DirectAutoSyncPlatform.configure(false)
        viewModelScope.launch {
            directConnectJob?.cancel()
            directConnectJob = null
            syncPreferences.setDirectAutoSync(false)
            directActivityPreview = null
            session.clear()
            directTargets = emptyMap()
            localState.update {
                it.copy(
                    directDevices = emptyList(),
                    directDevicesLoading = false,
                    directBusy = false,
                    directConnectedDeviceId = null,
                    directBatteryLevel = null,
                    directError = null,
                    directStatusText = L10n.text(L10n.settingsDirectIdle),
                    directActivitySummary = null,
                    directDebugLog = emptyList(),
                    directHealthSyncStatus = null,
                    directHealthSyncSummary = null,
                )
            }
            var committed = false
            try {
                committed = tokenStore.clear()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Treated as not committed below.
            }
            if (committed) {
                AutoSyncPlatform.cancelManualSync()
                localState.update { it.copy(loggedOut = true) }
            } else {
                // Stored credentials are still restorable: stay signed in
                // and let the user retry instead of reporting a logout
                // that a later restore would silently undo.
                localState.update { it.copy(logoutError = "Logout failed — try again") }
            }
        }
    }

    fun consumeLoggedOut() {
        localState.update { it.copy(loggedOut = false) }
    }

    private fun mapBgTestStatus(status: String): String = when (status) {
        "success" -> L10n.text(L10n.settingsTestOk)
        "partial_success" -> L10n.text(L10n.settingsPartialOk)
        "skipped" -> L10n.text(L10n.settingsSkipped)
        "not_logged_in" -> L10n.text(L10n.settingsNotSignedIn)
        "cancelled" -> L10n.text(L10n.settingsCancelled)
        else -> L10n.textFmt(L10n.settingsFailedStatus, status)
    }

    private data class LocalSettingsState(
        val canTestBgRefresh: Boolean = false,
        val bgTestStatus: String? = null,
        val bgTestRunning: Boolean = false,
        val loggedOut: Boolean = false,
        val logoutError: String? = null,
        val directDevices: List<DirectDeviceSummary> = emptyList(),
        val directDevicesLoading: Boolean = false,
        val directBusy: Boolean = false,
        val directStatusText: String = L10n.text(L10n.settingsDirectIdle),
        val directConnectedDeviceId: String? = null,
        val directBatteryLevel: Int? = null,
        val directError: String? = null,
        val directActivitySummary: String? = null,
        val directDebugLog: List<String> = emptyList(),
        val directHealthSyncStatus: String? = null,
        val directHealthSyncSummary: String? = null,
    )

    private fun MiPairedDevice.toSummary() = DirectDeviceSummary(
        deviceId = deviceId,
        name = name,
        model = model,
    )

    private fun MiPairedDevice.toDirectTarget(region: String) = DirectBleTarget(
        deviceId = deviceId,
        name = name,
        model = model,
        bluetoothAddress = bluetoothAddress,
        region = region,
    )

    private fun DirectBleProgress.localizedStatus(): String = when (this) {
        DirectBleProgress.SEARCHING -> L10n.text(L10n.settingsDirectSearching)
        DirectBleProgress.FOUND -> L10n.text(L10n.settingsDirectFound)
        DirectBleProgress.CONNECTING -> L10n.text(L10n.settingsDirectConnecting)
        DirectBleProgress.AUTHENTICATING -> L10n.text(L10n.settingsDirectAuthenticating)
        DirectBleProgress.READING_BATTERY -> L10n.text(L10n.settingsDirectReadingBattery)
        DirectBleProgress.FETCHING_ACTIVITY -> L10n.text(L10n.settingsDirectFetchingActivity)
    }
}

private const val MAX_DIRECT_LOG_ENTRIES = 1_000
private const val MAX_DIRECT_LOG_MESSAGE_CHARS = 600
