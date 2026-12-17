package com.bettermifitness.sync.diagnostics

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DebugLogBufferTest {

    @BeforeTest
    fun setUp() {
        DebugLogBuffer.clear()
    }

    @AfterTest
    fun tearDown() {
        DebugLogBuffer.clear()
    }

    @Test
    fun linesAreRedactedOnCapture() {
        DebugLogBuffer.append("WARN", "refresh failed passToken=FAKEPASS123 for fake@example.com")
        val lines = DebugLogBuffer.snapshot()
        assertEquals(1, lines.size)
        assertFalse(lines.single().contains("FAKEPASS123"))
        assertFalse(lines.single().contains("fake@example.com"))
        assertTrue(lines.single().contains("WARN"))
        assertTrue(lines.single().contains("refresh failed"))
    }

    @Test
    fun bufferIsBoundedAndDropsOldest() {
        repeat(350) { index -> DebugLogBuffer.append("INFO", "line $index") }
        val lines = DebugLogBuffer.snapshot()
        assertEquals(300, lines.size)
        assertTrue(lines.first().endsWith("line 50"))
        assertTrue(lines.last().endsWith("line 349"))
    }

    @Test
    fun longLinesAreTruncated() {
        DebugLogBuffer.append("INFO", "x".repeat(2_000))
        val line = DebugLogBuffer.snapshot().single()
        // Timestamp and level prefix plus the capped message.
        assertTrue(line.length < 600, "line was ${line.length} chars")
    }
}
