package com.mifitness.miclient.gps

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClassicGpsTest {
    private val start = 1_700_000_000

    private fun le(value: Int) = ByteArray(4) { (value ushr (8 * it)).toByte() }

    private fun header(version: Int, flags: Int = 0xff) =
        le(start) + byteArrayOf(0, version.toByte(), 22, 0, flags.toByte())

    private fun fix(second: Int) = le(start + second) + le(12.5f.toBits()) + le(45.5f.toBits())

    private fun v2(second: Int) = fix(second) + le(3.5f.toBits()) +
        byteArrayOf(0x53, 0x02) // speed 37 tenths of a m/s, source 3

    @Test
    fun allFlagsOnV2PreserveEveryTimestampAndRealGaps() {
        // A 26-byte stride only realigns with an 18-byte record every 13 fixes.
        val seconds = (0..39).filter { it !in 17..20 }
        val data = seconds.fold(header(2)) { bytes, second -> bytes + v2(second) }
        val points = SportGpsBinary.parsePoints(data)
        assertEquals(seconds.map { start.toLong() + it }, points.map { it.timeSec })
        for (point in points) {
            assertEquals(12.5, point.longitude)
            assertEquals(45.5, point.latitude)
            assertEquals(3.5f, point.accuracy)
            assertEquals(3.7f, point.speedMps)
            assertEquals(3, point.gpsSource)
            assertNull(point.altitude)
            assertNull(point.hdop)
        }
    }

    @Test
    fun disabledFieldsStillOccupySpace() {
        val points = SportGpsBinary.parsePoints(header(2, 0xe4) + v2(0) + v2(1))
        assertEquals(2, points.size)
        assertNull(points.last().accuracy)
        assertNull(points.last().speedMps)
        assertEquals(3, points.last().gpsSource)
        val full = v2(0) + le((-5f).toBits()) + le(1.5f.toBits())
        val v3 = SportGpsBinary.parsePoints(header(3, 0xe3) + full).single()
        assertEquals(-5f, v3.altitude)
        assertEquals(1.5f, v3.hdop)
    }

    @Test
    fun countedV1AndMalformedBodies() {
        val data = header(1) + le(2) + fix(1) + fix(2)
        assertEquals(2, SportGpsBinary.parsePoints(data).size)
        assertTrue(SportGpsBinary.parsePoints(header(1) + le(3) + fix(0)).isEmpty())
        // A trailing partial record does not discard the complete fixes before it,
        // with or without the optional count prefix.
        assertEquals(1, SportGpsBinary.parsePoints(header(2) + v2(0) + byteArrayOf(1)).size)
        assertEquals(1, SportGpsBinary.parsePoints(header(1) + fix(1) + fix(2).copyOf(7)).size)
        assertEquals(2, SportGpsBinary.parsePoints(data + byteArrayOf(1, 2, 3)).size)
        assertEquals(
            1,
            SportGpsBinary.parsePoints(header(1) + le(2) + fix(1) + fix(2).copyOf(5)).size,
        )
        assertTrue(SportGpsBinary.parsePoints(header(2, 0xc0) + v2(0)).isEmpty())
        assertTrue(SportGpsBinary.parsePoints(header(2)).isEmpty())
    }

    @Test
    fun invalidFixesDoNotShiftOrFabricateSamples() {
        val data = header(2) + v2(-1) + v2(0) + v2(0) + v2(5) + v2(2) + v2(100_000)
        assertEquals(listOf(start.toLong(), start + 5L), SportGpsBinary.parsePoints(data).map { it.timeSec })
    }
}
