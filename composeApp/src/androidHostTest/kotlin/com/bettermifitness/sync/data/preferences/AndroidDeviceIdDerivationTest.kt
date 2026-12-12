package com.bettermifitness.sync.data.preferences

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidDeviceIdDerivationTest {
    @Test
    fun sameAndroidIdProducesStableWbId() {
        val androidId = "abcdef1234567890"

        val first = AndroidDeviceIdDerivation.fromAndroidId(androidId)
        val second = AndroidDeviceIdDerivation.fromAndroidId(androidId)

        assertEquals("wb_18ca121379f3978e2a44525a9625a60a", first)
        assertEquals(first, second)
        assertTrue(Regex("^wb_[0-9a-f]{32}$").matches(first.orEmpty()))
    }

    @Test
    fun missingBlankAndKnownBrokenAndroidIdsFallBack() {
        assertNull(AndroidDeviceIdDerivation.fromAndroidId(null))
        assertNull(AndroidDeviceIdDerivation.fromAndroidId(""))
        assertNull(AndroidDeviceIdDerivation.fromAndroidId("   "))
        assertNull(AndroidDeviceIdDerivation.fromAndroidId("9774d56d682e549c"))
    }
}
