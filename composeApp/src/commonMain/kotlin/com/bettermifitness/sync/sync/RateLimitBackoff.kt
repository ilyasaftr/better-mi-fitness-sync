package com.bettermifitness.sync.sync

/**
 * Bounded wait-and-retry policy for Mi cloud HTTP 429 during history
 * backfill. Regular sync is unchanged: it reports the rate limit and
 * the next scheduled run retries. A history run is long and
 * user-started, so a period (or the older-data probe) waits and
 * retries in place instead of failing the whole backfill; after
 * [MAX_RETRIES] the existing failed-period retry is the backstop.
 */
object RateLimitBackoff {

    /** Retries after the first attempt, per period and per probe. */
    const val MAX_RETRIES: Int = 4

    private const val BASE_DELAY_MILLIS: Long = 5_000L
    private const val MAX_DELAY_MILLIS: Long = 300_000L

    /**
     * Delay before retry [attempt] (0-based). Exponential from
     * [BASE_DELAY_MILLIS] (5s, 10s, 20s, 40s). A server Retry-After
     * is honored as a floor, capped at [MAX_DELAY_MILLIS] so a huge
     * header cannot park the foreground service indefinitely; the
     * next 429 simply backs off again within the bounded retries.
     */
    fun delayMillis(attempt: Int, retryAfterSeconds: Long?): Long {
        val exponential = BASE_DELAY_MILLIS shl attempt.coerceIn(0, 6)
        val retryAfterMillis = retryAfterSeconds
            ?.takeIf { it > 0L }
            ?.let { it * 1_000L }
            ?: 0L
        return maxOf(exponential, retryAfterMillis)
            .coerceAtMost(MAX_DELAY_MILLIS)
    }
}
