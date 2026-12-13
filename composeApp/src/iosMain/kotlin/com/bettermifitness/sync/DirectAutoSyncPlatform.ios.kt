package com.bettermifitness.sync

import com.bettermifitness.sync.directble.DirectAutoSyncBackgroundBridge
import com.bettermifitness.sync.directble.IosDirectBleBackgroundController
import com.bettermifitness.sync.i18n.L10n

actual object DirectAutoSyncPlatform {
    actual fun configure(enabled: Boolean) {
        IosDirectBleBackgroundController.initialize(restorationEnabled = true)
        IosDirectBleBackgroundController.setAutoReconnectEnabled(enabled)
        if (enabled) {
            DirectAutoSyncBridge.invokeSchedule()
        } else {
            DirectAutoSyncBridge.invokeCancel()
        }
    }

    actual fun shouldKeepConnectionAlive(): Boolean = false

    actual fun nextStateLabel(enabled: Boolean, hasSelectedDevice: Boolean): String = when {
        !enabled -> L10n.text(L10n.settingsDirectAutoSyncPaused)
        !hasSelectedDevice -> L10n.text(L10n.settingsDirectAutoSyncSelectDevice)
        else -> L10n.text(L10n.settingsDirectAutoSyncIosArmed)
    }
}

object DirectAutoSyncBridge {
    private var onSchedule: (() -> Unit)? = null
    private var onCancel: (() -> Unit)? = null
    private var statusProvider: (() -> String)? = null

    fun setHandlers(
        onSchedule: (() -> Unit)?,
        onCancel: (() -> Unit)?,
        statusProvider: (() -> String)?,
    ) {
        this.onSchedule = onSchedule
        this.onCancel = onCancel
        this.statusProvider = statusProvider
    }

    fun invokeSchedule() {
        onSchedule?.invoke()
    }

    fun invokeCancel() {
        onCancel?.invoke()
    }

    fun invokeStatus(): String = statusProvider?.invoke() ?: "Unknown"

    fun runBackground(completion: (String) -> Unit): Int =
        DirectAutoSyncBackgroundBridge.run(completion)

    fun cancelBackground(taskId: Int) {
        DirectAutoSyncBackgroundBridge.cancel(taskId)
    }
}
