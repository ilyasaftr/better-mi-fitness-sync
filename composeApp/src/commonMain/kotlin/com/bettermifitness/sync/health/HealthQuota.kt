package com.bettermifitness.sync.health

import kotlin.time.Clock
import kotlinx.coroutines.delay

/**
 * Health platform API quota handling (issue #135 follow-up).
 *
 * Health Connect limits write calls (AOSP defaults: 1,000 calls per
 * 15 minutes, 8,000 per day, continuous refill; DeviceConfig can
 * change the numbers per device, so nothing here hard-codes them as
 * guarantees). Cost is per call regardless of record count, and
 * there is no API to query remaining quota, so the only mechanism
 * is: detect the quota failure, stop calling, back off in step
 * with the refill rate, and resume from pending state.
 *
 * A quota failure is retryable-later, never a record failure:
 * records stay PENDING and no fallback path may fire on it.
 */

/** Thrown when the health platform quota is exhausted. */
class HealthQuotaExceededException(
    val retryAfterMs: Long,
    cause: Throwable? = null,
) : Exception("Health API quota exceeded, retry after ${retryAfterMs}ms", cause)

object HealthQuota {

    /** Backoff ladder aligned to the quota refill rate. */
    private val BACKOFF_LADDER_MS = longArrayOf(60_000, 120_000, 300_000, 900_000)

    private val MESSAGE_MARKERS = listOf("quota exceeded", "rate limit")

    /**
     * True when [error] or any cause in its chain is a quota
     * failure, matched on the platform message markers
     * ("API call quota exceeded", "rate limited"). Android code
     * should prefer the platform error-code check in
     * `isHealthConnectQuotaExceeded`, which falls back to this.
     */
    fun isQuotaExceeded(error: Throwable): Boolean =
        generateSequence(error) { it.cause }
            .any { failure ->
                val message = failure.message?.lowercase().orEmpty()
                MESSAGE_MARKERS.any { marker -> marker in message }
            }

    /**
     * The quota exception to propagate for [error], or null when it
     * is an ordinary failure. Unwrapped platform quota errors are
     * wrapped with the first backoff step.
     */
    fun exceptionOrNull(error: Throwable): HealthQuotaExceededException? =
        when {
            error is HealthQuotaExceededException -> error
            isQuotaExceeded(error) -> HealthQuotaExceededException(
                retryAfterMs = backoffMs(0),
                cause = error,
            )
            else -> null
        }

    /** Delay before retry [attempt] (0-based), capped at the ladder top. */
    fun backoffMs(attempt: Int): Long =
        BACKOFF_LADDER_MS[attempt.coerceIn(0, BACKOFF_LADDER_MS.lastIndex)]
}

/**
 * Process-global quota gate: one backoff shared by every health
 * write path, so a quota refusal anywhere pauses all of them
 * instead of each path burning refilling quota on its own retries.
 *
 * Escalation: a hit while the gate is still closed is the same
 * burst and does not escalate. A hit after the gate reopened but
 * within [ESCALATION_WINDOW_MS] of the previous hit climbs the
 * ladder. A successful call resets the ladder.
 */
class HealthQuotaGate(
    private val nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    private var attempt = 0
    private var openAtMs = 0L
    private var lastHitMs: Long? = null

    /** Suspends until the gate is open. */
    suspend fun awaitOpen() {
        while (true) {
            val remainingMs = openAtMs - nowMs()
            if (remainingMs <= 0) return
            sleep(remainingMs)
        }
    }

    /**
     * Records a quota refusal and returns how long callers should
     * wait before retrying. Same-burst hits return the remaining
     * wait without escalating.
     */
    fun recordQuotaHit(): Long {
        val now = nowMs()
        if (now < openAtMs) return openAtMs - now
        val lastHit = lastHitMs
        attempt = if (lastHit != null && now - lastHit <= ESCALATION_WINDOW_MS) {
            attempt + 1
        } else {
            0
        }
        lastHitMs = now
        val delayMs = HealthQuota.backoffMs(attempt)
        openAtMs = now + delayMs
        return delayMs
    }

    /** A successful health call resets the escalation ladder. */
    fun recordSuccess() {
        attempt = 0
        openAtMs = 0L
        lastHitMs = null
    }

    companion object {
        /** Hits within this window of the previous hit escalate. */
        const val ESCALATION_WINDOW_MS = 30 * 60_000L

        /** The one gate shared by all health write paths. */
        val shared = HealthQuotaGate()
    }
}
