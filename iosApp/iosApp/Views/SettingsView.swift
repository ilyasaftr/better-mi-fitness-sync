import SwiftUI
import ComposeApp

struct SettingsView: View {
    @StateObject private var store = SettingsStore()
    @State private var showEraseConfirm = false
    @State private var showLogoutConfirm = false
    /// Called after logout so RootView can return to login.
    var onLogout: (() -> Void)? = nil
    var onOpenSync: (() -> Void)? = nil
    @State private var showHistorySheet = false

    private let rangeOptions = [1, 7, 14, 30]

    var body: some View {
        List {
            if store.state.healthNeedsAction || store.state.healthWeightReadMissing {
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
                    HistoryActionRow(history: store.state.history) {
                        if store.state.history.isRunning {
                            onOpenSync?()
                        } else if store.state.history.canResume {
                            store.resumeHistory()
                            onOpenSync?()
                        } else {
                            showHistorySheet = true
                        }
                    }
                }

                Section(L10n.settingsSectionAutoSync) {
                    Toggle(L10n.settingsBackgroundAutoSync, isOn: Binding(
                        get: { store.state.autoSync },
                        set: { store.setAutoSync($0) }
                    ))
                    Toggle(isOn: Binding(
                        get: { store.state.notificationsEnabled },
                        set: { store.setNotificationsEnabled($0) }
                    )) {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(L10n.settingsNotifications)
                            Text(L10n.settingsNotificationsDetail)
                                .font(.caption)
                                .foregroundStyle(Brand.secondaryLabel)
                        }
                    }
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
                            get: { store.enabledMetrics.contains(key) },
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

            if store.state.showShortcutsHelp {
                Section(L10n.settingsSectionShortcuts) {
                    Text(L10n.settingsShortcutsHelp)
                        .font(.caption)
                        .foregroundStyle(Brand.secondaryLabel)
                }
            }

            Section(L10n.settingsSectionLocalData) {
                if let label = store.state.localDataLabel {
                    Text(label)
                        .foregroundStyle(Brand.secondaryLabel)
                } else {
                    ProgressView()
                }
                Text(L10n.settingsExportLocalDataDetail)
                    .font(.caption)
                    .foregroundStyle(Brand.secondaryLabel)
                Button {
                    store.exportLocalData()
                } label: {
                    if store.state.exportingLocalData {
                        HStack(spacing: 8) {
                            ProgressView()
                            Text(L10n.settingsExportingLocalData)
                        }
                    } else {
                        Text(L10n.settingsExportLocalData)
                    }
                }
                .disabled(
                    store.state.exportingLocalData ||
                        store.state.erasingLocalData ||
                        (store.state.localRecordCount?.int64Value ?? 0) == 0
                )
                .sheet(
                    isPresented: Binding(
                        get: { store.exportFileURL != nil },
                        set: { if !$0 { store.exportFileURL = nil } }
                    )
                ) {
                    if let url = store.exportFileURL {
                        ShareSheet(items: [url])
                    }
                }
                Button(L10n.settingsEraseLocalData, role: .destructive) {
                    showEraseConfirm = true
                }
                .disabled(
                    store.state.erasingLocalData ||
                        (store.state.localRecordCount?.int64Value ?? 0) == 0
                )
                // Anchored to the Erase row itself: attaching this to
                // the whole List made iOS present it as a detached
                // popover at the top of the screen.
                .confirmationDialog(
                    L10n.settingsEraseLocalData,
                    isPresented: $showEraseConfirm,
                    titleVisibility: .visible
                ) {
                    Button(L10n.settingsEraseLocalData, role: .destructive) {
                        store.eraseLocalData()
                    }
                    Button(L10n.commonCancel, role: .cancel) {}
                } message: {
                    Text(L10n.settingsEraseLocalDataConfirm(store.state.healthServiceName))
                }
                if let message = store.state.localDataMessage {
                    Text(message)
                        .font(.caption)
                        .foregroundStyle(
                            store.state.localDataIsError ? Brand.danger : Brand.secondaryLabel
                        )
                }
            }

            Section(L10n.settingsSectionDiagnostics) {
                Text(L10n.settingsShareDiagnosticsDetail)
                    .font(.caption)
                    .foregroundStyle(Brand.secondaryLabel)
                Button {
                    store.shareDiagnostics()
                } label: {
                    if store.state.preparingDiagnostics {
                        HStack(spacing: 8) {
                            ProgressView()
                            Text(L10n.settingsPreparingDiagnostics)
                        }
                    } else {
                        Text(L10n.settingsShareDiagnostics)
                    }
                }
                .disabled(store.state.preparingDiagnostics)
                if let message = store.state.diagnosticsMessage {
                    Text(message)
                        .font(.caption)
                        .foregroundStyle(
                            store.state.diagnosticsIsError ? Brand.danger : Brand.secondaryLabel
                        )
                }
            }

            Section(L10n.settingsSectionAccount) {
                Button(L10n.settingsLogOut, role: .destructive) {
                    showLogoutConfirm = true
                }
                // Anchored to the Log out row itself, like Erase above:
                // attaching this to the whole List made iOS present it
                // as a detached popover at the top of the screen.
                .confirmationDialog(
                    L10n.settingsLogOut,
                    isPresented: $showLogoutConfirm,
                    titleVisibility: .visible
                ) {
                    Button(L10n.settingsLogOut, role: .destructive) {
                        store.logout()
                    }
                    Button(L10n.commonCancel, role: .cancel) {}
                } message: {
                    Text(L10n.settingsLogOutConfirm)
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
        .sheet(item: $store.diagnosticsShare) { item in
            ActivityView(items: [item.url])
        }
        .sheet(isPresented: $showHistorySheet) {
            HistoryRangeSheet(rangeDays: Int(store.state.rangeDays)) { choice, customStart, customEnd in
                store.startHistory(
                    choice: choice,
                    customStartEpochSeconds: customStart,
                    customEndEpochSeconds: customEnd
                )
                onOpenSync?()
            }
        }
        .navigationTitle(L10n.settingsTitle)
        .navigationBarTitleDisplayMode(.inline)
        .onAppear { store.refreshHealth() }
        .onChange(of: store.state.loggedOut) { loggedOut in
            if loggedOut {
                store.consumeLoggedOut()
                onLogout?()
            }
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
}


/// System share sheet for the exported CSV archive file.
private struct ShareSheet: UIViewControllerRepresentable {
    let items: [Any]

    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: items, applicationActivities: nil)
    }

    func updateUIViewController(
        _ uiViewController: UIActivityViewController,
        context: Context
    ) {}
}
