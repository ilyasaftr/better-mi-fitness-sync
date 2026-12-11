package com.bettermifitness.sync.data.api

import kotlin.test.Test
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
    fun frequentCloudHrIsDense() {
        assertTrue(MiDirectApi.isCloudHrDense(count = 240, startTime = 0, endTime = 3600))
    }
}
