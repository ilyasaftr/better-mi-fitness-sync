import SwiftUI
import ComposeApp

/// Reusable history-backfill components (issue #100), mirroring the Android
/// `HistorySyncComponents` one-to-one: same row, sheet, option rows and
/// progress card on both platforms, fed by the shared history state.

struct HistorySnapshot {
    var status: String = "IDLE"
    var choice: String = "ENTIRE"
    var periodsDone: Int = 0
    var totalPeriods: Int = 0
    var currentPeriodStartEpochSeconds: Int64 = 0
    var cursorEpochSeconds: Int64 = 0
    var startEpochSeconds: Int64 = 0
    var completedAtEpochSeconds: Int64 = 0
    var foundData: Bool = false
    var failedCount: Int = 0
    var message: String?

    var isRunning: Bool { status == "RUNNING" }
    var canResume: Bool { status == "STOPPED" || status == "FAILED" }
    var isCompleted: Bool { status == "COMPLETED" }
    var isIdle: Bool { status == "IDLE" }

    init() {}

    init(_ s: HistoryUiState) {
        status = s.status
        choice = s.choice
        periodsDone = Int(s.periodsDone)
        totalPeriods = Int(s.totalPeriods)
        currentPeriodStartEpochSeconds = s.currentPeriodStartEpochSeconds
        cursorEpochSeconds = s.cursorEpochSeconds
        startEpochSeconds = s.startEpochSeconds
        completedAtEpochSeconds = s.completedAtEpochSeconds
        foundData = s.foundData
        failedCount = Int(s.failedCount)
        message = s.message
    }
}

enum HistoryDateLabel {
    /// "June 2024" for a period start epoch, localized.
    static func period(_ epochSeconds: Int64) -> String {
        guard epochSeconds > 0 else { return "" }
        let formatter = DateFormatter()
        formatter.setLocalizedDateFormatFromTemplate("MMMM yyyy")
        return formatter.string(from: Date(timeIntervalSince1970: TimeInterval(epochSeconds)))
    }

    /// "1 Jan 2023" for a picked start date epoch, localized.
    static func date(_ epochSeconds: Int64) -> String {
        guard epochSeconds > 0 else { return "" }
        let formatter = DateFormatter()
        formatter.dateStyle = .medium
        formatter.timeStyle = .none
        return formatter.string(from: Date(timeIntervalSince1970: TimeInterval(epochSeconds)))
    }
}

struct HistoryActionRow: View {
    let history: HistorySnapshot
    var action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: 12) {
                Image(systemName: "clock.arrow.circlepath")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundStyle(Brand.primary)
                    .frame(width: 36, height: 36)
                    .background(Brand.primary.opacity(0.14))
                    .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))

                VStack(alignment: .leading, spacing: 2) {
                    Text(title)
                        .font(.body.weight(.medium))
                        .foregroundStyle(Brand.label)
                    Text(detail)
                        .font(.subheadline)
                        .foregroundStyle(Brand.secondaryLabel)
                }
                .frame(maxWidth: .infinity, alignment: .leading)

                if history.isRunning {
                    ProgressView().controlSize(.small)
                } else {
                    Image(systemName: "chevron.right")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(Brand.tertiaryLabel)
                }
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 10)
            .frame(minHeight: 56)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
    }

    private var title: String {
        switch history.status {
        case "RUNNING": return L10n.historySyncing
        case "STOPPED": return L10n.historyResume
        case "FAILED":
            return history.failedCount > 0 ? L10n.historyRetryRemaining : L10n.historyResume
        case "COMPLETED":
            return history.foundData ? L10n.historyDoneTitle : L10n.historyNoOlderTitle
        default: return L10n.historySyncOlder
        }
    }

    private var detail: String {
        switch history.status {
        case "RUNNING":
            return L10n.historyRunningDetail(
                HistoryDateLabel.period(history.currentPeriodStartEpochSeconds)
            )
        case "STOPPED":
            return L10n.historyStoppedDetail(HistoryDateLabel.period(history.cursorEpochSeconds))
        case "FAILED":
            return history.failedCount > 0
                ? L10n.historyFailedDetail(history.failedCount)
                : (history.message ?? L10n.historyFailedTitle)
        case "COMPLETED":
            return history.foundData
                ? L10n.historyDoneDetail(HistoryDateLabel.date(history.completedAtEpochSeconds))
                : L10n.historyNoOlderDetail
        default: return L10n.historySyncOlderDetail
        }
    }
}

struct HistoryProgressCard: View {
    let history: HistorySnapshot

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(title)
                .font(.headline)
                .foregroundStyle(Brand.label)

            if history.isRunning || history.canResume {
                if history.totalPeriods > 0 {
                    ProgressView(
                        value: Double(history.periodsDone),
                        total: Double(history.totalPeriods)
                    )
                    .tint(Brand.primary)
                } else if history.isRunning {
                    ProgressView()
                        .tint(Brand.primary)
                }
                HStack(alignment: .firstTextBaseline, spacing: 12) {
                    Text(detail)
                        .font(.subheadline)
                        .foregroundStyle(Brand.secondaryLabel)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    Text(periodsLabel)
                        .font(.subheadline)
                        .foregroundStyle(Brand.secondaryLabel)
                }
            }

            if history.isRunning {
                Text(L10n.historyLeaveNote)
                    .font(.caption)
                    .foregroundStyle(Brand.secondaryLabel)
            }
            if history.status == "FAILED", let message = history.message {
                Text(message)
                    .font(.caption)
                    .foregroundStyle(Brand.danger)
            }
        }
        .padding(18)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Brand.cardBackground)
        .clipShape(RoundedRectangle(cornerRadius: Brand.cardRadius, style: .continuous))
    }

    private var title: String {
        switch history.status {
        case "RUNNING": return L10n.historySyncing
        case "FAILED": return L10n.historyFailedTitle
        case "COMPLETED":
            return history.foundData ? L10n.historyDoneTitle : L10n.historyNoOlderTitle
        default: return L10n.historyResume
        }
    }

    private var detail: String {
        if history.isRunning {
            return L10n.historyNowSyncing(
                HistoryDateLabel.period(history.currentPeriodStartEpochSeconds)
            )
        }
        if history.status == "FAILED" && history.failedCount > 0 {
            return L10n.historyFailedDetail(history.failedCount)
        }
        return L10n.historyStoppedDetail(HistoryDateLabel.period(history.cursorEpochSeconds))
    }

    private var periodsLabel: String {
        history.totalPeriods > 0
            ? L10n.historyPeriodsDoneTotal(history.periodsDone, history.totalPeriods)
            : L10n.historyPeriodsDone(history.periodsDone)
    }
}

struct HistoryRangeSheet: View {
    let rangeDays: Int
    var onStart: (String, Int64) -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var choice = "ENTIRE"
    @State private var customDate = Calendar.current.date(
        byAdding: .year, value: -1, to: Date()
    ) ?? Date()

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 10) {
                    Text(L10n.historySheetDetail(rangeDays))
                        .font(.subheadline)
                        .foregroundStyle(Brand.secondaryLabel)

                    HistoryOptionRow(
                        title: L10n.historyEntire,
                        detail: L10n.historyEntireDetail,
                        selected: choice == "ENTIRE"
                    ) { choice = "ENTIRE" }
                    HistoryOptionRow(
                        title: L10n.historyLast90,
                        detail: L10n.historyLast90Detail,
                        selected: choice == "DAYS_90"
                    ) { choice = "DAYS_90" }
                    HistoryOptionRow(
                        title: L10n.historyLastYear,
                        detail: nil,
                        selected: choice == "YEAR_1"
                    ) { choice = "YEAR_1" }
                    HistoryOptionRow(
                        title: L10n.historyCustom,
                        detail: L10n.historyCustomDetail,
                        selected: choice == "CUSTOM"
                    ) { choice = "CUSTOM" }

                    if choice == "CUSTOM" {
                        DatePicker(
                            L10n.historyPickDate,
                            selection: $customDate,
                            in: ...Date(),
                            displayedComponents: .date
                        )
                        .datePickerStyle(.compact)
                        .padding(.horizontal, 14)
                        .padding(.vertical, 10)
                        .background(Brand.cardBackground)
                        .clipShape(
                            RoundedRectangle(cornerRadius: 16, style: .continuous)
                        )
                    }

                }
                .padding(.horizontal, 20)
                .padding(.vertical, 16)
            }
            // Start and Cancel stay pinned below the scrolling options,
            // including with the Custom date picker expanded.
            .safeAreaInset(edge: .bottom) {
                VStack(spacing: 4) {
                    Button {
                        onStart(choice, Int64(customDate.timeIntervalSince1970))
                        dismiss()
                    } label: {
                        Text(L10n.historyStart)
                    }
                    .buttonStyle(PrimaryButtonStyle())

                    Button(L10n.commonCancel) { dismiss() }
                        .font(.body.weight(.semibold))
                        .foregroundStyle(Brand.label)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 8)
                }
                .padding(.horizontal, 20)
                .padding(.top, 10)
                .padding(.bottom, 8)
                .background(Brand.pageBackground)
            }
            .background(Brand.pageBackground.ignoresSafeArea())
            .navigationTitle(L10n.historySyncOlder)
            .navigationBarTitleDisplayMode(.inline)
        }
        .presentationDetents([.medium, .large])
        .presentationDragIndicator(.visible)
    }
}

struct HistoryOptionRow: View {
    let title: String
    let detail: String?
    let selected: Bool
    var action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: 10) {
                Image(systemName: selected ? "largecircle.fill.circle" : "circle")
                    .font(.system(size: 21))
                    .foregroundStyle(selected ? Brand.primary : Brand.tertiaryLabel)

                VStack(alignment: .leading, spacing: 2) {
                    Text(title)
                        .font(.body.weight(.medium))
                        .foregroundStyle(Brand.label)
                    if let detail {
                        Text(detail)
                            .font(.subheadline)
                            .foregroundStyle(Brand.secondaryLabel)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .padding(.horizontal, 12)
            .padding(.vertical, 10)
            .frame(minHeight: 58)
            .background(selected ? Brand.primary.opacity(0.12) : Brand.cardBackground)
            .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 16, style: .continuous)
                    .strokeBorder(
                        selected ? Brand.primary : Brand.separator,
                        lineWidth: selected ? 1.5 : 1
                    )
            )
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(selected ? [.isSelected] : [])
    }
}
