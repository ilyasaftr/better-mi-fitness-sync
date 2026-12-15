package com.bettermifitness.sync.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HistoryProbeDecisionTest {

    private fun outcome(
        key: String,
        result: HistoryProbeKeyResult,
        error: Exception? = null,
    ) = HistoryProbeKeyOutcome(key, result, error)

    @Test
    fun anyHasOlder_continues() {
        val outcomes = listOf(
            outcome("steps", HistoryProbeKeyResult.EMPTY),
            outcome("sleep", HistoryProbeKeyResult.HAS_OLDER),
        )
        assertTrue(HistoryProbeDecision.hasOlder(outcomes))
        assertNull(HistoryProbeDecision.fatalOutcome(outcomes))
        assertEquals(
            "history-probe before=123 keys=[steps=empty,sleep=has-older] decision=continue",
            HistoryProbeDecision.formatDecisionLine(123L, outcomes),
        )
    }

    @Test
    fun allEmptyOrUnsupported_exhausted() {
        val outcomes = listOf(
            outcome("steps", HistoryProbeKeyResult.EMPTY),
            outcome("com.xiaomi.sleep.health", HistoryProbeKeyResult.UNSUPPORTED),
            outcome("mc_blood_pressure", HistoryProbeKeyResult.UNSUPPORTED),
        )
        assertFalse(HistoryProbeDecision.hasOlder(outcomes))
        assertNull(HistoryProbeDecision.fatalOutcome(outcomes))
        assertTrue(
            HistoryProbeDecision.formatDecisionLine(99L, outcomes)
                .endsWith("decision=exhausted"),
        )
    }

    @Test
    fun coreErrorWithoutOlderData_isFatal() {
        val boom = IllegalStateException("server down")
        val outcomes = listOf(
            outcome("steps", HistoryProbeKeyResult.EMPTY),
            outcome("heart_rate", HistoryProbeKeyResult.ERROR, boom),
        )
        assertEquals("heart_rate", HistoryProbeDecision.fatalOutcome(outcomes)?.key)
        assertTrue(
            HistoryProbeDecision.formatDecisionLine(7L, outcomes)
                .endsWith("decision=failed:heart_rate"),
        )
        assertEquals(
            "history-probe key=heart_rate result=error " +
                "error=IllegalStateException: server down",
            HistoryProbeDecision.formatKeyLine(outcomes[1]),
        )
    }

    @Test
    fun coreErrorWithOlderDataElsewhere_isNotFatal() {
        val outcomes = listOf(
            outcome("heart_rate", HistoryProbeKeyResult.ERROR, IllegalStateException("x")),
            outcome("steps", HistoryProbeKeyResult.HAS_OLDER),
        )
        assertNull(HistoryProbeDecision.fatalOutcome(outcomes))
        assertTrue(HistoryProbeDecision.hasOlder(outcomes))
    }

    @Test
    fun keyLine_withoutErrorHasNoErrorSuffix() {
        assertEquals(
            "history-probe key=steps result=empty",
            HistoryProbeDecision.formatKeyLine(
                outcome("steps", HistoryProbeKeyResult.EMPTY),
            ),
        )
    }
}
