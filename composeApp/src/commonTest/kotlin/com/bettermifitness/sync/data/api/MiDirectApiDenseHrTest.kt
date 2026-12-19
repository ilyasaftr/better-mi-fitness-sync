package com.bettermifitness.sync.data.api

import com.mifitness.miclient.gps.GpsPoint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MiDirectApiDenseHrTest {

    @Test
    fun sparseCloudHrOnLongWorkoutIsNotDense() {
        // 78-minute workout with a cloud reading about once a minute still needs the record file
        assertFalse(MiDirectApi.isCloudHrDense(count = 78, startTime = 0, endTime = 78 * 60))
    }

    @Test
    fun fewReadingsAreNeverDense() {
        assertFalse(MiDirectApi.isCloudHrDense(count = 59, startTime = 0, endTime = 600))
    }

    @Test
    fun fifteenSecondCloudSeriesStillNeedsTheRecordFile() {
        assertFalse(MiDirectApi.isCloudHrDense(count = 240, startTime = 0, endTime = 3600))
        assertTrue(MiDirectApi.isCloudHrDense(count = 3600, startTime = 0, endTime = 3600))
    }

    @Test
    fun requireContiguousCloudSecondsBeforeSkippingDetail() {
        val samples = (0L..60L).map { WorkoutTimedSample(it, 150.0) }
        assertTrue(MiDirectApi.hasPerSecondHr(samples.dropLast(1), 0, 60))
        assertTrue(MiDirectApi.hasPerSecondHr(samples.drop(1), 0, 60))
        assertTrue(MiDirectApi.hasPerSecondHr(samples, 0, 60))
        val gap = samples.filterNot { it.timeSec == 25L }
        assertFalse(MiDirectApi.hasPerSecondHr(gap + samples.first(), 0, 60))
        assertFalse(MiDirectApi.hasPerSecondHr(gap + WorkoutTimedSample(25, 0.0), 0, 60))
        assertFalse(MiDirectApi.hasPerSecondHr(gap + WorkoutTimedSample(61, 135.0), 0, 60))
    }

    @Test
    fun chooseOneSeriesByUsableSecondsInsteadOfRawCount() {
        val record = (0L..2L).map { WorkoutTimedSample(it, 140.0) }
        val cloud = List(5) { WorkoutTimedSample(1, 148.0) } + WorkoutTimedSample(3, 155.0)
        assertEquals(record, MiDirectApi.preferHeartRate(cloud, record, 0, 3))
        assertEquals(cloud, MiDirectApi.preferHeartRate(cloud, record.take(1), 0, 3))
        assertEquals(cloud, MiDirectApi.preferHeartRate(cloud, emptyList(), 0, 3))
        assertEquals(record.take(2), MiDirectApi.preferHeartRate(cloud, record.take(2), 0, 3))
    }

    @Test
    fun speedUsesMeasuredClassicFixesOnly() {
        val fixes = listOf(
            GpsPoint(1, 1.0, 2.0, speedMps = 2.5f),
            GpsPoint(2, 1.0, 2.0),
            GpsPoint(6, 1.0, 2.0, speedMps = 3f),
        )
        val header = byteArrayOf(0, 0, 0, 0, 0, 2, 22, 0, -1)
        assertEquals(
            listOf(WorkoutTimedSample(1, 2.5), WorkoutTimedSample(6, 3.0)),
            MiDirectApi.measuredGpsSpeed(header, fixes),
        )
        header[5] = 4
        assertTrue(MiDirectApi.measuredGpsSpeed(header, fixes).isEmpty())
    }
}
