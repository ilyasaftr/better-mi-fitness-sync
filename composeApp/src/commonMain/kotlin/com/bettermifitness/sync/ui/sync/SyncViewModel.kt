package com.bettermifitness.sync.ui.sync

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.bettermifitness.sync.data.preferences.SyncPreferences
import com.bettermifitness.sync.data.repository.HealthRepository
import com.bettermifitness.sync.data.repository.SyncProgress
import com.bettermifitness.sync.data.repository.SyncState
import com.bettermifitness.sync.health.HealthAvailability
import com.bettermifitness.sync.health.HealthPermissionRequester
import com.bettermifitness.sync.i18n.L10n
import com.bettermifitness.sync.data.preferences.HistoryRangeChoice
import com.bettermifitness.sync.sync.HistorySyncEngine
import com.bettermifitness.sync.sync.SyncCoordinator
import com.bettermifitness.sync.ui.HistoryUiState
import com.bettermifitness.sync.ui.toUiState
import com.bettermifitness.sync.sync.SyncOutcome
import com.bettermifitness.sync.ui.SyncMetric
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SyncUiState(
    val isSyncing: Boolean = false,
    val healthAvailable: Boolean = true,
    val availabilityHint: String? = null,
    val permissionError: String? = null,
    /** Non-fatal banner after a run (success / partial). */
    val outcomeMessage: String? = null,
    val outcomeIsWarning: Boolean = false,
    /** Increments per completed run so repeated identical results still report. */
    val outcomeSequence: Long = 0,
    val healthServiceName: String = "",
    val rangeDays: Int = 7,
    /** Empty until prefs load — rows render only once. */
    val enabledMetrics: Set<String> = emptySet(),
    /** False until the first hot-snapshot emission — screens hold skeleton. */
    val prefsReady: Boolean = false,
    val progress: SyncProgress = SyncProgress(),
    val readinessChecked: Boolean = false,
    val history: HistoryUiState = HistoryUiState(),
) {
    val visibleMetrics: List<SyncMetric>
        get() = SyncMetric.entries.filter { it.key in enabledMetrics }
}

/**
 * Foreground sync UI: observes shared [SyncCoordinator] + repository progress.
 * Does **not** own single-flight — [SyncCoordinator.run] is the only gate.
 */
class SyncViewModel(
    private val repository: HealthRepository,
    private val healthAvailability: HealthAvailability,
    private val healthPermissions: HealthPermissionRequester,
    private val syncPreferences: SyncPreferences,
    private val syncCoordinator: SyncCoordinator,
    private val historyEngine: HistorySyncEngine,
) : ViewModel() {

    private val local = MutableStateFlow(
        LocalSyncState(healthServiceName = healthAvailability.healthServiceName()),
    )

    val uiState: StateFlow<SyncUiState> = combine(
        local,
        repository.syncProgress,
        syncPreferences.snapshot,
        syncCoordinator.isRunning,
        historyEngine.state,
    ) { local, progress, snap, running, history ->
        SyncUiState(
            // App-wide: still true after leaving and re-entering Sync.
            isSyncing = running,
            healthAvailable = local.healthAvailable,
            availabilityHint = local.availabilityHint,
            permissionError = local.permissionError,
            outcomeMessage = local.outcomeMessage,
            outcomeIsWarning = local.outcomeIsWarning,
            outcomeSequence = local.outcomeSequence,
            healthServiceName = local.healthServiceName,
            rangeDays = snap.syncRangeDays,
            enabledMetrics = snap.enabledMetrics,
            prefsReady = snap.ready,
            progress = progress,
            readinessChecked = local.readinessChecked,
            history = history.toUiState(),
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        // Seed from the hot snapshot so the subtitle never flashes the
        // 7-day default before the first combine emission lands.
        initialValue = SyncUiState(
            healthServiceName = healthAvailability.healthServiceName(),
            isSyncing = syncCoordinator.isRunning.value,
            rangeDays = syncPreferences.snapshot.value.syncRangeDays,
            enabledMetrics = syncPreferences.snapshot.value.enabledMetrics,
            prefsReady = syncPreferences.snapshot.value.ready,
            history = historyEngine.state.value.toUiState(),
        ),
    )

    init {
        viewModelScope.launch {
            checkHealthReadiness()
        }
        // Report runs started elsewhere (Home's Sync now navigates here)
        // the same as runs started on this screen.
        viewModelScope.launch {
            syncCoordinator.completedOutcomes.collect { completed ->
                if (completed.recordAsBackground &&
                    completed.outcome is SyncOutcome.Skipped
                ) {
                    return@collect
                }
                applyOutcome(completed.outcome)
                // An external run may have recovered (or lost) the health
                // provider; refresh so Sync now is not stuck disabled.
                checkHealthReadiness()
            }
        }
    }

    private fun applyOutcome(outcome: SyncOutcome) {
        if (outcome !is SyncOutcome.AlreadyRunning) {
            local.update { it.copy(outcomeSequence = it.outcomeSequence + 1) }
        }
        when (outcome) {
            SyncOutcome.AlreadyRunning -> Unit
            is SyncOutcome.Failed ->
                local.update {
                    it.copy(
                        permissionError = outcome.message ?: L10n.text(L10n.syncFailed),
                        outcomeMessage = null,
                        outcomeIsWarning = false,
                    )
                }
            SyncOutcome.HealthUnavailable ->
                local.update {
                    it.copy(
                        healthAvailable = false,
                        permissionError = L10n.textFmt(
                            L10n.syncHealthUnavailable,
                            it.healthServiceName,
                        ),
                        outcomeMessage = null,
                        outcomeIsWarning = false,
                    )
                }
            SyncOutcome.NotLoggedIn ->
                local.update {
                    it.copy(
                        permissionError = L10n.text(L10n.syncNotLoggedIn),
                        outcomeMessage = null,
                        outcomeIsWarning = false,
                    )
                }
            SyncOutcome.Skipped ->
                local.update {
                    it.copy(
                        outcomeMessage = L10n.text(L10n.syncNothingToSync),
                        outcomeIsWarning = false,
                        permissionError = null,
                    )
                }
            SyncOutcome.Success ->
                local.update {
                    it.copy(
                        outcomeMessage = L10n.text(L10n.syncAllMetricsSynced),
                        outcomeIsWarning = false,
                        permissionError = null,
                    )
                }
            is SyncOutcome.PartialSuccess ->
                local.update {
                    it.copy(
                        outcomeMessage = outcome.summary,
                        outcomeIsWarning = true,
                        permissionError = null,
                    )
                }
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

    fun stopHistorySync() {
        historyEngine.stop()
    }

    fun startSync() {
        viewModelScope.launch {
            // Fast path — coordinator still enforces single-flight.
            if (syncCoordinator.isRunning.value || historyEngine.isRunning) return@launch
            runSync()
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
            checkHealthReadiness()
        }
    }

    fun stateFor(progress: SyncProgress, key: String): SyncState = when (key) {
        "heart_rate" -> progress.heartRate
        "resting_heart_rate" -> progress.restingHeartRate
        "sleep" -> progress.sleep
        "hrv" -> progress.hrv
        "steps" -> progress.steps
        "distance" -> progress.distance
        "active_calories" -> progress.activeCalories
        "spo2" -> progress.spo2
        "weight" -> progress.weight
        "workouts" -> progress.workouts
        "blood_pressure" -> progress.bloodPressure
        "temperature" -> progress.temperature
        "vo2_max" -> progress.vo2Max
        else -> SyncState.Idle
    }

    /** Health check only — never auto-starts sync on screen enter (spam-safe). */
    private suspend fun checkHealthReadiness() {
        try {
            val available = healthAvailability.isAvailable()
            val hint = healthAvailability.availabilityHint()
            val perms = if (available) {
                try {
                    healthAvailability.hasWritePermissions()
                } catch (_: Exception) {
                    true
                }
            } else {
                false
            }
            local.update {
                it.copy(
                    healthAvailable = available,
                    availabilityHint = when {
                        !available -> hint
                        !perms -> hint
                            ?: L10n.text(L10n.healthPermissionsIncomplete)
                        else -> null
                    },
                    readinessChecked = true,
                )
            }
        } catch (_: Exception) {
            local.update {
                it.copy(
                    healthAvailable = false,
                    availabilityHint = L10n.text(L10n.healthNotAvailable),
                    readinessChecked = true,
                )
            }
        }
    }

    private suspend fun runSync() {
        local.update {
            it.copy(
                permissionError = null,
                outcomeMessage = null,
                outcomeIsWarning = false,
            )
        }
        try {
            // Result lands via completedOutcomes (also covers Home-started runs).
            syncCoordinator.run(
                requestHealthPermissions = true,
                resetProgress = true,
                userInitiated = true,
            )
        } finally {
            // Refresh Health Connect / HealthKit readiness after a permission prompt.
            try {
                val available = healthAvailability.isAvailable()
                val hint = healthAvailability.availabilityHint()
                val perms = healthAvailability.hasWritePermissions()
                local.update {
                    it.copy(
                        healthAvailable = available,
                        availabilityHint = when {
                            !available -> hint
                            !perms -> hint
                                ?: L10n.text(L10n.healthPermissionsIncomplete)
                            else -> null
                        },
                    )
                }
            } catch (_: Exception) {
                // Keep previous readiness.
            }
        }
    }

    private data class LocalSyncState(
        val healthAvailable: Boolean = true,
        val availabilityHint: String? = null,
        val permissionError: String? = null,
        val outcomeMessage: String? = null,
        val outcomeIsWarning: Boolean = false,
        val outcomeSequence: Long = 0,
        val healthServiceName: String = "",
        val readinessChecked: Boolean = false,
    )
}
