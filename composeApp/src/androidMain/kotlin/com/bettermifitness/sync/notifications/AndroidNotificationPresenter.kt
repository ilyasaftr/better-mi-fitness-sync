package com.bettermifitness.sync.notifications

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.bettermifitness.sync.i18n.L10n

/** Tap destination handed from MainActivity to the NavGraph. */
object NotificationNavigation {
    var destination: String? by mutableStateOf(null)

    fun consume() {
        destination = null
    }
}

/**
 * Android local notifications for session expiry and repeated auto-sync
 * failure. Policy (when to alert) lives in common [NotificationPolicy];
 * this only presents, respecting OS permission and foreground state.
 */
class AndroidNotificationPresenter(
    private val context: Context,
) : NotificationPresenter {

    override suspend fun show(kind: AppNotificationKind): Boolean {
        if (isAppInForeground()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false
        ensureChannel()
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
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(smallIcon())
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(kind))
            .build()
        return try {
            manager.notify(notificationId(kind), notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    private fun ensureChannel() {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    L10n.text(L10n.notificationChannelAlerts),
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
        }
    }

    private fun openAppIntent(kind: AppNotificationKind): PendingIntent? {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: return null
        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_CLEAR_TOP or
            Intent.FLAG_ACTIVITY_SINGLE_TOP
        intent.putExtra(EXTRA_DESTINATION, kind.destination)
        return PendingIntent.getActivity(
            context,
            notificationId(kind),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun isAppInForeground(): Boolean {
        val manager = context.getSystemService(ActivityManager::class.java)
        val process = manager.runningAppProcesses
            ?.firstOrNull { it.pid == Process.myPid() }
            ?: return false
        return process.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    private fun smallIcon(): Int {
        val monochrome = context.resources.getIdentifier(
            "ic_launcher_monochrome",
            "drawable",
            context.packageName,
        )
        return if (monochrome != 0) monochrome else context.applicationInfo.icon
    }

    private fun notificationId(kind: AppNotificationKind): Int = when (kind) {
        AppNotificationKind.SESSION_EXPIRED -> SESSION_EXPIRED_ID
        AppNotificationKind.SYNC_FAILED -> SYNC_FAILED_ID
    }

    companion object {
        const val CHANNEL_ID = "sync_alerts"
        const val EXTRA_DESTINATION = "notification_destination"
        private const val SESSION_EXPIRED_ID = 4301
        private const val SYNC_FAILED_ID = 4302
    }
}
