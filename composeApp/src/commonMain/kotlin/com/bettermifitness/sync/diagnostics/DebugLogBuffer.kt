package com.bettermifitness.sync.diagnostics

import com.bettermifitness.sync.data.SessionLock
import kotlin.time.Clock

/**
 * Bounded in-memory capture of the app debug log
 * ([com.bettermifitness.sync.data.localstore.LocalStoreLog]) so a
 * diagnostics bundle can include recent lines without reading logcat
 * or the unified log, which neither platform lets an app do for
 * itself reliably.
 *
 * Lines are redacted on capture, so a secret interpolated into a log
 * message never sits in the buffer; the bundle redacts again with the
 * account ID as a known identifier before sharing. Nothing is
 * persisted: the buffer starts empty on every process start and holds
 * at most [MAX_LINES] lines, oldest dropped first.
 */
object DebugLogBuffer {

    private const val MAX_LINES = 300
    private const val MAX_LINE_CHARS = 500

    private val lock = SessionLock()
    private val lines = ArrayDeque<String>()

    fun append(level: String, message: String) {
        val safe = DiagnosticsRedactor.redact(message).take(MAX_LINE_CHARS)
        val line = "${Clock.System.now()} $level $safe"
        lock.withLock {
            lines.addLast(line)
            while (lines.size > MAX_LINES) {
                lines.removeFirst()
            }
        }
    }

    /** Oldest first, as captured. */
    fun snapshot(): List<String> = lock.withLock { lines.toList() }

    fun clear() {
        lock.withLock { lines.clear() }
    }
}
