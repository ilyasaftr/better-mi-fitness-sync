import Foundation
import ComposeApp
import Combine

@MainActor
final class SyncStore: ObservableObject {
    @Published private(set) var state = Snapshot()
    private let vm: SyncViewModel
    private var subscription: FlowSubscription?

    struct MetricRow: Identifiable {
        let id: String
        let label: String
        let kind: String
        let text: String
    }

    struct Snapshot {
        var isSyncing: Bool = false
        var healthAvailable: Bool = true
        var availabilityHint: String?
        var permissionError: String?
        var outcomeMessage: String?
        var outcomeIsWarning: Bool = false
        var healthServiceName: String = L10n.healthFallback
        var rangeDays: Int32 = 7
        var readinessChecked: Bool = false
        var metrics: [MetricRow] = []
        var history: HistoryUiState = HistoryUiStates.shared.idle
    }

    init() {
        self.vm = IosAppBridge.shared.createSyncViewModel()
        self.apply(IosAppBridge.shared.currentSyncState(vm: vm))
        subscription = FlowSubscription(
            IosAppBridge.shared.watchSync(vm: vm) { [weak self] s in
                Task { @MainActor in
                    self?.apply(s)
                }
            }
        )
    }

    deinit { subscription?.cancel() }

    private func apply(_ s: SyncUiState) {
        var snap = Snapshot()
        snap.isSyncing = s.isSyncing
        snap.healthAvailable = s.healthAvailable
        snap.availabilityHint = s.availabilityHint
        snap.permissionError = s.permissionError
        snap.outcomeMessage = s.outcomeMessage
        snap.outcomeIsWarning = s.outcomeIsWarning
        snap.healthServiceName = s.healthServiceName
        snap.rangeDays = s.rangeDays
        snap.readinessChecked = s.readinessChecked
        snap.history = s.history

        let keys = IosAppBridge.shared.visibleMetricKeys(state: s) as? [String] ?? []
        let labels = IosAppBridge.shared.visibleMetricLabels(state: s) as? [String] ?? []
        snap.metrics = zip(keys, labels).map { key, label in
            MetricRow(
                id: key,
                label: label,
                kind: IosAppBridge.shared.metricStatusKind(vm: vm, key: key),
                text: IosAppBridge.shared.metricStatusText(vm: vm, key: key)
            )
        }
        state = snap
    }

    func startSync() { vm.startSync() }

    func startHistory(choice: String, customStartEpochSeconds: Int64, customEndEpochSeconds: Int64) {
        vm.startHistorySync(
            choice: choice,
            customStartEpochSeconds: customStartEpochSeconds,
            customEndEpochSeconds: customEndEpochSeconds
        )
    }

    func resumeHistory() { vm.resumeHistorySync() }
    func stopHistory() { vm.stopHistorySync() }
    func openHealth() { vm.openHealthService() }
}
