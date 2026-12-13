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
        var directDevices: [DirectDeviceSummary] = []
        var directDevicesLoading: Bool = false
        var directBusy: Bool = false
        var directStatusText: String = L10n.settingsDirectIdle
        var directConnectedDeviceId: String?
        var directBatteryLevel: Int32?
        var directActivitySummary: String?
        var directHealthSyncStatus: String?
        var directHealthSyncSummary: String?
        var directDebugLog: [String] = []
        var directError: String?
        var directAutoSyncEnabled: Bool = false
        var directAcknowledgementPolicyKey: String = "never"
        var directSelectedDeviceId: String?
        var directLastSyncLabel: String = L10n.homeNever
        var directLastSyncStatus: String?
        var directLastSyncSummary: String?
        var directAutoSyncRunning: Bool = false
        var directAutoSyncProgress: String?
        var directAutoSyncNextState: String = ""
        var directLiveHeartRateToHealth: Bool = false
        var directLiveActive: Bool = false
        var directLiveStatus: String?
        var directLiveHeartRateBpm: Int32?
        var directLiveTimestamp: String?
        var directLiveStepsToday: String?
        var directLiveCaloriesToday: String?
        var directLiveStandingHours: String?
        var directLiveWorkoutSteps: String?
        var directLiveWorkoutCalories: String?
        var directLiveWorkoutDistance: String?
        var directLiveWorkoutStatsReceived: Bool = false
        var directLiveSampleCount: Int32 = 0
        var directLiveLowBatteryWarning: Bool = false
        var directLiveHealthWriteStatus: String?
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
        snap.directDevices = s.directDevices
        snap.directDevicesLoading = s.directDevicesLoading
        snap.directBusy = s.directBusy
        snap.directStatusText = s.directStatusText
        snap.directConnectedDeviceId = s.directConnectedDeviceId
        snap.directBatteryLevel = s.directBatteryLevel?.int32Value
        snap.directActivitySummary = s.directActivitySummary
        snap.directHealthSyncStatus = s.directHealthSyncStatus
        snap.directHealthSyncSummary = s.directHealthSyncSummary
        snap.directDebugLog = s.directDebugLog as? [String] ?? []
        snap.directError = s.directError
        snap.directAutoSyncEnabled = s.directAutoSyncEnabled
        snap.directAcknowledgementPolicyKey = s.directAcknowledgementPolicyKey
        snap.directSelectedDeviceId = s.directSelectedDeviceId
        snap.directLastSyncLabel = s.directLastSyncLabel
        snap.directLastSyncStatus = s.directLastSyncStatus
        snap.directLastSyncSummary = s.directLastSyncSummary
        snap.directAutoSyncRunning = s.directAutoSyncRunning
        snap.directAutoSyncProgress = s.directAutoSyncProgress
        snap.directAutoSyncNextState = s.directAutoSyncNextState
        snap.directLiveHeartRateToHealth = s.directLiveHeartRateToHealth
        snap.directLiveActive = s.directLiveActive
        snap.directLiveStatus = s.directLiveStatus
        snap.directLiveHeartRateBpm = s.directLiveHeartRateBpm?.int32Value
        snap.directLiveTimestamp = s.directLiveTimestamp
        snap.directLiveStepsToday = s.directLiveStepsToday
        snap.directLiveCaloriesToday = s.directLiveCaloriesToday
        snap.directLiveStandingHours = s.directLiveStandingHours
        snap.directLiveWorkoutSteps = s.directLiveWorkoutSteps
        snap.directLiveWorkoutCalories = s.directLiveWorkoutCalories
        snap.directLiveWorkoutDistance = s.directLiveWorkoutDistance
        snap.directLiveWorkoutStatsReceived = s.directLiveWorkoutStatsReceived
        snap.directLiveSampleCount = s.directLiveSampleCount
        snap.directLiveLowBatteryWarning = s.directLiveLowBatteryWarning
        snap.directLiveHealthWriteStatus = s.directLiveHealthWriteStatus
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

    func refreshHealth() { vm.refreshHealth() }
    func refreshDirectDevices() { vm.refreshDirectDevices() }
    func connectDirect(_ deviceId: String) { vm.connectDirectDevice(deviceId: deviceId) }
    func fetchDirectActivityData(_ deviceId: String) {
        IosAppBridge.shared.fetchDirectActivityData(vm: vm, deviceId: deviceId)
    }
    func syncDirectActivityToHealth() {
        IosAppBridge.shared.syncDirectActivityToHealth(vm: vm)
    }
    func startDirectLiveStats(allowLowBattery: Bool = false) {
        IosAppBridge.shared.startDirectLiveStats(vm: vm, allowLowBattery: allowLowBattery)
    }
    func stopDirectLiveStats() {
        IosAppBridge.shared.stopDirectLiveStats(vm: vm)
    }
    func setDirectLiveHeartRateToHealth(_ enabled: Bool) {
        IosAppBridge.shared.setDirectLiveHeartRateToHealth(vm: vm, enabled: enabled)
    }
    func dismissDirectLiveBatteryWarning() {
        IosAppBridge.shared.dismissDirectLiveBatteryWarning(vm: vm)
    }
    func setDirectAutoSync(_ enabled: Bool) {
        vm.setDirectAutoSync(enabled: enabled)
    }
    func setDirectAcknowledgementPolicy(_ key: String) {
        vm.setDirectAcknowledgementPolicyKey(policyKey: key)
    }
    func createDirectDebugLogFile() throws -> URL {
        guard let documentsDirectory = FileManager.default.urls(
            for: .documentDirectory,
            in: .userDomainMask
        ).first else {
            throw CocoaError(.fileNoSuchFile)
        }
        let fileURL = documentsDirectory.appendingPathComponent(
            IosAppBridge.shared.directDebugLogFileName()
        )
        try IosAppBridge.shared.directDebugLogFileContents(vm: vm)
            .write(to: fileURL, atomically: true, encoding: .utf8)
        return fileURL
    }
    func openHealth() { vm.openHealthService() }
    func runBgTest() { vm.runBackgroundRefreshTest() }
    func logout() { vm.logout() }
    func consumeLoggedOut() { vm.consumeLoggedOut() }
}
