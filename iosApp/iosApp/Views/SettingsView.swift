import Foundation
import SwiftUI
import ComposeApp
import UIKit

struct SettingsView: View {
    @StateObject private var store = SettingsStore()
    @State private var directDebugLogExpanded = false
    @State private var directDebugLogCopied = false
    @State private var directLogExportStatus: String?
    @State private var directDebugLogShareFile: SharedDirectDebugLogFile?
    @State private var ackConfirmationPresented = false
    /// Called after logout so RootView can return to login.
    var onLogout: (() -> Void)? = nil

    private let rangeOptions = [1, 7, 14, 30]

    var body: some View {
        List {
            if store.state.healthNeedsAction {
                Section {
                    VStack(alignment: .leading, spacing: 8) {
                        Text(store.state.healthStatusTitle)
                            .font(.headline)
                        Text(store.state.healthStatusDetail)
                            .font(.subheadline)
                            .foregroundStyle(Brand.secondaryLabel)
                        Button(L10n.openHealth(store.state.healthServiceName)) {
                            store.openHealth()
                        }
                    }
                }
            }

            if store.state.prefsReady {
                Section(L10n.settingsSectionSyncRange) {
                    Picker(L10n.settingsDaysPicker, selection: Binding(
                        get: { Int(store.state.rangeDays) },
                        set: { store.setRangeDays($0) }
                    )) {
                        ForEach(rangeOptions, id: \.self) { d in
                            Text(d == 1 ? L10n.settingsRange1Day : L10n.settingsRangeNDays(d)).tag(d)
                        }
                    }
                    .pickerStyle(.segmented)
                }

                Section(L10n.settingsSectionAutoSync) {
                    Toggle(L10n.settingsBackgroundAutoSync, isOn: Binding(
                        get: { store.state.autoSync },
                        set: { store.setAutoSync($0) }
                    ))
                    if store.state.canTestBgRefresh {
                        Button {
                            store.runBgTest()
                        } label: {
                            if store.state.bgTestRunning {
                                ProgressView()
                            } else {
                                Text(L10n.settingsTestBackgroundRefresh)
                            }
                        }
                        .disabled(!store.state.autoSync || store.state.bgTestRunning)
                    }
                    if let status = store.state.bgTestStatus {
                        Text(status)
                            .font(.caption)
                            .foregroundStyle(Brand.secondaryLabel)
                    }
                }

                Section(L10n.settingsSectionMetrics) {
                    ForEach(Array(zip(store.metricKeys, store.metricLabels)), id: \.0) { key, label in
                        Toggle(isOn: Binding(
                            get: { store.state.enabledMetrics.contains(key) },
                            set: { store.setMetric(key, enabled: $0) }
                        )) {
                            Label {
                                Text(label)
                            } icon: {
                                Image(systemName: MetricSymbol.name(for: key))
                                    .foregroundStyle(Brand.primary)
                            }
                        }
                    }
                }
            } else {
                Section(L10n.settingsSyncOptionsLoading) {
                    ProgressView()
                        .frame(maxWidth: .infinity)
                }
            }

            Section(L10n.settingsSectionStatus) {
                LabeledContent(L10n.settingsLastSync, value: store.state.lastSyncLabel)
                LabeledContent(L10n.settingsLastBackgroundSync, value: store.state.lastBackgroundSyncLabel)
            }

            Section(L10n.settingsDirectConnection) {
                Text(L10n.settingsDirectDetail)
                    .font(.subheadline)
                    .foregroundStyle(Brand.secondaryLabel)
                Text(L10n.settingsDirectPrivacy)
                    .font(.caption)
                    .foregroundStyle(Brand.secondaryLabel)

                Toggle(L10n.settingsDirectAutoSync, isOn: Binding(
                    get: { store.state.directAutoSyncEnabled },
                    set: { store.setDirectAutoSync($0) }
                ))
                .disabled(store.state.directBusy ||
                    (store.state.directSelectedDeviceId == nil && !store.state.directAutoSyncEnabled))
                Text(L10n.settingsDirectAutoSyncDetail)
                    .font(.caption)
                    .foregroundStyle(Brand.secondaryLabel)
                Text(L10n.settingsDirectAutoSyncIosLimits)
                    .font(.caption)
                    .foregroundStyle(Brand.secondaryLabel)
                Text(L10n.settingsDirectAutoSyncNextState(store.state.directAutoSyncNextState))
                    .font(.caption)
                    .foregroundStyle(Brand.secondaryLabel)
                LabeledContent(
                    L10n.settingsDirectAutoSyncLastSync(store.state.directLastSyncLabel),
                    value: store.state.directLastSyncStatus ?? L10n.homeNever
                )
                if let summary = store.state.directLastSyncSummary {
                    Text(L10n.settingsDirectAutoSyncLastResult(summary))
                        .font(.system(.caption2, design: .monospaced))
                        .textSelection(.enabled)
                        .frame(maxWidth: .infinity, alignment: .leading)
                }
                if store.state.directAutoSyncRunning {
                    HStack(spacing: 8) {
                        ProgressView()
                        Text(store.state.directAutoSyncProgress ?? L10n.settingsDirectAutoSyncRunning)
                            .font(.caption)
                            .foregroundStyle(Brand.secondaryLabel)
                    }
                }
                Picker(L10n.settingsDirectAckPolicy, selection: Binding(
                    get: { store.state.directAcknowledgementPolicyKey },
                    set: { key in
                        if key == "after_successful_health_write" {
                            ackConfirmationPresented = true
                        } else {
                            store.setDirectAcknowledgementPolicy(key)
                        }
                    }
                )) {
                    Text(L10n.settingsDirectAckNever).tag("never")
                    Text(L10n.settingsDirectAckAfterWrite).tag("after_successful_health_write")
                }
                .pickerStyle(.menu)
                if store.state.directAcknowledgementPolicyKey == "after_successful_health_write" {
                    Text(L10n.settingsDirectAckWarning)
                        .font(.caption)
                        .foregroundStyle(Brand.danger)
                }

                Button {
                    store.refreshDirectDevices()
                } label: {
                    if store.state.directDevicesLoading {
                        ProgressView()
                    } else {
                        Text(L10n.settingsDirectRefresh)
                    }
                }
                .disabled(store.state.directDevicesLoading || store.state.directBusy)

                if store.state.directDevices.isEmpty &&
                    !store.state.directDevicesLoading &&
                    store.state.directError == nil {
                    Text(L10n.settingsDirectNoDevices)
                        .font(.caption)
                        .foregroundStyle(Brand.secondaryLabel)
                }

                ForEach(store.state.directDevices, id: \.deviceId) { device in
                    VStack(alignment: .leading, spacing: 4) {
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(device.name)
                                Text(device.model)
                                    .font(.caption)
                                    .foregroundStyle(Brand.secondaryLabel)
                            }
                            Spacer()
                            Button(L10n.settingsDirectConnect) {
                                store.connectDirect(device.deviceId)
                            }
                            .disabled(store.state.directBusy)
                        }
                    }
                }

                if let history = store.state.directActivityHistory {
                    Text(L10n.settingsDirectHistoryTitle)
                        .font(.subheadline.weight(.semibold))
                    Text(
                        L10n.settingsDirectHistoryCounts(
                            Int(history.recordCount),
                            Int(history.pendingHealthWriteCount)
                        )
                    )
                    .font(.caption)
                    .foregroundStyle(Brand.secondaryLabel)
                    Text(
                        L10n.settingsDirectHistoryStepsToday(
                            history.todaySteps.map { String($0.int32Value) } ?? L10n.settingsDirectUnavailable
                        )
                    )
                    .font(.caption)
                    Text(
                        L10n.settingsDirectHistoryLatestHr(
                            history.latestHeartRateBpm.map { "\($0.int32Value) bpm" } ?? L10n.settingsDirectUnavailable
                        )
                    )
                    .font(.caption)
                    Text(
                        L10n.settingsDirectHistoryLatestSpo2(
                            history.latestSpo2Percent.map { "\($0.int32Value)%" } ?? L10n.settingsDirectUnavailable
                        )
                    )
                    .font(.caption)
                    Text(
                        L10n.settingsDirectHistoryLatestSleep(
                            history.latestSleepMinutes.map { "\($0.int32Value) min" } ?? L10n.settingsDirectUnavailable
                        )
                    )
                    .font(.caption)
                    ForEach(Array(history.recentSteps), id: \.date) { day in
                        Text(L10n.settingsDirectHistoryDaySteps(day.date, Int(day.steps)))
                            .font(.caption)
                            .foregroundStyle(Brand.secondaryLabel)
                    }
                    if let fallback = store.state.directHealthFallback, !fallback.isEmpty {
                        Text(L10n.settingsDirectHistoryHealthFallback(fallback))
                            .font(.caption)
                            .foregroundStyle(Brand.secondaryLabel)
                    } else if history.recordCount == 0 {
                        Text(L10n.settingsDirectHistoryNoData)
                            .font(.caption)
                            .foregroundStyle(Brand.secondaryLabel)
                    }
                }

                Text(store.state.directStatusText)
                    .font(.caption)
                    .foregroundStyle(Brand.secondaryLabel)
                if let battery = store.state.directBatteryLevel {
                    Text(L10n.settingsDirectBattery(Int(battery)))
                        .font(.subheadline)
                        .foregroundStyle(Brand.primary)
                }
                if let deviceId = store.state.directConnectedDeviceId {
                    Button {
                        store.fetchDirectActivityData(deviceId)
                    } label: {
                        if store.state.directBusy {
                            ProgressView()
                        } else {
                            Label(L10n.settingsDirectFetchActivity, systemImage: "arrow.down.circle")
                        }
                    }
                    .disabled(store.state.directBusy)

                    Divider()
                    Text(L10n.settingsDirectLiveTitle)
                        .font(.subheadline.weight(.semibold))
                        .alert(
                            L10n.settingsDirectLiveLowBatteryTitle,
                            isPresented: Binding(
                                get: { store.state.directLiveLowBatteryWarning },
                                set: { if !$0 { store.dismissDirectLiveBatteryWarning() } }
                            )
                        ) {
                            Button(L10n.settingsDirectLiveStartAnyway) {
                                store.startDirectLiveStats(allowLowBattery: true)
                            }
                            Button(L10n.commonCancel, role: .cancel) {
                                store.dismissDirectLiveBatteryWarning()
                            }
                        } message: {
                            Text(
                                L10n.settingsDirectLiveLowBattery(
                                    Int(store.state.directBatteryLevel ?? 0)
                                )
                            )
                        }
                    Text(L10n.settingsDirectLiveDetail)
                        .font(.caption)
                        .foregroundStyle(Brand.secondaryLabel)
                    Button {
                        if store.state.directLiveActive {
                            store.stopDirectLiveStats()
                        } else {
                            store.startDirectLiveStats()
                        }
                    } label: {
                        if store.state.directBusy && !store.state.directLiveActive {
                            ProgressView()
                        } else {
                            Label(
                                store.state.directLiveActive
                                    ? L10n.settingsDirectLiveStop
                                    : L10n.settingsDirectLiveStart,
                                systemImage: store.state.directLiveActive
                                    ? "stop.circle"
                                    : "waveform.path.ecg"
                            )
                        }
                    }
                    .disabled(store.state.directBusy && !store.state.directLiveActive)
                    if let status = store.state.directLiveStatus {
                        Text(status)
                            .font(.caption)
                            .foregroundStyle(Brand.secondaryLabel)
                    }
                    if let bpm = store.state.directLiveHeartRateBpm {
                        Text(L10n.settingsDirectLiveHeartRate(Int(bpm)))
                            .font(.title3.weight(.semibold).monospacedDigit())
                            .foregroundStyle(Brand.primary)
                    }
                    if let timestamp = store.state.directLiveTimestamp {
                        Text(L10n.settingsDirectLiveUpdated(timestamp))
                            .font(.caption)
                            .foregroundStyle(Brand.secondaryLabel)
                    }
                    if let steps = store.state.directLiveStepsToday {
                        Text(L10n.settingsDirectLiveSteps(steps))
                            .font(.subheadline)
                    }
                    if let calories = store.state.directLiveCaloriesToday {
                        Text(L10n.settingsDirectLiveCalories(calories))
                            .font(.caption)
                            .foregroundStyle(Brand.secondaryLabel)
                    }
                    if let hours = store.state.directLiveStandingHours {
                        Text(L10n.settingsDirectLiveStandingHours(hours))
                            .font(.caption)
                            .foregroundStyle(Brand.secondaryLabel)
                    }
                    Text(L10n.settingsDirectLiveSamples(Int(store.state.directLiveSampleCount)))
                        .font(.caption)
                        .foregroundStyle(Brand.secondaryLabel)
                    if store.state.directLiveWorkoutStatsReceived {
                        Text(L10n.settingsDirectLiveWorkoutStats)
                            .font(.caption.weight(.semibold))
                        if let steps = store.state.directLiveWorkoutSteps {
                            Text(L10n.settingsDirectLiveWorkoutSteps(steps))
                                .font(.caption)
                        }
                        if let calories = store.state.directLiveWorkoutCalories {
                            Text(L10n.settingsDirectLiveWorkoutCalories(calories))
                                .font(.caption)
                        }
                        if let distance = store.state.directLiveWorkoutDistance {
                            Text(L10n.settingsDirectLiveWorkoutDistance(distance))
                                .font(.caption)
                        }
                    }
                }
                Text(L10n.settingsDirectExperimental)
                    .font(.caption)
                    .foregroundStyle(Brand.secondaryLabel)
                if let summary = store.state.directActivitySummary {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(L10n.settingsDirectActivitySummary)
                            .font(.subheadline)
                        ForEach(Array(summary.components(separatedBy: "\n").enumerated()), id: \.offset) { _, line in
                            activitySummaryRow(line)
                        }
                    }
                    .padding(.vertical, 4)
                }
                if (store.state.directActivityHistory?.recordCount ?? 0) > 0 ||
                    store.state.directHealthSyncStatus != nil {
                    Text(L10n.settingsDirectHealthSyncManualOnly)
                        .font(.caption)
                        .foregroundStyle(Brand.secondaryLabel)
                    Button {
                        store.syncDirectActivityToHealth()
                    } label: {
                        if store.state.directBusy && store.state.directHealthSyncStatus != nil {
                            ProgressView()
                        } else {
                            Label(L10n.settingsDirectSyncToHealth, systemImage: "heart.text.square")
                        }
                    }
                    .disabled(store.state.directBusy)
                    if let status = store.state.directHealthSyncStatus {
                        Text(status)
                            .font(.caption)
                            .foregroundStyle(Brand.secondaryLabel)
                    }
                    if let results = store.state.directHealthSyncSummary {
                        Text(results)
                            .font(.system(.caption2, design: .monospaced))
                            .textSelection(.enabled)
                            .frame(maxWidth: .infinity, alignment: .leading)
                    }
                }
                DisclosureGroup(isExpanded: $directDebugLogExpanded) {
                    if store.state.directDebugLog.isEmpty {
                        Text(L10n.settingsDirectNoLog)
                            .font(.caption)
                            .foregroundStyle(Brand.secondaryLabel)
                    } else {
                        VStack(alignment: .leading, spacing: 4) {
                            ForEach(
                                Array(store.state.directDebugLog.suffix(maxVisibleDirectLogEntries).enumerated()),
                                id: \.offset
                            ) { _, line in
                                Text(line)
                                    .font(.system(.caption2, design: .monospaced))
                                    .textSelection(.enabled)
                                    .frame(maxWidth: .infinity, alignment: .leading)
                            }
                        }
                    }
                    Button {
                        UIPasteboard.general.string = store.state.directDebugLog.joined(separator: "\n")
                        directDebugLogCopied = true
                    } label: {
                        Label(
                            directDebugLogCopied ? L10n.settingsDirectLogCopied : L10n.settingsDirectCopyLog,
                            systemImage: directDebugLogCopied ? "checkmark" : "doc.on.doc"
                        )
                    }
                    .disabled(store.state.directDebugLog.isEmpty)
                    HStack(spacing: 20) {
                        Button {
                            saveDirectDebugLog()
                        } label: {
                            Label(L10n.settingsDirectSaveLog, systemImage: "square.and.arrow.down")
                        }
                        .disabled(store.state.directDebugLog.isEmpty)
                        Button {
                            shareDirectDebugLog()
                        } label: {
                            Label(L10n.settingsDirectShareLog, systemImage: "square.and.arrow.up")
                        }
                        .disabled(store.state.directDebugLog.isEmpty)
                    }
                    if let directLogExportStatus {
                        Text(directLogExportStatus)
                            .font(.caption)
                            .foregroundStyle(Brand.secondaryLabel)
                    }
                    Text(L10n.settingsDirectLogFileLocation)
                        .font(.caption)
                        .foregroundStyle(Brand.secondaryLabel)
                } label: {
                    Text("\(L10n.settingsDirectDebugLog) (\(store.state.directDebugLog.count))")
                }
                if let error = store.state.directError {
                    Text(error)
                        .font(.caption)
                        .foregroundStyle(Brand.danger)
                }
            }

            if store.state.showShortcutsHelp {
                Section(L10n.settingsSectionShortcuts) {
                    Text(L10n.settingsShortcutsHelp)
                        .font(.caption)
                        .foregroundStyle(Brand.secondaryLabel)
                }
            }

            Section(L10n.settingsSectionAccount) {
                Button(L10n.settingsLogOut, role: .destructive) {
                    store.logout()
                }
                if let logoutError = store.state.logoutError {
                    Text(logoutError)
                        .font(.caption)
                        .foregroundStyle(Brand.danger)
                }
            }

            Section(L10n.settingsSectionAbout) {
                LabeledContent(L10n.settingsVersion, value: appVersionLabel)
                Link(destination: creditURL) {
                    HStack {
                        Text(L10n.settingsCredit)
                            .foregroundStyle(Brand.label)
                        Spacer(minLength: 0)
                        Text(L10n.settingsCreditName)
                            .foregroundStyle(Brand.primary)
                    }
                }
            }
        }
        .navigationTitle(L10n.settingsTitle)
        .navigationBarTitleDisplayMode(.inline)
        .sheet(item: $directDebugLogShareFile) { file in
            DirectDebugLogShareSheet(fileURL: file.url)
        }
        .alert(L10n.settingsDirectAckPolicy, isPresented: $ackConfirmationPresented) {
            Button(L10n.settingsDirectAckAfterWrite, role: .destructive) {
                store.setDirectAcknowledgementPolicy("after_successful_health_write")
            }
            Button(L10n.commonCancel, role: .cancel) {}
        } message: {
            Text(L10n.settingsDirectAckWarning)
        }
        .onAppear { store.refreshHealth() }
        .onChange(of: store.state.loggedOut) { loggedOut in
            if loggedOut {
                store.consumeLoggedOut()
                onLogout?()
            }
        }
        .onChange(of: store.state.directDebugLog) { _ in
            directDebugLogCopied = false
        }
    }

    @ViewBuilder
    private func activitySummaryRow(_ line: String) -> some View {
        let parts = line.split(separator: ":", maxSplits: 1, omittingEmptySubsequences: false)
        if parts.count == 2 {
            LabeledContent(
                String(parts[0]),
                value: String(parts[1]).trimmingCharacters(in: .whitespacesAndNewlines)
            )
            .font(.caption)
        } else {
            Text(line)
                .font(.caption)
                .foregroundStyle(Brand.secondaryLabel)
        }
    }

    private func saveDirectDebugLog() {
        do {
            _ = try store.createDirectDebugLogFile()
            directLogExportStatus = L10n.settingsDirectLogSaved
        } catch {
            directLogExportStatus = L10n.settingsDirectLogSaveFailed
        }
    }

    private func shareDirectDebugLog() {
        do {
            let fileURL = try store.createDirectDebugLogFile()
            directDebugLogShareFile = SharedDirectDebugLogFile(url: fileURL)
            directLogExportStatus = nil
        } catch {
            directLogExportStatus = L10n.settingsDirectLogShareFailed
        }
    }

    private var appVersionLabel: String {
        let info = Bundle.main.infoDictionary
        let name = (info?["CFBundleShortVersionString"] as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let build = (info?["CFBundleVersion"] as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let n = (name?.isEmpty == false) ? name! : "—"
        let b = (build?.isEmpty == false) ? build! : "—"
        return "\(n) (\(b))"
    }

    private var creditURL: URL {
        URL(string: "https://github.com/ilyasaftr")!
    }

    private let maxVisibleDirectLogEntries = 120
}

private struct SharedDirectDebugLogFile: Identifiable {
    let url: URL
    var id: String { url.absoluteString }
}

private struct DirectDebugLogShareSheet: UIViewControllerRepresentable {
    let fileURL: URL

    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: [fileURL], applicationActivities: nil)
    }

    func updateUIViewController(_ controller: UIActivityViewController, context: Context) {}
}
