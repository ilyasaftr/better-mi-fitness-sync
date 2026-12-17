package com.bettermifitness.sync.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class HomeHealthBannerTest {

    @Test
    fun needsActionWinsOverEverything() {
        assertEquals(
            HomeHealthBanner.NEEDS_ACTION,
            homeHealthBanner(
                healthNeedsAction = true,
                healthWeightReadMissing = true,
                enabledMetricsCount = 0,
            ),
        )
    }

    @Test
    fun weightReadMissingShowsWhenWriteAccessIsFine() {
        assertEquals(
            HomeHealthBanner.WEIGHT_READ_MISSING,
            homeHealthBanner(
                healthNeedsAction = false,
                healthWeightReadMissing = true,
                enabledMetricsCount = 5,
            ),
        )
    }

    @Test
    fun weightReadMissingWinsOverNothingSelected() {
        assertEquals(
            HomeHealthBanner.WEIGHT_READ_MISSING,
            homeHealthBanner(
                healthNeedsAction = false,
                healthWeightReadMissing = true,
                enabledMetricsCount = 0,
            ),
        )
    }

    @Test
    fun nothingSelectedShowsWhenHealthIsReady() {
        assertEquals(
            HomeHealthBanner.NOTHING_SELECTED,
            homeHealthBanner(
                healthNeedsAction = false,
                healthWeightReadMissing = false,
                enabledMetricsCount = 0,
            ),
        )
    }

    @Test
    fun noBannerWhenReadyAndMetricsSelected() {
        assertNull(
            homeHealthBanner(
                healthNeedsAction = false,
                healthWeightReadMissing = false,
                enabledMetricsCount = 5,
            ),
        )
    }
}
