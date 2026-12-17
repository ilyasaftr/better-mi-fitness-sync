package com.bettermifitness.sync.data.localstore

/**
 * Debug log for local-store ingest and destination writes.
 * Android logcat / iOS NSLog, plus the in-memory
 * [com.bettermifitness.sync.diagnostics.DebugLogBuffer] the
 * diagnostics bundle shares from. Counts only, never health values;
 * exception messages ride along and are redacted on capture.
 */
expect object LocalStoreLog {
    fun info(message: String)
    fun warn(message: String)
}
