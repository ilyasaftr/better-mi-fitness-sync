package com.bettermifitness.sync.ui.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bettermifitness.sync.i18n.L10n
import com.bettermifitness.sync.i18n.string
import com.bettermifitness.sync.i18n.stringFmt
import com.bettermifitness.sync.data.repository.SyncState
import com.bettermifitness.sync.theme.BrandSpacing
import com.bettermifitness.sync.ui.HistoryPrimaryAction
import com.bettermifitness.sync.ui.SyncMetric
import com.bettermifitness.sync.ui.components.HistoryProgressCard
import com.bettermifitness.sync.ui.components.HistoryRangeSheet
import com.bettermifitness.sync.ui.components.PrimaryButton
import com.bettermifitness.sync.ui.components.SecondaryButton
import com.bettermifitness.sync.ui.components.StickyCtaBar
import com.bettermifitness.sync.ui.icons.AppIcon
import com.bettermifitness.sync.ui.icons.AppIcons

/**
 * Sync screen (parity with iOS SyncView): metric list + sticky Sync now.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SyncScreen(viewModel: SyncViewModel, onBack: () -> Unit) {
    val state by viewModel.uiState.collectAsState()

    val snackbarHostState = remember { SnackbarHostState() }
    val haptics = LocalHapticFeedback.current
    // Success / nothing-to-sync is transient: snackbar + haptic. Failures and
    // partial results keep their persistent inline banner (live region below),
    // so they are not duplicated in a snackbar.
    LaunchedEffect(state.outcomeSequence) {
        val message = state.outcomeMessage
        if (message != null) {
            if (state.outcomeIsWarning) {
                // Partial result: banner stays inline, haptic still reports it.
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            } else {
                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                snackbarHostState.showSnackbar(message)
            }
        }
    }
    LaunchedEffect(state.outcomeSequence) {
        if (state.outcomeSequence > 0 && state.permissionError != null) {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        }
    }

    val healthName = state.healthServiceName.ifBlank { L10n.string(L10n.healthFallback) }
    val metrics = state.visibleMetrics
    var showHistorySheet by rememberSaveable { mutableStateOf(false) }
    if (showHistorySheet) {
        HistoryRangeSheet(
            rangeDays = state.rangeDays,
            onDismiss = { showHistorySheet = false },
            onStart = { choice, customStart, customEnd ->
                showHistorySheet = false
                viewModel.startHistorySync(choice, customStart, customEnd)
            },
        )
    }
    val history = state.history
    // A completed history result is transient: it shows only when the
    // run finishes while this screen is open, and a later standard
    // sync clears it so it never leaks into standard sync.
    var historyCompletedThisSession by remember { mutableStateOf(false) }
    // Track having seen the run in progress, not just the previous
    // status value: opening this screen mid-run must still count, so
    // the subtitle keeps naming the history range through completion
    // instead of reverting to the standard range.
    var sawHistoryRunning by remember { mutableStateOf(history.isRunning) }
    LaunchedEffect(history.status) {
        if (history.isRunning) sawHistoryRunning = true
        if (sawHistoryRunning && history.isCompleted) {
            historyCompletedThisSession = true
        }
    }
    LaunchedEffect(state.isSyncing) {
        if (state.isSyncing) historyCompletedThisSession = false
    }
    val daysLabel = when {
        history.showsHistorySubtitle(historyCompletedThisSession) ->
            when (history.choice) {
            "DAYS_90" -> L10n.string(L10n.historyLast90)
            "YEAR_1" -> L10n.string(L10n.historyLastYear)
            "CUSTOM" -> L10n.stringFmt(
                L10n.historyRangeLabel,
                com.bettermifitness.sync.ui.components.historyDateLabel(
                    history.startEpochSeconds,
                ),
                com.bettermifitness.sync.ui.components.historyDateLabel(
                    history.endEpochSeconds,
                ),
            )
            else -> L10n.string(L10n.historyEntire)
        }
        state.rangeDays == 1 -> L10n.string(L10n.syncLastOneDay)
        else -> L10n.stringFmt(L10n.syncLastNDays, state.rangeDays)
    }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(L10n.string(L10n.syncTitle), fontWeight = FontWeight.SemiBold) },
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
        bottomBar = {
            StickyCtaBar(modifier = Modifier.navigationBarsPadding()) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val primaryEnabled = history.primaryEnabled(
                        state.isSyncing, state.healthAvailable, metrics.isNotEmpty(),
                    )
                    when (history.primaryAction) {
                        HistoryPrimaryAction.STOP -> SecondaryButton(
                            text = L10n.string(L10n.historyStop),
                            onClick = viewModel::stopHistorySync,
                            enabled = primaryEnabled,
                        )
                        HistoryPrimaryAction.RESUME,
                        HistoryPrimaryAction.RETRY -> PrimaryButton(
                            text = L10n.string(
                                if (history.primaryAction == HistoryPrimaryAction.RETRY) {
                                    L10n.historyRetryRemaining
                                } else L10n.historyResume,
                            ),
                            onClick = viewModel::resumeHistorySync,
                            enabled = primaryEnabled,
                            icon = AppIcons.Sync,
                        )
                        HistoryPrimaryAction.SYNC -> PrimaryButton(
                            text = L10n.string(
                                if (state.isSyncing) L10n.homeSyncing else L10n.syncNow,
                            ),
                            onClick = viewModel::startSync,
                            enabled = primaryEnabled,
                            loading = state.isSyncing,
                            icon = AppIcons.Sync,
                        )
                    }
                    if (!state.healthAvailable) {
                        TextButton(
                            onClick = viewModel::openHealthService,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(L10n.textFmt(L10n.syncOpenHealth, healthName))
                        }
                    }
                }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = BrandSpacing.ScreenHorizontal)
                .padding(top = 12.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                daysLabel,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val standardSyncDone = metrics.isNotEmpty() && metrics.all { metric ->
                viewModel.stateFor(state.progress, metric.key) is SyncState.Success
            }
            if (history.showsNeedOlderEntry(
                    standardSyncing = state.isSyncing,
                    standardSyncDone = standardSyncDone,
                    hasMetrics = metrics.isNotEmpty(),
                )
            ) {
                TextButton(
                    onClick = { showHistorySheet = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(L10n.string(L10n.historyNeedOlder))
                }
            }
            if (history.showsProgressCard(state.isSyncing, historyCompletedThisSession)) {
                HistoryProgressCard(history = history)
            }

            state.permissionError?.let { err ->
                CompactBanner(err, isError = true)
            }
            state.availabilityHint?.let { hint ->
                CompactBanner(hint, isError = false)
            }
            if (state.outcomeIsWarning) {
                state.outcomeMessage?.let { CompactBanner(it, isError = false) }
            }

            if (!state.prefsReady) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 20.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    }
                }
            } else if (metrics.isEmpty()) {
                Text(
                    if (state.healthAvailable) {
                        L10n.string(L10n.syncNoMetrics)
                    } else {
                        L10n.string(L10n.syncPreparing)
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 40.dp),
                )
            } else {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface,
                ) {
                    Column {
                        metrics.forEachIndexed { index, metric ->
                            MetricRow(
                                metric = metric,
                                syncState = viewModel.stateFor(state.progress, metric.key),
                            )
                            if (index < metrics.lastIndex) {
                                HorizontalDivider(Modifier.padding(start = 48.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactBanner(text: String, isError: Boolean) {
    val color = if (isError) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.tertiary
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(12.dp),
        color = color.copy(alpha = 0.12f),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = color,
            modifier = Modifier.padding(12.dp),
        )
    }
}

@Composable
private fun MetricRow(metric: SyncMetric, syncState: SyncState) {
    val (label, color) = when (syncState) {
        is SyncState.InProgress -> L10n.string(L10n.syncStatusSyncing) to MaterialTheme.colorScheme.primary
        is SyncState.Progress ->
            "${L10n.string(L10n.syncStatusSyncing)} ${syncState.done}/${syncState.total}" to
                MaterialTheme.colorScheme.primary
        is SyncState.Success -> L10n.string(L10n.syncStatusDone) to MaterialTheme.colorScheme.primary
        is SyncState.Error -> L10n.string(L10n.syncStatusFailed) to MaterialTheme.colorScheme.error
        is SyncState.Idle, is SyncState.Skipped ->
            L10n.string(L10n.syncStatusWaiting) to MaterialTheme.colorScheme.onSurfaceVariant
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .semantics(mergeDescendants = true) { stateDescription = label }
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppIcon(
            AppIcons.forMetric(metric.key),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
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
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
            modifier = Modifier.widthIn(min = 88.dp),
        ) {
            when (syncState) {
                is SyncState.InProgress, is SyncState.Progress ->
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                is SyncState.Success ->
                    AppIcon(
                        AppIcons.CheckCircle,
                        null,
                        Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                is SyncState.Error ->
                    AppIcon(
                        AppIcons.ErrorOutline,
                        null,
                        Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.error,
                    )
                is SyncState.Idle, is SyncState.Skipped -> { }
            }
            Text(
                label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
                color = color,
                maxLines = 2,
                textAlign = TextAlign.End,
            )
        }
    }
}
