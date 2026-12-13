package com.bettermifitness.sync

import com.bettermifitness.sync.directble.DirectBleAutoSyncScheduler
import com.bettermifitness.sync.i18n.L10n
import com.bettermifitness.sync.di.androidAppContext

actual object DirectAutoSyncPlatform {
    actual fun configure(enabled: Boolean) {
        DirectBleAutoSyncScheduler.configure(androidAppContext(), enabled)
    }

    actual fun shouldKeepConnectionAlive(): Boolean = false

    actual fun nextStateLabel(enabled: Boolean, hasSelectedDevice: Boolean): String = when {
        !enabled -> L10n.text(L10n.settingsDirectAutoSyncPaused)
        !hasSelectedDevice -> L10n.text(L10n.settingsDirectAutoSyncSelectDevice)
        !DirectBleAutoSyncScheduler.isScanArmed ->
            L10n.text(L10n.settingsDirectAutoSyncNeedsBluetooth)
        else -> L10n.text(L10n.settingsDirectAutoSyncAndroidArmed)
    }
}
