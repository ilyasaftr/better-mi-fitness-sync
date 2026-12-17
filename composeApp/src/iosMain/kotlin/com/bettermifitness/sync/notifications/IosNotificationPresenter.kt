package com.bettermifitness.sync.notifications

import com.bettermifitness.sync.i18n.L10n
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Swift registers the UNUserNotificationCenter handler at app launch so
 * common policy code can post local notifications without importing
 * UserNotifications into Kotlin. The completion reports whether a
 * notification was actually scheduled (permission granted and the app
 * not in the foreground).
 */
object NotificationBridge {
    private var handler: ((
        kind: String,
        title: String,
        body: String,
        destination: String,
        completion: (Boolean) -> Unit,
    ) -> Unit)? = null

    fun setHandler(
        handler: (
            kind: String,
            title: String,
            body: String,
            destination: String,
            completion: (Boolean) -> Unit,
        ) -> Unit,
    ) {
        this.handler = handler
    }

    fun invoke(
        kind: String,
        title: String,
        body: String,
        destination: String,
        completion: (Boolean) -> Unit,
    ): Boolean {
        val current = handler ?: return false
        current(kind, title, body, destination, completion)
        return true
    }
}

class IosNotificationPresenter : NotificationPresenter {
    override suspend fun show(kind: AppNotificationKind): Boolean {
        val title = when (kind) {
            AppNotificationKind.SESSION_EXPIRED ->
                L10n.text(L10n.notificationSessionExpiredTitle)
            AppNotificationKind.SYNC_FAILED ->
                L10n.text(L10n.notificationSyncFailedTitle)
        }
        val body = when (kind) {
            AppNotificationKind.SESSION_EXPIRED ->
                L10n.text(L10n.notificationSessionExpiredBody)
            AppNotificationKind.SYNC_FAILED ->
                L10n.text(L10n.notificationSyncFailedBody)
        }
        return suspendCancellableCoroutine { continuation ->
            val handled = NotificationBridge.invoke(
                kind = kind.name,
                title = title,
                body = body,
                destination = kind.destination,
            ) { shown ->
                if (continuation.isActive) continuation.resume(shown)
            }
            if (!handled && continuation.isActive) {
                continuation.resume(false)
            }
        }
    }
}
