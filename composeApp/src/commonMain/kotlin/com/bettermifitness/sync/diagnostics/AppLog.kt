package com.bettermifitness.sync.diagnostics

import com.bettermifitness.sync.platform.SessionLock

/** Severity of one [AppLog] line, ordered so gates compare directly. */
enum class LogLevel { DEBUG, INFO, WARN, ERROR }

/** Subsystem a log line belongs to; also the platform sink tag/category. */
enum class LogCategory(val tag: String) {
    SYNC("sync"),
    HISTORY("history"),
    DESTINATION("destination"),
    AUTH("auth"),
    BACKGROUND("background"),
    HEALTH("health"),
    STORAGE("storage"),
}

/**
 * Platform log destination (Android logcat, iOS unified log). The
 * message handed here is already redacted and single-line by
 * [DebugLogBuffer]; sinks never see the raw caller text or throwable.
 */
interface LogSink {
    fun write(level: LogLevel, category: LogCategory, message: String)
}

/** App-private persisted log lines, oldest first, already redacted. */
interface PersistedLogStore {
    fun append(line: String)
    fun readLines(): List<String>
    fun clear()
}

/** Raw text file behind [BoundedPersistedLogStore]; platform-thin. */
interface RawLogFile {
    fun readText(): String?
    fun appendText(text: String)
    fun writeText(text: String)
    fun clear()
}

/**
 * Bounded persisted ring: appends redacted lines to an app-private
 * file and, once it grows past [maxBytes], rewrites it keeping only
 * the newest lines within [keepBytes]. Survives process restart so a
 * diagnostics bundle can show what happened before a crash or a
 * background run the user never saw. Callers serialize access
 * ([DebugLogBuffer] holds its lock across append).
 */
class BoundedPersistedLogStore(
    private val file: RawLogFile,
    private val maxBytes: Int = DEFAULT_MAX_BYTES,
    private val keepBytes: Int = DEFAULT_KEEP_BYTES,
) : PersistedLogStore {

    override fun append(line: String) {
        file.appendText(line + "\n")
        val text = file.readText() ?: return
        if (text.encodeToByteArray().size <= maxBytes) return
        val lines = text.split("\n").filter { it.isNotEmpty() }
        val kept = ArrayDeque<String>()
        var keptBytes = 0
        for (candidate in lines.asReversed()) {
            val candidateBytes = candidate.encodeToByteArray().size + 1
            if (kept.isNotEmpty() && keptBytes + candidateBytes > keepBytes) break
            kept.addFirst(candidate)
            keptBytes += candidateBytes
        }
        file.writeText(kept.joinToString("\n", postfix = "\n"))
    }

    override fun readLines(): List<String> =
        file.readText()?.split("\n")?.filter { it.isNotEmpty() } ?: emptyList()

    override fun clear() = file.clear()

    companion object {
        const val DEFAULT_MAX_BYTES = 256 * 1024
        const val DEFAULT_KEEP_BYTES = 192 * 1024
    }
}

/**
 * One logger instance: level gate, redaction choke point, buffer and
 * platform sink. Constructed directly in tests; the app uses the
 * [AppLog] instance. The gate runs before any formatting or redaction
 * so a disabled level costs one comparison (callers still build their
 * message string; keep disabled-level messages cheap).
 */
class AppLogger(
    private val buffer: DebugLogBuffer,
    private val sink: LogSink,
    private val minLevel: LogLevel = LogLevel.INFO,
) {
    val hasPersistedStore: Boolean get() = buffer.hasPersistedStore

    fun isEnabled(level: LogLevel): Boolean = level >= minLevel

    fun log(
        level: LogLevel,
        category: LogCategory,
        message: String,
        throwable: Throwable? = null,
    ) {
        if (!isEnabled(level)) return
        // Only the throwable type and message ride along, inside the
        // text the buffer redacts once; the raw throwable (whose
        // message and stack can carry secrets) never reaches a sink.
        val text = if (throwable == null) {
            message
        } else {
            "$message error=${throwable::class.simpleName}: ${throwable.message}"
        }
        val entry = buffer.append(level, category, text)
        try {
            sink.write(level, category, entry.message)
        } catch (_: Exception) {
            // Logging must never break the caller.
        }
    }

    fun debug(category: LogCategory, message: String, throwable: Throwable? = null) =
        log(LogLevel.DEBUG, category, message, throwable)

    fun info(category: LogCategory, message: String, throwable: Throwable? = null) =
        log(LogLevel.INFO, category, message, throwable)

    fun warn(category: LogCategory, message: String, throwable: Throwable? = null) =
        log(LogLevel.WARN, category, message, throwable)

    fun error(category: LogCategory, message: String, throwable: Throwable? = null) =
        log(LogLevel.ERROR, category, message, throwable)

    fun markSessionStart() = buffer.markSessionStart()

    fun snapshot(): List<String> = buffer.snapshot()

    fun droppedCount(): Long = buffer.droppedCount()

    fun clear() = buffer.clear()

    /** Replays already-redacted lines into this logger's buffer/store. */
    internal fun restore(lines: List<String>) = buffer.restore(lines)
}

/**
 * App-wide log facade. Every Kotlin log site goes through here so
 * redaction, newline stripping, level gating, the in-memory buffer
 * and the persisted ring cannot be bypassed. Counts and statuses
 * only, never health values or credentials; exception messages ride
 * along and are redacted on capture.
 */
object AppLog {
    private val lock = SessionLock()
    private var logger: AppLogger? = null

    /**
     * Creates the app instance (persisted ring + session marker) if
     * needed. Called at platform startup; safe to call again. If a
     * line was logged before the platform store was available, the
     * in-memory lines are replayed into the persisted ring.
     */
    fun initialize() {
        lock.withLock {
            val current = logger
            if (current != null && current.hasPersistedStore) return@withLock
            val created = AppLogger(
                buffer = DebugLogBuffer(store = platformPersistedLogStore()),
                sink = platformLogSink(),
                minLevel = platformMinLogLevel(),
            )
            if (current != null) created.restore(current.snapshot())
            created.markSessionStart()
            logger = created
        }
    }

    private fun logger(): AppLogger {
        lock.withLock { logger }?.let { return it }
        initialize()
        return lock.withLock { logger!! }
    }

    fun debug(category: LogCategory, message: String, throwable: Throwable? = null) =
        logger().debug(category, message, throwable)

    fun info(category: LogCategory, message: String, throwable: Throwable? = null) =
        logger().info(category, message, throwable)

    fun warn(category: LogCategory, message: String, throwable: Throwable? = null) =
        logger().warn(category, message, throwable)

    fun error(category: LogCategory, message: String, throwable: Throwable? = null) =
        logger().error(category, message, throwable)

    /** Oldest first, across sessions since the last clear. */
    fun snapshot(): List<String> = logger().snapshot()

    fun droppedCount(): Long = logger().droppedCount()

    /** Clears buffer and persisted ring; wired to logout/account switch. */
    fun clear() {
        lock.withLock { logger }?.clear()
    }
}

/** Android logcat / iOS unified log sink for [AppLog]. */
expect fun platformLogSink(): LogSink

/** App-private persisted ring, or null when storage is unavailable. */
expect fun platformPersistedLogStore(): PersistedLogStore?

/** DEBUG on debuggable builds, INFO otherwise. */
expect fun platformMinLogLevel(): LogLevel
