package com.bettermifitness.sync.data.localstore

import android.util.Log
import com.bettermifitness.sync.diagnostics.DebugLogBuffer

actual object LocalStoreLog {
    private const val TAG = "LocalStore"

    actual fun info(message: String) {
        DebugLogBuffer.append("INFO", message)
        // Host tests run against the unmocked android.jar Log stub.
        runCatching { Log.i(TAG, message) }
    }

    actual fun warn(message: String) {
        DebugLogBuffer.append("WARN", message)
        runCatching { Log.w(TAG, message) }
    }
}
