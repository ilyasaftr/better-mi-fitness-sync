package com.bettermifitness.sync.data.localstore

import platform.Foundation.NSLog

actual object LocalStoreLog {
    actual fun info(message: String) {
        NSLog("LocalStore: %s", message)
    }

    actual fun warn(message: String) {
        NSLog("LocalStore WARN: %s", message)
    }
}
