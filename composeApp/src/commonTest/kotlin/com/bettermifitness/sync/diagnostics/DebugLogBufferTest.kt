package com.bettermifitness.sync.diagnostics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

class DebugLogBufferTest {

    private fun buffer(
        maxLines: Int = 300,
        store: PersistedLogStore? = null,
    ) = DebugLogBuffer(
        maxLines = maxLines,
        clock = { Instant.fromEpochSeconds(1_700_000_000) },
        store = store,
    )

    @Test
    fun linesAreRedactedOnCapture() {
        val buffer = buffer()
        val entry = buffer.append(
            LogLevel.WARN,
            LogCategory.SYNC,
            "refresh failed passToken=FAKEPASS123 for fake@example.com",
        )
        assertFalse(entry.line.contains("FAKEPASS123"))
        assertFalse(entry.line.contains("fake@example.com"))
        assertTrue(entry.line.contains("WARN [sync]"))
        assertTrue(entry.line.contains("refresh failed"))
        assertEquals(listOf(entry.line), buffer.snapshot())
    }

    @Test
    fun bufferIsBoundedAndDropsOldestWithCounter() {
        val buffer = buffer()
        repeat(350) { index -> buffer.append(LogLevel.INFO, LogCategory.SYNC, "line $index") }
        val lines = buffer.snapshot()
        assertEquals(300, lines.size)
        assertTrue(lines.first().endsWith("line 50"))
        assertTrue(lines.last().endsWith("line 349"))
        assertEquals(50, buffer.droppedCount())
    }

    @Test
    fun longLinesAreTruncated() {
        val buffer = buffer()
        val entry = buffer.append(LogLevel.INFO, LogCategory.SYNC, "x".repeat(2_000))
        // Timestamp, level and category prefix plus the capped message.
        assertTrue(entry.line.length < 600, "line was ${entry.line.length} chars")
    }

    @Test
    fun newlinesCannotForgeLogLines() {
        val buffer = buffer()
        val entry = buffer.append(
            LogLevel.WARN,
            LogCategory.AUTH,
            "failed\n2026-01-01 INFO [sync] forged\r\nnext",
        )
        assertFalse(entry.line.contains("\n"))
        assertFalse(entry.line.contains("\r"))
        assertEquals(1, buffer.snapshot().size)
    }

    @Test
    fun persistedLinesSurviveRestartAndClearEmptiesBoth() {
        val raw = FakeRawLogFile()
        val first = buffer(store = BoundedPersistedLogStore(raw))
        first.markSessionStart()
        first.append(LogLevel.INFO, LogCategory.BACKGROUND, "background sync finished")
        first.append(LogLevel.WARN, LogCategory.AUTH, "refresh passToken=FAKEPASS123")

        // A new buffer over the same file is the next process run.
        val second = buffer(store = BoundedPersistedLogStore(raw))
        val lines = second.snapshot()
        assertEquals(3, lines.size)
        assertTrue(lines.first().startsWith("--- session start"))
        assertFalse(lines.joinToString().contains("FAKEPASS123"))

        second.clear()
        assertTrue(second.snapshot().isEmpty())
        assertTrue(buffer(store = BoundedPersistedLogStore(raw)).snapshot().isEmpty())
    }

    @Test
    fun persistedRingRotatesAtSizeCapKeepingNewest() {
        val raw = FakeRawLogFile()
        val store = BoundedPersistedLogStore(raw, maxBytes = 1_000, keepBytes = 600)
        repeat(100) { index -> store.append("line-$index " + "x".repeat(40)) }
        val text = raw.text.orEmpty()
        assertTrue(
            text.encodeToByteArray().size <= 1_000,
            "persisted log was ${text.encodeToByteArray().size} bytes",
        )
        val lines = store.readLines()
        assertTrue(lines.last().startsWith("line-99"))
        assertFalse(lines.first().startsWith("line-0 "))
        // Rotation keeps a contiguous newest tail.
        val numbers = lines.map { it.substringAfter("line-").substringBefore(" ").toInt() }
        assertEquals((numbers.first()..99).toList(), numbers)
    }
}

internal class FakeRawLogFile : RawLogFile {
    var text: String? = null
    override fun readText(): String? = text
    override fun appendText(text: String) {
        this.text = (this.text ?: "") + text
    }
    override fun writeText(text: String) {
        this.text = text
    }
    override fun clear() {
        text = null
    }
}
