import ActivityKit
import SwiftUI
import WidgetKit

/// Brand orange, matching Brand.primary in the app target. Duplicated
/// as a literal because the extension does not link app sources.
private let brandOrange = Color(red: 1.0, green: 0.420, blue: 0.208)

@main
struct HistoryWidgetBundle: WidgetBundle {
    var body: some Widget {
        HistoryLiveActivityWidget()
    }
}

struct HistoryLiveActivityWidget: Widget {
    var body: some WidgetConfiguration {
        ActivityConfiguration(for: HistoryLiveActivityAttributes.self) { context in
            HistoryLockScreenView(state: context.state)
                .activityBackgroundTint(Color.black.opacity(0.85))
                .activitySystemActionForegroundColor(brandOrange)
        } dynamicIsland: { context in
            DynamicIsland {
                DynamicIslandExpandedRegion(.leading) {
                    HistoryStatusIcon(status: context.state.status)
                        .font(.title3)
                        .padding(.leading, 4)
                }
                DynamicIslandExpandedRegion(.trailing) {
                    Text(percentLabel(context.state))
                        .font(.headline)
                        .foregroundStyle(brandOrange)
                        .padding(.trailing, 4)
                }
                DynamicIslandExpandedRegion(.center) {
                    VStack(spacing: 2) {
                        Text(context.state.title)
                            .font(.headline)
                            .lineLimit(1)
                        Text(context.state.detail)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    }
                }
                DynamicIslandExpandedRegion(.bottom) {
                    VStack(spacing: 6) {
                        HistoryProgressBar(state: context.state)
                        HStack {
                            Text(periodsLabel(context.state))
                            Spacer()
                            Text(context.state.recordsLabel)
                        }
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    }
                    .padding(.horizontal, 4)
                }
            } compactLeading: {
                HistoryStatusIcon(status: context.state.status)
            } compactTrailing: {
                Text(percentLabel(context.state))
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(brandOrange)
            } minimal: {
                HistoryStatusIcon(status: context.state.status)
            }
            .keylineTint(brandOrange)
        }
    }
}

private struct HistoryLockScreenView: View {
    let state: HistoryLiveActivityAttributes.ContentState

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 10) {
                HistoryStatusIcon(status: state.status)
                    .font(.title3)
                VStack(alignment: .leading, spacing: 2) {
                    Text(state.title)
                        .font(.headline)
                        .lineLimit(1)
                    Text(state.detail)
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                }
                Spacer()
                Text(percentLabel(state))
                    .font(.headline)
                    .foregroundStyle(brandOrange)
            }
            HistoryProgressBar(state: state)
            HStack {
                Text(periodsLabel(state))
                Spacer()
                Text(state.recordsLabel)
            }
            .font(.caption)
            .foregroundStyle(.secondary)
        }
        .padding(16)
        .foregroundStyle(.white)
    }
}

private struct HistoryStatusIcon: View {
    let status: String

    var body: some View {
        Image(systemName: symbolName)
            .foregroundStyle(status == "COMPLETED" ? Color.green : brandOrange)
    }

    private var symbolName: String {
        switch status {
        case "COMPLETED": return "checkmark.circle.fill"
        case "STOPPED": return "pause.circle.fill"
        case "FAILED": return "exclamationmark.circle.fill"
        default: return "arrow.triangle.2.circlepath"
        }
    }
}

private struct HistoryProgressBar: View {
    let state: HistoryLiveActivityAttributes.ContentState

    var body: some View {
        if let progress = state.progress {
            ProgressView(value: progress)
                .tint(brandOrange)
        } else {
            // Entire history has no known total; never fake a percentage.
            // A partial capsule shows work in progress without a number.
            GeometryReader { geometry in
                ZStack(alignment: .leading) {
                    Capsule().fill(Color.white.opacity(0.25))
                    Capsule()
                        .fill(brandOrange)
                        .frame(width: geometry.size.width / 3)
                }
            }
            .frame(height: 4)
        }
    }
}

private func percentLabel(_ state: HistoryLiveActivityAttributes.ContentState) -> String {
    guard let progress = state.progress else { return "\(state.periodsDone)" }
    return "\(Int((progress * 100).rounded()))%"
}

private func periodsLabel(_ state: HistoryLiveActivityAttributes.ContentState) -> String {
    if state.totalPeriods > 0 {
        return "\(state.periodsDone)/\(state.totalPeriods)"
    }
    return "\(state.periodsDone)"
}
