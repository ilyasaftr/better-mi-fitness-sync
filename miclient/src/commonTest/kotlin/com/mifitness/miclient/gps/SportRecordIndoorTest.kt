package com.mifitness.miclient.gps

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SportRecordIndoorTest {

    private val start = 1_794_838_080L

    private fun u32(v: Long) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())

    /** IT summary after count + segment start: state byte, then 4 bytes from v4 and 6 more from v5. */
    private fun itSummary(version: Int): ByteArray {
        val len = 1 + (if (version >= 4) 4 else 0) + (if (version >= 5) 6 else 0)
        return ByteArray(len).also { it[0] = 0x7F }
    }

    private fun segment(
        bpm: List<Int>,
        segmentStart: Long,
        version: Int,
        sample: (Int) -> List<Byte> = { listOf(it.toByte(), 0, 0, 0) },
        count: Long = bpm.size.toLong(),
    ): ByteArray = u32(count) + u32(segmentStart) + itSummary(version) +
        bpm.flatMap(sample).toByteArray()

    /**
     * A strength-training record (proto 8): file header with the data-validity bitmap, then segments of
     * (hr, kcal tick, SpO2, stress) per second. Smart Band 10 writes version 3 and bitmap FF BB.
     */
    private fun record(
        segments: List<ByteArray>,
        version: Int = 3,
        validity: ByteArray = byteArrayOf(0xFF.toByte(), 0xBB.toByte()),
    ): ByteArray {
        val header = u32(start) + byteArrayOf(4, version.toByte(), 8, 0) + validity
        return segments.fold(header) { acc, seg -> acc + seg }
    }

    private fun record(bpm: List<Int>, count: Long = bpm.size.toLong()): ByteArray =
        record(listOf(segment(bpm, start, version = 3, count = count)))

    @Test
    fun oneReadingPerSecondFromTheStart() {
        val series = SportRecordBinary.parseSeries(record(listOf(0, 0, 89, 111, 156, 130)))
        assertEquals(
            listOf(
                SportRecordBinary.TimedValue(start + 2, 89.0),
                SportRecordBinary.TimedValue(start + 3, 111.0),
                SportRecordBinary.TimedValue(start + 4, 156.0),
                SportRecordBinary.TimedValue(start + 5, 130.0),
            ),
            series.heartRate,
        )
    }

    @Test
    fun aPauseStartsANewSegmentWithAGap() {
        val data = record(
            listOf(
                segment(listOf(100, 101, 102), start, version = 3),
                // Resumed 10 minutes after the first segment ended.
                segment(listOf(90, 95), start + 603, version = 3),
            ),
        )
        assertEquals(
            listOf(
                SportRecordBinary.TimedValue(start, 100.0),
                SportRecordBinary.TimedValue(start + 1, 101.0),
                SportRecordBinary.TimedValue(start + 2, 102.0),
                SportRecordBinary.TimedValue(start + 603, 90.0),
                SportRecordBinary.TimedValue(start + 604, 95.0),
            ),
            SportRecordBinary.parseIndoorSecondSamples(data),
        )
    }

    @Test
    fun newerVersionsHaveALongerItSummary() {
        for (version in listOf(4, 5, 6)) {
            val data = record(listOf(segment(listOf(100, 101), start, version)), version = version)
            assertEquals(
                listOf(
                    SportRecordBinary.TimedValue(start, 100.0),
                    SportRecordBinary.TimedValue(start + 1, 101.0),
                ),
                SportRecordBinary.parseIndoorSecondSamples(data),
                "version $version",
            )
        }
    }

    @Test
    fun multiSegmentNewerVersion() {
        val data = record(
            listOf(
                segment(listOf(100, 101), start, version = 5),
                segment(listOf(90), start + 300, version = 5),
            ),
            version = 5,
        )
        assertEquals(
            listOf(
                SportRecordBinary.TimedValue(start, 100.0),
                SportRecordBinary.TimedValue(start + 1, 101.0),
                SportRecordBinary.TimedValue(start + 300, 90.0),
            ),
            SportRecordBinary.parseIndoorSecondSamples(data),
        )
    }

    @Test
    fun dimensionsThatAreNotStoredTakeNoSpace() {
        // Bitmap FF 00: only heart rate and calorie tick stored, 2 bytes per second.
        val data = record(
            listOf(segment(listOf(100, 101), start, version = 3, sample = { listOf(it.toByte(), 0) })),
            validity = byteArrayOf(0xFF.toByte(), 0),
        )
        assertEquals(
            listOf(
                SportRecordBinary.TimedValue(start, 100.0),
                SportRecordBinary.TimedValue(start + 1, 101.0),
            ),
            SportRecordBinary.parseIndoorSecondSamples(data),
        )
    }

    @Test
    fun withoutStoredHeartRateItIsNotThisLayout() {
        // Bitmap 0F BB: heart rate dimension absent. Bitmap 8F BB: stored, but not as the byte value.
        for (validity in listOf(byteArrayOf(0x0F, 0xBB.toByte()), byteArrayOf(0x8F.toByte(), 0xBB.toByte()))) {
            val data = record(listOf(segment(listOf(100, 101), start, version = 3)), validity = validity)
            assertNull(SportRecordBinary.parseIndoorSecondSamples(data))
        }
    }

    @Test
    fun aCountThatDoesNotMatchTheSizeIsNotThisLayout() {
        assertNull(SportRecordBinary.parseIndoorSecondSamples(record(listOf(100, 101, 102), count = 4)))
    }

    @Test
    fun aTruncatedSecondSegmentIsNotThisLayout() {
        val data = record(
            listOf(
                segment(listOf(100, 101), start, version = 3),
                segment(listOf(90, 95), start + 300, version = 3),
            ),
        )
        assertNull(SportRecordBinary.parseIndoorSecondSamples(data.copyOf(data.size - 1)))
    }

    @Test
    fun trailingBytesAreNotThisLayout() {
        val data = record(listOf(100, 101, 102)) + byteArrayOf(1, 2, 3)
        assertNull(SportRecordBinary.parseIndoorSecondSamples(data))
    }

    @Test
    fun aSegmentGoingBackwardsIsNotThisLayout() {
        val data = record(
            listOf(
                segment(listOf(100, 101, 102), start, version = 3),
                segment(listOf(90), start + 1, version = 3),
            ),
        )
        assertNull(SportRecordBinary.parseIndoorSecondSamples(data))
    }

    @Test
    fun aBitmapThatDoesNotMatchTheSizeIsNotThisLayout() {
        val data = record(listOf(100, 101, 102)).also { it[9] = 0 }
        assertNull(SportRecordBinary.parseIndoorSecondSamples(data))
    }

    @Test
    fun anotherProtoIsNotThisLayout() {
        val data = record(listOf(100, 101, 102)).also { it[6] = 11 }
        assertNull(SportRecordBinary.parseIndoorSecondSamples(data))
    }

    @Test
    fun anUnsupportedVersionIsNotThisLayout() {
        for (version in listOf(2, 7)) {
            val data = record(listOf(segment(listOf(100, 101, 102), start, version = 3)), version = version)
            assertNull(SportRecordBinary.parseIndoorSecondSamples(data), "version $version")
        }
    }

    @Test
    fun aRecognizedRecordWithNoUsableReadingsIsEmptyNotNull() {
        assertEquals(emptyList(), SportRecordBinary.parseIndoorSecondSamples(record(listOf(0, 0))))
    }

    @Test
    fun aLongWorkoutKeepsEverySecond() {
        val bpm = (0 until 5057).map { 90 + it % 60 }
        assertEquals(5057, SportRecordBinary.parseSeries(record(bpm)).heartRate.size)
    }
}
