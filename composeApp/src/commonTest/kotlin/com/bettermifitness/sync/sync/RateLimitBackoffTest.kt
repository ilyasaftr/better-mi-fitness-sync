package com.bettermifitness.sync.sync

import kotlin.test.Test
import kotlin.test.assertEquals

class RateLimitBackoffTest {

    @Test
    fun exponentialWithoutRetryAfter() {
        assertEquals(5_000L, RateLimitBackoff.delayMillis(0, null))
        assertEquals(10_000L, RateLimitBackoff.delayMillis(1, null))
        assertEquals(20_000L, RateLimitBackoff.delayMillis(2, null))
        assertEquals(40_000L, RateLimitBackoff.delayMillis(3, null))
    }

    @Test
    fun retryAfterIsHonoredAsFloor() {
        assertEquals(90_000L, RateLimitBackoff.delayMillis(0, 90L))
        // A short Retry-After does not shorten the exponential wait.
        assertEquals(20_000L, RateLimitBackoff.delayMillis(2, 3L))
    }

    @Test
    fun retryAfterIsCappedAndInvalidIgnored() {
        assertEquals(300_000L, RateLimitBackoff.delayMillis(0, 86_400L))
        assertEquals(5_000L, RateLimitBackoff.delayMillis(0, 0L))
        assertEquals(5_000L, RateLimitBackoff.delayMillis(0, -30L))
    }
}
