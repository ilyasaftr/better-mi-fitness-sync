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
    var endEpochSeconds: Int64 = 0
    var completedAtEpochSeconds: Int64 = 0
    var foundData: Bool = false
    var failedCount: Int = 0
    var message: String?

    var isRunning: Bool { status == "RUNNING" }
    var canResume: Bool { status == "STOPPED" || status == "FAILED" }
    var isCompleted: Bool { status == "COMPLETED" }
    var isIdle: Bool { status == "IDLE" }
    /// Home shows the history row only in these states; idle and
    /// completed stay hidden so Activity remains a clean status card.
    var needsAttention: Bool { isRunning || canResume }
    /// Persisted signal that an older-history run finished, any range.
    var hasCompletedHistoryRun: Bool { isCompleted }

    /// History card only in history mode; a completed result shows
    /// only transiently in the session where that run finished.
    func showsProgressCard(standardSyncing: Bool, completedThisSession: Bool) -> Bool {
        needsAttention || (isCompleted && completedThisSession && !standardSyncing)
    }

    func showsHistorySubtitle(completedThisSession: Bool) -> Bool {
        needsAttention || (isCompleted && completedThisSession)
    }

    /// Completion wording names the scope actually synced: only an
    /// entire-history run may claim history as a whole or say no
    /// older history exists.
    var completionWording: HistoryCompletionWording {
        switch (choice, foundData) {
        case ("ENTIRE", true): return .entireSynced
        case ("ENTIRE", false): return .noOlderHistory
        case (_, true): return .finished
        case (_, false): return .noNewDataInRange
        }
    }

    /// Settings row subtitle selection; title is always the feature.
    var rowDetail: HistoryRowDetail {
        switch status {
        case "RUNNING": return .running
        case "STOPPED": return .stopped
        case "FAILED": return failedCount > 0 ? .failedRetry : .failed
        case "COMPLETED":
            if choice == "ENTIRE" {
                return foundData ? .completedEntire : .completedNoOlder
            }
            return choice == "CUSTOM" ? .completedCustom : .completedBounded
        default: return .neverRun
        }
    }

    /// Only after a standard sync finishes all-done, never in history
    /// mode, and never again after any older-history run completes.
    func showsNeedOlderEntry(
        standardSyncing: Bool,
        standardSyncDone: Bool,
        hasMetrics: Bool
    ) -> Bool {
        !needsAttention && !standardSyncing && standardSyncDone && hasMetrics
            && !hasCompletedHistoryRun
    }

    init() {}

    init(_ s: HistoryUiState) {
        status = s.status
        choice = s.choice
        periodsDone = Int(s.periodsDone)
        totalPeriods = Int(s.totalPeriods)
        currentPeriodStartEpochSeconds = s.currentPeriodStartEpochSeconds
        cursorEpochSeconds = s.cursorEpochSeconds
        startEpochSeconds = s.startEpochSeconds
        endEpochSeconds = s.endEpochSeconds
        completedAtEpochSeconds = s.completedAtEpochSeconds
        foundData = s.foundData
        failedCount = Int(s.failedCount)
        message = s.message
    }
}

enum HistoryCompletionWording {
    case entireSynced
    case noOlderHistory
    case finished
    case noNewDataInRange
}

enum HistoryRowDetail {
    case neverRun
    case running
    case stopped
    case failedRetry
    case failed
    case completedEntire
    case completedNoOlder
    case completedCustom
    case completedBounded
}

extension HistorySnapshot {
    /// Localized label naming the range a history run covered.
    var choiceLabel: String {
        switch choice {
        case "DAYS_90": return L10n.historyLast90
        case "YEAR_1": return L10n.historyLastYear
        case "CUSTOM":
            return L10n.historyRangeLabel(
                HistoryDateLabel.date(startEpochSeconds),
                HistoryDateLabel.date(endEpochSeconds)
            )
        default: return L10n.historyEntire
        }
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

    /// "16 Dec" for a completion date epoch, localized.
    static func shortDate(_ epochSeconds: Int64) -> String {
        guard epochSeconds > 0 else { return "" }
        let formatter = DateFormatter()
        formatter.setLocalizedDateFormatFromTemplate("d MMM")
        return formatter.string(from: Date(timeIntervalSince1970: TimeInterval(epochSeconds)))
    }

    /// Compact one-line range: "1–16 Dec 2026", cross-month and
    /// cross-year variants, single day "16 Dec 2026".
    static func compactRange(_ startEpochSeconds: Int64, _ endEpochSeconds: Int64) -> String {
        guard startEpochSeconds > 0, endEpochSeconds > 0 else { return "" }
        let calendar = Calendar.current
        let start = Date(timeIntervalSince1970: TimeInterval(startEpochSeconds))
        let end = Date(timeIntervalSince1970: TimeInterval(endEpochSeconds))
        func format(_ template: String, _ date: Date) -> String {
            let formatter = DateFormatter()
            formatter.setLocalizedDateFormatFromTemplate(template)
            return formatter.string(from: date)
        }
        let startDay = calendar.component(.day, from: start)
        let endDay = calendar.component(.day, from: end)
        if calendar.isDate(start, inSameDayAs: end) {
            return format("d MMM yyyy", start)
        }
        if calendar.component(.year, from: start) == calendar.component(.year, from: end) {
            if calendar.component(.month, from: start) == calendar.component(.month, from: end) {
                return "\(startDay)–\(endDay) \(format("MMM yyyy", end))"
            }
            return "\(format("d MMM", start))–\(format("d MMM yyyy", end))"
        }
        return "\(format("d MMM yyyy", start))–\(format("d MMM yyyy", end))"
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
                        .lineLimit(1)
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

    // Title always names the feature; state and scope in subtitle.
    private var title: String { L10n.historySyncOlder }

    private var detail: String {
        switch history.rowDetail {
        case .running:
            return L10n.historyRunningDetail(
                HistoryDateLabel.period(history.currentPeriodStartEpochSeconds)
            )
        case .stopped:
            return L10n.historyStoppedDetail(HistoryDateLabel.period(history.cursorEpochSeconds))
        case .failedRetry:
            return L10n.historyFailedDetail(history.failedCount)
        case .failed:
            return history.message ?? L10n.historyFailedTitle
        case .completedEntire:
            return L10n.historyEntireSyncedDetail(
                HistoryDateLabel.shortDate(history.completedAtEpochSeconds)
            )
        case .completedNoOlder:
            return L10n.historyNoOlderTitle
        case .completedCustom:
            return L10n.historySyncedRangeDetail(
                HistoryDateLabel.compactRange(
                    history.startEpochSeconds, history.endEpochSeconds
                )
            )
        case .completedBounded:
            return L10n.historyScopedSyncedDetail(
                history.choiceLabel,
                HistoryDateLabel.shortDate(history.completedAtEpochSeconds)
            )
        case .neverRun:
            return L10n.historySyncOlderDetail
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

            if let completedDetail {
                Text(completedDetail)
                    .font(.subheadline)
                    .foregroundStyle(Brand.secondaryLabel)
            }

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
            switch history.completionWording {
            case .entireSynced: return L10n.historyEntireSyncedTitle
            case .noOlderHistory: return L10n.historyNoOlderTitle
            case .finished: return L10n.historyFinishedTitle
            case .noNewDataInRange: return L10n.historyNoNewDataTitle
            }
        default: return L10n.historyResume
        }
    }

    private var completedDetail: String? {
        guard history.isCompleted else { return nil }
        switch history.completionWording {
        case .entireSynced:
            return L10n.historyFinishedDetail(
                HistoryDateLabel.date(history.completedAtEpochSeconds)
            )
        case .noOlderHistory:
            return L10n.historyNoOlderDetail
        case .finished:
            return history.choiceLabel
        case .noNewDataInRange:
            return L10n.historyNoNewDataDetail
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

/// One-time backfill sheet (mockup v5), mirroring Android: fits its
/// content, Custom range expands inline with From/To fields, and the
/// date picker is a page pushed inside the sheet. No Cancel button;
/// the close icon and swipe-down dismiss, Start stays pinned.
struct HistoryRangeSheet: View {
    let rangeDays: Int
    var onStart: (String, Int64, Int64) -> Void

    @Environment(\.dismiss) private var dismiss
    @State private var choice = "ENTIRE"
    @State private var fromDate = Calendar.current.date(
        byAdding: .year, value: -1, to: Date()
    ) ?? Date()
    @State private var toDate = Date()
    // nil = options page; "FROM"/"TO" = date page inside the sheet.
    // A plain state switch, not a navigation push: the push slide plus
    // the graphical picker's own layout animation made the calendar
    // visibly shift and drift while opening.
    @State private var datePage: String?

    private var customSelected: Bool { choice == "CUSTOM" }

    var body: some View {
        Group {
            if let page = datePage {
                HistoryDatePage(
                    title: page == "FROM" ? L10n.historyFromDate : L10n.historyToDate,
                    date: page == "FROM" ? $fromDate : $toDate
                ) {
                    datePage = nil
                }
            } else {
                optionsPage
            }
        }
        .animation(nil, value: datePage)
        .presentationDetents([.fraction(0.72), .large])
        .presentationDragIndicator(.visible)
    }

    private var optionsPage: some View {
        VStack(spacing: 0) {
            ZStack {
                Text(L10n.historySyncOlder)
                    .font(.headline)
                    .foregroundStyle(Brand.label)
                HStack {
                    Spacer()
                    Button {
                        dismiss()
                    } label: {
                        Image(systemName: "xmark")
                            .font(.body.weight(.semibold))
                            .foregroundStyle(Brand.secondaryLabel)
                    }
                    .accessibilityLabel(L10n.commonCancel)
                }
            }
            .padding(.horizontal, 20)
            .padding(.top, 18)
            .padding(.bottom, 4)

            ScrollView {
                VStack(alignment: .leading, spacing: 10) {
                    Text(L10n.historySheetDetail(rangeDays))
                        .font(.subheadline)
                        .foregroundStyle(Brand.secondaryLabel)

                    HistoryOptionRow(
                        title: L10n.historyEntire,
                        detail: customSelected ? nil : L10n.historyEntireDetail,
                        selected: choice == "ENTIRE"
                    ) { choice = "ENTIRE" }
                    HistoryOptionRow(
                        title: L10n.historyLast90,
                        detail: customSelected ? nil : L10n.historyLast90Detail,
                        selected: choice == "DAYS_90"
                    ) { choice = "DAYS_90" }
                    HistoryOptionRow(
                        title: L10n.historyLastYear,
                        detail: customSelected ? nil : L10n.historyLastYearDetail,
                        selected: choice == "YEAR_1"
                    ) { choice = "YEAR_1" }
                    HistoryOptionRow(
                        title: L10n.historyCustom,
                        detail: customSelected ? nil : L10n.historyCustomDetail,
                        selected: customSelected
                    ) { choice = "CUSTOM" } expanded: {
                        if customSelected {
                            HistoryDateField(
                                label: L10n.historyFrom,
                                date: fromDate
                            ) { datePage = "FROM" }
                            HistoryDateField(
                                label: L10n.historyTo,
                                date: toDate
                            ) { datePage = "TO" }
                        }
                    }
                }
                .padding(.horizontal, 20)
                .padding(.vertical, 16)
            }
        }
        .safeAreaInset(edge: .bottom) {
            Button {
                // Keep From before To without an error state. The
                // To day is included in full.
                let from = min(fromDate, toDate)
                let to = max(fromDate, toDate)
                let toEnd = Calendar.current.startOfDay(for: to)
                    .addingTimeInterval(24 * 60 * 60 - 1)
                onStart(
                    choice,
                    Int64(from.timeIntervalSince1970),
                    Int64(toEnd.timeIntervalSince1970)
                )
                dismiss()
            } label: {
                Text(L10n.historyStart)
            }
            .buttonStyle(PrimaryButtonStyle())
            .padding(.horizontal, 20)
            .padding(.top, 10)
            .padding(.bottom, 8)
            .background(Brand.pageBackground)
        }
        .background(Brand.pageBackground.ignoresSafeArea())
    }
}

private struct HistoryDateField: View {
    let label: String
    let date: Date
    var action: () -> Void

    var body: some View {
        HStack(spacing: 12) {
            Text(label)
                .font(.subheadline)
                .foregroundStyle(Brand.secondaryLabel)
                .frame(width: 56, alignment: .leading)
            Button(action: action) {
                HStack {
                    Text(HistoryDateLabel.date(Int64(date.timeIntervalSince1970)))
                        .font(.body.weight(.medium))
                        .foregroundStyle(Brand.label)
                    Spacer()
                    Image(systemName: "chevron.right")
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundStyle(Brand.tertiaryLabel)
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 12)
                .background(Brand.pageBackground)
                .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
        }
    }
}

private struct HistoryDatePage: View {
    let title: String
    @Binding var date: Date
    var onDone: () -> Void

    var body: some View {
        VStack(spacing: 0) {
            ZStack {
                Text(title)
                    .font(.headline)
                    .foregroundStyle(Brand.label)
                HStack {
                    Button(action: onDone) {
                        Image(systemName: "chevron.left")
                            .font(.body.weight(.semibold))
                            .foregroundStyle(Brand.secondaryLabel)
                    }
                    .accessibilityLabel(L10n.back)
                    Spacer()
                }
            }
            .padding(.horizontal, 20)
            .padding(.top, 18)
            .padding(.bottom, 4)

            // No ScrollView around the graphical picker and a fixed
            // height: months have 5 or 6 week rows, and letting the
            // picker size itself inside a scroll view made the
            // calendar shift and drift while it settled. Animations
            // are off so month changes swap in place.
            DatePicker(
                title,
                selection: $date,
                in: ...Date(),
                displayedComponents: .date
            )
            .datePickerStyle(.graphical)
            .labelsHidden()
            .frame(height: 420, alignment: .top)
            .transaction { $0.animation = nil }
            .padding(.horizontal, 20)
            .padding(.vertical, 16)

            Spacer(minLength: 0)
        }
        .safeAreaInset(edge: .bottom) {
            Button(action: onDone) {
                Text(L10n.syncStatusDone)
            }
            .buttonStyle(PrimaryButtonStyle())
            .padding(.horizontal, 20)
            .padding(.top, 10)
            .padding(.bottom, 8)
            .background(Brand.pageBackground)
        }
        .background(Brand.pageBackground.ignoresSafeArea())
    }
}

struct HistoryOptionRow<Expanded: View>: View {
    let title: String
    let detail: String?
    let selected: Bool
    var action: () -> Void
    @ViewBuilder var expanded: () -> Expanded

    init(
        title: String,
        detail: String?,
        selected: Bool,
        action: @escaping () -> Void,
        @ViewBuilder expanded: @escaping () -> Expanded = { EmptyView() }
    ) {
        self.title = title
        self.detail = detail
        self.selected = selected
        self.action = action
        self.expanded = expanded
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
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
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityAddTraits(selected ? [.isSelected] : [])

            expanded()
                .padding(.leading, 31)
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 10)
        .frame(minHeight: 54)
        .background(selected ? Brand.primary.opacity(0.12) : Brand.cardBackground)
        .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 16, style: .continuous)
                .strokeBorder(
                    selected ? Brand.primary : Brand.separator,
                    lineWidth: selected ? 1.5 : 1
                )
        )
    }
}
