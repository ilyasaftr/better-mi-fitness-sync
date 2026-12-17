import ActivityKit
import ComposeApp
import Foundation

/// Drives the history-sync Live Activity from the shared Kotlin history
/// state. Display only: updates come from the app while it runs (no
/// push, no app group), and the final stopped/completed state stays on
/// the lock screen briefly before the system dismisses it.
final class HistoryLiveActivityManager {
    static let shared = HistoryLiveActivityManager()

    private var subscription: FlowSubscription?
    /// String key of the last content state sent (avoids storing a
    /// 16.2-only type in a class used on iOS 16.0).
    private var lastStateKey: String?
    private var started = false

    private init() {}

    func start() {
        guard !started else { return }
        started = true
        guard #available(iOS 16.2, *) else { return }
        subscription = FlowSubscription(
            IosAppBridge.shared.watchHistory { [weak self] history in
                Task { @MainActor in
                    self?.handle(history)
                }
            }
        )
    }

    @MainActor
    private func handle(_ history: HistoryUiState) {
        guard #available(iOS 16.2, *) else { return }
        switch history.status {
        case "RUNNING":
            update(contentState(for: history))
        case "COMPLETED", "STOPPED", "FAILED":
            // Only end an activity this run started; a persisted
            // terminal state at launch must not pop a new activity.
            guard lastStateKey != nil || !Activity<HistoryLiveActivityAttributes>.activities.isEmpty else {
                return
            }
            end(contentState(for: history))
        default:
            break
        }
    }

    @available(iOS 16.2, *)
    @MainActor
    private func update(_ state: HistoryLiveActivityAttributes.ContentState) {
        let key = String(describing: state)
        guard key != lastStateKey else { return }
        lastStateKey = key
        guard ActivityAuthorizationInfo().areActivitiesEnabled else { return }
        if let activity = Activity<HistoryLiveActivityAttributes>.activities.first {
            Task {
                await activity.update(
                    ActivityContent(state: state, staleDate: nil)
                )
            }
        } else {
            do {
                _ = try Activity.request(
                    attributes: HistoryLiveActivityAttributes(appName: L10n.appName),
                    content: ActivityContent(state: state, staleDate: nil),
                    pushType: nil
                )
            } catch {
                // Live Activities off or not permitted: the in-app card
                // and notification settings remain the report.
                AppLogger.history.error("live activity request failed: \(error)")
            }
        }
    }

    @available(iOS 16.2, *)
    @MainActor
    private func end(_ state: HistoryLiveActivityAttributes.ContentState) {
        lastStateKey = nil
        let dismissal: ActivityUIDismissalPolicy = .after(
            Date(timeIntervalSinceNow: state.status == "COMPLETED" ? 15 * 60 : 5 * 60)
        )
        for activity in Activity<HistoryLiveActivityAttributes>.activities {
            Task {
                await activity.end(
                    ActivityContent(state: state, staleDate: nil),
                    dismissalPolicy: dismissal
                )
            }
        }
    }

    @available(iOS 16.2, *)
    private func contentState(
        for history: HistoryUiState
    ) -> HistoryLiveActivityAttributes.ContentState {
        let title: String
        let detail: String
        switch history.status {
        case "COMPLETED":
            title = L10n.historyFinishedTitle
            detail = L10n.historyNotificationDoneText
        case "STOPPED":
            title = L10n.outcomeStopped
            detail = L10n.historyStoppedDetail(
                HistoryDateLabel.period(history.cursorEpochSeconds)
            )
        case "FAILED":
            title = L10n.historyFailedTitle
            detail = history.message ?? L10n.historyNotificationFailedText
        default:
            title = L10n.historySyncing
            detail = L10n.historyNowSyncing(
                HistoryDateLabel.period(history.currentPeriodStartEpochSeconds)
            )
        }
        let total = Int(history.totalPeriods)
        let done = Int(history.periodsDone)
        return HistoryLiveActivityAttributes.ContentState(
            status: history.status,
            title: title,
            detail: detail,
            periodsDone: done,
            totalPeriods: total,
            recordsLabel: L10n.syncRecords(Int(history.recordsSynced)),
            progress: history.status == "COMPLETED"
                ? 1.0
                : (total > 0 ? min(1.0, Double(done) / Double(total)) : nil)
        )
    }
}
