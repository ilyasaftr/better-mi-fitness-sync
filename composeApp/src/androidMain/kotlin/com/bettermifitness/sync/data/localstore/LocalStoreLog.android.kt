package com.bettermifitness.sync.data.localstore

import android.util.Log

actual object LocalStoreLog {
    private const val TAG = "LocalStore"

    actual fun info(message: String) {
        // Host tests run against the unmocked android.jar Log stub.
        runCatching { Log.i(TAG, message) }
    }

    actual fun warn(message: String) {
        runCatching { Log.w(TAG, message) }
    }
}
