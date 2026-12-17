package com.bettermifitness.sync.data.repository
import com.bettermifitness.sync.i18n.L10n


/**
 * Aggregate result of a multi-metric sync pass (each metric fails independently).
 */
data class SyncRunResult(
    val attempted: Int,
    val succeeded: Int,
    val failed: Int,
    val totalRecords: Int,
    val hadRetryableFailure: Boolean,
    val hadAuthFailure: Boolean,
    val errorMessages: List<String>,
    /** Any metric failed with HTTP 429; history backfill backs off on this. */
    val hadRateLimitFailure: Boolean = false,
    /** Largest Retry-After (seconds) seen among rate-limited metrics. */
    val rateLimitRetryAfterSeconds: Long? = null,
    /** Metrics fenced by a mid-run session change; neither success nor failure. */
    val skipped: Int = 0,
    /**
     * The bound session ended mid-run (logout / account switch /
     * same-account re-login). The coordinator maps the whole run to
     * Skipped and stamps no last-sync, whatever already succeeded.
     */
    val sessionChanged: Boolean = false,
    /** Auth failure known to be a dead session, not a transient refresh. */
    val hadDefinitiveAuthFailure: Boolean = false,
) {
    val isFullSuccess: Boolean get() = attempted > 0 && failed == 0
    val isPartialSuccess: Boolean get() = succeeded > 0 && failed > 0
    val isTotalFailure: Boolean get() = attempted > 0 && succeeded == 0 && failed > 0
    val isEmpty: Boolean get() = attempted == 0

    fun summary(): String = when {
        isEmpty -> L10n.text(L10n.outcomeNothingToDo)
        isFullSuccess -> L10n.text(L10n.outcomeSuccessDetail)
        isPartialSuccess ->
            L10n.text(L10n.outcomePartialLabel) +
                errorMessages.firstOrNull()?.let { " — $it" }.orEmpty()
        isTotalFailure ->
            errorMessages.firstOrNull()
                ?: L10n.text(L10n.outcomeCouldNotFinish)
        else -> L10n.text(L10n.outcomeInProgress)
    }

    companion object {
        fun from(
            progress: SyncProgress,
            metricKeys: Collection<String>,
            retryableFlags: List<Boolean>,
            authFailure: Boolean,
            definitiveAuthFailure: Boolean = false,
            rateLimitFailure: Boolean = false,
            rateLimitRetryAfterSeconds: Long? = null,
            sessionChanged: Boolean = false,
        ): SyncRunResult {
            val states = metricKeys.mapNotNull { key -> progress.stateForKey(key) }
            var succeeded = 0
            var failed = 0
            var skipped = 0
            var records = 0
            val errors = mutableListOf<String>()
            for (state in states) {
                when (state) {
                    is SyncState.Success -> {
                        succeeded++
                        records += state.count
                    }
                    is SyncState.Error -> {
                        failed++
                        errors += state.message
                    }
                    is SyncState.Skipped -> skipped++
                    else -> Unit
                }
            }
            return SyncRunResult(
                attempted = succeeded + failed,
                succeeded = succeeded,
                failed = failed,
                totalRecords = records,
                hadRetryableFailure = retryableFlags.any { it },
                hadAuthFailure = authFailure,
                hadDefinitiveAuthFailure = definitiveAuthFailure,
                errorMessages = errors,
                hadRateLimitFailure = rateLimitFailure,
                rateLimitRetryAfterSeconds = rateLimitRetryAfterSeconds,
                skipped = skipped,
                // A fenced metric proves the session changed even if
                // the caller sampled the session before it tripped.
                sessionChanged = sessionChanged || skipped > 0,
            )
        }
    }
}

fun SyncProgress.stateForKey(key: String): SyncState? = when (key) {
    "heart_rate" -> heartRate
    "resting_heart_rate" -> restingHeartRate
    "sleep" -> sleep
    "hrv" -> hrv
    "steps" -> steps
    "distance" -> distance
    "active_calories" -> activeCalories
    "spo2" -> spo2
    "weight" -> weight
    "workouts" -> workouts
    "blood_pressure" -> bloodPressure
    "temperature" -> temperature
    "vo2_max" -> vo2Max
    else -> null
}
