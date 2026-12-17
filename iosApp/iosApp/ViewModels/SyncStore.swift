import Foundation
import ComposeApp
import Combine

@MainActor
final class SyncStore: ObservableObject {
    @Published private(set) var state: SyncUiState
    /// Metric rows derived from `state` (labels + per-metric status).
    @Published private(set) var metrics: [MetricRow] = []
    private let vm: SyncViewModel
    private var subscription: FlowSubscription?

    struct MetricRow: Identifiable {
        let id: String
        let label: String
        let kind: String
        let text: String
    }

    init() {
        self.vm = IosAppBridge.shared.createSyncViewModel()
        self.state = IosAppBridge.shared.currentSyncState(vm: vm)
        self.metrics = Self.metricRows(vm: vm, state: state)
        subscription = FlowSubscription(
            IosAppBridge.shared.watchSync(vm: vm) { [weak self] s in
                Task { @MainActor in
                    guard let self else { return }
                    self.state = s
                    self.metrics = Self.metricRows(vm: self.vm, state: s)
                }
            }
        )
    }

    deinit { subscription?.cancel() }

    private static func metricRows(vm: SyncViewModel, state: SyncUiState) -> [MetricRow] {
        let keys = IosAppBridge.shared.visibleMetricKeys(state: state) as? [String] ?? []
        let labels = IosAppBridge.shared.visibleMetricLabels(state: state) as? [String] ?? []
        return zip(keys, labels).map { key, label in
            MetricRow(
                id: key,
                label: label,
                kind: IosAppBridge.shared.metricStatusKind(vm: vm, key: key),
                text: IosAppBridge.shared.metricStatusText(vm: vm, key: key)
            )
        }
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
