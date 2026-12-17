package com.bettermifitness.sync.data.localstore

import com.bettermifitness.sync.diagnostics.DebugLogBuffer
import platform.Foundation.NSLog

actual object LocalStoreLog {
    actual fun info(message: String) {
        DebugLogBuffer.append("INFO", message)
        NSLog("LocalStore: %s", message)
    }

    actual fun warn(message: String) {
        DebugLogBuffer.append("WARN", message)
        NSLog("LocalStore WARN: %s", message)
    }
}
