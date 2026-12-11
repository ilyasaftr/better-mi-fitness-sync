package com.mifitness.miclient.gps

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SportRecordGeneralTest {

    private val start = 1_794_838_080L

    private fun u32(v: Long) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())

    private fun header(proto: Int, version: Int, validity: ByteArray): ByteArray =
        u32(start) + byteArrayOf(4, version.toByte(), proto.toByte(), 0) + validity

    /** One segment: pause-initial bytes, count, segment start, IT summary, then the samples. */
    private fun segment(
        samples: List<ByteArray>,
        segmentStart: Long,
        pauseInitialLen: Int = 0,
        itSummaryLen: Int = 0,
        count: Long = samples.size.toLong(),
    ): ByteArray = ByteArray(pauseInitialLen) + u32(count) + u32(segmentStart) + ByteArray(itSummaryLen) +
        samples.fold(ByteArray(0)) { acc, sample -> acc + sample }

    private fun timed(vararg values: Pair<Long, Double>): List<SportRecordBinary.TimedValue> =
        values.map { SportRecordBinary.TimedValue(it.first, it.second) }

    @Test
    fun ellipticalIsCalorieFirst() {
        // Proto 11 v3, bitmap FF F0 (calorie, heart rate, cadence stored), 1-byte IT summary.
        // Sample: calorie tick in the high nibble, heart rate, cadence.
        val data = header(11, 3, byteArrayOf(0xFF.toByte(), 0xF0.toByte())) + segment(
            listOf(
                byteArrayOf(0x13, 100, 60),
                byteArrayOf(0x23, 101, 61),
            ),
            start,
            itSummaryLen = 1,
        )
        val samples = SportRecordBinary.parseSecondSamples(data)
        assertEquals(timed(start to 100.0, start + 1 to 101.0), samples?.heartRate)
        assertEquals(timed(start to 1.0, start + 1 to 2.0), samples?.calorieTicks)
    }

    @Test
    fun outdoorSportWithPauseInitialAndPauseGap() {
        // Proto 1 v2, bitmap FF FF, 4 pause-initial bytes and a 1-byte IT summary per segment.
        // Sample: calorie nibble, heart rate, flags, distance tick.
        val data = header(1, 2, byteArrayOf(0xFF.toByte(), 0xFF.toByte())) +
            segment(
                listOf(byteArrayOf(0x10, 120, 0, 0), byteArrayOf(0x00, 121, 0, 0)),
                start,
                pauseInitialLen = 4,
                itSummaryLen = 1,
            ) +
            segment(
                listOf(byteArrayOf(0x20, 110, 0, 0)),
                start + 900,
                pauseInitialLen = 4,
                itSummaryLen = 1,
            )
        val samples = SportRecordBinary.parseSecondSamples(data)
        assertEquals(
            timed(start to 120.0, start + 1 to 121.0, start + 900 to 110.0),
            samples?.heartRate,
        )
        assertEquals(timed(start to 1.0, start + 1 to 0.0, start + 900 to 2.0), samples?.calorieTicks)
    }

    @Test
    fun yogaIsOneDimension() {
        // Proto 12 v3, validity bits for heart rate + calorie, no IT summary. Sample: heart rate, tick.
        val data = header(12, 3, byteArrayOf(0xC0.toByte(), 0)) + segment(
            listOf(byteArrayOf(80, 0), byteArrayOf(82, 1)),
            start,
        )
        val samples = SportRecordBinary.parseSecondSamples(data)
        assertEquals(timed(start to 80.0, start + 1 to 82.0), samples?.heartRate)
        assertEquals(timed(start to 0.0, start + 1 to 1.0), samples?.calorieTicks)
    }

    @Test
    fun hiTrainingHasAnItSummaryByte() {
        // Proto 16 v2, 1 validity byte, IT summary state byte from version 2.
        val data = header(16, 2, byteArrayOf(0xC0.toByte())) + segment(
            listOf(byteArrayOf(150.toByte(), 1)),
            start,
            itSummaryLen = 1,
        )
        assertEquals(timed(start to 150.0), SportRecordBinary.parseSecondSamples(data)?.heartRate)
    }

    @Test
    fun ropeSkippingNewerVersionIsFourDimension() {
        // Proto 14 v6, bitmap FF FF F0, IT summary 1 + 4 bytes.
        // Sample: heart rate, calorie tick, count u16, then two more bytes.
        val data = header(14, 6, byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xF0.toByte())) + segment(
            listOf(byteArrayOf(130.toByte(), 1, 2, 0, 0, 0), byteArrayOf(131.toByte(), 0, 4, 0, 0, 0)),
            start,
            itSummaryLen = 5,
        )
        val samples = SportRecordBinary.parseSecondSamples(data)
        assertEquals(timed(start to 130.0, start + 1 to 131.0), samples?.heartRate)
        assertEquals(timed(start to 1.0, start + 1 to 0.0), samples?.calorieTicks)
    }

    @Test
    fun indoorRunVersion6() {
        // Proto 3 v6, bitmap FF FF FF FF, IT summary 1 + 4 bytes. Sample stride 12:
        // calorie nibble, heart rate, distance tick, then 4 + 1 + 1 + 2 bytes of other dimensions.
        val sample = { bpm: Int -> ByteArray(12).also { it[0] = 0x10; it[1] = bpm.toByte() } }
        val data = header(3, 6, ByteArray(4) { 0xFF.toByte() }) + segment(
            listOf(sample(140), sample(141)),
            start,
            itSummaryLen = 5,
        )
        assertEquals(
            timed(start to 140.0, start + 1 to 141.0),
            SportRecordBinary.parseSecondSamples(data)?.heartRate,
        )
    }

    @Test
    fun triathlonLegsAreSubRecords() {
        // Proto 17 v2: swim leg (sub-type 0, version 3, no heart rate, 36-byte samples), then a
        // biking leg (sub-type 1 -> proto 23, version 2) with pause-initial and IT summary.
        val swim = byteArrayOf(0, 3, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()) +
            segment(listOf(ByteArray(36), ByteArray(36)), start)
        val bike = byteArrayOf(1, 2, 0xFF.toByte(), 0xFF.toByte()) + segment(
            listOf(byteArrayOf(0x10, 130.toByte(), 0, 0), byteArrayOf(0x00, 131.toByte(), 0, 0)),
            start + 1800,
            pauseInitialLen = 4,
            itSummaryLen = 5,
        )
        val data = header(17, 2, ByteArray(0)) + swim + bike
        val samples = SportRecordBinary.parseSecondSamples(data)
        assertEquals(timed(start + 1800 to 130.0, start + 1801 to 131.0), samples?.heartRate)
        // Swim samples are per length, not per second, so only the bike ticks are returned.
        assertEquals(timed(start + 1800 to 1.0, start + 1801 to 0.0), samples?.calorieTicks)
    }


    @Test
    fun triathlonBikeLegWithoutHeartRateKeepsCalorieTicks() {
        // Bike leg (proto 23 v2) bitmap F0 FF: calorie stored, heart rate not, so samples are
        // calorie nibble + two more bytes. Run leg (proto 22 v2) bitmap FF FF F0 carries heart rate.
        val bike = byteArrayOf(1, 2, 0xF0.toByte(), 0xFF.toByte()) + segment(
            listOf(byteArrayOf(0x10, 0, 0), byteArrayOf(0x20, 0, 0)),
            start + 1800,
            pauseInitialLen = 4,
            itSummaryLen = 5,
        )
        val run = byteArrayOf(2, 2, 0xFF.toByte(), 0xFF.toByte(), 0xF0.toByte()) + segment(
            listOf(byteArrayOf(0x10, 140.toByte(), 0, 0, 0)),
            start + 3600,
            pauseInitialLen = 4,
            itSummaryLen = 1,
        )
        val samples = SportRecordBinary.parseSecondSamples(header(17, 2, ByteArray(0)) + bike + run)
        assertEquals(timed(start + 3600 to 140.0), samples?.heartRate)
        assertEquals(
            timed(start + 1800 to 1.0, start + 1801 to 2.0, start + 3600 to 1.0),
            samples?.calorieTicks,
        )
    }


    @Test
    fun calorieTicksSurviveWhenNoUsableHeartRate() {
        // Yoga sample with a filtered-out BPM still carries its calorie tick into the fallback result.
        val data = header(12, 3, byteArrayOf(0xC0.toByte(), 0)) + segment(listOf(byteArrayOf(0, 1)), start)
        val series = SportRecordBinary.parseSeries(data, start)
        assertEquals(timed(start to 1.0), series.calorieTicks)
    }

    @Test
    fun unusableStartTimesAreRejectedWithoutAHint() {
        val data = header(12, 1, byteArrayOf(0xC0.toByte())) +
            segment(listOf(byteArrayOf(100, 0), byteArrayOf(101, 0)), segmentStart = 0)
        val zeroed = data.copyOf().also { for (i in 0 until 4) it[i] = 0 }
        assertNull(SportRecordBinary.parseSecondSamples(zeroed))
        assertEquals(
            timed(start to 100.0, start + 1 to 101.0),
            SportRecordBinary.parseSecondSamples(zeroed, sessionStartHint = start)?.heartRate,
        )
    }

    @Test
    fun zeroCountHeartRateSegmentDoesNotSatisfyTheRequirement() {
        // Calorie-only bike leg followed by an HR-enabled run leg with no samples stores no HR.
        val bike = byteArrayOf(1, 2, 0xF0.toByte(), 0xFF.toByte()) + segment(
            listOf(byteArrayOf(0x10, 0, 0)),
            start + 1800,
            pauseInitialLen = 4,
            itSummaryLen = 5,
        )
        val emptyRun = byteArrayOf(2, 2, 0xFF.toByte(), 0xFF.toByte(), 0xF0.toByte()) + segment(
            emptyList(),
            start + 3600,
            pauseInitialLen = 4,
            itSummaryLen = 1,
        )
        assertNull(SportRecordBinary.parseSecondSamples(header(17, 2, ByteArray(0)) + bike + emptyRun))
    }

    @Test
    fun triathlonTransitionLegFallsBack() {
        val transition = byteArrayOf(3, 1, 0xC0.toByte()) + segment(listOf(byteArrayOf(90, 0)), start)
        assertNull(SportRecordBinary.parseSecondSamples(header(17, 2, ByteArray(0)) + transition))
    }

    @Test
    fun sportsWithoutHeartRateFallBack() {
        // Swimming (9), golf (20) and diving (25) store no heart-rate dimension.
        val swim = header(9, 3, ByteArray(3) { 0xFF.toByte() }) + segment(listOf(ByteArray(36)), start)
        assertNull(SportRecordBinary.parseSecondSamples(swim))
        val golf = header(20, 1, byteArrayOf(0xFF.toByte())) + segment(listOf(ByteArray(16)), start)
        assertNull(SportRecordBinary.parseSecondSamples(golf))
        val diving = header(25, 2, byteArrayOf(0xFF.toByte(), 0xFF.toByte())) +
            segment(listOf(ByteArray(7)), start, itSummaryLen = 21)
        assertNull(SportRecordBinary.parseSecondSamples(diving))
    }

    @Test
    fun unknownProtoAndUnsupportedVersionFallBack() {
        val unknown = header(99, 1, byteArrayOf(0xFF.toByte())) + segment(listOf(byteArrayOf(100, 0)), start)
        assertNull(SportRecordBinary.parseSecondSamples(unknown))
        // Elliptical only goes to version 3 in the official layout table.
        val ellipticalV4 = header(11, 4, byteArrayOf(0xFF.toByte(), 0xF0.toByte())) +
            segment(listOf(byteArrayOf(0x10, 100, 60)), start, itSummaryLen = 1)
        assertNull(SportRecordBinary.parseSecondSamples(ellipticalV4))
    }

    @Test
    fun missingHeartRateDimensionFallsBack() {
        // Elliptical bitmap F0 F0: calorie and cadence stored, heart rate not.
        val fourDimen = header(11, 3, byteArrayOf(0xF0.toByte(), 0xF0.toByte())) +
            segment(listOf(byteArrayOf(0x10, 60)), start, itSummaryLen = 1)
        assertNull(SportRecordBinary.parseSecondSamples(fourDimen))
        // Yoga validity bit for heart rate clear.
        val oneDimen = header(12, 3, byteArrayOf(0x40, 0)) + segment(listOf(byteArrayOf(80, 0)), start)
        assertNull(SportRecordBinary.parseSecondSamples(oneDimen))
    }

    @Test
    fun malformedOutdoorFileFallsBack() {
        val data = header(1, 2, byteArrayOf(0xFF.toByte(), 0xFF.toByte())) + segment(
            listOf(byteArrayOf(0x10, 120, 0, 0)),
            start,
            pauseInitialLen = 4,
            itSummaryLen = 1,
            count = 5,
        )
        assertNull(SportRecordBinary.parseSecondSamples(data))
        val truncated = header(1, 2, byteArrayOf(0xFF.toByte(), 0xFF.toByte())) + segment(
            listOf(byteArrayOf(0x10, 120, 0, 0), byteArrayOf(0x00, 121, 0, 0)),
            start,
            pauseInitialLen = 4,
            itSummaryLen = 1,
        )
        assertNull(SportRecordBinary.parseSecondSamples(truncated.copyOf(truncated.size - 2)))
    }
}
