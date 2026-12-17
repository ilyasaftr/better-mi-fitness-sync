package com.bettermifitness.sync.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bettermifitness.sync.i18n.L10n
import com.bettermifitness.sync.i18n.L10nPlatform
import com.bettermifitness.sync.util.LocalDataSizeFormatter
import com.bettermifitness.sync.AutoSyncPlatform
import com.bettermifitness.sync.data.MiSessionManager
import com.bettermifitness.sync.data.localstore.LocalHealthRecordStore
import com.bettermifitness.sync.data.preferences.SyncPreferences
import com.bettermifitness.sync.data.preferences.TokenStore
import com.bettermifitness.sync.data.preferences.UserPrefsSnapshot
import com.bettermifitness.sync.health.HealthAvailability
import com.bettermifitness.sync.health.HealthPermissionRequester
import com.bettermifitness.sync.health.HealthReadiness
import com.bettermifitness.sync.data.preferences.HistoryRangeChoice
import com.bettermifitness.sync.sync.HistorySyncEngine
import com.bettermifitness.sync.sync.SyncOutcomeLabels
import com.bettermifitness.sync.ui.HistoryUiState
import com.bettermifitness.sync.ui.toUiState
import com.bettermifitness.sync.util.RelativeTime
import com.bettermifitness.sync.data.export.LocalDataCsvExporter
import com.bettermifitness.sync.data.export.LocalExportBundle
import com.bettermifitness.sync.data.localstore.clearAccount
import com.bettermifitness.sync.data.localstore.databaseSizeBytes
import com.bettermifitness.sync.data.localstore.exportRecords
import com.bettermifitness.sync.data.localstore.recordCount
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.bettermifitness.sync.data.localstore.recordCountsByMetricAndState
import com.bettermifitness.sync.data.localstore.recentSyncRunsAllAccounts
import com.bettermifitness.sync.data.localstore.totalRecordCount
import com.bettermifitness.sync.diagnostics.AppLog
import com.bettermifitness.sync.diagnostics.DiagnosticsBundle
import com.bettermifitness.sync.diagnostics.DiagnosticsInput
import com.bettermifitness.sync.diagnostics.DiagnosticsMetricCount
import com.bettermifitness.sync.diagnostics.DiagnosticsSyncRun
import com.bettermifitness.sync.platform.appVersionLabel
import com.bettermifitness.sync.platform.diagnosticsLocaleTag
import com.bettermifitness.sync.platform.diagnosticsPlatformLabel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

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
    val notificationsEnabled: Boolean = true,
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
    val healthWeightReadMissing: Boolean = false,
    val loggedOut: Boolean = false,
    val logoutError: String? = null,
    /** Records in the local store for the signed-in account; null while loading. */
    val localRecordCount: Long? = null,
    /**
     * Preformatted "6,835 records · 4.2 MB": the count is the signed-in
     * account's, the size is the whole local database's used pages.
     * Null while loading.
     */
    val localDataLabel: String? = null,
    val erasingLocalData: Boolean = false,
    val exportingLocalData: Boolean = false,
    val localDataMessage: String? = null,
    val localDataIsError: Boolean = false,
    val preparingDiagnostics: Boolean = false,
    val diagnosticsMessage: String? = null,
    val diagnosticsIsError: Boolean = false,
    val history: HistoryUiState = HistoryUiState(),
)

internal fun SettingsUiState.withPreferences(snapshot: UserPrefsSnapshot): SettingsUiState = copy(
    enabledMetrics = snapshot.enabledMetrics,
    prefsReady = snapshot.ready,
    rangeDays = snapshot.syncRangeDays,
    autoSync = snapshot.autoSync,
    dynamicColor = snapshot.dynamicColor,
    notificationsEnabled = snapshot.notificationsEnabled,
)

class SettingsViewModel(
    private val syncPreferences: SyncPreferences,
    private val healthAvailability: HealthAvailability,
    private val healthPermissions: HealthPermissionRequester,
    private val tokenStore: TokenStore,
    private val session: MiSessionManager,
    private val localStore: LocalHealthRecordStore,
    private val historyEngine: HistorySyncEngine,
) : ViewModel() {

    /** Hot snapshot: single DataStore subscription, shared with all screens. */
    private val prefsSnapshot: StateFlow<UserPrefsSnapshot> = syncPreferences.snapshot

    private val showShortcutsHelp = AutoSyncPlatform.supportsShortcutsHelp()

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
            notificationsEnabled = snap.notificationsEnabled,
        ) to snap.ready
    }

    private data class ConfigBundle(
        val enabledMetrics: Set<String>,
        val rangeDays: Int,
        val autoSync: Boolean,
        val dynamicColor: Boolean,
        val notificationsEnabled: Boolean,
    )

    val uiState: StateFlow<SettingsUiState> = combine(
        combine(configBundle, historyEngine.state) { config, history ->
            config to history.toUiState()
        },
        lastSyncBundle,
        lastBgBundle,
        localState,
        healthState,
    ) { configAndHistory, lastSync, lastBg, local, health ->
        val config = configAndHistory.first
        SettingsUiState(
            enabledMetrics = config.first.enabledMetrics,
            prefsReady = config.second,
            rangeDays = config.first.rangeDays,
            autoSync = config.first.autoSync,
            dynamicColor = config.first.dynamicColor,
            notificationsEnabled = config.first.notificationsEnabled,
            history = configAndHistory.second,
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
            healthWeightReadMissing = health.weightReadPermissionsMissing,
            loggedOut = local.loggedOut,
            logoutError = local.logoutError,
            localRecordCount = local.localRecordCount,
            localDataLabel = local.localDataLabel,
            erasingLocalData = local.erasingLocalData,
            exportingLocalData = local.exportingLocalData,
            localDataMessage = local.localDataMessage,
            localDataIsError = local.localDataIsError,
            preparingDiagnostics = local.preparingDiagnostics,
            diagnosticsMessage = local.diagnosticsMessage,
            diagnosticsIsError = local.diagnosticsIsError,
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
        ).withPreferences(prefsSnapshot.value),
    )

    init {
        historyEngine.validateAccount()
        refreshHealth()
        refreshLocalData()
    }

    fun refreshLocalData() {
        viewModelScope.launch {
            val accountId = session.activeUserIdOrNull
            var count: Long? = null
            var label: String? = null
            if (accountId != null) {
                try {
                    count = localStore.recordCount(accountId)
                    val sizeLabel = try {
                        LocalDataSizeFormatter.format(
                            localStore.databaseSizeBytes(),
                            L10nPlatform.decimalSeparator(),
                        )
                    } catch (_: Exception) {
                        // Count still shows; only the size is unknown.
                        "—"
                    }
                    label = L10n.textFmt(
                        L10n.settingsLocalRecords,
                        L10nPlatform.groupedCount(count),
                        sizeLabel,
                    )
                } catch (_: Exception) {
                    count = null
                    label = null
                }
            }
            localState.update { it.copy(localRecordCount = count, localDataLabel = label) }
        }
    }

    /**
     * Erases the signed-in account's local-store records. Health and
     * Mi Fitness data are untouched; logout alone never does this.
     * Synced-workout marks are cleared too, so workouts re-enter the
     * store on the next sync instead of staying skipped.
     */
    fun eraseLocalData() {
        if (localState.value.erasingLocalData) return
        val accountId = session.activeUserIdOrNull
        if (accountId == null) {
            localState.update {
                it.copy(
                    localDataMessage = L10n.text(L10n.settingsEraseLocalDataFailed),
                    localDataIsError = true,
                )
            }
            return
        }
        localState.update { it.copy(erasingLocalData = true, localDataMessage = null) }
        viewModelScope.launch {
            try {
                localStore.clearAccount(accountId)
                syncPreferences.clearSyncedWorkouts()
                localState.update {
                    it.copy(
                        erasingLocalData = false,
                        localRecordCount = 0L,
                        localDataMessage = L10n.text(L10n.settingsLocalDataErased),
                        localDataIsError = false,
                    )
                }
                // Used pages shrink once the rows are gone; re-read the
                // count and size instead of leaving the old label up.
                refreshLocalData()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                localState.update {
                    it.copy(
                        erasingLocalData = false,
                        localDataMessage = L10n.text(L10n.settingsEraseLocalDataFailed),
                        localDataIsError = true,
                    )
                }
                refreshLocalData()
            }
        }
    }

    /**
     * Builds the redacted diagnostics bundle and hands the text to
     * [onReady] for the platform share sheet. The account ID is read
     * only as a known identifier for the redaction pass; it is never
     * part of the bundle. A store or health-check failure degrades
     * that section instead of failing the whole bundle.
     */
    fun prepareDiagnostics(onReady: (String) -> Unit) {
        if (localState.value.preparingDiagnostics) return
        localState.update {
            it.copy(preparingDiagnostics = true, diagnosticsMessage = null)
        }
        viewModelScope.launch {
            try {
                val text = buildDiagnostics()
                localState.update { it.copy(preparingDiagnostics = false) }
                onReady(text)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                localState.update {
                    it.copy(
                        preparingDiagnostics = false,
                        diagnosticsMessage = L10n.text(L10n.settingsDiagnosticsFailed),
                        diagnosticsIsError = true,
                    )
                }
            }
        }
    }

    /**
     * Builds the CSV export archive for the signed-in account from
     * the local store only, then hands it to the platform share
     * sheet through [onReady]. Nothing is uploaded. An empty store
     * and failures surface as a local-data message instead.
     */
    fun prepareExport(onReady: (LocalExportBundle) -> Unit) {
        if (localState.value.exportingLocalData) return
        val accountId = session.activeUserIdOrNull
        if (accountId == null) {
            reportExportFailed()
            return
        }
        localState.update { it.copy(exportingLocalData = true, localDataMessage = null) }
        viewModelScope.launch {
            try {
                val bundle = withContext(Dispatchers.Default) {
                    val records = localStore.exportRecords(accountId)
                    if (records.isEmpty()) {
                        null
                    } else {
                        LocalDataCsvExporter.export(
                            records = records,
                            generatedAtSeconds = Clock.System.now().epochSeconds,
                        )
                    }
                }
                localState.update { it.copy(exportingLocalData = false) }
                if (bundle == null) {
                    localState.update {
                        it.copy(
                            localDataMessage = L10n.text(L10n.settingsExportLocalDataEmpty),
                            localDataIsError = false,
                        )
                    }
                } else {
                    onReady(bundle)
                }
            } catch (e: CancellationException) {
                localState.update { it.copy(exportingLocalData = false) }
                throw e
            } catch (_: Exception) {
                localState.update { it.copy(exportingLocalData = false) }
                reportExportFailed()
            }
        }
    }

    private suspend fun buildDiagnostics(): String {
        val prefs = syncPreferences.snapshot.value
        val history = syncPreferences.historyState.first()
        val health = orNull { healthAvailability.readiness() }
        val knownIdentifiers = listOfNotNull(
            session.activeUserIdOrNull,
            orNull { tokenStore.miUserId.first() },
            history.userId,
        ).distinct()
        return DiagnosticsBundle.render(
            DiagnosticsInput(
                generatedAtIso = Clock.System.now().toString(),
                appVersion = appVersionLabel(),
                platformLabel = diagnosticsPlatformLabel(),
                localeTag = diagnosticsLocaleTag(),
                syncMethod = syncPreferences.syncMethod.first().name,
                signedIn = session.activeUserIdOrNull != null,
                region = orNull { tokenStore.region.first() },
                autoSync = prefs.autoSync,
                notificationsEnabled = prefs.notificationsEnabled,
                syncRangeDays = prefs.syncRangeDays,
                enabledMetrics = prefs.enabledMetrics.sorted(),
                healthServiceName = healthAvailability.healthServiceName(),
                healthAvailable = health?.available,
                healthPermissionsGranted = health?.permissionsGranted,
                healthWeightReadMissing = health?.weightReadPermissionsMissing,
                lastSyncTime = prefs.lastSyncTime,
                lastSyncStatus = syncPreferences.lastSyncStatus.first(),
                lastSyncMessage = syncPreferences.lastSyncMessage.first(),
                lastBackgroundSyncTime = prefs.lastBackgroundSyncTime,
                lastBackgroundSyncStatus = syncPreferences.lastBackgroundSyncStatus.first(),
                lastBackgroundSyncMessage = syncPreferences.lastBackgroundSyncMessage.first(),
                historyStatus = history.status.name,
                historyChoice = history.choice.name,
                historyPeriodsDone = history.periodsDone,
                historyTotalPeriods = history.totalPeriods,
                historyRecordsSynced = history.recordsSynced,
                historyFailedPeriods = history.failedPeriodStarts.size,
                historyMessage = history.message,
                localRecordTotal = orNull { localStore.totalRecordCount() },
                localDatabaseBytes = orNull { localStore.databaseSizeBytes() },
                metricStateCounts = orNull {
                    localStore.recordCountsByMetricAndState().map { count ->
                        DiagnosticsMetricCount(
                            metric = count.metric,
                            destination = count.destination,
                            state = count.state,
                            count = count.count,
                        )
                    }
                } ?: emptyList(),
                // Map to the diagnostics DTO here so the stored run's
                // account and run IDs never enter the bundle input.
                recentRuns = orNull {
                    localStore.recentSyncRunsAllAccounts().map { run ->
                        DiagnosticsSyncRun(
                            method = run.method.name,
                            startedAtSeconds = run.startedAtSeconds,
                            finishedAtSeconds = run.finishedAtSeconds,
                            insertedCount = run.insertedCount,
                            duplicateCount = run.duplicateCount,
                            correctedCount = run.correctedCount,
                            writtenCount = run.writtenCount,
                            failedCount = run.failedCount,
                            error = run.error,
                        )
                    }
                } ?: emptyList(),
                debugLogLines = AppLog.snapshot(),
                droppedLogLines = AppLog.droppedCount(),
                knownIdentifiers = knownIdentifiers,
            ),
        )
    }

    /** Section-level failure isolation that never swallows cancellation. */
    private suspend fun <T> orNull(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /** The platform share sheet could not present the archive. */
    fun reportExportFailed() {
        localState.update {
            it.copy(
                exportingLocalData = false,
                localDataMessage = L10n.text(L10n.settingsExportLocalDataFailed),
                localDataIsError = true,
            )
        }
    }

    fun startHistorySync(
        choice: String,
        customStartEpochSeconds: Long,
        customEndEpochSeconds: Long,
    ) {
        historyEngine.start(
            HistoryRangeChoice.fromName(choice),
            customStartEpochSeconds.takeIf { it > 0L },
            customEndEpochSeconds.takeIf { it > 0L },
        )
    }

    fun resumeHistorySync() {
        historyEngine.resume()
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

    fun setNotificationsEnabled(enabled: Boolean) {
        viewModelScope.launch {
            syncPreferences.setNotificationsEnabled(enabled)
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
                localState.update { it.copy(loggedOut = true) }
            } else {
                // Stored credentials are still restorable: stay signed in
                // and let the user retry instead of reporting a logout
                // that a later restore would silently undo.
                localState.update { it.copy(logoutError = L10n.text(L10n.settingsLogOutFailed)) }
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
        val localRecordCount: Long? = null,
        val localDataLabel: String? = null,
        val erasingLocalData: Boolean = false,
        val exportingLocalData: Boolean = false,
        val localDataMessage: String? = null,
        val localDataIsError: Boolean = false,
        val preparingDiagnostics: Boolean = false,
        val diagnosticsMessage: String? = null,
        val diagnosticsIsError: Boolean = false,
    )
}
