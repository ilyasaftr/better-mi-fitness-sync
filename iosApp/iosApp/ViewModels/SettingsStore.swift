import Foundation
import ComposeApp
import Combine

@MainActor
final class SettingsStore: ObservableObject {
    @Published private(set) var state = Snapshot()
    private let vm: SettingsViewModel
    private var subscription: FlowSubscription?

    struct Snapshot {
        var prefsReady: Bool = false
        var enabledMetrics: Set<String> = []
        var rangeDays: Int32 = 7
        var autoSync: Bool = false
        var lastBackgroundSyncLabel: String = L10n.homeNever
        var lastBackgroundStatusTitle: String = L10n.outcomeNotSynced
        var lastBackgroundDetail: String = ""
        var lastBackgroundIsError: Bool = false
        var lastSyncLabel: String = L10n.homeNever
        var lastSyncStatusTitle: String = L10n.outcomeNotSynced
        var lastSyncDetail: String = ""
        var lastSyncIsError: Bool = false
        var lastSyncIsWarning: Bool = false
        var canTestBgRefresh: Bool = false
        var bgTestStatus: String?
        var bgTestRunning: Bool = false
        var showShortcutsHelp: Bool = false
        var healthServiceName: String = L10n.healthFallback
        var healthStatusTitle: String = ""
        var healthStatusDetail: String = ""
        var healthNeedsAction: Bool = false
        var loggedOut: Bool = false
        var logoutError: String?
        var localRecordCount: Int64?
        var localDataLabel: String?
        var erasingLocalData: Bool = false
        var localDataMessage: String?
        var localDataIsError: Bool = false
        var history: HistoryUiState = HistoryUiStates.shared.idle
    }

    let metricKeys: [String]
    let metricLabels: [String]

    init() {
        self.vm = IosAppBridge.shared.createSettingsViewModel()
        self.metricKeys = IosAppBridge.shared.allMetricKeys() as? [String] ?? []
        self.metricLabels = IosAppBridge.shared.allMetricLabels() as? [String] ?? []
        self.apply(IosAppBridge.shared.currentSettingsState(vm: vm))
        subscription = FlowSubscription(
            IosAppBridge.shared.watchSettings(vm: vm) { [weak self] s in
                Task { @MainActor in
                    self?.apply(s)
                }
            }
        )
    }

    deinit { subscription?.cancel() }

    private func apply(_ s: SettingsUiState) {
        var snap = Snapshot()
        // Kotlin Set → Swift
        if let set = s.enabledMetrics as? Set<String> {
            snap.enabledMetrics = set
        } else if let arr = s.enabledMetrics as? NSSet {
            snap.enabledMetrics = Set(arr.compactMap { $0 as? String })
        } else {
            snap.enabledMetrics = Set(metricKeys)
        }
        snap.prefsReady = s.prefsReady
        snap.rangeDays = s.rangeDays
        snap.autoSync = s.autoSync
        snap.lastBackgroundSyncLabel = s.lastBackgroundSyncLabel
        snap.lastBackgroundStatusTitle = s.lastBackgroundStatusTitle
        snap.lastBackgroundDetail = s.lastBackgroundDetail
        snap.lastBackgroundIsError = s.lastBackgroundIsError
        snap.lastSyncLabel = s.lastSyncLabel
        snap.lastSyncStatusTitle = s.lastSyncStatusTitle
        snap.lastSyncDetail = s.lastSyncDetail
        snap.lastSyncIsError = s.lastSyncIsError
        snap.lastSyncIsWarning = s.lastSyncIsWarning
        snap.canTestBgRefresh = s.canTestBgRefresh
        snap.bgTestStatus = s.bgTestStatus
        snap.bgTestRunning = s.bgTestRunning
        snap.showShortcutsHelp = s.showShortcutsHelp
        snap.healthServiceName = s.healthServiceName
        snap.healthStatusTitle = s.healthStatusTitle
        snap.healthStatusDetail = s.healthStatusDetail
        snap.healthNeedsAction = s.healthNeedsAction
        snap.loggedOut = s.loggedOut
        snap.logoutError = s.logoutError
        snap.localRecordCount = s.localRecordCount?.int64Value
        snap.localDataLabel = s.localDataLabel
        snap.erasingLocalData = s.erasingLocalData
        snap.localDataMessage = s.localDataMessage
        snap.localDataIsError = s.localDataIsError
        snap.history = s.history
        state = snap
    }

    func setMetric(_ key: String, enabled: Bool) {
        vm.setMetricEnabled(key: key, enabled: enabled)
    }

    func setRangeDays(_ days: Int) {
        vm.setSyncRangeDays(days: Int32(days))
    }

    func setAutoSync(_ on: Bool) {
        vm.setAutoSync(enabled: on)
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
    func logout() { vm.logout() }
    func consumeLoggedOut() { vm.consumeLoggedOut() }
}
