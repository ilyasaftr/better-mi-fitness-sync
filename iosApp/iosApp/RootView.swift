import SwiftUI
import ComposeApp

/// Native SwiftUI shell: auth bootstrap + navigation (no Compose UI).
struct RootView: View {
    enum AuthPhase: Equatable {
        case loading
        case loggedOut
        case loggedIn
    }

    enum MainRoute: Hashable {
        case home
        case settings
        case sync
        case dashboard
    }

    @State private var auth: AuthPhase = .loading
    @State private var path = NavigationPath()

    var body: some View {
        Group {
            switch auth {
            case .loading:
                ZStack {
                    Brand.pageBackground.ignoresSafeArea()
                    ProgressView(L10n.homeLoadingProfile)
                        .tint(Brand.primary)
                }
            case .loggedOut:
                LoginView {
                    auth = .loggedIn
                    path = NavigationPath()
                }
            case .loggedIn:
                MainTabView(onLogout: {
                    path = NavigationPath()
                    auth = .loggedOut
                })
            }
        }
        .tint(Brand.primary)
        .preferredColorScheme(.dark)
        .task {
            await restoreSession()
        }
    }

    private func restoreSession() async {
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            IosAppBridge.shared.restoreAuth { result in
                Task { @MainActor in
                    auth = (result == "logged_in") ? .loggedIn : .loggedOut
                    cont.resume()
                }
            }
        }
    }
}

/// Apple HIG tab bar: five top-level sections, each with its own navigation stack.
struct MainTabView: View {
    var onLogout: () -> Void
    @State private var selection = 0
    @State private var showSettings = false
    @State private var syncPath = NavigationPath()

    var body: some View {
        TabView(selection: $selection) {
            dashboardTab(.today, "Today", "figure.walk").tag(0)
            dashboardTab(.activity, "Activity", "flame.fill").tag(1)
            dashboardTab(.sleep, "Sleep", "moon.zzz.fill").tag(2)
            dashboardTab(.health, "Health", "heart.fill").tag(3)
            NavigationStack(path: $syncPath) {
                HomeView(
                    onSync: { if syncPath.isEmpty { syncPath.append(RootView.MainRoute.sync) } },
                    onSettings: { showSettings = true },
                    onDashboard: { selection = 0 },
                    onLogout: onLogout
                )
                .navigationDestination(for: RootView.MainRoute.self) { route in
                    switch route {
                    case .sync: SyncView()
                    case .settings: SettingsView(onLogout: onLogout)
                    case .home, .dashboard: EmptyView()
                    }
                }
            }
            .tabItem { Label("Sync", systemImage: "arrow.triangle.2.circlepath") }
            .tag(4)
        }
        .sheet(isPresented: $showSettings) {
            NavigationStack {
                SettingsView(onLogout: {
                    showSettings = false
                    onLogout()
                })
                .toolbar {
                    ToolbarItem(placement: .confirmationAction) {
                        Button("Done") { showSettings = false }
                    }
                }
            }
        }
    }

    private func dashboardTab(_ tab: DashboardTabKind, _ title: String, _ icon: String) -> some View {
        NavigationStack {
            DashboardView(
                tab: tab,
                onDirectSync: { showSettings = true },
                onSettings: { showSettings = true }
            )
        }
        .tabItem { Label(title, systemImage: icon) }
    }
}
