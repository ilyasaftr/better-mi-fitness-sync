package com.bettermifitness.sync.diagnostics

import com.bettermifitness.sync.platform.SessionLock
import kotlin.time.Clock
import kotlin.time.Instant

/** One captured line: [message] is redacted, [line] is the stored form. */
data class LogEntry(
    val level: LogLevel,
    val category: LogCategory,
    val message: String,
    val line: String,
)

/**
 * Bounded capture of the app log ([AppLog]) so a diagnostics bundle
 * can include recent lines without reading logcat or the unified
 * log, which neither platform lets an app do for itself reliably.
 *
 * This is the single redaction choke point: a message is stripped of
 * CR/LF (no forged log lines), redacted and truncated here, once,
 * before both the buffer/persisted ring and the platform sink see
 * it. With a [store] the ring survives process restart for
 * post-mortem bundles; [clear] (logout, account switch) empties
 * memory and disk together. Oldest lines drop first and are counted
 * in [droppedCount] so a bundle can say its log is truncated.
 */
class DebugLogBuffer(
    private val maxLines: Int = DEFAULT_MAX_LINES,
    private val maxLineChars: Int = DEFAULT_MAX_LINE_CHARS,
    private val clock: () -> Instant = { Clock.System.now() },
    private val redactor: (String) -> String = { DiagnosticsRedactor.redact(it) },
    private val store: PersistedLogStore? = null,
) {
    private val lock = SessionLock()
    private val lines = ArrayDeque<String>()
    private var dropped = 0L

    val hasPersistedStore: Boolean get() = store != null

    init {
        val persisted = runCatching { store?.readLines() }.getOrNull().orEmpty()
        if (persisted.size > maxLines) dropped += persisted.size - maxLines
        lines.addAll(persisted.takeLast(maxLines))
    }

    fun append(level: LogLevel, category: LogCategory, message: String): LogEntry {
        val safe = redactor(message.replace('\r', ' ').replace('\n', ' '))
            .take(maxLineChars)
        val entry = lock.withLock {
            val line = "${clock()} ${level.name} [${category.tag}] $safe"
            addLocked(line)
            LogEntry(level, category, safe, line)
        }
        return entry
    }

    /** Marker separating one process run from the previous in the ring. */
    fun markSessionStart() {
        lock.withLock { addLocked("--- session start ${clock()} ---") }
    }

    /** Oldest first, as captured. */
    fun snapshot(): List<String> = lock.withLock { lines.toList() }

    fun droppedCount(): Long = lock.withLock { dropped }

    fun clear() {
        lock.withLock {
            lines.clear()
            dropped = 0
            try {
                store?.clear()
            } catch (_: Exception) {
                // Best effort; in-memory lines are already gone.
            }
        }
    }

    /** Replays already-redacted lines (pre-store startup lines). */
    internal fun restore(restored: List<String>) {
        lock.withLock { restored.forEach { addLocked(it) } }
    }

    private fun addLocked(line: String) {
        lines.addLast(line)
        while (lines.size > maxLines) {
            lines.removeFirst()
            dropped++
        }
        try {
            store?.append(line)
        } catch (_: Exception) {
            // Best effort; the in-memory line remains for the bundle.
        }
    }

    companion object {
        const val DEFAULT_MAX_LINES = 300
        const val DEFAULT_MAX_LINE_CHARS = 500
    }
}
