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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bettermifitness.sync.i18n.L10n
import com.bettermifitness.sync.i18n.string
import com.bettermifitness.sync.i18n.stringFmt
import com.bettermifitness.sync.platform.appVersionLabel
import com.bettermifitness.sync.platform.openPerAppLanguageSettings
import com.bettermifitness.sync.platform.shareLocalExport
import com.bettermifitness.sync.platform.supportsDynamicColor
import com.bettermifitness.sync.platform.supportsPerAppLanguage
import com.bettermifitness.sync.theme.BrandShapes
import com.bettermifitness.sync.theme.BrandSpacing
import com.bettermifitness.sync.ui.SyncMetric
import com.bettermifitness.sync.ui.HistoryUiState
import com.bettermifitness.sync.ui.components.HistoryActionRow
import com.bettermifitness.sync.ui.components.rememberHistoryNotificationPermissionRequester
import com.bettermifitness.sync.ui.components.HistoryRangeSheet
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
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    onLogout: () -> Unit = {},
    onOpenSync: () -> Unit = {},
) {
    val state by viewModel.uiState.collectAsState()
    var showHistorySheet by rememberSaveable { mutableStateOf(false) }
    if (showHistorySheet) {
        HistoryRangeSheet(
            rangeDays = state.rangeDays,
            onDismiss = { showHistorySheet = false },
            onStart = { choice, customStart, customEnd ->
                showHistorySheet = false
                viewModel.startHistorySync(choice, customStart, customEnd)
                onOpenSync()
            },
        )
    }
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
                    history = state.history,
                    onHistoryClick = {
                        when {
                            state.history.isRunning -> onOpenSync()
                            state.history.canResume -> {
                                viewModel.resumeHistorySync()
                                onOpenSync()
                            }
                            else -> showHistorySheet = true
                        }
                    },
                )
                AutoSyncCard(
                    state = state,
                    onAutoSyncChange = viewModel::setAutoSync,
                    onNotificationsChange = viewModel::setNotificationsEnabled,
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
            StatusCard(state)

            if (state.showShortcutsHelp) {
                ShortcutsHelpCard()
            }

            val exportContext = LocalContext.current
            val exportTitle = L10n.string(L10n.settingsExportLocalData)
            LocalDataCard(
                state = state,
                healthName = healthName,
                onErase = viewModel::eraseLocalData,
                onExport = {
                    viewModel.prepareExport { bundle ->
                        if (!shareLocalExport(exportContext, bundle, exportTitle)) {
                            viewModel.reportExportFailed()
                        }
                    }
                },
            )
            DiagnosticsCard(
                state = state,
                onShare = viewModel::prepareDiagnostics,
            )
            AccountCard(onLogout = viewModel::logout, logoutError = state.logoutError)
            AboutCard()

            Spacer(Modifier.height(16.dp))
        }
    }
}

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
private fun HowFarBackCard(
    rangeDays: Int,
    onRangeSelected: (Int) -> Unit,
    history: HistoryUiState,
    onHistoryClick: () -> Unit,
) {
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
        HorizontalDivider(
            Modifier.padding(start = 14.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
        )
        HistoryActionRow(history = history, onClick = onHistoryClick)
    }
}

@Composable
private fun AutoSyncCard(
    state: SettingsUiState,
    onAutoSyncChange: (Boolean) -> Unit,
    onNotificationsChange: (Boolean) -> Unit,
    onTestBg: () -> Unit,
) {
    val requestNotificationPermission = rememberHistoryNotificationPermissionRequester()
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
                onCheckedChange = { enabled ->
                    // Failure alerts are part of auto-sync; ask once here
                    // instead of silently never alerting.
                    if (enabled && state.notificationsEnabled) {
                        requestNotificationPermission()
                    }
                    onAutoSyncChange(enabled)
                },
            )
        }
        HorizontalDivider(
            Modifier.padding(start = 14.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(
                    L10n.string(L10n.settingsNotifications),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    L10n.string(L10n.settingsNotificationsDetail),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = state.notificationsEnabled,
                onCheckedChange = { enabled ->
                    if (enabled) requestNotificationPermission()
                    onNotificationsChange(enabled)
                },
                modifier = Modifier.semantics {
                    contentDescription = L10n.text(L10n.settingsNotifications)
                },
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
private fun LocalDataCard(
    state: SettingsUiState,
    healthName: String,
    onErase: () -> Unit,
    onExport: () -> Unit,
) {
    var showEraseConfirm by rememberSaveable { mutableStateOf(false) }
    if (showEraseConfirm) {
        AlertDialog(
            onDismissRequest = { showEraseConfirm = false },
            title = { Text(L10n.string(L10n.settingsEraseLocalData)) },
            text = {
                Text(L10n.stringFmt(L10n.settingsEraseLocalDataConfirm, healthName))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showEraseConfirm = false
                        onErase()
                    },
                ) {
                    Text(
                        L10n.string(L10n.settingsEraseLocalData),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showEraseConfirm = false }) {
                    Text(L10n.string(L10n.commonCancel))
                }
            },
        )
    }
    SettingsGroup(title = L10n.string(L10n.settingsSectionLocalData)) {
        Text(
            text = state.localDataLabel ?: L10n.string(L10n.healthChecking),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
        )
        HorizontalDivider(
            Modifier.padding(start = 14.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
        )
        Text(
            text = L10n.string(L10n.settingsExportLocalDataDetail),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
        )
        TextButton(
            onClick = onExport,
            enabled = !state.exportingLocalData && !state.erasingLocalData &&
                (state.localRecordCount ?: 0L) > 0L,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(horizontal = 4.dp, vertical = 4.dp),
        ) {
            if (state.exportingLocalData) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.size(8.dp))
            }
            Text(
                L10n.string(
                    if (state.exportingLocalData) {
                        L10n.settingsExportingLocalData
                    } else {
                        L10n.settingsExportLocalData
                    },
                ),
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        HorizontalDivider(
            Modifier.padding(start = 14.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
        )
        TextButton(
            onClick = { showEraseConfirm = true },
            enabled = !state.erasingLocalData && (state.localRecordCount ?: 0L) > 0L,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(horizontal = 4.dp, vertical = 4.dp),
        ) {
            if (state.erasingLocalData) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.size(8.dp))
            }
            Text(
                L10n.string(L10n.settingsEraseLocalData),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        state.localDataMessage?.let { message ->
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = if (state.localDataIsError) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun DiagnosticsCard(
    state: SettingsUiState,
    onShare: ((String) -> Unit) -> Unit,
) {
    val context = LocalContext.current
    SettingsGroup(title = L10n.string(L10n.settingsSectionDiagnostics)) {
        Text(
            text = L10n.string(L10n.settingsShareDiagnosticsDetail),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
        )
        HorizontalDivider(
            Modifier.padding(start = 14.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
        )
        TextButton(
            onClick = { onShare { text -> shareDiagnostics(context, text) } },
            enabled = !state.preparingDiagnostics,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .padding(horizontal = 4.dp, vertical = 4.dp),
        ) {
            if (state.preparingDiagnostics) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.size(8.dp))
            }
            Text(
                text = if (state.preparingDiagnostics) {
                    L10n.string(L10n.settingsPreparingDiagnostics)
                } else {
                    L10n.string(L10n.settingsShareDiagnostics)
                },
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        state.diagnosticsMessage?.let { message ->
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = if (state.diagnosticsIsError) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
            )
        }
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
