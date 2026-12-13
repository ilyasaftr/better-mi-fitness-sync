package com.bettermifitness.sync.health

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DirectHealthFallbackFormatterTest {
    @Test
    fun formatsOnlyAvailableHealthValuesInStableOrder() {
        assertEquals(
            "steps 1579 · HR 95 bpm · SpO2 97% · sleep 420 min",
            DirectHealthFallbackFormatter.format(
                DirectHealthLatestSnapshot(
                    steps = 1579,
                    heartRateBpm = 95,
                    spo2Percent = 97,
                    sleepMinutes = 420,
                ),
            ),
        )
    }

    @Test
    fun emptyHealthSnapshotHasNoFallbackDisplay() {
        assertNull(DirectHealthFallbackFormatter.format(DirectHealthLatestSnapshot()))
    }
}
