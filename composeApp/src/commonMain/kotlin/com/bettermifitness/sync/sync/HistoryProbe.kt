package com.bettermifitness.sync.sync

/** Per-key outcome of the entire-history older-data probe. */
enum class HistoryProbeKeyResult {
    /** The server holds data older than the probe bound for this key. */
    HAS_OLDER,

    /** No data older than the probe bound for this key. */
    EMPTY,

    /**
     * The account does not support this key (open sleep, medical).
     * Ignored for the decision; never ends or extends history alone.
     */
    UNSUPPORTED,

    /** The probe request failed; see [HistoryProbeKeyOutcome.error]. */
    ERROR,
}

data class HistoryProbeKeyOutcome(
    val key: String,
    val result: HistoryProbeKeyResult,
    val error: Exception? = null,
)

/**
 * Decision and debug-log formatting for the entire-history older-data
 * probe, kept pure so the stop/continue/fail paths are unit-testable
 * without a server. The repository probes every enabled key (no early
 * exit) and logs each outcome plus the final decision, so one device
 * log capture shows exactly why a backfill stopped or kept going.
 */
object HistoryProbeDecision {

    /** Older data on any key means history is not exhausted. */
    fun hasOlder(outcomes: List<HistoryProbeKeyOutcome>): Boolean =
        outcomes.any { it.result == HistoryProbeKeyResult.HAS_OLDER }

    /**
     * The failure that must stop the run, or null. A core-key error is
     * fatal only when nothing proved older data exists: if another key
     * already has older data the backfill continues and that key's
     * period fetch surfaces the error in context. Unsupported keys are
     * never fatal. Auth/retryable failures on optional keys are mapped
     * to ERROR by the repository, so they stay fatal here.
     */
    fun fatalOutcome(outcomes: List<HistoryProbeKeyOutcome>): HistoryProbeKeyOutcome? {
        if (hasOlder(outcomes)) return null
        return outcomes.firstOrNull { it.result == HistoryProbeKeyResult.ERROR }
    }

    fun formatKeyLine(outcome: HistoryProbeKeyOutcome): String {
        val base = "history-probe key=${outcome.key} result=${outcome.result.label()}"
        val error = outcome.error ?: return base
        return "$base error=${error::class.simpleName}: ${error.message}"
    }

    fun formatDecisionLine(
        endEpochSeconds: Long,
        outcomes: List<HistoryProbeKeyOutcome>,
    ): String {
        val keys = outcomes.joinToString(",") { "${it.key}=${it.result.label()}" }
        val fatal = fatalOutcome(outcomes)
        val decision = when {
            hasOlder(outcomes) -> "continue"
            fatal != null -> "failed:${fatal.key}"
            else -> "exhausted"
        }
        return "history-probe before=$endEpochSeconds keys=[$keys] decision=$decision"
    }

    private fun HistoryProbeKeyResult.label(): String = when (this) {
        HistoryProbeKeyResult.HAS_OLDER -> "has-older"
        HistoryProbeKeyResult.EMPTY -> "empty"
        HistoryProbeKeyResult.UNSUPPORTED -> "unsupported"
        HistoryProbeKeyResult.ERROR -> "error"
    }
}
