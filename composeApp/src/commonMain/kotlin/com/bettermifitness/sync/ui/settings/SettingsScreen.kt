package com.bettermifitness.sync.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bettermifitness.sync.i18n.L10n
import com.bettermifitness.sync.directble.rememberDirectBlePermissionRequest
import com.bettermifitness.sync.data.preferences.DirectActivityAckPolicy
import com.bettermifitness.sync.directble.directBleDebugLogFileContents
import com.bettermifitness.sync.directble.directBleDebugLogFileName
import com.bettermifitness.sync.directble.rememberDirectBleLogExportActions
import com.bettermifitness.sync.platform.appVersionLabel
import com.bettermifitness.sync.platform.openPerAppLanguageSettings
import com.bettermifitness.sync.platform.supportsDynamicColor
import com.bettermifitness.sync.platform.supportsPerAppLanguage
import com.bettermifitness.sync.theme.BrandShapes
import com.bettermifitness.sync.theme.BrandSpacing
import com.bettermifitness.sync.ui.SyncMetric
import com.bettermifitness.sync.ui.components.StatusBanner
import com.bettermifitness.sync.ui.components.StatusTone
import com.bettermifitness.sync.ui.icons.AppIcon
import com.bettermifitness.sync.ui.icons.AppIcons

private const val CREDIT_URL = "https://github.com/ilyasaftr"

/**
 * Settings (parity with iOS SettingsView).
 * User-visible chrome uses moko [L10n] (system language SSOT).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(viewModel: SettingsViewModel, onBack: () -> Unit, onLogout: () -> Unit = {}) {
    val state by viewModel.uiState.collectAsState()
    val healthName = state.healthServiceName.ifBlank { L10n.string(L10n.healthFallback) }

    LaunchedEffect(state.loggedOut) {
        if (state.loggedOut) {
            viewModel.consumeLoggedOut()
            onLogout()
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        L10n.string(L10n.settingsTitle),
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    titleContentColor = MaterialTheme.colorScheme.onBackground,
                ),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        AppIcon(AppIcons.ArrowBack, contentDescription = L10n.string(L10n.back))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = BrandSpacing.ScreenHorizontal, vertical = 12.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(BrandSpacing.Section),
        ) {
            if (state.healthNeedsAction || state.healthWeightReadMissing) {
                StatusBanner(
                    title = state.healthStatusTitle,
                    detail = state.healthStatusDetail,
                    tone = if (state.healthNeedsAction) StatusTone.Error else StatusTone.Warning,
                    actions = {
                        OutlinedButton(
                            onClick = viewModel::openHealthService,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(L10n.stringFmt(L10n.openHealth, healthName))
                        }
                    },
                )
            }

            if (state.prefsReady) {
                HowFarBackCard(
                    rangeDays = state.rangeDays,
                    onRangeSelected = viewModel::setSyncRangeDays,
                )
                AutoSyncCard(
                    state = state,
                    onAutoSyncChange = viewModel::setAutoSync,
                    onTestBg = viewModel::runBackgroundRefreshTest,
                )
                WhatToSyncCard(
                    enabledMetrics = state.enabledMetrics,
                    onToggle = viewModel::setMetricEnabled,
                )
            } else {
                SettingsGroup(title = L10n.string(L10n.settingsSyncOptionsLoading)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 20.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    }
                }
            }
            AppearanceCard(
                dynamicColor = state.dynamicColor,
                onDynamicColorChange = viewModel::setDynamicColor,
            )
            DirectConnectionCard(state, viewModel)
            StatusCard(state)

            if (state.showShortcutsHelp) {
                ShortcutsHelpCard()
            }

            AccountCard(onLogout = viewModel::logout, logoutError = state.logoutError)
            AboutCard()

            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun DirectConnectionCard(state: SettingsUiState, viewModel: SettingsViewModel) {
    var pendingAction by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var pendingAutoSyncPermission by rememberSaveable { mutableStateOf(false) }
    val requestConnection = rememberDirectBlePermissionRequest(
        onGranted = {
            if (pendingAutoSyncPermission) {
                pendingAutoSyncPermission = false
                viewModel.setDirectAutoSync(true)
            } else {
                pendingAction?.let { (deviceId, fetchActivity) ->
                    if (fetchActivity) viewModel.fetchDirectActivityData(deviceId)
                    else viewModel.connectDirectDevice(deviceId)
                }
            }
        },
        onDenied = {
            pendingAutoSyncPermission = false
            viewModel.directBluetoothPermissionDenied()
        },
    )
    SettingsGroup(title = L10n.string(L10n.settingsDirectConnection)) {
        Text(
            L10n.string(L10n.settingsDirectDetail),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        )
        Text(
            L10n.string(L10n.settingsDirectPrivacy),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
        )
        DirectAutoSyncControls(
            state = state,
            onAutoSyncChange = { enabled ->
                if (enabled) {
                    pendingAutoSyncPermission = true
                    requestConnection()
                } else {
                    viewModel.setDirectAutoSync(false)
                }
            },
            onAcknowledgementPolicyChange = viewModel::setDirectAcknowledgementPolicy,
        )
        DirectDevicesSection(
            state = state,
            onRefresh = viewModel::refreshDirectDevices,
            onConnect = { deviceId ->
                pendingAction = deviceId to false
                requestConnection()
            },
            onFetch = { deviceId ->
                pendingAction = deviceId to true
                requestConnection()
            },
        )
        DirectConnectionStatus(state)
        DirectHistorySection(state)
        DirectLiveStatsSection(
            state = state,
            onStart = viewModel::startDirectLiveStats,
            onStop = viewModel::stopDirectLiveStats,
            onDismissLowBatteryWarning = viewModel::dismissDirectLiveBatteryWarning,
        )
        DirectActivityHealthSection(state, viewModel::syncDirectActivityToHealth)
        state.directError?.let { error ->
            Text(
                error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
            )
        }
        DirectDebugLogSection(state)
    }
}

@Composable
private fun DirectLiveStatsSection(
    state: SettingsUiState,
    onStart: (Boolean) -> Unit,
    onStop: () -> Unit,
    onDismissLowBatteryWarning: () -> Unit,
) {
    if (state.directConnectedDeviceId == null) return
    HorizontalDivider(
        Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
    )
    Text(
        L10n.string(L10n.settingsDirectLiveTitle),
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
    )
    Text(
        L10n.string(L10n.settingsDirectLiveDetail),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (state.directLiveActive) {
            OutlinedButton(onClick = onStop, enabled = true) {
                Text(L10n.string(L10n.settingsDirectLiveStop))
            }
        } else {
            OutlinedButton(
                onClick = { onStart(false) },
                enabled = !state.directBusy,
            ) {
                if (state.directBusy) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(8.dp))
                }
                Text(L10n.string(L10n.settingsDirectLiveStart))
            }
        }
        Text(
            L10n.stringFmt(
                L10n.settingsDirectLiveSamples,
                state.directLiveSampleCount,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    state.directLiveStatus?.let { status ->
        Text(
            status,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
        )
    }
    state.directLiveHeartRateBpm?.let { bpm ->
        Text(
            L10n.stringFmt(L10n.settingsDirectLiveHeartRate, bpm),
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
        )
    }
    state.directLiveTimestamp?.let { timestamp ->
        Text(
            L10n.stringFmt(L10n.settingsDirectLiveUpdated, timestamp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
        )
    }
    state.directLiveStepsToday?.let { steps ->
        Text(
            L10n.stringFmt(L10n.settingsDirectLiveSteps, steps),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
        )
    }
    state.directLiveCaloriesToday?.let { calories ->
        Text(
            L10n.stringFmt(L10n.settingsDirectLiveCalories, calories),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
        )
    }
    state.directLiveStandingHours?.let { hours ->
        Text(
            L10n.stringFmt(L10n.settingsDirectLiveStandingHours, hours),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
        )
    }
    if (state.directLiveWorkoutStatsReceived) {
        Text(
            L10n.string(L10n.settingsDirectLiveWorkoutStats),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
        )
        state.directLiveWorkoutSteps?.let { steps ->
            Text(
                L10n.stringFmt(L10n.settingsDirectLiveWorkoutSteps, steps),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
            )
        }
        state.directLiveWorkoutCalories?.let { calories ->
            Text(
                L10n.stringFmt(L10n.settingsDirectLiveWorkoutCalories, calories),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
            )
        }
        state.directLiveWorkoutDistance?.let { distance ->
            Text(
                L10n.stringFmt(L10n.settingsDirectLiveWorkoutDistance, distance),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
            )
        }
    }
    if (state.directLiveLowBatteryWarning) {
        AlertDialog(
            onDismissRequest = onDismissLowBatteryWarning,
            title = { Text(L10n.string(L10n.settingsDirectLiveLowBatteryTitle)) },
            text = {
                Text(
                    L10n.stringFmt(
                        L10n.settingsDirectLiveLowBattery,
                        state.directBatteryLevel ?: 0,
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = { onStart(true) }) {
                    Text(L10n.string(L10n.settingsDirectLiveStartAnyway))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissLowBatteryWarning) {
                    Text(L10n.string(L10n.commonCancel))
                }
            },
        )
    }
}

@Composable
private fun DirectAutoSyncControls(
    state: SettingsUiState,
    onAutoSyncChange: (Boolean) -> Unit,
    onAcknowledgementPolicyChange: (DirectActivityAckPolicy) -> Unit,
) {
    var showAckWarning by rememberSaveable { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(L10n.string(L10n.settingsDirectAutoSync), style = MaterialTheme.typography.bodyLarge)
            Text(
                L10n.string(L10n.settingsDirectAutoSyncDetail),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = state.directAutoSyncEnabled,
            onCheckedChange = onAutoSyncChange,
            enabled = !state.directBusy &&
                (state.directSelectedDeviceId != null || state.directAutoSyncEnabled),
        )
    }
    Text(
        L10n.string(L10n.settingsDirectAutoSyncAndroidLimits),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
    )
    Text(
        L10n.stringFmt(L10n.settingsDirectAutoSyncNextState, state.directAutoSyncNextState),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
    )
    Text(
        L10n.string(L10n.settingsDirectAckPolicy),
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
    )
    listOf(
        DirectActivityAckPolicy.NEVER,
        DirectActivityAckPolicy.AFTER_SUCCESSFUL_HEALTH_WRITE,
    ).forEach { policy ->
        val label = L10n.string(
            if (policy == DirectActivityAckPolicy.NEVER) {
                L10n.settingsDirectAckNever
            } else {
                L10n.settingsDirectAckAfterWrite
            },
        )
        val selectPolicy = {
            if (policy == DirectActivityAckPolicy.AFTER_SUCCESSFUL_HEALTH_WRITE) {
                showAckWarning = true
            } else {
                onAcknowledgementPolicyChange(policy)
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = selectPolicy)
                .padding(horizontal = 10.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(
                selected = state.directAcknowledgementPolicy == policy,
                onClick = selectPolicy,
            )
            Text(label, style = MaterialTheme.typography.bodySmall)
        }
    }
    if (state.directAcknowledgementPolicy == DirectActivityAckPolicy.AFTER_SUCCESSFUL_HEALTH_WRITE) {
        Text(
            L10n.string(L10n.settingsDirectAckWarning),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
        )
    }
    Text(
        L10n.stringFmt(L10n.settingsDirectAutoSyncLastSync, state.directLastSyncLabel),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
    )
    state.directLastSyncStatus?.let { status ->
        Text(
            L10n.stringFmt(L10n.settingsDirectAutoSyncLastResult, status),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
        )
    }
    state.directLastSyncSummary?.let { summary ->
        Text(
            summary,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
        )
    }
    if (state.directAutoSyncRunning) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Text(
                state.directAutoSyncProgress ?: L10n.string(L10n.settingsDirectAutoSyncRunning),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
    if (showAckWarning) {
        AlertDialog(
            onDismissRequest = { showAckWarning = false },
            title = { Text(L10n.string(L10n.settingsDirectAckPolicy)) },
            text = { Text(L10n.string(L10n.settingsDirectAckWarning)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showAckWarning = false
                        onAcknowledgementPolicyChange(
                            DirectActivityAckPolicy.AFTER_SUCCESSFUL_HEALTH_WRITE,
                        )
                    },
                ) {
                    Text(L10n.string(L10n.settingsDirectAckAfterWrite))
                }
            },
            dismissButton = {
                TextButton(onClick = { showAckWarning = false }) {
                    Text(L10n.string(L10n.commonCancel))
                }
            },
        )
    }
}

@Composable
private fun DirectDevicesSection(
    state: SettingsUiState,
    onRefresh: () -> Unit,
    onConnect: (String) -> Unit,
    onFetch: (String) -> Unit,
) {
    TextButton(
        onClick = onRefresh,
        enabled = !state.directDevicesLoading && !state.directBusy,
        modifier = Modifier.padding(horizontal = 4.dp),
    ) {
        if (state.directDevicesLoading) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(Modifier.size(8.dp))
        }
        Text(L10n.string(L10n.settingsDirectRefresh))
    }
    when {
        state.directDevicesLoading -> Unit
        state.directDevices.isEmpty() && state.directError == null -> Text(
            L10n.string(L10n.settingsDirectNoDevices),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        )
        else -> state.directDevices.forEachIndexed { index, device ->
            if (index > 0) {
                HorizontalDivider(
                    Modifier.padding(start = 14.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(device.name, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        device.model,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    OutlinedButton(onClick = { onConnect(device.deviceId) }, enabled = !state.directBusy) {
                        Text(L10n.string(L10n.settingsDirectConnect))
                    }
                    if (state.directConnectedDeviceId == device.deviceId) {
                        TextButton(onClick = { onFetch(device.deviceId) }, enabled = !state.directBusy) {
                            Text(L10n.string(L10n.settingsDirectFetchActivity))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DirectConnectionStatus(state: SettingsUiState) {
    Text(
        state.directStatusText,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
    )
    state.directBatteryLevel?.let { battery ->
        Text(
            L10n.stringFmt(L10n.settingsDirectBattery, battery),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun DirectHistorySection(state: SettingsUiState) {
    val history = state.directActivityHistory
    val fallback = state.directHealthFallback
    HorizontalDivider(
        Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
    )
    Text(
        L10n.string(L10n.settingsDirectHistoryTitle),
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
    )
    Text(
        L10n.stringFmt(
            L10n.settingsDirectHistoryCounts,
            history.recordCount,
            history.pendingHealthWriteCount,
        ),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
    )
    Text(
        L10n.stringFmt(
            L10n.settingsDirectHistoryStepsToday,
            history.todaySteps?.toString() ?: L10n.string(L10n.settingsDirectUnavailable),
        ),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
    )
    Text(
        L10n.stringFmt(
            L10n.settingsDirectHistoryLatestHr,
            history.latestHeartRateBpm?.let { "$it bpm" }
                ?: L10n.string(L10n.settingsDirectUnavailable),
        ),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
    )
    Text(
        L10n.stringFmt(
            L10n.settingsDirectHistoryLatestSpo2,
            history.latestSpo2Percent?.let { "$it%" }
                ?: L10n.string(L10n.settingsDirectUnavailable),
        ),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
    )
    Text(
        L10n.stringFmt(
            L10n.settingsDirectHistoryLatestSleep,
            history.latestSleepMinutes?.let { "$it min" }
                ?: L10n.string(L10n.settingsDirectUnavailable),
        ),
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
    )
    history.recentSteps.forEach { day ->
        Text(
            L10n.stringFmt(L10n.settingsDirectHistoryDaySteps, day.date, day.steps),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 1.dp),
        )
    }
    if (!fallback.isNullOrBlank()) {
        Text(
            L10n.stringFmt(
                L10n.settingsDirectHistoryHealthFallback,
                fallback,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
        )
    } else if (history.recordCount == 0) {
        Text(
            L10n.string(L10n.settingsDirectHistoryNoData),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun DirectActivityHealthSection(
    state: SettingsUiState,
    onSyncToHealth: () -> Unit,
) {
    val summary = state.directActivitySummary
    if (summary == null && state.directActivityHistory.recordCount == 0 && state.directHealthSyncStatus == null) {
        return
    }
    HorizontalDivider(
        Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
    )
    Text(
        L10n.string(L10n.settingsDirectActivitySummary),
        style = MaterialTheme.typography.titleSmall,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
    )
    Text(
        L10n.string(L10n.settingsDirectExperimental),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
    )
    summary?.let {
        Text(
            it,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
        )
    }
    Text(
        L10n.string(L10n.settingsDirectHealthSyncManualOnly),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
    )
    TextButton(onClick = onSyncToHealth, enabled = !state.directBusy) {
        if (state.directBusy && state.directHealthSyncStatus != null) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(Modifier.size(8.dp))
        }
        Text(L10n.string(L10n.settingsDirectSyncToHealth))
    }
    state.directHealthSyncStatus?.let { status ->
        Text(
            status,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
        )
    }
    state.directHealthSyncSummary?.let { result ->
        Text(
            result,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun DirectDebugLogSection(state: SettingsUiState) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var copied by rememberSaveable { mutableStateOf(false) }
    val exportActions = rememberDirectBleLogExportActions()
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    val enabled = state.directDebugLog.isNotEmpty()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "${L10n.string(L10n.settingsDirectDebugLog)} (${state.directDebugLog.size})",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(onClick = { expanded = !expanded }) {
            Text(L10n.string(if (expanded) L10n.settingsDirectHideLog else L10n.settingsDirectShowLog))
        }
    }
    if (expanded) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = {
                    exportActions.save(
                        directBleDebugLogFileName(),
                        directBleDebugLogFileContents(
                            state.directDebugLog,
                            state.directActivitySummary ?: state.directLastSyncSummary,
                            state.directAutoSyncEnabled,
                            state.directAcknowledgementPolicy,
                            state.directLastSyncStatus,
                        ),
                    )
                },
                enabled = enabled,
            ) {
                Text(L10n.string(L10n.settingsDirectSaveLog))
            }
            TextButton(
                onClick = {
                    exportActions.share(
                        directBleDebugLogFileName(),
                        directBleDebugLogFileContents(
                            state.directDebugLog,
                            state.directActivitySummary ?: state.directLastSyncSummary,
                            state.directAutoSyncEnabled,
                            state.directAcknowledgementPolicy,
                            state.directLastSyncStatus,
                        ),
                    )
                },
                enabled = enabled,
            ) {
                Text(L10n.string(L10n.settingsDirectShareLog))
            }
            TextButton(
                onClick = {
                    clipboard.setText(AnnotatedString(state.directDebugLog.joinToString("\n")))
                    copied = true
                },
                enabled = enabled,
            ) {
                Text(L10n.string(L10n.settingsDirectCopyLog))
            }
        }
        if (copied) {
            Text(
                L10n.string(L10n.settingsDirectLogCopied),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 14.dp),
            )
        }
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 4.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
            shape = MaterialTheme.shapes.small,
        ) {
            Column(
                modifier = Modifier
                    .heightIn(max = 260.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(10.dp),
            ) {
                Text(
                    state.directDebugLog.takeLast(MAX_VISIBLE_DIRECT_LOG_ENTRIES)
                        .joinToString("\n")
                        .ifBlank { L10n.string(L10n.settingsDirectNoLog) },
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private const val MAX_VISIBLE_DIRECT_LOG_ENTRIES = 80

@Composable
private fun StatusCard(state: SettingsUiState) {
    SettingsGroup(title = L10n.string(L10n.settingsSectionStatus)) {
        StatusRow(label = L10n.string(L10n.settingsLastSync), value = state.lastSyncLabel)
        HorizontalDivider(
            Modifier.padding(start = 14.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
        )
        StatusRow(
            label = L10n.string(L10n.settingsLastBackgroundSync),
            value = state.lastBackgroundSyncLabel,
        )
    }
}

@Composable
private fun StatusRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) { stateDescription = value }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.End,
        )
    }
}

@Composable
private fun AppearanceCard(
    dynamicColor: Boolean,
    onDynamicColorChange: (Boolean) -> Unit,
) {
    val showDynamicColor = remember { supportsDynamicColor() }
    val showLanguage = remember { supportsPerAppLanguage() }
    if (!showDynamicColor && !showLanguage) return
    SettingsGroup(title = L10n.string(L10n.settingsSectionAppearance)) {
        if (showDynamicColor) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        L10n.string(L10n.settingsDynamicColor),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        L10n.string(L10n.settingsDynamicColorDetail),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = dynamicColor,
                    onCheckedChange = onDynamicColorChange,
                    modifier = Modifier.semantics {
                        contentDescription = L10n.text(L10n.settingsDynamicColor)
                    },
                )
            }
        }
        if (showDynamicColor && showLanguage) {
            HorizontalDivider(
                Modifier.padding(start = 14.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
            )
        }
        if (showLanguage) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .clickable { openPerAppLanguageSettings() }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        L10n.string(L10n.settingsLanguage),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        L10n.string(L10n.settingsLanguageDetail),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                AppIcon(
                    AppIcons.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun WhatToSyncCard(
    enabledMetrics: Set<String>,
    onToggle: (String, Boolean) -> Unit,
) {
    SettingsGroup(title = L10n.string(L10n.settingsSectionMetrics)) {
        SyncMetric.entries.forEachIndexed { index, metric ->
            MetricRow(
                metric = metric,
                enabled = metric.key in enabledMetrics,
                onToggle = { on -> onToggle(metric.key, on) },
            )
            if (index < SyncMetric.entries.lastIndex) {
                HorizontalDivider(
                    Modifier.padding(start = 50.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                )
            }
        }
    }
}

@Composable
private fun HowFarBackCard(rangeDays: Int, onRangeSelected: (Int) -> Unit) {
    val options = listOf(1, 7, 14, 30)
    SettingsGroup(title = L10n.string(L10n.settingsSectionSyncRange)) {
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
        ) {
            options.forEachIndexed { index, days ->
                val label = if (days == 1) {
                    L10n.string(L10n.settingsRange1Day)
                } else {
                    L10n.stringFmt(L10n.settingsRangeNDays, days)
                }
                SegmentedButton(
                    selected = rangeDays == days,
                    onClick = { onRangeSelected(days) },
                    modifier = Modifier.heightIn(min = 48.dp),
                    shape = SegmentedButtonDefaults.itemShape(
                        index = index,
                        count = options.size,
                    ),
                    label = {
                        Text(
                            label,
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 2,
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun AutoSyncCard(
    state: SettingsUiState,
    onAutoSyncChange: (Boolean) -> Unit,
    onTestBg: () -> Unit,
) {
    SettingsGroup(title = L10n.string(L10n.settingsSectionAutoSync)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                L10n.string(L10n.settingsBackgroundAutoSync),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f).padding(end = 12.dp),
            )
            Switch(
                checked = state.autoSync,
                onCheckedChange = onAutoSyncChange,
            )
        }

        if (state.canTestBgRefresh) {
            HorizontalDivider(
                Modifier.padding(start = 14.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
            )
            TextButton(
                onClick = onTestBg,
                enabled = state.autoSync && !state.bgTestRunning,
                modifier = Modifier.padding(horizontal = 4.dp),
            ) {
                if (state.bgTestRunning) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.size(8.dp))
                }
                Text(L10n.string(L10n.settingsTestBackgroundRefresh))
            }
            state.bgTestStatus?.let { status ->
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun ShortcutsHelpCard() {
    SettingsGroup(title = L10n.string(L10n.settingsSectionShortcuts)) {
        Text(
            L10n.string(L10n.settingsShortcutsHelp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
        )
    }
}

@Composable
private fun AccountCard(onLogout: () -> Unit, logoutError: String? = null) {
    var showLogoutConfirm by rememberSaveable { mutableStateOf(false) }
    if (showLogoutConfirm) {
        AlertDialog(
            onDismissRequest = { showLogoutConfirm = false },
            title = { Text(L10n.string(L10n.settingsLogOut)) },
            text = { Text(L10n.string(L10n.settingsLogOutConfirm)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showLogoutConfirm = false
                        onLogout()
                    },
                ) {
                    Text(
                        L10n.string(L10n.settingsLogOut),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showLogoutConfirm = false }) {
                    Text(L10n.string(L10n.commonCancel))
                }
            },
        )
    }
    SettingsGroup(title = L10n.string(L10n.settingsSectionAccount)) {
        TextButton(
            onClick = { showLogoutConfirm = true },
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(horizontal = 4.dp, vertical = 4.dp),
        ) {
            AppIcon(
                AppIcons.Logout,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.size(8.dp))
            Text(
                L10n.string(L10n.settingsLogOut),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        logoutError?.let { error ->
            Text(
                error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun AboutCard() {
    val uriHandler = LocalUriHandler.current
    val version = remember { appVersionLabel() }
    SettingsGroup(title = L10n.string(L10n.settingsSectionAbout)) {
        StatusRow(label = L10n.string(L10n.settingsVersion), value = version)
        HorizontalDivider(
            Modifier.padding(start = 14.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable { uriHandler.openUri(CREDIT_URL) }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                L10n.string(L10n.settingsCredit),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                L10n.string(L10n.settingsCreditName),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun SettingsGroup(
    title: String,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            title.uppercase(),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp),
        )
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = BrandShapes.Card,
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column {
                content()
            }
        }
    }
}

@Composable
private fun MetricRow(metric: SyncMetric, enabled: Boolean, onToggle: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(
            AppIcons.forMetric(metric.key),
            contentDescription = null,
            tint = if (enabled) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.size(22.dp),
        )
        Text(
            L10n.metric(metric.key),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Switch(checked = enabled, onCheckedChange = onToggle)
    }
}
