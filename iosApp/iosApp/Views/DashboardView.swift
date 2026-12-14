import SwiftUI
import ComposeApp

/// Whoop-style local dashboard: real stored direct-BLE data only, no invented scores.
struct DashboardView: View {
    @StateObject private var store = SettingsStore()
    var onDirectSync: () -> Void = {}

    private let cardBg = Color(red: 0.078, green: 0.125, blue: 0.20)
    private let pageBg = Color(red: 0.043, green: 0.082, blue: 0.141)
    private let muted = Color(red: 0.69, green: 0.74, blue: 0.82)

    var body: some View {
        ScrollView {
            VStack(spacing: 16) {
                if let history = store.state.directActivityHistory, history.recordCount > 0 {
                    stepsRing(history)
                    sleepCard(history)
                    metricGrid(history)
                    weekChart(history)
                    Text(footer(history))
                        .font(.caption)
                        .foregroundStyle(muted)
                        .frame(maxWidth: .infinity, alignment: .leading)
                } else {
                    emptyState
                }
            }
            .padding(20)
        }
        .background(pageBg.ignoresSafeArea())
        .navigationTitle("Today")
        .navigationBarTitleDisplayMode(.inline)
        .toolbarColorScheme(.dark, for: .navigationBar)
    }

    private func footer(_ h: DirectActivityHistory) -> String {
        var text = "\(h.recordCount) records stored locally"
        text += h.pendingHealthWriteCount > 0
            ? " · \(h.pendingHealthWriteCount) pending Health write"
            : " · all written to Health"
        return text
    }

    private var emptyState: some View {
        VStack(spacing: 12) {
            Text("No local data yet")
                .font(.title2.bold()).foregroundStyle(.white)
            Text("Sync your band directly over Bluetooth and your sleep, heart rate, steps and stress will show here, stored on this phone.")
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
        return VStack(spacing: 14) {
            Text("STEPS TODAY").font(.caption.bold()).foregroundStyle(muted)
            ZStack {
                Circle().stroke(Color.white.opacity(0.12), lineWidth: 18)
                Circle()
                    .trim(from: 0, to: fraction)
                    .stroke(Brand.primary, style: StrokeStyle(lineWidth: 18, lineCap: .round))
                    .rotationEffect(.degrees(-90))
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

    private func miniStat(_ label: String, _ value: String?) -> some View {
        VStack(spacing: 2) {
            Text(value ?? "—").font(.headline).foregroundStyle(.white)
            Text(label).font(.caption).foregroundStyle(muted)
        }
    }

    @ViewBuilder
    private func sleepCard(_ h: DirectActivityHistory) -> some View {
        if let minutes = h.latestSleepMinutes?.int32Value {
            let stages: [(String, Int, Color)] = [
                ("Deep", Int(h.sleepDeepMinutes?.int32Value ?? 0), Color(red: 0.24, green: 0.35, blue: 1.0)),
                ("Light", Int(h.sleepLightMinutes?.int32Value ?? 0), Color(red: 0.25, green: 0.77, blue: 1.0)),
                ("REM", Int(h.sleepRemMinutes?.int32Value ?? 0), Color(red: 0.70, green: 0.53, blue: 1.0)),
                ("Awake", Int(h.sleepAwakeMinutes?.int32Value ?? 0), Color(red: 1.0, green: 0.67, blue: 0.25)),
            ]
            let total = max(stages.reduce(0) { $0 + $1.1 }, 1)
            VStack(alignment: .leading, spacing: 12) {
                Text("SLEEP").font(.caption.bold()).foregroundStyle(muted)
                Text("\(minutes / 60)h \(minutes % 60)m")
                    .font(.largeTitle.bold()).foregroundStyle(.white)
                GeometryReader { geo in
                    HStack(spacing: 0) {
                        ForEach(stages, id: \.0) { stage in
                            if stage.1 > 0 {
                                stage.2.frame(width: geo.size.width * CGFloat(stage.1) / CGFloat(total))
                            }
                        }
                    }
                }
                .frame(height: 14)
                .clipShape(RoundedRectangle(cornerRadius: 7))
                HStack {
                    ForEach(stages, id: \.0) { stage in
                        VStack(spacing: 2) {
                            Text(stage.0).font(.caption.bold()).foregroundStyle(stage.2)
                            Text("\(stage.1)m").font(.caption).foregroundStyle(muted)
                        }
                        if stage.0 != "Awake" { Spacer() }
                    }
                }
            }
            .padding(24)
            .background(cardBg, in: RoundedRectangle(cornerRadius: 24))
        }
    }

    private func metricGrid(_ h: DirectActivityHistory) -> some View {
        var metrics: [(String, String)] = []
        if let v = h.latestHeartRateBpm { metrics.append(("Heart rate", "\(v.int32Value) bpm")) }
        if let v = h.latestRestingHeartRateBpm { metrics.append(("Resting HR", "\(v.int32Value) bpm")) }
        if let v = h.latestSpo2Percent { metrics.append(("SpO2", "\(v.int32Value)%")) }
        if let v = h.latestHrvMs { metrics.append(("HRV", "\(v.int32Value) ms")) }
        if let v = h.latestStress { metrics.append(("Stress", "\(v.int32Value)")) }
        let rows = stride(from: 0, to: metrics.count, by: 2).map {
            Array(metrics[$0..<min($0 + 2, metrics.count)])
        }
        return VStack(spacing: 12) {
            ForEach(rows.indices, id: \.self) { index in
                HStack(spacing: 12) {
                    ForEach(rows[index], id: \.0) { metric in
                        VStack(alignment: .leading, spacing: 4) {
                            Text(metric.0.uppercased()).font(.caption2.bold()).foregroundStyle(muted)
                            Text(metric.1).font(.title3.bold()).foregroundStyle(.white)
                        }
                        .padding(18)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(cardBg, in: RoundedRectangle(cornerRadius: 20))
                    }
                    if rows[index].count == 1 { Spacer().frame(maxWidth: .infinity) }
                }
            }
        }
    }

    @ViewBuilder
    private func weekChart(_ h: DirectActivityHistory) -> some View {
        let days = Array(h.recentSteps).reversed()
        if !days.isEmpty {
            let maxSteps = max(days.map { Int($0.steps) }.max() ?? 1, 1)
            VStack(alignment: .leading, spacing: 12) {
                Text("LAST 7 DAYS · STEPS").font(.caption.bold()).foregroundStyle(muted)
                HStack(alignment: .bottom, spacing: 12) {
                    ForEach(days, id: \.date) { day in
                        VStack(spacing: 6) {
                            RoundedRectangle(cornerRadius: 6)
                                .fill(Brand.primary)
                                .frame(width: 26, height: max(90 * CGFloat(day.steps) / CGFloat(maxSteps), 4))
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
    }
}
