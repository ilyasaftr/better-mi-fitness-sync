import ComposeApp
import Foundation
import UIKit
import UserNotifications

/// Tap destination from a local notification, consumed by RootView.
/// "login" for session expiry, "sync" for repeated auto-sync failure.
final class NotificationRouter: ObservableObject {
    static let shared = NotificationRouter()
    @Published var destination: String?
    private init() {}
}

/// Local notifications for session expiry and repeated auto-sync failure.
/// When to alert is decided by the shared Kotlin NotificationPolicy;
/// this only presents, respecting OS permission and foreground state.
enum NotificationManager {
    private static let delegate = NotificationDelegate()

    /// Must be called during app launch.
    static func register() {
        UNUserNotificationCenter.current().delegate = delegate
        NotificationBridge.shared.setHandler { kind, title, body, destination, completion in
            show(
                kind: kind,
                title: title,
                body: body,
                destination: destination,
                completion: { shown in completion(KotlinBoolean(bool: shown)) }
            )
        }
    }

    /// Asks for notification permission in context (enabling auto-sync
    /// or the notifications toggle), never at launch.
    static func requestAuthorization() {
        UNUserNotificationCenter.current().requestAuthorization(
            options: [.alert, .sound, .badge]
        ) { _, _ in }
    }

    private static func show(
        kind: String,
        title: String,
        body: String,
        destination: String,
        completion: @escaping (Bool) -> Void
    ) {
        DispatchQueue.main.async {
            // The in-app UI already reports the failure; do not mark
            // the episode as notified while the user is looking at it.
            guard UIApplication.shared.applicationState != .active else {
                completion(false)
                return
            }
            let center = UNUserNotificationCenter.current()
            center.getNotificationSettings { settings in
                switch settings.authorizationStatus {
                case .authorized, .provisional, .ephemeral:
                    break
                default:
                    completion(false)
                    return
                }
                let content = UNMutableNotificationContent()
                content.title = title
                content.body = body
                content.sound = .default
                content.userInfo = ["destination": destination]
                let request = UNNotificationRequest(
                    identifier: "bettermifitness.\(kind.lowercased())",
                    content: content,
                    trigger: nil
                )
                center.add(request) { error in
                    completion(error == nil)
                }
            }
        }
    }
}

private final class NotificationDelegate: NSObject, UNUserNotificationCenterDelegate {
    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse,
        withCompletionHandler completionHandler: @escaping () -> Void
    ) {
        let destination = response.notification.request.content
            .userInfo["destination"] as? String
        DispatchQueue.main.async {
            NotificationRouter.shared.destination = destination
        }
        completionHandler()
    }

    func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        willPresent notification: UNNotification,
        withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
    ) {
        completionHandler([.banner, .list, .sound])
    }
}
