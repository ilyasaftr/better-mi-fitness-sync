package com.bettermifitness.sync.directble

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DirectRecordStoreTest {
    @Test
    fun encodeDecodeRoundTripsWrittenState() {
        val records = listOf(
            DirectRecord("steps", 1_700_000_000L, 120.0, writtenToHealth = true),
            DirectRecord("heart-rate", 1_700_000_060L, 88.0),
        )

        assertEquals(records, DirectRecordStore.decode(DirectRecordStore.encode(records)))
        assertEquals(emptyList(), DirectRecordStore.decode("not,a,record"))
        assertEquals(emptyList(), DirectRecordStore.decode(null))
    }

    @Test
    fun summaryCountsUnwrittenAndSevenDaySteps() {
        val now = 1_700_000_000L
        val records = listOf(
            DirectRecord("steps", now, 100.0, writtenToHealth = true),
            DirectRecord("steps", now - 8L * 24 * 60 * 60, 500.0, writtenToHealth = true),
            DirectRecord("heart-rate", now, 91.0),
            DirectRecord("spo2", now, 97.0),
            DirectRecord("stress", now, 34.0),
        )

        val summary = DirectRecordStore.summarize(records, newlyStored = 2)

        assertEquals(5, summary.total)
        assertEquals(2, summary.newlyStored)
        assertEquals(3, summary.unwritten)
        assertEquals(100, summary.stepsLast7Days)
        assertEquals(91, summary.latestHeartRate)
        assertEquals(97, summary.latestSpo2)
        assertEquals(34, summary.latestStress)
        assertTrue(summary.summaryLine().contains("local-db total=5"))
    }

    @Test
    fun pruneDropsOldestWrittenFirst() {
        val records = (0 until DirectRecordStore.MAX_RECORDS + 2).map { index ->
            DirectRecord("steps", index.toLong(), 1.0, writtenToHealth = index > 1)
        }

        val pruned = DirectRecordStore.prune(records)

        assertEquals(DirectRecordStore.MAX_RECORDS, pruned.size)
        assertTrue(pruned.any { it.timestampSeconds == 0L && !it.writtenToHealth })
        assertTrue(pruned.any { it.timestampSeconds == 1L && !it.writtenToHealth })
    }
}
