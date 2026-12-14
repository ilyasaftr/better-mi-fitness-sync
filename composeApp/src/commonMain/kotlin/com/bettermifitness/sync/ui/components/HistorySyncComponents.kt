package com.bettermifitness.sync.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.bettermifitness.sync.i18n.L10n
import com.bettermifitness.sync.theme.BrandShapes
import com.bettermifitness.sync.theme.BrandSpacing
import com.bettermifitness.sync.ui.HistoryUiState
import com.bettermifitness.sync.ui.icons.AppIcon
import com.bettermifitness.sync.ui.icons.AppIcons
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/**
 * Reusable history-backfill components (issue #100), mirroring the iOS
 * `HistorySyncComponents` one-to-one: same row, sheet, option rows and
 * progress card on both platforms, fed by the shared [HistoryUiState].
 */

/** "June 2024" label for a period start epoch. */
fun historyPeriodLabel(epochSeconds: Long): String {
    if (epochSeconds <= 0L) return ""
    val date = Instant.fromEpochSeconds(epochSeconds)
        .toLocalDateTime(TimeZone.currentSystemDefault()).date
    val month = date.month.name.lowercase().replaceFirstChar { it.uppercase() }
    return "$month ${date.year}"
}

/** "1 Jan 2023" label for a picked start date epoch. */
fun historyDateLabel(epochSeconds: Long): String {
    if (epochSeconds <= 0L) return ""
    val date = Instant.fromEpochSeconds(epochSeconds)
        .toLocalDateTime(TimeZone.currentSystemDefault()).date
    val month = date.month.name.take(3).lowercase().replaceFirstChar { it.uppercase() }
    return "${date.day} $month ${date.year}"
}

@Composable
fun HistoryActionRow(
    history: HistoryUiState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val (title, detail) = when {
        history.isRunning -> L10n.string(L10n.historySyncing) to
            L10n.stringFmt(
                L10n.historyRunningDetail,
                historyPeriodLabel(history.currentPeriodStartEpochSeconds),
            )
        history.status == "STOPPED" -> L10n.string(L10n.historyResume) to
            L10n.stringFmt(
                L10n.historyStoppedDetail,
                historyPeriodLabel(history.cursorEpochSeconds),
            )
        history.status == "FAILED" -> L10n.string(
            if (history.failedCount > 0) L10n.historyRetryRemaining else L10n.historyResume,
        ) to if (history.failedCount > 0) {
            L10n.stringFmt(L10n.historyFailedDetail, history.failedCount)
        } else {
            history.message ?: L10n.string(L10n.historyFailedTitle)
        }
        history.isCompleted && history.foundData -> L10n.string(L10n.historyDoneTitle) to
            L10n.stringFmt(
                L10n.historyDoneDetail,
                historyDateLabel(history.completedAtEpochSeconds),
            )
        history.isCompleted -> L10n.string(L10n.historyNoOlderTitle) to
            L10n.string(L10n.historyNoOlderDetail)
        else -> L10n.string(L10n.historySyncOlder) to
            L10n.string(L10n.historySyncOlderDetail)
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconWell(
            icon = AppIcons.Sync,
            accent = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(36.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                detail,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (history.isRunning) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        } else {
            AppIcon(
                AppIcons.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
fun HistoryProgressCard(
    history: HistoryUiState,
    modifier: Modifier = Modifier,
) {
    val title = when {
        history.isRunning -> L10n.string(L10n.historySyncing)
        history.status == "FAILED" -> L10n.string(L10n.historyFailedTitle)
        history.isCompleted && history.foundData -> L10n.string(L10n.historyDoneTitle)
        history.isCompleted -> L10n.string(L10n.historyNoOlderTitle)
        else -> L10n.string(L10n.historyResume)
    }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = BrandShapes.Card,
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            Modifier.padding(BrandSpacing.CardPadding),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (history.isRunning || history.canResume) {
                if (history.totalPeriods > 0) {
                    LinearProgressIndicator(
                        progress = {
                            (history.periodsDone.toFloat() / history.totalPeriods)
                                .coerceIn(0f, 1f)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else if (history.isRunning) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        when {
                            history.isRunning -> L10n.stringFmt(
                                L10n.historyNowSyncing,
                                historyPeriodLabel(
                                    history.currentPeriodStartEpochSeconds,
                                ),
                            )
                            history.status == "FAILED" && history.failedCount > 0 ->
                                L10n.stringFmt(
                                    L10n.historyFailedDetail,
                                    history.failedCount,
                                )
                            else -> L10n.stringFmt(
                                L10n.historyStoppedDetail,
                                historyPeriodLabel(history.cursorEpochSeconds),
                            )
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        if (history.totalPeriods > 0) {
                            L10n.stringFmt(
                                L10n.historyPeriodsDoneTotal,
                                history.periodsDone,
                                history.totalPeriods,
                            )
                        } else {
                            L10n.stringFmt(L10n.historyPeriodsDone, history.periodsDone)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (history.isRunning) {
                Text(
                    L10n.string(L10n.historyLeaveNote),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            history.message?.takeIf { history.status == "FAILED" }?.let { message ->
                Text(
                    message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryRangeSheet(
    rangeDays: Int,
    onDismiss: () -> Unit,
    onStart: (choice: String, customStartEpochSeconds: Long) -> Unit,
) {
    var choice by remember { mutableStateOf("ENTIRE") }
    var customStart by remember {
        mutableLongStateOf(Clock.System.now().epochSeconds - 365L * 24L * 60L * 60L)
    }
    var showDatePicker by remember { mutableStateOf(false) }
    val requestNotificationPermission = rememberHistoryNotificationPermissionRequester()

    if (showDatePicker) {
        val pickerState = rememberDatePickerState(
            initialSelectedDateMillis = customStart * 1000L,
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long): Boolean =
                    utcTimeMillis <= Clock.System.now().toEpochMilliseconds()
            },
        )
        // DatePickerDialog keeps its confirm/cancel row pinned below the
        // calendar; an AlertDialog around a raw DatePicker pushed the
        // buttons off screen on shorter phones.
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        pickerState.selectedDateMillis?.let { millis ->
                            customStart = millis / 1000L
                            choice = "CUSTOM"
                        }
                        showDatePicker = false
                    },
                ) {
                    Text(L10n.string(L10n.syncStatusDone))
                }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) {
                    Text(L10n.string(L10n.commonCancel))
                }
            },
        ) {
            DatePicker(state = pickerState, showModeToggle = false)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        // Options scroll; Start and Cancel stay pinned in the footer so
        // they are always visible, including with Custom expanded.
        Column(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    // Cap the scrolling area so the pinned footer below
                    // stays on screen even on short phones.
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = BrandSpacing.ScreenHorizontal),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    L10n.string(L10n.historySyncOlder),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    L10n.stringFmt(L10n.historySheetDetailAndroid, rangeDays),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(2.dp))
                HistoryOptionRow(
                    title = L10n.string(L10n.historyEntire),
                    detail = L10n.string(L10n.historyEntireDetail),
                    selected = choice == "ENTIRE",
                    onClick = { choice = "ENTIRE" },
                )
                HistoryOptionRow(
                    title = L10n.string(L10n.historyLast90),
                    detail = L10n.string(L10n.historyLast90Detail),
                    selected = choice == "DAYS_90",
                    onClick = { choice = "DAYS_90" },
                )
                HistoryOptionRow(
                    title = L10n.string(L10n.historyLastYear),
                    detail = null,
                    selected = choice == "YEAR_1",
                    onClick = { choice = "YEAR_1" },
                )
                HistoryOptionRow(
                    title = L10n.string(L10n.historyCustom),
                    detail = L10n.string(L10n.historyCustomDetail),
                    selected = choice == "CUSTOM",
                    onClick = { choice = "CUSTOM" },
                    trailing = {
                        Surface(
                            shape = BrandShapes.Chip,
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.clickable {
                                choice = "CUSTOM"
                                showDatePicker = true
                            },
                        ) {
                            Text(
                                historyDateLabel(customStart),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(
                                    horizontal = 12.dp,
                                    vertical = 7.dp,
                                ),
                            )
                        }
                    },
                )
                Spacer(Modifier.height(4.dp))
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = BrandSpacing.ScreenHorizontal)
                    .padding(top = 10.dp, bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                PrimaryButton(
                    text = L10n.string(L10n.historyStart),
                    onClick = {
                        requestNotificationPermission()
                        onStart(choice, customStart)
                    },
                    icon = null,
                )
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(L10n.string(L10n.commonCancel))
                }
            }
        }
    }
}

@Composable
fun HistoryOptionRow(
    title: String,
    detail: String?,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        shape = BrandShapes.CardMd,
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
        } else {
            MaterialTheme.colorScheme.surface
        },
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.outlineVariant
            },
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 58.dp)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = selected, onClick = onClick)
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (detail != null) {
                    Text(
                        detail,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            trailing?.invoke()
        }
    }
}
