package com.bettermifitness.sync.directble

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class MiWearWorkoutSummaryParserTest {
    @Test
    fun supportedWorkoutSubtypeVersionPairsHaveSyntheticFixtures() {
        val supportedPairs = listOf(
            0x01 to listOf(4),
            0x02 to listOf(4),
            0x03 to listOf(5, 9, 10, 11),
            0x07 to listOf(8, 9),
            0x08 to listOf(5, 7, 8, 9, 10),
            0x0b to listOf(3, 4, 5, 6),
            0x0d to listOf(4, 6, 7, 8),
            0x16 to listOf(1, 2, 4, 5, 6, 9),
            0x17 to listOf(4, 5, 6, 8),
        )

        supportedPairs.forEach { (subtype, versions) ->
            versions.forEach { version ->
                val id = workoutId(subtype, version)
                val file = encodeActivityFile(id, ByteArray(256))
                val parsed = assertNotNull(
                    MiWearActivityFileCodec.verify(file, id),
                    "missing records for subtype=$subtype version=$version",
                )
                assertNotNull(
                    parsed.workout,
                    "missing workout for subtype=$subtype version=$version warning=${parsed.warningCode}",
                )
            }
        }
    }

    @Test
    fun outdoorRunV5MapsMetricsAndTrainingFields() {
        val id = workoutId(subtype = 0x16, version = 5, timezone = -8)
        val body = ByteArray(9) +
            littleEndian16(1) +
            littleEndian32(TEST_TIMESTAMP) +
            littleEndian32(TEST_TIMESTAMP + 3_600) +
            littleEndian32(3_500) +
            ByteArray(4) +
            littleEndian32(5_000) +
            littleEndian16(500) +
            littleEndian16(400) +
            littleEndian32(300) +
            littleEndian32(290) +
            littleEndian32(350) +
            littleEndianFloat(12f) +
            littleEndianFloat(15f) +
            littleEndian32(5_000) +
            littleEndian16(90) +
            littleEndian16(160) +
            littleEndian16(170) +
            byteArrayOf(130.toByte(), 170.toByte(), 80) +
            ByteArray(20) +
            littleEndianFloat(3.4f) +
            byteArrayOf(0) +
            littleEndianFloat(1.4f) +
            byteArrayOf(0, 45, 0, 0, 24, 0, 0) +
            listOf(60, 600, 900, 1_000, 440).fold(ByteArray(0)) { bytes, seconds ->
                bytes + littleEndian32(seconds)
            }
        val records = assertNotNull(MiWearActivityFileCodec.verify(encodeActivityFile(id, body), id))
        val workout = assertNotNull(records.workout)

        assertEquals(TEST_TIMESTAMP.toLong(), workout.startSeconds)
        assertEquals(TEST_TIMESTAMP.toLong() + 3_600, workout.endSeconds)
        assertEquals("outdoor_running", workout.activityType)
        assertEquals(5_000.0, workout.distanceMeters)
        assertEquals(400.0, workout.activeCaloriesKcal)
        assertEquals(130, workout.averageHeartRateBpm)
        assertEquals(170, workout.maximumHeartRateBpm)
        assertEquals(80, workout.minimumHeartRateBpm)
        assertEquals(5_000, workout.totalSteps)
        assertEquals(300.0, workout.averagePaceSecondsPerKm)
        assertEquals(3.4, assertNotNull(workout.averageTrainingEffect), 0.001)
        assertEquals(1.4, assertNotNull(workout.anaerobicTrainingEffect), 0.001)
        assertEquals(45.0, workout.vo2Max)
        assertEquals(24, workout.recoveryHours)
        assertEquals(900, workout.zoneAerobicSeconds)
        assertEquals(-8, workout.timezoneQuarterHours)
    }

    @Test
    fun legacyOutdoorV4MapsStepsDistanceCaloriesAndHeartRate() {
        val id = workoutId(subtype = 0x01, version = 4)
        val body = ByteArray(4) +
            littleEndian32(TEST_TIMESTAMP) +
            littleEndian32(TEST_TIMESTAMP + 600) +
            littleEndian32(590) +
            littleEndian32(5_000) +
            littleEndian32(400) +
            ByteArray(12) +
            littleEndian32(5_000) +
            ByteArray(2) +
            byteArrayOf(120, 170.toByte(), 80)
        val parsed = assertNotNull(MiWearActivityFileCodec.verify(encodeActivityFile(id, body), id))
        val workout = assertNotNull(parsed.workout)

        assertEquals("outdoor_running", workout.activityType)
        assertEquals(5_000.0, workout.distanceMeters)
        assertEquals(400.0, workout.activeCaloriesKcal)
        assertEquals(5_000, workout.totalSteps)
        assertEquals(120, workout.averageHeartRateBpm)
        assertEquals(170, workout.maximumHeartRateBpm)
        assertEquals(80, workout.minimumHeartRateBpm)
    }

    @Test
    fun unsupportedWorkoutKindsAndVersionsAreReportedWithoutGuessingLayouts() {
        val unsupportedKind = assertNotNull(
            MiWearActivityFileCodec.verify(
                encodeActivityFile(workoutId(subtype = 0x09, version = 5), ByteArray(128)),
            ),
        )
        val unsupportedVersion = assertNotNull(
            MiWearActivityFileCodec.verify(
                encodeActivityFile(workoutId(subtype = 0x16, version = 3), ByteArray(128)),
            ),
        )

        assertNull(unsupportedKind.workout)
        assertEquals("unsupported_workout_summary_layout", unsupportedKind.warningCode)
        assertNull(unsupportedVersion.workout)
        assertEquals("unsupported_workout_summary_layout", unsupportedVersion.warningCode)
    }

    private fun workoutId(subtype: Int, version: Int, timezone: Int = 0) = MiWearActivityFileId(
        timestampSeconds = TEST_TIMESTAMP.toLong(),
        timezoneQuarterHours = timezone,
        version = version,
        type = MiWearActivityFileId.TYPE_SPORTS,
        subtype = subtype,
        detailType = MiWearActivityFileId.DETAIL_SUMMARY,
    )

    private fun encodeActivityFile(id: MiWearActivityFileId, body: ByteArray): ByteArray {
        val withoutCrc = id.encode() + byteArrayOf(0) + body
        val crc = MiWearActivityFileCodec.crc32(withoutCrc)
        return withoutCrc + ByteArray(4) { index -> (crc ushr (index * 8)).toByte() }
    }

    private fun littleEndian16(value: Int): ByteArray =
        byteArrayOf(value.toByte(), (value ushr 8).toByte())

    private fun littleEndian32(value: Int): ByteArray =
        ByteArray(4) { index -> (value ushr (index * 8)).toByte() }

    private fun littleEndianFloat(value: Float): ByteArray = littleEndian32(value.toBits())

    private companion object {
        const val TEST_TIMESTAMP = 1_700_000_000
    }
}
