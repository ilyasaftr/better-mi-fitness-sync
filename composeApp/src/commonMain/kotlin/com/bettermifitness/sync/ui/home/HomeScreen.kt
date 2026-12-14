package com.bettermifitness.sync.ui.home

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bettermifitness.sync.i18n.L10n
import com.bettermifitness.sync.sync.SyncOutcome
import kotlinx.coroutines.launch
import com.bettermifitness.sync.theme.BrandColors
import com.bettermifitness.sync.theme.BrandShapes
import com.bettermifitness.sync.theme.BrandSpacing
import com.bettermifitness.sync.ui.components.PrimaryButton
import com.bettermifitness.sync.ui.components.StickyCtaBar
import com.bettermifitness.sync.ui.icons.AppIcon
import com.bettermifitness.sync.ui.icons.AppIcons
import mi_fitness_app.composeapp.generated.resources.Res
import mi_fitness_app.composeapp.generated.resources.coach_bara_celebrate
import mi_fitness_app.composeapp.generated.resources.coach_bara_flex
import org.jetbrains.compose.resources.painterResource

/**
 * Home hub (parity with iOS SwiftUI HomeView):
 * account hero → optional banner → Setup → Activity → sticky Sync CTA.
 * No live health values — those live in Health Connect / Apple Health.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    viewModel: HomeViewModel,
    onSyncClick: () -> Unit,
    onSettingsClick: () -> Unit,
    onDashboardClick: () -> Unit = {},
    onLogout: () -> Unit,
) {
    val state by viewModel.uiState.collectAsState()

    LaunchedEffect(state.loggedOut) {
        if (state.loggedOut) {
            viewModel.consumeLoggedOut()
            onLogout()
        }
    }
    LaunchedEffect(Unit) {
        viewModel.loadProfile()
        viewModel.refreshHealthReadiness()
    }

    val snackbarHostState = remember { SnackbarHostState() }
    val snackbarScope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    // Failures stay inline until a later run succeeds; only success is transient.
    var failureMessage by remember { mutableStateOf<String?>(null) }
    // Transient feedback for a sync that finishes while Home is visible,
    // using that run's own outcome (a background failure must not announce
    // the previous foreground success). Persistent status stays in Activity.
    LaunchedEffect(viewModel) {
        viewModel.completedOutcomes.collect { completed ->
            val outcome = completed.outcome
            // Background no-ops (auto-sync off, nothing enabled) stay silent.
            if (completed.recordAsBackground && outcome is SyncOutcome.Skipped) {
                return@collect
            }
            val message = when (outcome) {
                SyncOutcome.Success -> L10n.text(L10n.syncAllMetricsSynced)
                SyncOutcome.Skipped -> L10n.text(L10n.syncNothingToSync)
                is SyncOutcome.PartialSuccess -> outcome.summary
                is SyncOutcome.Failed -> outcome.message ?: L10n.text(L10n.syncFailed)
                SyncOutcome.NotLoggedIn -> L10n.text(L10n.syncNotLoggedIn)
                SyncOutcome.HealthUnavailable ->
                    L10n.textFmt(L10n.syncHealthUnavailable, state.healthServiceName)
                SyncOutcome.AlreadyRunning -> return@collect
            }
            val failed = outcome is SyncOutcome.Failed ||
                outcome is SyncOutcome.NotLoggedIn ||
                outcome is SyncOutcome.HealthUnavailable
            haptics.performHapticFeedback(
                if (failed) HapticFeedbackType.LongPress else HapticFeedbackType.Confirm,
            )
            // Don't suspend the collector on the snackbar: completions
            // arriving meanwhile must still be received.
            if (failed) {
                failureMessage = message
            } else {
                failureMessage = null
                snackbarScope.launch { snackbarHostState.showSnackbar(message) }
            }
        }
    }

    val healthName = state.healthServiceName.ifBlank { L10n.string(L10n.healthFallback) }
    val fullName = state.profile?.result?.name?.trim()?.takeIf { it.isNotEmpty() }
    val titleName = fullName ?: L10n.string(L10n.homeAccount)
    val canUpdate = state.prefsReady && state.enabledMetricsCount > 0

    val primaryLabel = when {
        !state.prefsReady -> L10n.string(L10n.homeSyncOptions)
        state.healthNeedsAction -> L10n.string(L10n.healthAllowAccess)
        !canUpdate -> L10n.string(L10n.homeOpenSettings)
        state.isSyncing -> L10n.string(L10n.homeSyncing)
        else -> L10n.string(L10n.homeSyncNow)
    }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = BrandColors.NavyDeep,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = BrandColors.NavyDeep,
                ),
                actions = {
                    IconButton(onClick = onSettingsClick) {
                        AppIcon(
                            AppIcons.Settings,
                            contentDescription = L10n.string(L10n.homeSettingsAccessibility),
                            tint = Color.White,
                        )
                    }
                },
            )
        },
        bottomBar = {
            StickyCtaBar(modifier = Modifier.navigationBarsPadding(), containerColor = BrandColors.NavyDeep) {
                PrimaryButton(
                    text = primaryLabel,
                    onClick = {
                        when {
                            state.healthNeedsAction -> viewModel.openHealthService()
                            !canUpdate -> onSettingsClick()
                            else -> {
                                if (!state.isSyncing) viewModel.startSyncIfIdle()
                                onSyncClick()
                            }
                        }
                    },
                    loading = state.isSyncing,
                    icon = if (!canUpdate && !state.healthNeedsAction) null else AppIcons.Sync,
                )
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = BrandSpacing.ScreenHorizontal)
                .padding(top = 4.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            SyncHeader()
            AccountHero(
                name = titleName,
                subtitle = when {
                    state.profileError != null -> state.profileError ?: L10n.string(L10n.homeSignedIn)
                    state.profile != null -> L10n.string(L10n.homeConnected)
                    else -> L10n.string(L10n.homeLoadingProfile)
                },
                isError = state.profileError != null,
                avatarImageBase64 = state.avatarImageBase64,
            )

            blockingBanner(state, healthName)?.let { banner ->
                BlockingBannerCard(banner)
            }
            failureMessage?.let { message ->
                BlockingBannerCard(
                    Banner(
                        title = L10n.text(L10n.syncFailed),
                        detail = message,
                        error = true,
                    ),
                )
            }

            SetupSection(
                state = state,
                healthName = healthName,
                onHealthClick = {
                    if (state.healthNeedsAction || state.healthWeightReadMissing) {
                        viewModel.openHealthService()
                    }
                },
                onSyncOptionsClick = onSettingsClick,
            )

            Surface(
                modifier = Modifier.fillMaxWidth().clickable { onDashboardClick() },
                shape = RoundedCornerShape(24.dp),
                color = BrandColors.NavyMid,
            ) {
                Row(
                    Modifier.padding(20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Today", color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Text(
                            "Sleep, steps, heart rate and stress from your band, stored on this phone.",
                            color = BrandColors.OnDarkMuted,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    Image(
                        painterResource(Res.drawable.coach_bara_celebrate),
                        contentDescription = null,
                        modifier = Modifier.size(64.dp),
                        contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                    )
                    AppIcon(
                        AppIcons.ChevronRight,
                        contentDescription = null,
                        tint = BrandColors.OnDarkMuted,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            ActivitySection(state = state)
        }
    }
}

@Composable
private fun SyncHeader() {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                "Sync",
                color = Color.White,
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                "Coach Bara keeps your band and Health in step.",
                color = BrandColors.OnDarkMuted,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        Image(
            painterResource(Res.drawable.coach_bara_flex),
            contentDescription = null,
            modifier = Modifier.size(72.dp),
            contentScale = androidx.compose.ui.layout.ContentScale.Fit,
        )
    }
}

@Composable
private fun AccountHero(name: String, subtitle: String, isError: Boolean, avatarImageBase64: String?) {
    val letter = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = BrandColors.NavyMid,
    ) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 20.dp),
    ) {
        AvatarImage(avatarImageBase64) ?: LetterAvatar(letter)
        Text(
            name,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = Color.White,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = if (isError) {
                MaterialTheme.colorScheme.error
            } else {
                BrandColors.OnDarkMuted
            },
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
    }
}

/** Cached avatar image, or null to fall back to the letter avatar. */
@Composable
private fun AvatarImage(imageBase64: String?): Unit? {
    val bytes = remember(imageBase64) {
        imageBase64?.let { runCatching { kotlin.io.encoding.Base64.decode(it) }.getOrNull() }
    } ?: return null
    coil3.compose.AsyncImage(
        model = bytes,
        contentDescription = null,
        contentScale = androidx.compose.ui.layout.ContentScale.Crop,
        modifier = Modifier.size(72.dp).clip(CircleShape),
    )
    return Unit
}

// Initial-letter circle.
@Composable
private fun LetterAvatar(letter: String) {
    Box(
        modifier = Modifier
            .size(72.dp)
            .clip(CircleShape)
            .background(BrandColors.Orange),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            letter,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = Color.White,
        )
    }
}

private data class Banner(val title: String, val detail: String, val error: Boolean)

private fun blockingBanner(state: HomeUiState, healthName: String): Banner? {
    if (state.healthNeedsAction) {
        return Banner(
            title = state.healthStatusTitle.ifBlank {
                L10n.textFmt(L10n.openHealth, healthName)
            },
            detail = state.healthStatusDetail.ifBlank {
                L10n.textFmt(L10n.homeAllowAccessDetail, healthName)
            },
            error = true,
        )
    }
    if (state.healthWeightReadMissing) {
        return Banner(
            title = L10n.text(L10n.healthAllowAccess),
            detail = state.healthStatusDetail,
            error = false,
        )
    }
    if (state.enabledMetricsCount == 0) {
        return Banner(
            title = L10n.text(L10n.homeNothingSelectedTitle),
            detail = L10n.textFmt(L10n.homeNothingSelectedDetail, healthName),
            error = false,
        )
    }
    return null
}

@Composable
private fun BlockingBannerCard(banner: Banner) {
    val accent = if (banner.error) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.tertiary
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(24.dp),
        color = BrandColors.NavyMid,
    ) {
        Column(
            Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                banner.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = accent,
            )
            Text(
                banner.detail,
                style = MaterialTheme.typography.bodySmall,
                color = BrandColors.OnDarkMuted,
            )
        }
    }
}

@Composable
private fun SetupSection(
    state: HomeUiState,
    healthName: String,
    onHealthClick: () -> Unit,
    onSyncOptionsClick: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SectionLabel(L10n.string(L10n.homeSetup))
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = BrandColors.NavyMid,
        ) {
            Column {
                SetupRow(
                    icon = AppIcons.Favorite,
                    badgeColor = if (state.healthNeedsAction) {
                        MaterialTheme.colorScheme.error
                    } else {
                        Color(0xFFFF2D55) // Health-like pink
                    },
                    title = healthName,
                    trailing = when {
                        state.healthNeedsAction || state.healthWeightReadMissing ->
                            L10n.string(L10n.healthAllowAccess)
                        state.healthReady -> L10n.string(L10n.healthReady)
                        else -> state.healthStatusTitle.ifBlank { L10n.string(L10n.healthChecking) }
                    },
                    trailingColor = if (state.healthNeedsAction) {
                        MaterialTheme.colorScheme.error
                    } else {
                        BrandColors.OnDarkMuted
                    },
                    showChevron = state.healthNeedsAction || state.healthWeightReadMissing,
                    onClick = if (state.healthNeedsAction || state.healthWeightReadMissing) {
                        onHealthClick
                    } else {
                        null
                    },
                )
                HorizontalDivider(Modifier.padding(start = 58.dp), color = Color.White.copy(alpha = 0.08f))
                SetupRow(
                    icon = AppIcons.Tune,
                    badgeColor = if (state.enabledMetricsCount == 0) {
                        MaterialTheme.colorScheme.tertiary
                    } else {
                        BrandColors.Orange
                    },
                    title = L10n.string(L10n.homeSyncOptions),
                    detail = planSummary(state),
                    detailColor = if (state.enabledMetricsCount == 0) {
                        MaterialTheme.colorScheme.tertiary
                    } else {
                        BrandColors.OnDarkMuted
                    },
                    showChevron = true,
                    onClick = onSyncOptionsClick,
                )
            }
        }
    }
}

private fun planSummary(state: HomeUiState): String {
    if (!state.prefsReady) return L10n.text(L10n.settingsSyncOptionsLoading)
    if (state.enabledMetricsCount == 0) return L10n.text(L10n.homeNoneSelected)
    val metrics = if (state.enabledMetricsCount == 1) {
        L10n.text(L10n.homeMetricOne)
    } else {
        L10n.textFmt(L10n.homeMetricMany, state.enabledMetricsCount)
    }
    val days = if (state.rangeDays == 1) L10n.text(L10n.homeDayOne) else L10n.textFmt(L10n.homeDayMany, state.rangeDays)
    val auto = if (state.autoSync) L10n.text(L10n.homeAutoOn) else L10n.text(L10n.homeManual)
    return "$metrics · $days · $auto"
}

@Composable
private fun SetupRow(
    icon: org.jetbrains.compose.resources.DrawableResource,
    badgeColor: Color,
    title: String,
    detail: String? = null,
    detailColor: Color = BrandColors.OnDarkMuted,
    trailing: String? = null,
    trailingColor: Color = BrandColors.OnDarkMuted,
    showChevron: Boolean,
    onClick: (() -> Unit)?,
) {
    val rowState = trailing ?: detail
    val rowModifier = Modifier
        .fillMaxWidth()
        .semantics(mergeDescendants = true) {
            if (rowState != null) stateDescription = rowState
        }
        .then(
            if (onClick != null) {
                Modifier.clickable(onClick = onClick)
            } else {
                Modifier
            },
        )
        .padding(horizontal = 16.dp, vertical = 14.dp)

    Row(
        modifier = rowModifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(RoundedCornerShape(7.dp))
                .background(badgeColor),
            contentAlignment = Alignment.Center,
        ) {
            AppIcon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                color = Color.White,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (detail != null) {
                Text(
                    detail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = detailColor,
                )
            }
        }
        if (trailing != null) {
            Text(
                trailing,
                style = MaterialTheme.typography.bodyMedium,
                color = trailingColor,
                maxLines = 2,
                textAlign = TextAlign.End,
            )
        }
        if (showChevron) {
            AppIcon(
                AppIcons.ChevronRight,
                contentDescription = null,
                tint = BrandColors.OnDarkMuted.copy(alpha = 0.7f),
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun ActivitySection(state: HomeUiState) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SectionLabel(L10n.string(L10n.homeActivity))
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = BrandColors.NavyMid,
        ) {
            Column {
                FootnoteRow(
                    title = L10n.string(L10n.homeLastSync),
                    value = lastSyncValue(state),
                    valueColor = lastSyncColor(state),
                )
                HorizontalDivider(Modifier.padding(start = 16.dp), color = Color.White.copy(alpha = 0.08f))
                FootnoteRow(
                    title = L10n.string(L10n.homeBackgroundSync),
                    value = backgroundValue(state),
                    valueColor = if (state.lastBackgroundIsError) {
                        MaterialTheme.colorScheme.error
                    } else {
                        BrandColors.OnDarkMuted
                    },
                )
            }
        }
    }
}

private fun lastSyncValue(state: HomeUiState): String {
    if (state.isSyncing) return L10n.text(L10n.homeSyncing)
    val whenLabel = state.lastSyncLabel
    if (whenLabel == L10n.text(L10n.homeNever)) return L10n.text(L10n.homeNever)
    if (state.lastSyncIsError) return L10n.textFmt(L10n.homeFailedSuffix, whenLabel)
    if (state.lastSyncIsWarning) return L10n.textFmt(L10n.homePartialSuffix, whenLabel)
    return whenLabel
}

@Composable
private fun lastSyncColor(state: HomeUiState): Color = when {
    state.isSyncing -> MaterialTheme.colorScheme.primary
    state.lastSyncIsError -> MaterialTheme.colorScheme.error
    state.lastSyncIsWarning -> MaterialTheme.colorScheme.tertiary
    else -> BrandColors.OnDarkMuted
}

private fun backgroundValue(state: HomeUiState): String {
    val label = state.lastBackgroundLabel
    return if (state.lastBackgroundIsError) L10n.textFmt(L10n.homeFailedSuffix, label) else label
}

@Composable
private fun FootnoteRow(title: String, value: String, valueColor: Color) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) { stateDescription = value }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            style = MaterialTheme.typography.bodyMedium,
            color = BrandColors.OnDarkMuted,
            modifier = Modifier.weight(1f),
        )
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            color = valueColor,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End,
        )
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text.uppercase(),
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.SemiBold,
        color = BrandColors.OnDarkMuted,
        modifier = Modifier.padding(start = 4.dp),
    )
}
