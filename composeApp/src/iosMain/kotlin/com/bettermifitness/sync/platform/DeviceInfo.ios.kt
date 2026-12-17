package com.bettermifitness.sync.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import platform.Foundation.NSLocale
import platform.Foundation.currentLocale
import platform.Foundation.localeIdentifier
import platform.UIKit.UIDevice
import platform.posix.uname
import platform.posix.utsname

actual fun diagnosticsPlatformLabel(): String {
    val device = UIDevice.currentDevice
    // UIDevice.model is only the family ("iPhone"); the machine
    // identifier ("iPhone16,2") is what a bug report needs.
    val machine = machineIdentifier() ?: device.model
    return "${device.systemName} ${device.systemVersion}, $machine"
}

actual fun diagnosticsLocaleTag(): String =
    NSLocale.currentLocale.localeIdentifier.replace('_', '-')

@OptIn(ExperimentalForeignApi::class)
private fun machineIdentifier(): String? = memScoped {
    val info = alloc<utsname>()
    if (uname(info.ptr) != 0) {
        null
    } else {
        info.machine.toKString().takeIf { it.isNotBlank() }
    }
}
