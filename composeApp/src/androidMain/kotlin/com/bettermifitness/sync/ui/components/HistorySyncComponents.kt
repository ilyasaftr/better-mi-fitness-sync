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
import androidx.compose.material3.IconButton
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
import com.bettermifitness.sync.i18n.string
import com.bettermifitness.sync.i18n.stringFmt
import com.bettermifitness.sync.theme.BrandShapes
import com.bettermifitness.sync.theme.BrandSpacing
import com.bettermifitness.sync.ui.HistoryCompletionWording
import com.bettermifitness.sync.ui.HistoryRowDetail
import com.bettermifitness.sync.ui.HistoryUiState
import com.bettermifitness.sync.ui.compactHistoryRangeLabel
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

/** "16 Dec" label for a completion date epoch. */
fun historyShortDateLabel(epochSeconds: Long): String {
    if (epochSeconds <= 0L) return ""
    val date = Instant.fromEpochSeconds(epochSeconds)
        .toLocalDateTime(TimeZone.currentSystemDefault()).date
    val month = date.month.name.take(3).lowercase().replaceFirstChar { it.uppercase() }
    return "${date.day} $month"
}

/** Compact custom-range label for the one-line row subtitle. */
fun historyCompactRangeLabel(history: HistoryUiState): String {
    if (history.startEpochSeconds <= 0L || history.endEpochSeconds <= 0L) return ""
    val zone = TimeZone.currentSystemDefault()
    val start = Instant.fromEpochSeconds(history.startEpochSeconds)
        .toLocalDateTime(zone).date
    val end = Instant.fromEpochSeconds(history.endEpochSeconds)
        .toLocalDateTime(zone).date
    return compactHistoryRangeLabel(start, end)
}

/** Localized label naming the range a history run covered. */
@Composable
fun historyChoiceLabel(history: HistoryUiState): String = when (history.choice) {
    "DAYS_90" -> L10n.string(L10n.historyLast90)
    "YEAR_1" -> L10n.string(L10n.historyLastYear)
    "CUSTOM" -> L10n.stringFmt(
        L10n.historyRangeLabel,
        historyDateLabel(history.startEpochSeconds),
        historyDateLabel(history.endEpochSeconds),
    )
    else -> L10n.string(L10n.historyEntire)
}

@Composable
fun HistoryActionRow(
    history: HistoryUiState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // Title always names the feature; state and its scope live in the
    // subtitle, so a bounded run never reads as "history synced".
    val title = L10n.string(L10n.historySyncOlder)
    val detail = when (history.rowDetail) {
        HistoryRowDetail.RUNNING -> L10n.stringFmt(
            L10n.historyRunningDetail,
            historyPeriodLabel(history.currentPeriodStartEpochSeconds),
        )
        HistoryRowDetail.STOPPED -> L10n.stringFmt(
            L10n.historyStoppedDetail,
            historyPeriodLabel(history.cursorEpochSeconds),
        )
        HistoryRowDetail.FAILED_RETRY ->
            L10n.stringFmt(L10n.historyFailedDetail, history.failedCount)
        HistoryRowDetail.FAILED ->
            history.message ?: L10n.string(L10n.historyFailedTitle)
        HistoryRowDetail.COMPLETED_ENTIRE -> L10n.stringFmt(
            L10n.historyEntireSyncedDetail,
            historyShortDateLabel(history.completedAtEpochSeconds),
        )
        HistoryRowDetail.COMPLETED_NO_OLDER ->
            L10n.string(L10n.historyNoOlderTitle)
        HistoryRowDetail.COMPLETED_CUSTOM -> L10n.stringFmt(
            L10n.historySyncedRangeDetail,
            historyCompactRangeLabel(history),
        )
        HistoryRowDetail.COMPLETED_BOUNDED -> L10n.stringFmt(
            L10n.historyScopedSyncedDetail,
            historyChoiceLabel(history),
            historyShortDateLabel(history.completedAtEpochSeconds),
        )
        HistoryRowDetail.NEVER_RUN -> L10n.string(L10n.historySyncOlderDetail)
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
                maxLines = 1,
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
        history.isCompleted -> when (history.completionWording) {
            HistoryCompletionWording.ENTIRE_SYNCED ->
                L10n.string(L10n.historyEntireSyncedTitle)
            HistoryCompletionWording.NO_OLDER_HISTORY ->
                L10n.string(L10n.historyNoOlderTitle)
            HistoryCompletionWording.FINISHED ->
                L10n.string(L10n.historyFinishedTitle)
            HistoryCompletionWording.NO_NEW_DATA_IN_RANGE ->
                L10n.string(L10n.historyNoNewDataTitle)
        }
        else -> L10n.string(L10n.historyResume)
    }
    val completedDetail = if (history.isCompleted) {
        when (history.completionWording) {
            HistoryCompletionWording.ENTIRE_SYNCED -> L10n.stringFmt(
                L10n.historyFinishedDetail,
                historyDateLabel(history.completedAtEpochSeconds),
            )
            HistoryCompletionWording.NO_OLDER_HISTORY ->
                L10n.string(L10n.historyNoOlderDetail)
            HistoryCompletionWording.FINISHED -> historyChoiceLabel(history)
            HistoryCompletionWording.NO_NEW_DATA_IN_RANGE ->
                L10n.string(L10n.historyNoNewDataDetail)
        }
    } else {
        null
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
            completedDetail?.let { detail ->
                Text(
                    detail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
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

/**
 * One-time backfill sheet (mockup v5): fits its content instead of
 * expanding full screen, Custom range expands inline with From/To
 * fields, and the date picker is a page inside the sheet rather than
 * a dialog stacked on it. No Cancel button; the close icon and
 * swipe-down dismiss, Start stays pinned in the footer.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryRangeSheet(
    rangeDays: Int,
    onDismiss: () -> Unit,
    onStart: (choice: String, customStartEpochSeconds: Long, customEndEpochSeconds: Long) -> Unit,
) {
    var choice by remember { mutableStateOf("ENTIRE") }
    var customStart by remember {
        mutableLongStateOf(Clock.System.now().epochSeconds - 365L * 24L * 60L * 60L)
    }
    var customEnd by remember {
        mutableLongStateOf(Clock.System.now().epochSeconds)
    }
    // null = options page; "FROM"/"TO" = date page inside the sheet.
    var datePage by remember { mutableStateOf<String?>(null) }
    val requestNotificationPermission = rememberHistoryNotificationPermissionRequester()
    val customSelected = choice == "CUSTOM"

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (datePage == null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 560.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = BrandSpacing.ScreenHorizontal),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            L10n.string(L10n.historySyncOlder),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = onDismiss) {
                            AppIcon(
                                AppIcons.Close,
                                L10n.string(L10n.commonCancel),
                                Modifier.size(22.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Text(
                        L10n.stringFmt(L10n.historySheetDetailAndroid, rangeDays),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(2.dp))
                    HistoryOptionRow(
                        title = L10n.string(L10n.historyEntire),
                        detail = if (customSelected) {
                            null
                        } else {
                            L10n.string(L10n.historyEntireDetail)
                        },
                        selected = choice == "ENTIRE",
                        onClick = { choice = "ENTIRE" },
                    )
                    HistoryOptionRow(
                        title = L10n.string(L10n.historyLast90),
                        detail = if (customSelected) {
                            null
                        } else {
                            L10n.string(L10n.historyLast90Detail)
                        },
                        selected = choice == "DAYS_90",
                        onClick = { choice = "DAYS_90" },
                    )
                    HistoryOptionRow(
                        title = L10n.string(L10n.historyLastYear),
                        detail = if (customSelected) {
                            null
                        } else {
                            L10n.string(L10n.historyLastYearDetail)
                        },
                        selected = choice == "YEAR_1",
                        onClick = { choice = "YEAR_1" },
                    )
                    HistoryOptionRow(
                        title = L10n.string(L10n.historyCustom),
                        detail = if (customSelected) {
                            null
                        } else {
                            L10n.string(L10n.historyCustomDetail)
                        },
                        selected = customSelected,
                        onClick = { choice = "CUSTOM" },
                        expandedContent = if (customSelected) {
                            {
                                HistoryDateField(
                                    label = L10n.string(L10n.historyFrom),
                                    epochSeconds = customStart,
                                    onClick = { datePage = "FROM" },
                                )
                                HistoryDateField(
                                    label = L10n.string(L10n.historyTo),
                                    epochSeconds = customEnd,
                                    onClick = { datePage = "TO" },
                                )
                            }
                        } else {
                            null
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
                ) {
                    PrimaryButton(
                        text = L10n.string(L10n.historyStart),
                        onClick = {
                            requestNotificationPermission()
                            // Keep From before To without an error state.
                            val from = minOf(customStart, customEnd)
                            val to = maxOf(customStart, customEnd)
                            onStart(choice, from, to)
                        },
                        icon = null,
                    )
                }
            } else {
                val editingFrom = datePage == "FROM"
                val pickerState = rememberDatePickerState(
                    initialSelectedDateMillis = (if (editingFrom) customStart else customEnd) * 1000L,
                    selectableDates = object : SelectableDates {
                        override fun isSelectableDate(utcTimeMillis: Long): Boolean =
                            utcTimeMillis <= Clock.System.now().toEpochMilliseconds()
                    },
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = BrandSpacing.ScreenHorizontal),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { datePage = null }) {
                        AppIcon(
                            AppIcons.ArrowBack,
                            L10n.string(L10n.commonCancel),
                            Modifier.size(22.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        L10n.string(
                            if (editingFrom) L10n.historyFromDate else L10n.historyToDate,
                        ),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                // Fixed height: months have 5 or 6 week rows, and a
                // height that follows the month makes the whole sheet
                // shift while paging through the calendar.
                DatePicker(
                    state = pickerState,
                    showModeToggle = false,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(480.dp),
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = BrandSpacing.ScreenHorizontal)
                        .padding(top = 10.dp, bottom = 20.dp),
                ) {
                    PrimaryButton(
                        text = L10n.string(L10n.syncStatusDone),
                        onClick = {
                            pickerState.selectedDateMillis?.let { millis ->
                                if (editingFrom) {
                                    customStart = millis / 1000L
                                } else {
                                    // End of the picked day, so that day is included.
                                    customEnd = millis / 1000L + 24L * 60L * 60L - 1L
                                }
                            }
                            datePage = null
                        },
                        icon = null,
                    )
                }
            }
        }
    }
}

@Composable
private fun HistoryDateField(
    label: String,
    epochSeconds: Long,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.25f),
        )
        Surface(
            shape = BrandShapes.Chip,
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier
                .weight(0.75f)
                .clickable(onClick = onClick),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    historyDateLabel(epochSeconds),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                AppIcon(
                    AppIcons.ChevronRight,
                    null,
                    Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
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
    expandedContent: (@Composable () -> Unit)? = null,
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
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 54.dp)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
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
            }
            if (expandedContent != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 58.dp, end = 16.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    expandedContent()
                }
            }
        }
    }
}
