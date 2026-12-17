package com.bettermifitness.sync.diagnostics

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

class AppLogTest {

    private class RecordingSink : LogSink {
        val entries = mutableListOf<Triple<LogLevel, LogCategory, String>>()
        override fun write(level: LogLevel, category: LogCategory, message: String) {
            entries += Triple(level, category, message)
        }
    }

    private fun logger(
        sink: RecordingSink = RecordingSink(),
        minLevel: LogLevel = LogLevel.INFO,
        maxLines: Int = 300,
    ) = AppLogger(
        buffer = DebugLogBuffer(
            maxLines = maxLines,
            clock = { Instant.fromEpochSeconds(1_700_000_000) },
        ),
        sink = sink,
        minLevel = minLevel,
    )

    @Test
    fun sinkReceivesRedactedSingleLineMessageOnly() {
        val sink = RecordingSink()
        val logger = logger(sink)
        logger.warn(
            LogCategory.AUTH,
            "refresh failed\nforged line",
            IllegalStateException("passToken=FAKEPASS123 for fake@example.com"),
        )
        val (level, category, message) = sink.entries.single()
        assertEquals(LogLevel.WARN, level)
        assertEquals(LogCategory.AUTH, category)
        assertFalse(message.contains("FAKEPASS123"))
        assertFalse(message.contains("fake@example.com"))
        assertFalse(message.contains("\n"))
        assertTrue(message.contains("error=IllegalStateException"))
        // Buffer and sink see the same redacted text.
        assertTrue(logger.snapshot().single().endsWith(message))
    }

    @Test
    fun levelGateDropsBelowMinimumBeforeBufferAndSink() {
        val sink = RecordingSink()
        val logger = logger(sink, minLevel = LogLevel.WARN)
        logger.debug(LogCategory.SYNC, "debug line")
        logger.info(LogCategory.SYNC, "info line")
        logger.warn(LogCategory.SYNC, "warn line")
        logger.error(LogCategory.SYNC, "error line")
        assertEquals(
            listOf(LogLevel.WARN, LogLevel.ERROR),
            sink.entries.map { it.first },
        )
        assertEquals(2, logger.snapshot().size)
        assertFalse(logger.isEnabled(LogLevel.INFO))
        assertTrue(logger.isEnabled(LogLevel.WARN))
    }

    @Test
    fun clearEmptiesBufferAndDroppedCounter() {
        val logger = logger(maxLines = 2)
        repeat(5) { logger.info(LogCategory.SYNC, "line $it") }
        assertEquals(3, logger.droppedCount())
        logger.clear()
        assertTrue(logger.snapshot().isEmpty())
        assertEquals(0, logger.droppedCount())
    }

    @Test
    fun concurrentAppendsKeepWholeLinesInOrderPerWriter() = runBlocking {
        val logger = logger(maxLines = 1_000)
        val writers = 8
        val perWriter = 50
        (0 until writers).map { writer ->
            async(Dispatchers.Default) {
                repeat(perWriter) { index ->
                    logger.info(LogCategory.SYNC, "writer=$writer seq=$index")
                }
            }
        }.awaitAll()
        val lines = logger.snapshot()
        assertEquals(writers * perWriter, lines.size)
        assertEquals(0, logger.droppedCount())
        for (writer in 0 until writers) {
            val seqs = lines
                .filter { it.contains("writer=$writer ") }
                .map { it.substringAfter("seq=").toInt() }
            assertEquals((0 until perWriter).toList(), seqs)
        }
    }
}
