import BackgroundTasks
import ComposeApp
import UIKit

/// Schedules and runs opportunistic background auto-sync.
///
/// Two scheduler contracts cover days one slot is skipped (both OS-gated):
/// - BGAppRefreshTask: short (~30s) refresh.
/// - BGProcessingTask: longer (minutes) deferred work, network-required.
/// The Kotlin side only syncs the **last 1 day** so the work fits either budget.
/// Full-range sync is for:
/// - Manual "Sync Now"
/// - Foreground auto-sync when the app is opened
/// - Shortcuts / App Intent (`SyncBetterMiFitnessIntent`)
///
/// Simulator: tasks won't fire alone — use:
///   e -l objc -- (void)[[BGTaskScheduler sharedScheduler] _simulateLaunchForTaskWithIdentifier:@"com.bettermifitness.sync.refresh"]
///   e -l objc -- (void)[[BGTaskScheduler sharedScheduler] _simulateLaunchForTaskWithIdentifier:@"com.bettermifitness.sync.processing"]
enum BackgroundSyncManager {
    static let taskIdentifier = "com.bettermifitness.sync.refresh"
    static let processingIdentifier = "com.bettermifitness.sync.processing"
    static let directTaskIdentifier = "com.bettermifitness.sync.direct.refresh"
    static let directProcessingIdentifier = "com.bettermifitness.sync.direct.processing"

    /// Finishing assertion so an in-flight foreground sync gets ~30s grace
    /// when the app backgrounds instead of stopping mid-write.
    private static var finishingTask: UIBackgroundTaskIdentifier = .invalid

    /// Registers the task handlers and wires Kotlin → Swift scheduling bridges.
    /// Must be called during app launch.
    static func register() {
        BGTaskScheduler.shared.register(
            forTaskWithIdentifier: taskIdentifier,
            using: nil
        ) { task in
            handle(task: task as! BGAppRefreshTask)
        }
        BGTaskScheduler.shared.register(
            forTaskWithIdentifier: processingIdentifier,
            using: nil
        ) { task in
            handleProcessing(task: task as! BGProcessingTask)
        }
        BGTaskScheduler.shared.register(
            forTaskWithIdentifier: directTaskIdentifier,
            using: nil
        ) { task in
            handleDirect(task: task as! BGAppRefreshTask)
        }
        BGTaskScheduler.shared.register(
            forTaskWithIdentifier: directProcessingIdentifier,
            using: nil
        ) { task in
            handleDirectProcessing(task: task as! BGProcessingTask)
        }

        AutoSyncBridge.shared.setHandlers(
            onSchedule: { schedule() },
            onScheduleRefresh: { scheduleRefresh() },
            onCancel: { cancel() },
            statusProvider: { backgroundRefreshStatusLabel() },
            supportsDebugTest: { KotlinBoolean(bool: isDebugRefreshEnabled) }
        )
        DirectAutoSyncBridge.shared.setHandlers(
            onSchedule: { scheduleDirect() },
            onCancel: { cancelDirect() },
            statusProvider: { directBackgroundStatusLabel() }
        )
    }

    /// Debug / Simulator only — never shown or callable in App Store Release.
    static var isDebugRefreshEnabled: Bool {
        #if DEBUG
        return true
        #elseif targetEnvironment(simulator)
        return true
        #else
        return false
        #endif
    }

    /// Asks iOS to schedule the next opportunistic refresh (earliest ~15 min)
    /// plus a deferred processing run (network-required, no charger needed).
    /// iOS treats earliestBeginDate as a floor, not a guarantee.
    static func schedule() {
        BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: taskIdentifier)
        BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: processingIdentifier)
        let refresh = BGAppRefreshTaskRequest(identifier: taskIdentifier)
        refresh.earliestBeginDate = Date(timeIntervalSinceNow: 15 * 60)
        do {
            try BGTaskScheduler.shared.submit(refresh)
            print("[BGSync] scheduled \(taskIdentifier)")
        } catch {
            print("[BGSync] schedule failed: \(error)")
        }
        let processing = BGProcessingTaskRequest(identifier: processingIdentifier)
        processing.requiresNetworkConnectivity = true
        processing.requiresExternalPower = false
        do {
            try BGTaskScheduler.shared.submit(processing)
            print("[BGSync] scheduled \(processingIdentifier)")
        } catch {
            print("[BGSync] schedule processing failed: \(error)")
        }
        #if DEBUG
        BGTaskScheduler.shared.getPendingTaskRequests { requests in
            print("[BGSync] pending: \(requests.map(\.identifier))")
        }
        #endif
    }

    /// Cancels pending requests (e.g. auto-sync turned off).
    static func cancel() {
        BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: taskIdentifier)
        BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: processingIdentifier)
        print("[BGSync] cancelled \(taskIdentifier) + \(processingIdentifier)")
    }

    /// Schedules only while the experimental Direct auto-sync toggle is enabled.
    /// Both requests are opportunistic; iOS decides whether and when to run them.
    static func scheduleDirect() {
        BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: directTaskIdentifier)
        BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: directProcessingIdentifier)
        let refresh = BGAppRefreshTaskRequest(identifier: directTaskIdentifier)
        refresh.earliestBeginDate = Date(timeIntervalSinceNow: 15 * 60)
        do {
            try BGTaskScheduler.shared.submit(refresh)
            print("[DirectBLE] scheduled refresh")
        } catch {
            print("[DirectBLE] refresh schedule failed: \(error)")
        }
        let processing = BGProcessingTaskRequest(identifier: directProcessingIdentifier)
        processing.requiresNetworkConnectivity = true
        processing.requiresExternalPower = false
        do {
            try BGTaskScheduler.shared.submit(processing)
            print("[DirectBLE] scheduled processing")
        } catch {
            print("[DirectBLE] processing schedule failed: \(error)")
        }
    }

    static func cancelDirect() {
        BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: directTaskIdentifier)
        BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: directProcessingIdentifier)
        print("[DirectBLE] cancelled background requests")
    }

    static func directBackgroundStatusLabel() -> String {
        #if targetEnvironment(simulator)
        return "Simulator background BLE is unavailable"
        #else
        return "CoreBluetooth restoration enabled; iOS scheduling is opportunistic"
        #endif
    }

    /// Keeps a lightweight keepalive tick scheduled even when data sync is off.
    /// The handler rolls the passport session forward (no data sync), which is what
    /// keeps the login alive during weeks without a sync.
    static func scheduleRefresh() {
        BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: taskIdentifier)
        let refresh = BGAppRefreshTaskRequest(identifier: taskIdentifier)
        refresh.earliestBeginDate = Date(timeIntervalSinceNow: 12 * 60 * 60)
        do {
            try BGTaskScheduler.shared.submit(refresh)
            print("[BGSync] scheduled keepalive \(taskIdentifier)")
        } catch {
            print("[BGSync] keepalive schedule failed: \(error)")
        }
    }

    /// Debug/simulator-only diagnostic. The OS permission does not indicate this app's Auto-sync state.
    static func backgroundRefreshStatusLabel() -> String {
        guard isDebugRefreshEnabled else { return "" }

        #if targetEnvironment(simulator)
        return L10n.backgroundSimulator
        #else
        switch UIApplication.shared.backgroundRefreshStatus {
        case .available:
            return L10n.backgroundOn
        case .denied:
            return L10n.backgroundOff
        case .restricted:
            return L10n.backgroundRestricted
        @unknown default:
            return L10n.backgroundUnknown
        }
        #endif
    }

    /// Runs the same 1-day path as BGAppRefresh (Debug / Simulator only).
    /// URL: `bettermifitness://debug/bg-refresh`
    static func handleDebugURL(_ url: URL) {
        guard isDebugRefreshEnabled else { return }
        guard url.scheme == "bettermifitness" else { return }
        let host = url.host?.lowercased() ?? ""
        let path = url.path.lowercased()
        guard host == "debug", path.contains("bg-refresh") else { return }
        print("[BGSync] debug URL trigger — running opportunistic 1-day sync")
        BackgroundSync.shared.runSessionRefresh { userId in
            _ = BackgroundSync.shared.runOpportunisticBackgroundSync(
                expectedUserId: userId as? String ?? ""
            ) { status in
                let code = (status as? String) ?? "?"
                print("[BGSync] debug opportunistic finished status=\(code)")
            }
        }
    }

    /// Begins the finishing assertion; call from scenePhase.background so an
    /// in-flight sync can complete instead of stopping mid-write.
    /// Wired in iOSApp; kept here so all BGTask-adjacent code stays together.
    static func beginFinishing() {
        guard finishingTask == .invalid else { return }
        finishingTask = UIApplication.shared.beginBackgroundTask(withName: "finish-sync") {
            endFinishing()
        }
    }

    /// Ends the finishing assertion; call when the app returns to foreground.
    static func endFinishing() {
        guard finishingTask != .invalid else { return }
        UIApplication.shared.endBackgroundTask(finishingTask)
        finishingTask = .invalid
    }

    private static func handle(task: BGAppRefreshTask) {
        // Keepalive chain always continues; the data-sync chain only when enabled.
        scheduleRefresh()
        AutoSyncSchedule.shared.rescheduleIfEnabled()

        // Serializes expiration against starting the sync: either expiration
        // wins and no sync is enqueued, or the sync job is registered first
        // and expiration's cancel() finds it.
        let gate = NSRecursiveLock()
        var finished = false
        var syncTaskId: Int32 = 0
        func finish(success: Bool) {
            gate.lock()
            guard !finished else { gate.unlock(); return }
            finished = true
            gate.unlock()
            task.setTaskCompleted(success: success)
        }

        task.expirationHandler = {
            print("[BGSync] task expired — cancelling in-flight sync")
            gate.lock()
            let alreadyFinished = finished
            finished = true
            if !alreadyFinished && syncTaskId != 0 {
                BackgroundSync.shared.cancel(taskId: syncTaskId)
            }
            gate.unlock()
            if !alreadyFinished { task.setTaskCompleted(success: false) }
        }

        // Session first (cheap, keeps the login alive), then data when enabled.
        BackgroundSync.shared.runSessionRefresh { userId in
            gate.lock()
            // Expired while keepalive ran: do not enqueue a new sync.
            guard !finished else { gate.unlock(); return }
            // Last 1 day only — see BackgroundSync.runOpportunisticBackgroundSync
            syncTaskId = BackgroundSync.shared.runOpportunisticBackgroundSync(
                expectedUserId: userId as? String ?? ""
            ) { status in
                let code = (status as? String) ?? BackgroundSync.shared.STATUS_FAILED
                // success or quiet skip both count as a completed task for the OS
                let ok = code == BackgroundSync.shared.STATUS_SUCCESS
                    || code == BackgroundSync.shared.STATUS_SKIPPED
                print("[BGSync] opportunistic sync finished status=\(code)")
                finish(success: ok)
            }
            gate.unlock()
        }
    }

    private static func handleProcessing(task: BGProcessingTask) {
        // Keepalive chain always continues; the data-sync chain only when enabled.
        scheduleRefresh()
        AutoSyncSchedule.shared.rescheduleIfEnabled()

        let gate = NSRecursiveLock()
        var finished = false
        var syncTaskId: Int32 = 0
        func finish(success: Bool) {
            gate.lock()
            guard !finished else { gate.unlock(); return }
            finished = true
            gate.unlock()
            task.setTaskCompleted(success: success)
        }

        task.expirationHandler = {
            print("[BGSync] processing task expired — cancelling in-flight sync")
            gate.lock()
            let alreadyFinished = finished
            finished = true
            if !alreadyFinished && syncTaskId != 0 {
                BackgroundSync.shared.cancel(taskId: syncTaskId)
            }
            gate.unlock()
            if !alreadyFinished { task.setTaskCompleted(success: false) }
        }

        // Session first (cheap, keeps the login alive), then data when enabled.
        // Same 1-day path as BGAppRefresh; processing just gets minutes of budget.
        BackgroundSync.shared.runSessionRefresh { userId in
            gate.lock()
            // Expired while keepalive ran: do not enqueue a new sync.
            guard !finished else { gate.unlock(); return }
            syncTaskId = BackgroundSync.shared.runOpportunisticBackgroundSync(
                expectedUserId: userId as? String ?? ""
            ) { status in
                let code = (status as? String) ?? BackgroundSync.shared.STATUS_FAILED
                let ok = code == BackgroundSync.shared.STATUS_SUCCESS
                    || code == BackgroundSync.shared.STATUS_SKIPPED
                print("[BGSync] processing sync finished status=\(code)")
                finish(success: ok)
            }
            gate.unlock()
        }
    }

    private static func handleDirect(task: BGAppRefreshTask) {
        scheduleDirect()
        handleDirectTask(task, label: "refresh")
    }

    private static func handleDirectProcessing(task: BGProcessingTask) {
        scheduleDirect()
        handleDirectTask(task, label: "processing")
    }

    private static func handleDirectTask(_ task: BGTask, label: String) {
        let gate = NSRecursiveLock()
        var finished = false
        var directTaskId: Int32 = 0
        func finish(success: Bool) {
            gate.lock()
            guard !finished else { gate.unlock(); return }
            finished = true
            gate.unlock()
            task.setTaskCompleted(success: success)
        }

        task.expirationHandler = {
            print("[DirectBLE] \(label) task expired; cancelling direct run")
            gate.lock()
            let alreadyFinished = finished
            finished = true
            if !alreadyFinished && directTaskId != 0 {
                DirectAutoSyncBridge.shared.cancelBackground(taskId: directTaskId)
            }
            gate.unlock()
            if !alreadyFinished { task.setTaskCompleted(success: false) }
        }

        directTaskId = DirectAutoSyncBridge.shared.runBackground { status in
            let code = (status as? String) ?? "failed"
            let succeeded = ![
                "failed",
                "timeout",
                "device_not_found",
                "authentication_failed",
                "cancelled",
            ].contains(code)
            print("[DirectBLE] \(label) task finished status=\(code)")
            finish(success: succeeded)
        }
    }
}
