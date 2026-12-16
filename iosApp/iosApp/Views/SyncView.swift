import SwiftUI

/// Compact single-column metric list + sticky bottom Sync CTA (consistent row height).
struct SyncView: View {
    @StateObject private var store = SyncStore()
    @State private var showHistorySheet = false
    // A completed history result is transient: it shows only when the
    // run finishes while this screen is open, and a later standard
    // sync clears it so it never leaks into standard sync.
    @State private var historyCompletedThisSession = false
    // Track having seen the run in progress: opening this screen
    // mid-run must still count, so the subtitle keeps naming the
    // history range through completion instead of reverting to the
    // standard range.
    @State private var sawHistoryRunning = false

    private var history: HistorySnapshot { store.state.history }

    private var subtitle: String {
        if history.showsHistorySubtitle(completedThisSession: historyCompletedThisSession) {
            switch history.choice {
            case "DAYS_90": return L10n.historyLast90
            case "YEAR_1": return L10n.historyLastYear
            case "CUSTOM":
                return L10n.historyRangeLabel(
                    HistoryDateLabel.date(history.startEpochSeconds),
                    HistoryDateLabel.date(history.endEpochSeconds)
                )
            default: return L10n.historyEntire
            }
        }
        return L10n.syncLast(Int(store.state.rangeDays))
    }

    var body: some View {
        VStack(spacing: 0) {
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    Text(subtitle)
                        .font(.subheadline)
                        .foregroundStyle(Brand.secondaryLabel)
                        .padding(.horizontal, 4)

                    if history.showsNeedOlderEntry(
                        standardSyncing: store.state.isSyncing,
                        standardSyncDone: !store.state.metrics.isEmpty
                            && store.state.metrics.allSatisfy { $0.kind == "success" },
                        hasMetrics: !store.state.metrics.isEmpty
                    ) {
                        Button(L10n.historyNeedOlder) { showHistorySheet = true }
                            .font(.subheadline.weight(.semibold))
                            .foregroundStyle(Brand.primary)
                            .frame(maxWidth: .infinity)
                    }

                    if history.showsProgressCard(
                        standardSyncing: store.state.isSyncing,
                        completedThisSession: historyCompletedThisSession
                    ) {
                        HistoryProgressCard(history: history)
                    }

                    if let err = store.state.permissionError {
                        statusBanner(err, color: Brand.danger)
                    }
                    if let hint = store.state.availabilityHint {
                        statusBanner(hint, color: Brand.caution)
                    }
                    // Skip plain success banners ("All enabled metrics synced") — rows already show Done.
                    // Keep partial-failure summaries so issues stay visible.
                    if let msg = store.state.outcomeMessage, store.state.outcomeIsWarning {
                        statusBanner(msg, color: Brand.caution)
                    }

                    if store.state.metrics.isEmpty {
                        emptyMetrics
                    } else {
                        VStack(spacing: 0) {
                            ForEach(Array(store.state.metrics.enumerated()), id: \.element.id) { index, row in
                                metricRow(row)
                                if index < store.state.metrics.count - 1 {
                                    Divider()
                                        .padding(.leading, 48)
                                }
                            }
                        }
                        .background(Brand.cardBackground)
                        .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
                        .shadow(color: .black.opacity(0.04), radius: 6, y: 2)
                    }
                }
                .padding(.horizontal, 20)
                .padding(.top, 12)
                .padding(.bottom, 16)
            }

            // Sticky primary — same chrome as Home (`StickyPrimaryBar`).
            StickyPrimaryBar(
                primaryEnabled: history.isRunning
                    || (!store.state.isSyncing && store.state.healthAvailable),
                secondary: history.isRunning,
                primaryAction: {
                    if history.isRunning {
                        store.stopHistory()
                    } else if history.canResume {
                        store.resumeHistory()
                    } else {
                        store.startSync()
                    }
                },
                label: {
                    if history.isRunning {
                        Text(L10n.historyStop)
                    } else if history.canResume {
                        Label(
                            history.failedCount > 0
                                ? L10n.historyRetryRemaining
                                : L10n.historyResume,
                            systemImage: "arrow.triangle.2.circlepath"
                        )
                    } else if store.state.isSyncing {
                        SyncingPrimaryLabel()
                    } else {
                        Label(L10n.syncNow, systemImage: "arrow.triangle.2.circlepath")
                    }
                },
                footer: {
                    if !store.state.healthAvailable {
                        Button(L10n.openHealth(store.state.healthServiceName)) {
                            store.openHealth()
                        }
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(Brand.primary)
                        .frame(maxWidth: .infinity)
                    }
                }
            )
        }
        .sheet(isPresented: $showHistorySheet) {
            HistoryRangeSheet(rangeDays: Int(store.state.rangeDays)) { choice, customStart, customEnd in
                store.startHistory(
                    choice: choice,
                    customStartEpochSeconds: customStart,
                    customEndEpochSeconds: customEnd
                )
            }
        }
        .onAppear {
            if history.isRunning { sawHistoryRunning = true }
        }
        .onChange(of: history.status) { _ in
            if history.isRunning { sawHistoryRunning = true }
            if sawHistoryRunning && history.isCompleted {
                historyCompletedThisSession = true
            }
        }
        .onChange(of: store.state.isSyncing) { syncing in
            if syncing { historyCompletedThisSession = false }
        }
        .background(Brand.pageBackground.ignoresSafeArea())
        .navigationTitle(L10n.syncTitle)
        .navigationBarTitleDisplayMode(.inline)
    }

    private var emptyMetrics: some View {
        Text(store.state.readinessChecked ? L10n.syncNoMetrics : L10n.syncPreparing)
            .font(.subheadline)
            .foregroundStyle(Brand.secondaryLabel)
            .frame(maxWidth: .infinity)
            .padding(.vertical, 40)
    }

    private func statusBanner(_ text: String, color: Color) -> some View {
        Text(text)
            .font(.subheadline)
            .foregroundStyle(color)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(12)
            .background(color.opacity(0.1))
            .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
    }

    /// Adaptive row: icon | title (up to 2 lines) | trailing status
    private func metricRow(_ row: SyncStore.MetricRow) -> some View {
        HStack(spacing: 12) {
            Image(systemName: MetricSymbol.name(for: row.id))
                .font(.system(size: 17, weight: .semibold))
                .foregroundStyle(Brand.primary)
                .frame(width: 28, height: 28)

            Text(row.label)
                .font(.body)
                .foregroundStyle(Brand.label)
                .lineLimit(2)
                .fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, alignment: .leading)
                .accessibilityLabel(row.label)

            HStack(spacing: 6) {
                statusIcon(for: row.kind)
                Text(shortStatus(row))
                    .font(.caption.weight(.medium))
                    .foregroundStyle(color(for: row.kind))
                    .lineLimit(1)
            }
            .frame(minWidth: 88, alignment: .trailing)
        }
        .padding(.horizontal, 14)
        .frame(minHeight: 52)
        .contentShape(Rectangle())
    }

    /// Trailing labels must stay consistent — raw sample counts differ by metric type
    /// (HR samples vs sleep sessions vs hourly steps) and read as random numbers.
    private func shortStatus(_ row: SyncStore.MetricRow) -> String {
        switch row.kind {
        case "progress":
            // Workout progress carries counts ("Syncing 3/14") in the
            // bridge text; show them instead of the static label.
            return row.text.contains("/") ? row.text : L10n.syncStatusSyncing
        case "success":
            return L10n.syncStatusDone
        case "error":
            return L10n.syncStatusFailed
        default:
            return L10n.syncStatusWaiting
        }
    }

    @ViewBuilder
    private func statusIcon(for kind: String) -> some View {
        switch kind {
        case "progress":
            ProgressView().controlSize(.small)
        case "success":
            Image(systemName: "checkmark.circle.fill").foregroundStyle(Brand.success)
        case "error":
            Image(systemName: "xmark.circle.fill").foregroundStyle(Brand.danger)
        default:
            Image(systemName: "circle").foregroundStyle(Brand.secondaryLabel.opacity(0.35))
        }
    }

    private func color(for kind: String) -> Color {
        switch kind {
        case "success": return Brand.success
        case "error": return Brand.danger
        case "progress": return Brand.primary
        default: return Brand.secondaryLabel
        }
    }
}
