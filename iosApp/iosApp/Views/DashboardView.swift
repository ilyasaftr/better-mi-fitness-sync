import SwiftUI
import ComposeApp

enum DashboardTabKind: String {
    case today, activity, sleep, health
    var title: String { rawValue.capitalized }
}

struct MetricDef {
    let key: String
    let title: String
    let unit: String
    let icon: String
    let value: (DirectMetricDay) -> Int?
    var format: (Int) -> String = { "\($0)" }
}

private func stepsValue(_ day: DirectMetricDay) -> Int? {
    guard let value = day.steps else { return nil }
    return Int(value.int32Value)
}
private func sleepValue(_ day: DirectMetricDay) -> Int? {
    guard let value = day.sleepMinutes else { return nil }
    return Int(value.int32Value)
}
private func heartRateValue(_ day: DirectMetricDay) -> Int? {
    guard let value = day.avgHeartRateBpm else { return nil }
    return Int(value.int32Value)
}
private func restingHeartRateValue(_ day: DirectMetricDay) -> Int? {
    guard let value = day.restingHeartRateBpm else { return nil }
    return Int(value.int32Value)
}
private func spo2Value(_ day: DirectMetricDay) -> Int? {
    guard let value = day.spo2Percent else { return nil }
    return Int(value.int32Value)
}
private func stressValue(_ day: DirectMetricDay) -> Int? {
    guard let value = day.stress else { return nil }
    return Int(value.int32Value)
}
private func activeCaloriesValue(_ day: DirectMetricDay) -> Int? {
    guard let value = day.activeCalories else { return nil }
    return Int(value.int32Value)
}
private func distanceValue(_ day: DirectMetricDay) -> Int? {
    guard let value = day.distanceMeters else { return nil }
    return Int(value.int32Value)
}
private func formatSleepMinutes(_ minutes: Int) -> String {
    "\(minutes / 60)h \(minutes % 60)m"
}
private func formatDistanceMeters(_ meters: Int) -> String {
    String(format: "%.1f km", Double(meters) / 1000.0)
}

private let stepsDef = MetricDef(key: "steps", title: "Steps", unit: "steps", icon: "figure.walk", value: stepsValue)
private let sleepDef = MetricDef(key: "sleep", title: "Sleep", unit: "min", icon: "moon.zzz.fill", value: sleepValue, format: formatSleepMinutes)
private let heartRateDef = MetricDef(key: "heart_rate", title: "Heart rate", unit: "bpm", icon: "heart.fill", value: heartRateValue)
private let restingHeartRateDef = MetricDef(key: "resting_heart_rate", title: "Resting HR", unit: "bpm", icon: "heart.circle.fill", value: restingHeartRateValue)
private let spo2Def = MetricDef(key: "spo2", title: "SpO2", unit: "%", icon: "drop.fill", value: spo2Value)
private let stressDef = MetricDef(key: "stress", title: "Stress", unit: "", icon: "leaf.fill", value: stressValue)
private let activeCaloriesDef = MetricDef(key: "active_calories", title: "Active calories", unit: "kcal", icon: "flame.fill", value: activeCaloriesValue)
private let distanceDef = MetricDef(key: "distance", title: "Distance", unit: "m", icon: "ruler.fill", value: distanceValue, format: formatDistanceMeters)

let metricDefs: [MetricDef] = [
    stepsDef, sleepDef, heartRateDef, restingHeartRateDef,
    spo2Def, stressDef, activeCaloriesDef, distanceDef,
]

func metricDef(_ key: String) -> MetricDef { metricDefs.first { $0.key == key } ?? metricDefs[0] }

private let cardBg = Color(red: 0.078, green: 0.125, blue: 0.20)
private let pageBg = Color(red: 0.043, green: 0.082, blue: 0.141)
private let muted = Color(red: 0.69, green: 0.74, blue: 0.82)
private let teal = Color(red: 0.18, green: 0.83, blue: 0.75)

private struct SleepStage: Identifiable {
    let name: String
    let minutes: Int
    let color: Color
    var id: String { name }
}

private func sleepStages(_ h: DirectActivityHistory) -> [SleepStage] {
    let deep = SleepStage(name: "Deep", minutes: Int(h.sleepDeepMinutes?.int32Value ?? 0), color: Color(red: 0.24, green: 0.35, blue: 1.0))
    let light = SleepStage(name: "Light", minutes: Int(h.sleepLightMinutes?.int32Value ?? 0), color: Color(red: 0.25, green: 0.77, blue: 1.0))
    let rem = SleepStage(name: "REM", minutes: Int(h.sleepRemMinutes?.int32Value ?? 0), color: Color(red: 0.70, green: 0.53, blue: 1.0))
    let awake = SleepStage(name: "Awake", minutes: Int(h.sleepAwakeMinutes?.int32Value ?? 0), color: Color(red: 1.0, green: 0.67, blue: 0.25))
    return [deep, light, rem, awake]
}

/// Whoop-style local dashboard with Coach Bara. Real stored direct-BLE data only.
struct DashboardView: View {
    @StateObject private var store = SettingsStore()
    var tab: DashboardTabKind = .today
    var onDirectSync: () -> Void = {}
    var onSettings: () -> Void = {}
    @State private var selectedMetric: String?
    @State private var showEditWidgets = false

    var body: some View {
        ScrollView {
            VStack(spacing: 16) {
                header
                if let history = store.state.directActivityHistory, history.recordCount > 0 {
                    content(history)
                } else {
                    emptyState
                }
            }
            .padding(20)
        }
        .background(pageBg.ignoresSafeArea())
        .navigationBarTitleDisplayMode(.inline)
        .toolbarColorScheme(.dark, for: .navigationBar)
        .sheet(isPresented: $showEditWidgets) {
            EditTodayWidgetsView(
                initialRaw: store.state.todayWidgetsRaw,
                onChange: { store.setTodayWidgetsRaw($0) }
            )
            .preferredColorScheme(.dark)
        }
        .background(
            NavigationLink(
                destination: MetricDetailView(
                    metricKey: selectedMetric ?? "steps",
                    onDirectSync: onDirectSync
                ),
                isActive: Binding(
                    get: { selectedMetric != nil },
                    set: { if !$0 { selectedMetric = nil } }
                )
            ) { EmptyView() }
            .hidden()
        )
    }

    private var header: some View {
        HStack {
            Text(tab.title).font(.largeTitle.bold()).foregroundStyle(.white)
            Spacer()
            if tab == .today {
                Button("Edit") { showEditWidgets = true }
                    .font(.headline).foregroundStyle(Brand.primary)
                    .frame(minWidth: 44, minHeight: 44)
                    .accessibilityLabel("Customize Today widgets")
            }
            Button(action: onSettings) {
                Image(systemName: "gearshape.fill").foregroundStyle(.white).frame(width: 44, height: 44)
            }
            .accessibilityLabel("Settings")
        }
    }

    @ViewBuilder
    private func content(_ h: DirectActivityHistory) -> some View {
        switch tab {
        case .today:
            todayWidgets(h)
            Text(footer(h)).font(.caption).foregroundStyle(muted)
                .frame(maxWidth: .infinity, alignment: .leading)
        case .activity:
            mascotBanner("encourage", "Keep moving", "Steps, distance and calories from your band.")
            metricGrid(h, keys: ["steps", "distance", "active_calories", "stress"])
            weekChart(h)
        case .sleep:
            mascotBanner("sleepy", "Rest well", "Sleep duration and stages, stored locally.")
            sleepCard(h)
            metricGrid(h, keys: ["sleep", "resting_heart_rate", "spo2"])
        case .health:
            mascotBanner("happy", "Health vitals", "Heart, oxygen and stress at a glance.")
            metricGrid(h, keys: ["heart_rate", "resting_heart_rate", "spo2", "stress"])
        }
    }

    private func footer(_ h: DirectActivityHistory) -> String {
        var text = "\(h.recordCount) records stored locally"
        text += h.pendingHealthWriteCount > 0
            ? " · \(h.pendingHealthWriteCount) pending Health write"
            : " · all written to Health"
        return text
    }

    @ViewBuilder
    private func todayWidgets(_ h: DirectActivityHistory) -> some View {
        let widgets = decodeTodayWidgets(store.state.todayWidgetsRaw)
        if widgets.isEmpty {
            Text("All Today widgets are hidden. Tap Edit to add some back.")
                .foregroundStyle(muted)
        }
        ForEach(widgets, id: \.key) { widget in
            switch widget.key {
            case "bara_insight": coachBaraGreeting(h)
            case "steps_ring": stepsRing(h)
            case "sleep": sleepCard(h)
            case "week_chart": weekChart(h)
            default: metricGrid(h, keys: [widget.key])
            }
        }
    }

    private func coachBaraGreeting(_ h: DirectActivityHistory) -> some View {
        let insight = CoachBaraInsightsKt.coachBaraInsight(history: h)
        return VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 16) {
                CoachBaraLottieView(emotion: insight.emotion.key, size: 84)
                VStack(alignment: .leading, spacing: 4) {
                    Text("Coach Bara").font(.headline).foregroundStyle(Brand.primary)
                    Text(insight.headline).font(.title3.bold()).foregroundStyle(.white)
                    if let funFact = insight.funFact {
                        Text(funFact).font(.caption).foregroundStyle(muted)
                    }
                }
                Spacer()
            }
            ForEach(insight.analytics, id: \.self) { line in
                Text("• \(line)").font(.caption).foregroundStyle(muted)
            }
        }
        .padding(16)
        .background(cardBg, in: RoundedRectangle(cornerRadius: 24))
    }

    private func mascotBanner(_ emotion: String, _ title: String, _ subtitle: String) -> some View {
        HStack(spacing: 16) {
            CoachBaraLottieView(emotion: emotion, size: 72)
            VStack(alignment: .leading, spacing: 4) {
                Text(title).font(.title2.bold()).foregroundStyle(.white)
                Text(subtitle).font(.caption).foregroundStyle(muted)
            }
            Spacer()
        }
        .padding(16)
        .background(cardBg, in: RoundedRectangle(cornerRadius: 24))
    }

    private var emptyState: some View {
        VStack(spacing: 12) {
            CoachBaraLottieView(emotion: "empty", size: 200)
            Text("No local data yet").font(.title2.bold()).foregroundStyle(.white)
            Text("Coach Bara is ready. Sync your band directly over Bluetooth and sleep, heart rate, steps and stress will show here, stored on this phone. Cloud history is not imported into local charts yet.")
                .foregroundStyle(muted).multilineTextAlignment(.center)
            Button("Set up direct sync") { onDirectSync() }
                .buttonStyle(.borderedProminent).tint(Brand.primary)
        }
        .padding(28)
        .frame(maxWidth: .infinity)
        .background(cardBg, in: RoundedRectangle(cornerRadius: 24))
    }

    private func stepsRing(_ h: DirectActivityHistory) -> some View {
        let steps = Int(h.todaySteps?.int32Value ?? 0)
        let fraction = min(Double(steps) / 10_000.0, 1.0)
        return Button { selectedMetric = "steps" } label: {
            VStack(spacing: 14) {
                Text("STEPS TODAY").font(.caption.bold()).foregroundStyle(muted)
                ZStack {
                    Circle().stroke(Color.white.opacity(0.12), lineWidth: 18)
                    Circle()
                        .trim(from: 0, to: fraction)
                        .stroke(
                            AngularGradient(colors: [Brand.primary, .orange, Brand.primary], center: .center),
                            style: StrokeStyle(lineWidth: 18, lineCap: .round)
                        )
                        .rotationEffect(.degrees(-90))
                        .animation(.easeOut(duration: 0.9), value: fraction)
                    VStack(spacing: 2) {
                        Text("\(steps)").font(.system(size: 44, weight: .bold)).foregroundStyle(.white)
                        Text("of 10000 goal").font(.caption).foregroundStyle(muted)
                    }
                }
                .frame(width: 200, height: 200)
                HStack {
                    miniStat("Calories", h.todayActiveCalories.map { "\($0.int32Value) kcal" })
                    Spacer()
                    miniStat("Distance", h.todayDistanceMeters.map {
                        String(format: "%.1f km", Double($0.int32Value) / 1000.0)
                    })
                    Spacer()
                    miniStat("Stress", h.latestStress.map { "\($0.int32Value)" })
                }
            }
            .padding(24)
            .background(cardBg, in: RoundedRectangle(cornerRadius: 24))
        }
        .buttonStyle(.plain)
    }

    private func miniStat(_ label: String, _ value: String?) -> some View {
        VStack(spacing: 2) {
            Text(value ?? "—").font(.headline).foregroundStyle(.white)
            Text(label).font(.caption).foregroundStyle(muted)
        }
    }

    @ViewBuilder
    private func sleepCard(_ h: DirectActivityHistory) -> some View {
        if let minutes = h.latestSleepMinutes?.int32Value {
            let stages: [SleepStage] = sleepStages(h)
            let total: Int = max(stages.reduce(0) { $0 + $1.minutes }, 1)
            Button { selectedMetric = "sleep" } label: {
                VStack(alignment: .leading, spacing: 12) {
                    Label("SLEEP", systemImage: "moon.zzz.fill")
                        .font(.caption.bold()).foregroundStyle(muted)
                    Text("\(minutes / 60)h \(minutes % 60)m")
                        .font(.largeTitle.bold()).foregroundStyle(.white)
                    GeometryReader { geo in
                        HStack(spacing: 0) {
                            ForEach(stages) { stage in
                                if stage.minutes > 0 {
                                    stage.color.frame(width: geo.size.width * CGFloat(stage.minutes) / CGFloat(total))
                                }
                            }
                        }
                    }
                    .frame(height: 14)
                    .clipShape(RoundedRectangle(cornerRadius: 7))
                    HStack {
                        ForEach(stages) { stage in
                            VStack(spacing: 2) {
                                Text(stage.name).font(.caption.bold()).foregroundStyle(stage.color)
                                Text("\(stage.minutes)m").font(.caption).foregroundStyle(muted)
                            }
                            if stage.name != "Awake" { Spacer() }
                        }
                    }
                }
                .padding(24)
                .background(cardBg, in: RoundedRectangle(cornerRadius: 24))
            }
            .buttonStyle(.plain)
        }
    }

    private func latestValue(_ h: DirectActivityHistory, _ key: String) -> String? {
        switch key {
        case "steps": return h.todaySteps.map { "\($0.int32Value)" }
        case "sleep": return h.latestSleepMinutes.map { "\($0.int32Value / 60)h \($0.int32Value % 60)m" }
        case "heart_rate": return h.latestHeartRateBpm.map { "\($0.int32Value) bpm" }
        case "resting_heart_rate": return h.latestRestingHeartRateBpm.map { "\($0.int32Value) bpm" }
        case "spo2": return h.latestSpo2Percent.map { "\($0.int32Value)%" }
        case "stress": return h.latestStress.map { "\($0.int32Value)" }
        case "active_calories": return h.todayActiveCalories.map { "\($0.int32Value) kcal" }
        case "distance": return h.todayDistanceMeters.map { String(format: "%.1f km", Double($0.int32Value) / 1000) }
        default: return nil
        }
    }

    private func metricGrid(_ h: DirectActivityHistory, keys: [String]) -> some View {
        let metrics: [(MetricDef, String)] = keys.compactMap { key in
            latestValue(h, key).map { (metricDef(key), $0) }
        }
        let rows = stride(from: 0, to: metrics.count, by: 2).map {
            Array(metrics[$0..<min($0 + 2, metrics.count)])
        }
        return VStack(spacing: 12) {
            ForEach(rows.indices, id: \.self) { index in
                HStack(spacing: 12) {
                    ForEach(rows[index], id: \.0.key) { metric in
                        Button { selectedMetric = metric.0.key } label: {
                            VStack(alignment: .leading, spacing: 6) {
                                Image(systemName: metric.0.icon).foregroundStyle(Brand.primary)
                                Text(metric.0.title.uppercased()).font(.caption2.bold()).foregroundStyle(muted)
                                Text(metric.1).font(.title3.bold()).foregroundStyle(.white)
                            }
                            .padding(18)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .background(cardBg, in: RoundedRectangle(cornerRadius: 20))
                        }
                        .buttonStyle(.plain)
                    }
                    if rows[index].count == 1 { Spacer().frame(maxWidth: .infinity) }
                }
            }
        }
    }

    @ViewBuilder
    private func weekChart(_ h: DirectActivityHistory) -> some View {
        let days = Array(h.dailySeries.suffix(7))
        if days.contains(where: { $0.steps != nil }) {
            let maxSteps = max(days.map { Int($0.steps?.int32Value ?? 0) }.max() ?? 1, 1)
            Button { selectedMetric = "steps" } label: {
                VStack(alignment: .leading, spacing: 12) {
                    Text("LAST 7 DAYS · STEPS").font(.caption.bold()).foregroundStyle(muted)
                    HStack(alignment: .bottom, spacing: 12) {
                        ForEach(days, id: \.date) { day in
                            VStack(spacing: 6) {
                                RoundedRectangle(cornerRadius: 6)
                                    .fill(LinearGradient(colors: [.orange, Brand.primary], startPoint: .top, endPoint: .bottom))
                                    .frame(width: 26, height: max(90 * CGFloat(day.steps?.int32Value ?? 0) / CGFloat(maxSteps), 4))
                                Text(String(day.date.suffix(2))).font(.caption).foregroundStyle(muted)
                            }
                            .frame(maxWidth: .infinity)
                        }
                    }
                    .frame(height: 120, alignment: .bottom)
                }
                .padding(24)
                .background(cardBg, in: RoundedRectangle(cornerRadius: 24))
            }
            .buttonStyle(.plain)
        }
    }
}

struct MetricDetailView: View {
    @StateObject private var store = SettingsStore()
    let metricKey: String
    var onDirectSync: () -> Void = {}
    @State private var range = 1
    @State private var selected: (String, Int)?

    private var def: MetricDef { metricDef(metricKey) }

    private var series: [DirectMetricDay] {
        guard let history = store.state.directActivityHistory else { return [] }
        return Array(history.dailySeries)
    }

    private var days: [DirectMetricDay] {
        switch range {
        case 0: return Array(series.suffix(1))
        case 1: return Array(series.suffix(7))
        default: return Array(series.suffix(30))
        }
    }

    private var values: [(String, Int)] {
        var result: [(String, Int)] = []
        for day in days {
            if let value = def.value(day) {
                result.append((day.date, value))
            }
        }
        return result
    }

    private var previous: [Int] {
        let previousDays: [DirectMetricDay]
        switch range {
        case 0: previousDays = Array(series.dropLast(1).suffix(1))
        case 1: previousDays = Array(series.dropLast(7).suffix(7))
        default: previousDays = []
        }
        var result: [Int] = []
        for day in previousDays {
            if let value = def.value(day) {
                result.append(value)
            }
        }
        return result
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                if values.isEmpty {
                    detailEmptyState
                } else {
                    Text(def.format(values.last?.1 ?? 0))
                        .font(.system(size: 44, weight: .bold)).foregroundStyle(.white)
                    Picker("Range", selection: $range) {
                        Text("Day").tag(0)
                        Text("Week").tag(1)
                        Text("Month").tag(2)
                    }
                    .pickerStyle(.segmented)
                    .onChange(of: range) { _ in selected = nil }
                    Text(selected.map { "\($0.0) · \(def.format($0.1)) \(def.unit)" } ?? "Tap a bar for detail")
                        .font(.headline).foregroundStyle(teal)
                    chart(days: days, def: def)
                    let avg = values.map(\.1).reduce(0, +) / max(values.count, 1)
                    statRow("Average", "\(def.format(avg)) \(def.unit)")
                    if !previous.isEmpty {
                        let prevAvg = Double(previous.reduce(0, +)) / Double(previous.count)
                        let pct = prevAvg > 0 ? Int((Double(avg) - prevAvg) / prevAvg * 100) : 0
                        statRow("Trend vs previous", "\(pct >= 0 ? "▲" : "▼") \(abs(pct))%")
                    }
                    if let best = values.max(by: { $0.1 < $1.1 }) {
                        statRow("Best day", "\(def.format(best.1)) \(def.unit) · \(best.0)")
                    }
                }
            }
            .padding(20)
        }
        .background(pageBg.ignoresSafeArea())
        .navigationTitle(def.title)
        .navigationBarTitleDisplayMode(.inline)
        .toolbarColorScheme(.dark, for: .navigationBar)
    }

    private var detailEmptyState: some View {
        VStack(spacing: 12) {
            CoachBaraLottieView(emotion: "empty", size: 200)
            Text("No local data yet").font(.title2.bold()).foregroundStyle(.white)
            Text("Sync your band directly over Bluetooth. Cloud history is not imported into local charts yet.")
                .foregroundStyle(muted).multilineTextAlignment(.center)
            Button("Set up direct sync") { onDirectSync() }
                .buttonStyle(.borderedProminent).tint(Brand.primary)
        }
        .padding(28).frame(maxWidth: .infinity)
        .background(cardBg, in: RoundedRectangle(cornerRadius: 24))
    }

    private func chart(days: [DirectMetricDay], def: MetricDef) -> some View {
        let maxValue = max(days.map { def.value($0) ?? 0 }.max() ?? 1, 1)
        return HStack(alignment: .bottom, spacing: days.count > 14 ? 3 : 10) {
            ForEach(days, id: \.date) { day in
                let value = def.value(day) ?? 0
                Button { selected = (day.date, value) } label: {
                    VStack(spacing: 6) {
                        RoundedRectangle(cornerRadius: 6)
                            .fill(
                                LinearGradient(
                                    colors: selected?.0 == day.date ? [teal, .teal] : [.orange, Brand.primary],
                                    startPoint: .top, endPoint: .bottom
                                )
                            )
                            .frame(width: days.count > 14 ? 8 : 24, height: max(130 * CGFloat(value) / CGFloat(maxValue), 4))
                            .animation(.easeOut(duration: 0.6), value: value)
                        if days.count <= 7 {
                            Text(String(day.date.suffix(2))).font(.caption).foregroundStyle(muted)
                        }
                    }
                    .frame(maxWidth: .infinity)
                }
                .buttonStyle(.plain)
                .accessibilityLabel("\(day.date), \(def.format(value)) \(def.unit)")
            }
        }
        .frame(height: 190, alignment: .bottom)
        .padding(16)
        .background(cardBg, in: RoundedRectangle(cornerRadius: 24))
    }

    private func statRow(_ label: String, _ value: String) -> some View {
        HStack {
            Text(label).foregroundStyle(muted)
            Spacer()
            Text(value).font(.headline).foregroundStyle(.white)
        }
        .padding(16)
        .background(cardBg, in: RoundedRectangle(cornerRadius: 16))
    }
}


struct TodayWidgetItem: Identifiable {
    let key: String
    let title: String
    var id: String { key }
}

let allTodayWidgets: [TodayWidgetItem] = [
    TodayWidgetItem(key: "bara_insight", title: "Coach Bara insight"),
    TodayWidgetItem(key: "steps_ring", title: "Steps ring"),
    TodayWidgetItem(key: "sleep", title: "Sleep"),
    TodayWidgetItem(key: "heart_rate", title: "Heart rate"),
    TodayWidgetItem(key: "resting_heart_rate", title: "Resting HR"),
    TodayWidgetItem(key: "spo2", title: "SpO2"),
    TodayWidgetItem(key: "stress", title: "Stress"),
    TodayWidgetItem(key: "active_calories", title: "Active calories"),
    TodayWidgetItem(key: "distance", title: "Distance"),
    TodayWidgetItem(key: "week_chart", title: "7-day chart"),
]

func decodeTodayWidgets(_ raw: String?) -> [TodayWidgetItem] {
    guard let raw, !raw.isEmpty else { return allTodayWidgets }
    let parsed = raw.split(separator: ",").compactMap { key in
        allTodayWidgets.first { $0.key == key.trimmingCharacters(in: .whitespaces) }
    }
    return parsed.isEmpty ? allTodayWidgets : parsed
}

/// HIG edit sheet: toggles plus drag reorder in edit mode.
struct EditTodayWidgetsView: View {
    @Environment(\.dismiss) private var dismiss
    @State private var visibleKeys: [String]
    var onChange: (String) -> Void

    init(initialRaw: String?, onChange: @escaping (String) -> Void) {
        _visibleKeys = State(initialValue: decodeTodayWidgets(initialRaw).map(\.key))
        self.onChange = onChange
    }

    private var orderedVisible: [TodayWidgetItem] {
        visibleKeys.compactMap { key in allTodayWidgets.first { $0.key == key } }
    }

    var body: some View {
        NavigationStack {
            List {
                Section("Shown on Today, drag to reorder") {
                    ForEach(orderedVisible) { widget in
                        Toggle(widget.title, isOn: binding(for: widget.key))
                            .frame(minHeight: 44)
                    }
                    .onMove { source, destination in
                        visibleKeys.move(fromOffsets: source, toOffset: destination)
                        save()
                    }
                }
                Section("Hidden") {
                    ForEach(allTodayWidgets.filter { !visibleKeys.contains($0.key) }) { widget in
                        Toggle(widget.title, isOn: binding(for: widget.key))
                            .frame(minHeight: 44)
                    }
                }
            }
            .scrollContentBackground(.hidden)
            .background(pageBg.ignoresSafeArea())
            .navigationTitle("Customize Today")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") { dismiss() }
                }
                ToolbarItem(placement: .navigationBarLeading) {
                    EditButton()
                }
            }
            .tint(Brand.primary)
        }
    }

    private func binding(for key: String) -> Binding<Bool> {
        Binding(
            get: { visibleKeys.contains(key) },
            set: { on in
                if on {
                    if !visibleKeys.contains(key) { visibleKeys.append(key) }
                } else {
                    visibleKeys.removeAll { $0 == key }
                }
                save()
            }
        )
    }

    private func save() {
        onChange(visibleKeys.joined(separator: ","))
    }
}
