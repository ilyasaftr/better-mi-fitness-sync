import ActivityKit
import Foundation

/// Live Activity for a history backfill. Display only: no buttons, no
/// App Intents, no app group. The app passes pre-localized strings in
/// the content state, so the widget extension needs no resource bundle.
struct HistoryLiveActivityAttributes: ActivityAttributes {
    struct ContentState: Codable, Hashable {
        /// RUNNING, STOPPED, FAILED, or COMPLETED.
        var status: String
        var title: String
        var detail: String
        var periodsDone: Int
        var totalPeriods: Int
        var recordsLabel: String
        /// 0...1 when the total is known, nil for entire history.
        var progress: Double?
    }

    var appName: String
}
