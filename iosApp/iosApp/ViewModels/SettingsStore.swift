import Foundation
import ComposeApp
import Combine

@MainActor
final class SettingsStore: ObservableObject {
    @Published private(set) var state: SettingsUiState
    /// Set when a diagnostics bundle is ready to share; the view
    /// presents the share sheet and clears it on dismiss.
    @Published var diagnosticsShare: DiagnosticsShareItem?
    private let vm: SettingsViewModel
    private var subscription: FlowSubscription?

    let metricKeys: [String]
    let metricLabels: [String]

    /// Enabled metrics from the Kotlin state, via the bridge list.
    /// A failed bridge cast means no metrics enabled, never all of
    /// them: defaulting to all-on would flash wrong toggles and could
    /// sync metrics the user turned off.
    var enabledMetrics: Set<String> {
        Set(IosAppBridge.shared.enabledMetricKeys(state: state) as? [String] ?? [])
    }

    init() {
        self.vm = IosAppBridge.shared.createSettingsViewModel()
        self.metricKeys = IosAppBridge.shared.allMetricKeys() as? [String] ?? []
        self.metricLabels = IosAppBridge.shared.allMetricLabels() as? [String] ?? []
        self.state = IosAppBridge.shared.currentSettingsState(vm: vm)
        subscription = FlowSubscription(
            IosAppBridge.shared.watchSettings(vm: vm) { [weak self] s in
                Task { @MainActor in
                    self?.state = s
                }
            }
        )
    }

    deinit { subscription?.cancel() }

    func setMetric(_ key: String, enabled: Bool) {
        vm.setMetricEnabled(key: key, enabled: enabled)
    }

    func setRangeDays(_ days: Int) {
        vm.setSyncRangeDays(days: Int32(days))
    }

    func setAutoSync(_ on: Bool) {
        // Failure alerts are part of auto-sync; ask once here instead
        // of silently never alerting.
        if on && state.notificationsEnabled {
            NotificationManager.requestAuthorization()
        }
        vm.setAutoSync(enabled: on)
    }

    func setNotificationsEnabled(_ on: Bool) {
        if on {
            NotificationManager.requestAuthorization()
        }
        vm.setNotificationsEnabled(enabled: on)
    }

    func startHistory(choice: String, customStartEpochSeconds: Int64, customEndEpochSeconds: Int64) {
        vm.startHistorySync(
            choice: choice,
            customStartEpochSeconds: customStartEpochSeconds,
            customEndEpochSeconds: customEndEpochSeconds
        )
    }

    func resumeHistory() { vm.resumeHistorySync() }

    func refreshHealth() { vm.refreshHealth() }
    func openHealth() { vm.openHealthService() }
    func runBgTest() { vm.runBackgroundRefreshTest() }
    func eraseLocalData() { vm.eraseLocalData() }

    func shareDiagnostics() {
        vm.prepareDiagnostics { [weak self] text in
            Task { @MainActor in
                self?.presentDiagnostics(text)
            }
        }
    }

    private func presentDiagnostics(_ text: String) {
        let url = FileManager.default.temporaryDirectory
            .appendingPathComponent("better-mi-fitness-sync-diagnostics.txt")
        do {
            try text.write(to: url, atomically: true, encoding: .utf8)
            diagnosticsShare = DiagnosticsShareItem(url: url)
        } catch {
            // The Kotlin side already reported preparation failures;
            // a temp-file write failure has no recovery here.
        }
    }
    /// Builds the CSV export archive in the shared ViewModel, writes
    /// it to a temporary file, and publishes its URL for the share
    /// sheet. Failure and empty-store messages come through state.
    @Published var exportFileURL: URL?

    func exportLocalData() {
        vm.prepareExport { [weak self] bundle in
            Task { @MainActor in
                guard let self else { return }
                if let path = IosAppBridge.shared.writeExportFile(bundle: bundle) {
                    self.exportFileURL = URL(fileURLWithPath: path)
                } else {
                    self.vm.reportExportFailed()
                }
            }
        }
    }
    func logout() { vm.logout() }
    func consumeLoggedOut() { vm.consumeLoggedOut() }
}


/// Identifiable wrapper so SwiftUI can present the share sheet by item.
struct DiagnosticsShareItem: Identifiable {
    let id = UUID()
    let url: URL
}
