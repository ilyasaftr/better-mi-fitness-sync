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
    }

    @State private var auth: AuthPhase = .loading
    @State private var path = NavigationPath()
    @ObservedObject private var notificationRouter = NotificationRouter.shared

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
                NavigationStack(path: $path) {
                    HomeView(
                        // Guard on an empty path so rapid taps during the
                        // transition cannot stack duplicate screens.
                        onSync: { if path.isEmpty { path.append(MainRoute.sync) } },
                        onSettings: { if path.isEmpty { path.append(MainRoute.settings) } },
                        onLogout: {
                            path = NavigationPath()
                            auth = .loggedOut
                        }
                    )
                    .navigationDestination(for: MainRoute.self) { route in
                        switch route {
                        case .home:
                            EmptyView()
                        case .settings:
                            SettingsView(
                                onLogout: {
                                    path = NavigationPath()
                                    auth = .loggedOut
                                },
                                onOpenSync: { path.append(MainRoute.sync) }
                            )
                        case .sync:
                            SyncView()
                        }
                    }
                }
            }
        }
        .tint(Brand.primary)
        .task {
            await restoreSession()
        }
        .onChange(of: notificationRouter.destination) { destination in
            guard let destination else { return }
            notificationRouter.destination = nil
            switch destination {
            case "login":
                // Session expired: open login even though stored
                // credentials still exist.
                path = NavigationPath()
                auth = .loggedOut
            case "sync":
                if auth == .loggedIn {
                    path = NavigationPath()
                    path.append(MainRoute.sync)
                }
            default:
                break
            }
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
