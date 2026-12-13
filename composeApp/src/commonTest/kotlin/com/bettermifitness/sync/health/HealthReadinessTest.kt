package com.bettermifitness.sync.health

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class HealthReadinessTest {

    private class FakeAvailability(
        private val writeGranted: Boolean,
        private val weightReadGranted: Boolean,
    ) : HealthAvailability {
        override suspend fun isAvailable(): Boolean = true
        override suspend fun availabilityHint(): String? = null
        override fun healthServiceName(): String = "Health Connect"
        override fun openHealthService() = Unit
        override suspend fun hasWritePermissions(): Boolean = writeGranted
        override suspend fun hasWeightReadPermissions(): Boolean = weightReadGranted
    }

    @Test
    fun missingWeightReadsAreSurfacedWithoutBlockingSync() = runTest {
        val readiness = FakeAvailability(writeGranted = true, weightReadGranted = false).readiness()

        assertTrue(readiness.isReady)
        assertTrue(readiness.weightReadPermissionsMissing)
    }

    @Test
    fun grantedWeightReadsShowReady() = runTest {
        val readiness = FakeAvailability(writeGranted = true, weightReadGranted = true).readiness()

        assertTrue(readiness.isReady)
        assertFalse(readiness.weightReadPermissionsMissing)
    }

    @Test
    fun missingWriteAccessDoesNotAlsoFlagWeightReads() = runTest {
        val readiness = FakeAvailability(writeGranted = false, weightReadGranted = false).readiness()

        assertFalse(readiness.isReady)
        assertFalse(readiness.weightReadPermissionsMissing)
    }
}
