package com.bettermifitness.sync

import com.bettermifitness.sync.data.MiSessionManager
import com.bettermifitness.sync.data.preferences.TokenStore
import com.bettermifitness.sync.data.repository.SyncState
import com.bettermifitness.sync.directble.directBleDebugLogFileContents
import com.bettermifitness.sync.directble.directBleDebugLogFileName
import com.bettermifitness.sync.directble.DirectAutoSyncLifecycle
import com.bettermifitness.sync.directble.IosDirectBleBackgroundController
import com.bettermifitness.sync.i18n.L10n
import com.bettermifitness.sync.platform.FlowWatcher
import com.bettermifitness.sync.platform.watchStateFlow
import com.bettermifitness.sync.sync.SyncCoordinator
import com.bettermifitness.sync.ui.SyncMetric
import com.bettermifitness.sync.ui.home.HomeUiState
import com.bettermifitness.sync.ui.home.HomeViewModel
import com.bettermifitness.sync.ui.login.LoginUiState
import com.bettermifitness.sync.ui.login.LoginViewModel
import com.bettermifitness.sync.ui.settings.SettingsUiState
import com.bettermifitness.sync.ui.settings.SettingsViewModel
import com.bettermifitness.sync.ui.sync.SyncUiState
import com.bettermifitness.sync.ui.sync.SyncViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import org.koin.core.component.inject

/**
 * Single entry point for SwiftUI to create ViewModels and restore session.
 * Call [doInitKoin] before using this object.
 */
object IosAppBridge : KoinComponent {

    private val sessionManager: MiSessionManager by inject()
    private val tokenStore: TokenStore by inject()
    private val syncCoordinator: SyncCoordinator by inject()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun createLoginViewModel(): LoginViewModel = get()
    fun createHomeViewModel(): HomeViewModel = get()
    fun createSettingsViewModel(): SettingsViewModel = get()
    fun createSyncViewModel(): SyncViewModel = get()

    fun isSessionActive(): Boolean = sessionManager.isActive

    fun isSyncRunning(): Boolean = syncCoordinator.isRunning.value

    fun initializeDirectBleBackground(restorationEnabled: Boolean) {
        IosDirectBleBackgroundController.initialize(restorationEnabled)
        IosDirectBleBackgroundController.setBackgroundEventHandler {
            DirectAutoSyncLifecycle.onBluetoothEvent()
        }
    }

    fun restoreDirectAutoSync() {
        DirectAutoSyncLifecycle.restore(runImmediately = true)
    }

    /**
     * Starts a user sync if idle (single-flight). Safe from Home before opening Sync.
     */
    fun startUserSyncIfIdle() {
        if (syncCoordinator.isRunning.value) return
        scope.launch {
            syncCoordinator.run(
                requestHealthPermissions = true,
                resetProgress = true,
                userInitiated = true,
            )
        }
    }

    /**
     * Restores credentials from disk if needed.
    * [onResult] is invoked on main with "loading" already done → "logged_in" | "logged_out".
     */
    fun restoreAuth(onResult: (String) -> Unit) {
        scope.launch {
            tokenStore.credentials.backfillPlatformDeviceIdIfPresent()
            if (sessionManager.isActive) {
                onResult("logged_in")
                return@launch
            }
            // Restoration, not a new sign-in: ensureActive is generation-
            // guarded and does not invalidate an in-flight refresh.
            if (sessionManager.ensureActive()) {
                onResult("logged_in")
            } else {
                // Signed out with no saved account: any saved sign-in password
                // is orphaned (an interrupted logout left it behind). Retry
                // its removal before showing the login screen.
                if (tokenStore.loadCredentials() == null) {
                    try {
                        tokenStore.clear()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Retried again on the next signed-out start.
                    }
                }
                onResult("logged_out")
            }
        }
    }

    fun watchLogin(vm: LoginViewModel, onEach: (LoginUiState) -> Unit): FlowWatcher =
        watchStateFlow(vm.uiState, onEach)

    fun watchHome(vm: HomeViewModel, onEach: (HomeUiState) -> Unit): FlowWatcher =
        watchStateFlow(vm.uiState, onEach)

    fun watchSettings(vm: SettingsViewModel, onEach: (SettingsUiState) -> Unit): FlowWatcher =
        watchStateFlow(vm.uiState, onEach)

    fun currentSettingsState(vm: SettingsViewModel): SettingsUiState = vm.uiState.value

    fun fetchDirectActivityData(vm: SettingsViewModel, deviceId: String) {
        vm.fetchDirectActivityData(deviceId)
    }

    fun syncDirectActivityToHealth(vm: SettingsViewModel) {
        vm.syncDirectActivityToHealth()
    }

    fun startDirectLiveStats(vm: SettingsViewModel, allowLowBattery: Boolean) {
        vm.startDirectLiveStats(allowLowBattery)
    }

    fun stopDirectLiveStats(vm: SettingsViewModel) {
        vm.stopDirectLiveStats()
    }

    fun setDirectLiveHeartRateToHealth(vm: SettingsViewModel, enabled: Boolean) {
        vm.setDirectLiveHeartRateToHealth(enabled)
    }

    fun dismissDirectLiveBatteryWarning(vm: SettingsViewModel) {
        vm.dismissDirectLiveBatteryWarning()
    }

    fun directDebugLogFileContents(vm: SettingsViewModel): String {
        val state = vm.uiState.value
        return directBleDebugLogFileContents(
            state.directDebugLog,
            state.directActivitySummary ?: state.directLastSyncSummary,
            state.directAutoSyncEnabled,
            state.directAcknowledgementPolicy,
            state.directLastSyncStatus,
        )
    }

    fun directDebugLogFileName(): String = directBleDebugLogFileName()

    fun watchSync(vm: SyncViewModel, onEach: (SyncUiState) -> Unit): FlowWatcher =
        watchStateFlow(vm.uiState, onEach)

    /** All metrics for Settings toggles (key + label). */
    fun allMetricKeys(): List<String> = SyncMetric.entries.map { it.key }

    fun allMetricLabels(): List<String> = SyncMetric.entries.map { L10n.metric(it.key) }

    fun metricStatusKind(vm: SyncViewModel, key: String): String =
        when (val s = vm.stateFor(vm.uiState.value.progress, key)) {
            is SyncState.Idle -> "idle"
            is SyncState.InProgress -> "progress"
            is SyncState.Progress -> "progress"
            is SyncState.Success -> "success"
            is SyncState.Error -> "error"
        }

    fun metricStatusText(vm: SyncViewModel, key: String): String =
        when (val s = vm.stateFor(vm.uiState.value.progress, key)) {
            is SyncState.Idle -> L10n.text(L10n.syncStatusWaiting)
            is SyncState.InProgress -> L10n.text(L10n.syncStatusSyncing)
            is SyncState.Progress -> "${L10n.text(L10n.syncStatusSyncing)} ${s.done}/${s.total}"
            is SyncState.Success -> if (s.count > 0) L10n.textFmt(L10n.syncRecords, s.count) else L10n.text(L10n.syncStatusDone)
            is SyncState.Error -> s.message
        }

    fun profileName(state: HomeUiState): String =
        state.profile?.result?.name?.takeIf { it.isNotBlank() } ?: L10n.text(L10n.homeAccount)

    fun avatarImageBase64(state: HomeUiState): String? = state.avatarImageBase64

    fun visibleMetricKeys(state: SyncUiState): List<String> =
        state.visibleMetrics.map { it.key }

    fun visibleMetricLabels(state: SyncUiState): List<String> = state.visibleMetrics.map { L10n.metric(it.key) }
}
