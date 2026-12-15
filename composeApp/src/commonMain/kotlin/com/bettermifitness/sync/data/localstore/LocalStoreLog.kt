package com.bettermifitness.sync.data.localstore

/**
 * Debug log for local-store ingest and destination writes.
 * Android logcat / iOS NSLog; counts only, never health values.
 */
expect object LocalStoreLog {
    fun info(message: String)
    fun warn(message: String)
}
