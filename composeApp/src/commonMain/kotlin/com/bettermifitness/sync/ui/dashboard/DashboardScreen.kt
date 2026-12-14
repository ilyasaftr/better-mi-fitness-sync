package com.bettermifitness.sync.ui.dashboard

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.bettermifitness.sync.directble.DirectActivityHistory
import com.bettermifitness.sync.theme.BrandColors
import com.bettermifitness.sync.ui.icons.AppIcon
import com.bettermifitness.sync.ui.icons.AppIcons
import com.bettermifitness.sync.ui.settings.SettingsViewModel

private val CardBg = BrandColors.NavyMid
private val Muted = BrandColors.OnDarkMuted
private const val STEP_GOAL = 10_000

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    onDirectSyncClick: () -> Unit,
) {
    val state by viewModel.uiState.collectAsState()
    LaunchedEffect(Unit) { viewModel.refreshDirectHistory() }
    val history = state.directActivityHistory
    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = BrandColors.NavyDeep,
        topBar = {
            TopAppBar(
                title = {
                    Text("Today", color = Color.White, fontWeight = FontWeight.Bold)
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        AppIcon(AppIcons.ArrowBack, contentDescription = "Back", tint = Color.White)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = BrandColors.NavyDeep),
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (history.recordCount == 0) {
                EmptyState(onDirectSyncClick)
            } else {
                StepsRingCard(history)
                SleepCard(history)
                MetricGrid(history)
                WeekChart(history)
                Text(
                    "${history.recordCount} records stored locally" +
                        if (history.pendingHealthWriteCount > 0) {
                            " · ${history.pendingHealthWriteCount} pending Health write"
                        } else {
                            " · all written to Health"
                        },
                    color = Muted,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun EmptyState(onDirectSyncClick: () -> Unit) {
    Surface(shape = RoundedCornerShape(24.dp), color = CardBg, modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "No local data yet",
                color = Color.White,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            Text(
                "Sync your band directly over Bluetooth and your sleep, heart rate, " +
                    "steps and stress will show here, stored on this phone.",
                color = Muted,
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(
                onClick = onDirectSyncClick,
                colors = ButtonDefaults.buttonColors(containerColor = BrandColors.Orange),
            ) { Text("Set up direct sync", color = Color.White) }
        }
    }
}

@Composable
private fun StepsRingCard(history: DirectActivityHistory) {
    val steps = history.todaySteps ?: 0
    val fraction = (steps.toFloat() / STEP_GOAL).coerceIn(0f, 1f)
    Surface(shape = RoundedCornerShape(24.dp), color = CardBg, modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "STEPS TODAY",
                color = Muted,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
            )
            Box(contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(200.dp)) {
                    val stroke = 18.dp.toPx()
                    val arcSize = Size(size.width - stroke, size.height - stroke)
                    val topLeft = androidx.compose.ui.geometry.Offset(stroke / 2, stroke / 2)
                    drawArc(
                        Color.White.copy(alpha = 0.12f),
                        -90f,
                        360f,
                        false,
                        topLeft,
                        arcSize,
                        style = Stroke(stroke,
                        cap = StrokeCap.Round),
                    )
                    drawArc(
                        BrandColors.Orange,
                        -90f,
                        360f * fraction,
                        false,
                        topLeft,
                        arcSize,
                        style = Stroke(stroke,
                        cap = StrokeCap.Round),
                    )
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        "$steps",
                        color = Color.White,
                        style = MaterialTheme.typography.displayMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text("of $STEP_GOAL goal", color = Muted, style = MaterialTheme.typography.bodySmall)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                MiniStat("Calories", history.todayActiveCalories?.let { "$it kcal" } ?: "—")
                MiniStat("Distance", history.todayDistanceMeters?.let { "${it / 1000.0} km" } ?: "—")
                MiniStat("Stress", history.latestStress?.toString() ?: "—")
            }
        }
    }
}

@Composable
private fun MiniStat(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, color = Color.White, fontWeight = FontWeight.Bold)
        Text(label, color = Muted, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun SleepCard(history: DirectActivityHistory) {
    val minutes = history.latestSleepMinutes ?: return
    Surface(shape = RoundedCornerShape(24.dp), color = CardBg, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("SLEEP", color = Muted, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
            Text(
                "${minutes / 60}h ${minutes % 60}m",
                color = Color.White,
                style = MaterialTheme.typography.headlineLarge,
                fontWeight = FontWeight.Bold,
            )
            val stages = listOf(
                "Deep" to (history.sleepDeepMinutes ?: 0) to Color(0xFF3D5AFE),
                "Light" to (history.sleepLightMinutes ?: 0) to Color(0xFF40C4FF),
                "REM" to (history.sleepRemMinutes ?: 0) to Color(0xFFB388FF),
                "Awake" to (history.sleepAwakeMinutes ?: 0) to Color(0xFFFFAB40),
            )
            val total = stages.sumOf { it.first.second }.coerceAtLeast(1)
            Row(
                Modifier.fillMaxWidth().height(14.dp).clip(RoundedCornerShape(7.dp)),
            ) {
                stages.forEach { (labelMinutes, color) ->
                    val mins = labelMinutes.second
                    if (mins > 0) {
                        Box(
                            Modifier
                                .weight(mins.toFloat() / total)
                                .fillMaxSize()
                                .background(color),
                        )
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                stages.forEach { (labelMinutes, color) ->
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            labelMinutes.first,
                            color = color,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Bold,
                        )
                        Text("${labelMinutes.second}m", color = Muted, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun MetricGrid(history: DirectActivityHistory) {
    val metrics = buildList {
        history.latestHeartRateBpm?.let { add("Heart rate" to "$it bpm") }
        history.latestRestingHeartRateBpm?.let { add("Resting HR" to "$it bpm") }
        history.latestSpo2Percent?.let { add("SpO2" to "$it%") }
        history.latestHrvMs?.let { add("HRV" to "$it ms") }
        history.latestStress?.let { add("Stress" to "$it") }
    }
    if (metrics.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        metrics.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                row.forEach { (label, value) ->
                    Surface(shape = RoundedCornerShape(20.dp), color = CardBg, modifier = Modifier.weight(1f)) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                label.uppercase(),
                                color = Muted,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                value,
                                color = Color.White,
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun WeekChart(history: DirectActivityHistory) {
    if (history.recentSteps.isEmpty()) return
    val days = history.recentSteps.reversed()
    val max = days.maxOf { it.steps }.coerceAtLeast(1)
    Surface(shape = RoundedCornerShape(24.dp), color = CardBg, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                "LAST 7 DAYS · STEPS",
                color = Muted,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
            )
            Row(
                Modifier.fillMaxWidth().height(120.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.Bottom,
            ) {
                days.forEach { day ->
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            Modifier
                                .size(width = 26.dp, height = (90f * day.steps / max).coerceAtLeast(4f).dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(BrandColors.Orange),
                        )
                        Text(day.date.takeLast(2), color = Muted, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}
