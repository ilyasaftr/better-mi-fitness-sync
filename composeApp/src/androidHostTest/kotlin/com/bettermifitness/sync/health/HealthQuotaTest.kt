package com.bettermifitness.sync.health

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class HealthQuotaTest {

    @Test
    fun detectsQuotaMessageInCauseChain() {
        val quota = RuntimeException("API call quota exceeded, availableQuota: 0.6")
        assertTrue(HealthQuota.isQuotaExceeded(quota))
        assertTrue(HealthQuota.isQuotaExceeded(IllegalStateException("insert failed", quota)))
        assertTrue(HealthQuota.isQuotaExceeded(RuntimeException("rate limited")))
    }

    @Test
    fun ignoresOtherFailures() {
        assertFalse(HealthQuota.isQuotaExceeded(RuntimeException("permission denied")))
        assertFalse(
            HealthQuota.isQuotaExceeded(
                IllegalStateException("insert failed", RuntimeException("invalid record")),
            ),
        )
    }

    @Test
    fun backoffLadderEscalatesAndCaps() {
        assertEquals(60_000L, HealthQuota.backoffMs(0))
        assertEquals(120_000L, HealthQuota.backoffMs(1))
        assertEquals(300_000L, HealthQuota.backoffMs(2))
        assertEquals(900_000L, HealthQuota.backoffMs(3))
        assertEquals(900_000L, HealthQuota.backoffMs(10))
    }

    @Test
    fun gateEscalatesWithinWindowAndSameBurstDoesNot() {
        var now = 0L
        val gate = HealthQuotaGate(nowMs = { now }, sleep = { now += it })

        assertEquals(60_000L, gate.recordQuotaHit())
        // Same burst: gate still closed, remaining wait, no escalation.
        now += 10_000
        assertEquals(50_000L, gate.recordQuotaHit())
        // Gate reopened, hit again within 30 min: escalate.
        now += 50_000
        assertEquals(120_000L, gate.recordQuotaHit())
        now += 120_000
        assertEquals(300_000L, gate.recordQuotaHit())
    }

    @Test
    fun gateResetsAfterSuccessAndAfterQuietWindow() {
        var now = 0L
        val gate = HealthQuotaGate(nowMs = { now }, sleep = { now += it })

        gate.recordQuotaHit()
        now += 60_000
        assertEquals(120_000L, gate.recordQuotaHit())
        now += 120_000
        gate.recordSuccess()
        assertEquals(60_000L, gate.recordQuotaHit())

        // No hit for over 30 minutes: ladder restarts.
        now += 60_000 + HealthQuotaGate.ESCALATION_WINDOW_MS + 1
        assertEquals(60_000L, gate.recordQuotaHit())
    }

    @Test
    fun awaitOpenSleepsUntilGateOpens() = runBlocking {
        var now = 0L
        val sleeps = mutableListOf<Long>()
        val gate = HealthQuotaGate(
            nowMs = { now },
            sleep = { ms -> sleeps += ms; now += ms },
        )
        gate.awaitOpen()
        assertTrue(sleeps.isEmpty())

        gate.recordQuotaHit()
        gate.awaitOpen()
        assertEquals(listOf(60_000L), sleeps)
        assertEquals(60_000L, now)
    }
}
