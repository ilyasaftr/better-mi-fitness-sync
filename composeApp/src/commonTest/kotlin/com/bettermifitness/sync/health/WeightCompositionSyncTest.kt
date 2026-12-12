package com.bettermifitness.sync.health

import com.bettermifitness.sync.data.api.WeightMeasurement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WeightCompositionSyncTest {

    @Test
    fun nearestCompanion_selectsClosestNonSelfRecordInsideWindow() {
        val timestamp = 1_700_000_000L
        val nearest = WeightCompositionMatcher.nearest(
            timestamp,
            listOf(
                TimedHealthValue(timestamp - 240, "earlier"),
                TimedHealthValue(timestamp + 30, "closest"),
                TimedHealthValue(timestamp + 5, "self", selfWritten = true),
                TimedHealthValue(timestamp + 301, "outside"),
            ),
        )

        assertEquals("closest", nearest)
    }

    @Test
    fun nearestCompanion_acceptsWindowEdgesAndReturnsNullWhenOnlySelfOrOutside() {
        val timestamp = 1_700_000_000L
        assertEquals(
            "edge",
            WeightCompositionMatcher.nearest(
                timestamp,
                listOf(TimedHealthValue(timestamp - WeightCompositionMatcher.WINDOW_SECONDS, "edge")),
            ),
        )
        assertNull(
            WeightCompositionMatcher.nearest(
                timestamp,
                listOf(
                    TimedHealthValue(timestamp, 1.0, selfWritten = true),
                    TimedHealthValue(timestamp + WeightCompositionMatcher.WINDOW_SECONDS + 1, 2.0),
                ),
            ),
        )
    }

    @Test
    fun equalWeightAndTime_prefersHealthCompositionForMiUpload() {
        val mi = WeightMeasurement(
            timestamp = 1_700_000_000L,
            weightKg = 70.0,
            muscleMassKg = 32.0,
        )
        val health = WeightMeasurement(
            timestamp = 1_700_000_020L,
            weightKg = 70.02,
            bodyFatPercent = 21.0,
        )

        assertEquals(
            WeightSyncDirection.HEALTH_TO_MI,
            WeightCompositionSync.direction(mi, health),
        )
        val merged = WeightCompositionSync.mergeHealthCompositionIntoMi(mi, health)
        assertEquals(mi.timestamp, merged.timestamp)
        assertEquals(mi.weightKg, merged.weightKg)
        assertEquals(21.0, merged.bodyFatPercent)
        assertEquals(32.0, merged.muscleMassKg)
    }

    @Test
    fun equalCompositionIsNoOpAndNewerWeighInStillWins() {
        val mi = WeightMeasurement(1_700_000_000L, 70.0, bodyFatPercent = 20.0)
        val same = mi.copy(timestamp = 1_700_000_010L)
        val newerHealth = WeightMeasurement(1_700_000_100L, 70.4)
        val newerMi = WeightMeasurement(1_700_000_200L, 70.2)
        val olderHealth = WeightMeasurement(1_699_999_800L, 69.8)

        assertEquals(WeightSyncDirection.NONE, WeightCompositionSync.direction(mi, same))
        assertEquals(
            WeightSyncDirection.HEALTH_TO_MI,
            WeightCompositionSync.direction(mi, newerHealth),
        )
        assertEquals(
            WeightSyncDirection.MI_TO_HEALTH,
            WeightCompositionSync.direction(newerMi, olderHealth),
        )
    }

    @Test
    fun equalTimestampButDifferentWeightRetainsExistingNoOpBehavior() {
        val mi = WeightMeasurement(1_700_000_000L, 70.0)
        val health = WeightMeasurement(1_700_000_000L, 71.0)

        assertEquals(WeightSyncDirection.NONE, WeightCompositionSync.direction(mi, health))
    }
}
