package com.bettermifitness.sync.ui.dashboard

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.bettermifitness.sync.directble.DirectActivityHistory
import com.bettermifitness.sync.directble.DirectMetricDay
import com.bettermifitness.sync.theme.BrandColors
import com.bettermifitness.sync.ui.icons.AppIcon
import com.bettermifitness.sync.ui.icons.AppIcons
import com.bettermifitness.sync.ui.settings.SettingsViewModel

private val CardBg = BrandColors.NavyMid
private val Muted = BrandColors.OnDarkMuted
private val Teal = Color(0xFF2DD4BF)
private const val STEP_GOAL = 10_000

enum class DashboardTab(val title: String) {
    Today("Today"),
    Activity("Activity"),
    Sleep("Sleep"),
    Health("Health"),
}

data class MetricDef(
    val key: String,
    val title: String,
    val unit: String,
    val iconKey: String,
    val value: (DirectMetricDay) -> Int?,
    val format: (Int) -> String = { "$it" },
)

val MetricDefs = listOf(
    MetricDef("steps", "Steps", "steps", "steps", { it.steps }),
    MetricDef("sleep", "Sleep", "min", "sleep", { it.sleepMinutes }, { "${it / 60}h ${it % 60}m" }),
    MetricDef("heart_rate", "Heart rate", "bpm", "heart_rate", { it.avgHeartRateBpm }),
    MetricDef("resting_heart_rate", "Resting HR", "bpm", "resting_heart_rate", { it.restingHeartRateBpm }),
    MetricDef("spo2", "SpO2", "%", "spo2", { it.spo2Percent }),
    MetricDef("stress", "Stress", "", "stress", { it.stress }),
    MetricDef("active_calories", "Active calories", "kcal", "active_calories", { it.activeCalories }),
    MetricDef("distance", "Distance", "m", "distance", { it.distanceMeters }, { "${it / 1000}.${(it % 1000) / 100} km" }),
)

fun metricDef(key: String): MetricDef = MetricDefs.firstOrNull { it.key == key } ?: MetricDefs.first()

@Composable
fun DashboardScreen(
    viewModel: SettingsViewModel,
    tab: DashboardTab,
    onSettingsClick: () -> Unit,
    onDirectSyncClick: () -> Unit,
    onMetricClick: (String) -> Unit,
) {
    val state by viewModel.uiState.collectAsState()
    LaunchedEffect(Unit) { viewModel.refreshDirectHistory() }
    val history = state.directActivityHistory
    var showEditWidgets by remember { mutableStateOf(false) }
    val widgetConfig = TodayWidgetConfig(TodayWidget.decode(state.todayWidgetsRaw))
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(BrandColors.NavyDeep)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Header(tab.title, onSettingsClick, onEditWidgets = if (tab == DashboardTab.Today) {
            { showEditWidgets = true }
        } else {
            null
        })
        if (history.recordCount == 0) {
            EmptyState(onDirectSyncClick)
        } else {
            when (tab) {
                DashboardTab.Today -> {
                    TodayWidgets(history, widgetConfig, onMetricClick)
                    Footer(history)
                }
                DashboardTab.Activity -> {
                    MascotBanner(BaraEmotion.Encourage, "Keep moving", "Steps, distance and calories from your band.")
                    MetricGrid(
                        history,
                        listOf("steps", "distance", "active_calories", "stress"),
                        onMetricClick,
                    )
                    WeekChart(history) { onMetricClick("steps") }
                }
                DashboardTab.Sleep -> {
                    MascotBanner(BaraEmotion.Sleepy, "Rest well", "Sleep duration and stages, stored locally.")
                    SleepCard(history) { onMetricClick("sleep") }
                    MetricGrid(history, listOf("sleep", "resting_heart_rate", "spo2"), onMetricClick)
                }
                DashboardTab.Health -> {
                    MascotBanner(BaraEmotion.Happy, "Health vitals", "Heart, oxygen and stress at a glance.")
                    MetricGrid(
                        history,
                        listOf("heart_rate", "resting_heart_rate", "spo2", "stress"),
                        onMetricClick,
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
    if (showEditWidgets) {
        EditWidgetsSheet(
            config = widgetConfig,
            onChange = { viewModel.setTodayWidgetsRaw(TodayWidget.encode(it.visibleInOrder)) },
            onDismiss = { showEditWidgets = false },
        )
    }
}

@Composable
private fun TodayWidgets(
    history: DirectActivityHistory,
    config: TodayWidgetConfig,
    onMetricClick: (String) -> Unit,
) {
    config.visibleInOrder.forEach { widget ->
        when (widget) {
            TodayWidget.BaraInsight -> CoachBaraGreeting(history)
            TodayWidget.StepsRing -> StepsRingCard(history) { onMetricClick("steps") }
            TodayWidget.Sleep -> SleepCard(history) { onMetricClick("sleep") }
            TodayWidget.HeartRate -> MetricGrid(history, listOf("heart_rate"), onMetricClick)
            TodayWidget.RestingHeartRate -> MetricGrid(history, listOf("resting_heart_rate"), onMetricClick)
            TodayWidget.Spo2 -> MetricGrid(history, listOf("spo2"), onMetricClick)
            TodayWidget.Stress -> MetricGrid(history, listOf("stress"), onMetricClick)
            TodayWidget.Calories -> MetricGrid(history, listOf("active_calories"), onMetricClick)
            TodayWidget.Distance -> MetricGrid(history, listOf("distance"), onMetricClick)
            TodayWidget.WeekChart -> WeekChart(history) { onMetricClick("steps") }
        }
    }
    if (config.visibleInOrder.isEmpty()) {
        Text(
            "All Today widgets are hidden. Tap Edit to add some back.",
            color = Muted,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditWidgetsSheet(
    config: TodayWidgetConfig,
    onChange: (TodayWidgetConfig) -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = BrandColors.NavyMid) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "Customize Today",
                color = Color.White,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            Text("Toggle widgets and reorder with the arrows.", color = Muted)
            TodayWidget.entries.forEach { widget ->
                val visible = config.isVisible(widget)
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(widget.title, color = Color.White, modifier = Modifier.weight(1f))
                    TextButton(
                        onClick = { onChange(config.moved(widget, -1)) },
                        enabled = visible,
                    ) { Text("↑", color = if (visible) BrandColors.Orange else Muted) }
                    TextButton(
                        onClick = { onChange(config.moved(widget, 1)) },
                        enabled = visible,
                    ) { Text("↓", color = if (visible) BrandColors.Orange else Muted) }
                    Switch(
                        checked = visible,
                        onCheckedChange = { onChange(config.toggled(widget, it)) },
                    )
                }
            }
            Button(
                onClick = onDismiss,
                colors = ButtonDefaults.buttonColors(containerColor = BrandColors.Orange),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Done", color = Color.White) }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun Header(
    title: String,
    onSettingsClick: () -> Unit,
    onEditWidgets: (() -> Unit)? = null,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = Color.White, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.weight(1f))
        if (onEditWidgets != null) {
            TextButton(onClick = onEditWidgets) {
                Text("Edit", color = BrandColors.Orange, fontWeight = FontWeight.Bold)
            }
        }
        IconButton(onClick = onSettingsClick) {
            AppIcon(AppIcons.Settings, contentDescription = "Settings", tint = Color.White)
        }
    }
}

@Composable
private fun CoachBaraGreeting(history: DirectActivityHistory) {
    val insight = coachBaraInsight(history)
    Surface(shape = RoundedCornerShape(24.dp), color = CardBg, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CoachBaraAnimation(insight.emotion, Modifier.size(84.dp))
                Column(Modifier.padding(start = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Coach Bara", color = BrandColors.Orange, fontWeight = FontWeight.Bold)
                    Text(
                        insight.headline,
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    insight.funFact?.let {
                        Text(it, color = Muted, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            insight.analytics.forEach { line ->
                Text("• $line", color = Muted, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun MascotBanner(emotion: BaraEmotion, title: String, subtitle: String) {
    Surface(shape = RoundedCornerShape(24.dp), color = CardBg, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            CoachBaraAnimation(emotion, Modifier.size(72.dp))
            Column(Modifier.padding(start = 16.dp)) {
                Text(title, color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(subtitle, color = Muted, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun Footer(history: DirectActivityHistory) {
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

@Composable
private fun EmptyState(onDirectSyncClick: () -> Unit) {
    Surface(shape = RoundedCornerShape(24.dp), color = CardBg, modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CoachBaraAnimation(BaraEmotion.Empty, Modifier.size(180.dp))
            Text("No local data yet", color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text(
                "Coach Bara is ready. Sync your band directly over Bluetooth and sleep, " +
                    "heart rate, steps and stress will show here, stored on this phone. " +
                    "Cloud history is not imported into local charts yet.",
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
private fun StepsRingCard(history: DirectActivityHistory, onClick: () -> Unit) {
    val steps = history.todaySteps ?: 0
    val target = (steps.toFloat() / STEP_GOAL).coerceIn(0f, 1f)
    val fraction by animateFloatAsState(target, tween(900), label = "stepsRing")
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = CardBg,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    ) {
        Column(
            Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("STEPS TODAY", color = Muted, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
            Box(contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(200.dp)) {
                    val stroke = 18.dp.toPx()
                    val arcSize = Size(size.width - stroke, size.height - stroke)
                    val topLeft = Offset(stroke / 2, stroke / 2)
                    drawArc(
                        Color.White.copy(alpha = 0.12f), -90f, 360f, false, topLeft, arcSize,
                        style = Stroke(stroke, cap = StrokeCap.Round),
                    )
                    drawArc(
                        Brush.sweepGradient(listOf(BrandColors.Orange, Color(0xFFFFB020), BrandColors.Orange)),
                        -90f,
                        360f * fraction,
                        false,
                        topLeft,
                        arcSize,
                        style = Stroke(stroke, cap = StrokeCap.Round),
                    )
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("$steps", color = Color.White, style = MaterialTheme.typography.displayMedium, fontWeight = FontWeight.Bold)
                    Text("of $STEP_GOAL goal", color = Muted, style = MaterialTheme.typography.bodySmall)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                MiniStat("Calories", history.todayActiveCalories?.let { "$it kcal" } ?: "—")
                MiniStat("Distance", history.todayDistanceMeters?.let { "${it / 1000}.${(it % 1000) / 100} km" } ?: "—")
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
private fun SleepCard(history: DirectActivityHistory, onClick: () -> Unit) {
    val minutes = history.latestSleepMinutes ?: return
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = CardBg,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    ) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIcon(AppIcons.Bedtime, contentDescription = null, tint = BrandColors.Orange)
                Text("  SLEEP", color = Muted, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
            }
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
            Row(Modifier.fillMaxWidth().height(14.dp).clip(RoundedCornerShape(7.dp))) {
                stages.forEach { (labelMinutes, color) ->
                    if (labelMinutes.second > 0) {
                        Box(
                            Modifier.weight(labelMinutes.second.toFloat() / total).fillMaxSize().background(color),
                        )
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                stages.forEach { (labelMinutes, color) ->
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(labelMinutes.first, color = color, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                        Text("${labelMinutes.second}m", color = Muted, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

private fun latestValue(history: DirectActivityHistory, key: String): String? = when (key) {
    "steps" -> history.todaySteps?.toString()
    "sleep" -> history.latestSleepMinutes?.let { "${it / 60}h ${it % 60}m" }
    "heart_rate" -> history.latestHeartRateBpm?.let { "$it bpm" }
    "resting_heart_rate" -> history.latestRestingHeartRateBpm?.let { "$it bpm" }
    "spo2" -> history.latestSpo2Percent?.let { "$it%" }
    "stress" -> history.latestStress?.toString()
    "active_calories" -> history.todayActiveCalories?.let { "$it kcal" }
    "distance" -> history.todayDistanceMeters?.let { "${it / 1000}.${(it % 1000) / 100} km" }
    else -> null
}

@Composable
private fun MetricGrid(history: DirectActivityHistory, keys: List<String>, onMetricClick: (String) -> Unit) {
    val metrics = keys.mapNotNull { key -> latestValue(history, key)?.let { metricDef(key) to it } }
    if (metrics.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        metrics.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                row.forEach { (def, value) ->
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = CardBg,
                        modifier = Modifier.weight(1f).clickable { onMetricClick(def.key) },
                    ) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            AppIcon(AppIcons.forMetric(def.iconKey), contentDescription = null, tint = BrandColors.Orange)
                            Text(
                                def.title.uppercase(), color = Muted,
                                style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold,
                            )
                            Text(value, color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        }
                    }
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun WeekChart(history: DirectActivityHistory, onClick: () -> Unit) {
    val days = history.dailySeries.takeLast(7)
    if (days.all { it.steps == null }) return
    val max = days.maxOf { it.steps ?: 0 }.coerceAtLeast(1)
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = CardBg,
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    ) {
        Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("LAST 7 DAYS · STEPS", color = Muted, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
            Row(
                Modifier.fillMaxWidth().height(120.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.Bottom,
            ) {
                days.forEach { day ->
                    val steps = day.steps ?: 0
                    val h by animateFloatAsState((90f * steps / max).coerceAtLeast(4f), tween(700), label = "bar")
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(
                            Modifier.size(width = 26.dp, height = h.dp).clip(RoundedCornerShape(6.dp))
                                .background(Brush.verticalGradient(listOf(Color(0xFFFFB020), BrandColors.Orange))),
                        )
                        Text(day.date.takeLast(2), color = Muted, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
fun MetricDetailScreen(
    viewModel: SettingsViewModel,
    metricKey: String,
    onBack: () -> Unit,
    onDirectSyncClick: () -> Unit,
) {
    val state by viewModel.uiState.collectAsState()
    LaunchedEffect(Unit) { viewModel.refreshDirectHistory() }
    val history = state.directActivityHistory
    val def = metricDef(metricKey)
    var range by remember { mutableIntStateOf(1) }
    var selected by remember { mutableStateOf<Pair<String, Int>?>(null) }
    val days = when (range) {
        0 -> history.dailySeries.takeLast(1)
        1 -> history.dailySeries.takeLast(7)
        else -> history.dailySeries.takeLast(30)
    }
    val values = days.mapNotNull { day -> def.value(day)?.let { day.date to it } }
    val previous = when (range) {
        0 -> history.dailySeries.dropLast(1).takeLast(1)
        1 -> history.dailySeries.dropLast(7).takeLast(7)
        else -> emptyList()
    }.mapNotNull { def.value(it) }
    Column(
        modifier = Modifier.fillMaxSize().background(BrandColors.NavyDeep)
            .verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                AppIcon(AppIcons.ArrowBack, contentDescription = "Back", tint = Color.White)
            }
            Text(def.title, color = Color.White, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        }
        if (history.recordCount == 0 || values.isEmpty()) {
            EmptyState(onDirectSyncClick)
        } else {
            Text(
                latestValue(history, def.key) ?: def.format(values.last().second),
                color = Color.White,
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.Bold,
            )
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                listOf("Day", "Week", "Month").forEachIndexed { index, label ->
                    SegmentedButton(
                        selected = range == index,
                        onClick = {
                            range = index
                            selected = null
                        },
                        shape = SegmentedButtonDefaults.itemShape(index, 3),
                        colors = SegmentedButtonDefaults.colors(
                            activeContainerColor = BrandColors.Orange,
                            activeContentColor = Color.White,
                            inactiveContainerColor = CardBg,
                            inactiveContentColor = Muted,
                        ),
                    ) { Text(label) }
                }
            }
            Text(
                selected?.let { "${it.first} · ${def.format(it.second)} ${def.unit}" } ?: "Tap a bar for detail",
                color = Teal,
                fontWeight = FontWeight.Bold,
            )
            InteractiveChart(days, def, selected?.first) { date, value -> selected = date to value }
            val avg = values.map { it.second }.average().toInt()
            val best = values.maxByOrNull { it.second }
            StatRow("Average", "${def.format(avg)} ${def.unit}")
            if (previous.isNotEmpty()) {
                val prevAvg = previous.average()
                val pct = if (prevAvg > 0) ((avg - prevAvg) / prevAvg * 100).toInt() else 0
                StatRow("Trend vs previous", "${if (pct >= 0) "▲" else "▼"} ${kotlin.math.abs(pct)}%")
            }
            best?.let { StatRow("Best day", "${def.format(it.second)} ${def.unit} · ${it.first}") }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun StatRow(label: String, value: String) {
    Surface(shape = RoundedCornerShape(16.dp), color = CardBg, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp)) {
            Text(label, color = Muted)
            Spacer(Modifier.weight(1f))
            Text(value, color = Color.White, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun InteractiveChart(
    days: List<DirectMetricDay>,
    def: MetricDef,
    selectedDate: String?,
    onSelect: (String, Int) -> Unit,
) {
    val max = days.maxOfOrNull { def.value(it) ?: 0 }?.coerceAtLeast(1) ?: 1
    Surface(shape = RoundedCornerShape(24.dp), color = CardBg, modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().height(190.dp).padding(16.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.Bottom,
        ) {
            days.forEach { day ->
                val value = def.value(day) ?: 0
                val h by animateFloatAsState((130f * value / max).coerceAtLeast(4f), tween(600), label = "detailBar")
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f)
                        .semantics { contentDescription = "${day.date}, ${def.format(value)} ${def.unit}" }
                        .clickable { onSelect(day.date, value) },
                ) {
                    Box(
                        Modifier.size(width = if (days.size > 14) 8.dp else 24.dp, height = h.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(
                                if (day.date == selectedDate) {
                                    Brush.verticalGradient(listOf(Teal, Color(0xFF0D9488)))
                                } else {
                                    Brush.verticalGradient(listOf(Color(0xFFFFB020), BrandColors.Orange))
                                },
                            ),
                    )
                    if (days.size <= 7) {
                        Text(day.date.takeLast(2), color = Muted, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}
