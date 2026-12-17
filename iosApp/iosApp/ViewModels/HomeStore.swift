import Foundation
import ComposeApp
import Combine

@MainActor
final class HomeStore: ObservableObject {
    @Published private(set) var state: HomeUiState
    private let vm: HomeViewModel
    private var subscription: FlowSubscription?

    /// Display name derived from the profile in `state`.
    var profileName: String { IosAppBridge.shared.profileName(state: state) }
    var avatarImageBase64: String? { state.avatarImageBase64 }

    init() {
        self.vm = IosAppBridge.shared.createHomeViewModel()
        self.state = IosAppBridge.shared.currentHomeState(vm: vm)
        subscription = FlowSubscription(
            IosAppBridge.shared.watchHome(vm: vm) { [weak self] s in
                Task { @MainActor in
                    self?.state = s
                }
            }
        )
    }

    deinit { subscription?.cancel() }

    func refresh() {
        vm.loadProfile()
        vm.refreshHealthReadiness()
    }

    func openHealth() { vm.openHealthService() }
    /// Starts sync if idle, then caller should navigate to Sync to observe.
    func startSyncIfIdle() { vm.startSyncIfIdle() }
    func logout() { vm.logout() }
    func consumeLoggedOut() { vm.consumeLoggedOut() }
}
