package com.bettermifitness.sync.data.repository

import com.bettermifitness.sync.data.api.MiDirectApi
import com.bettermifitness.sync.diagnostics.AppLog
import com.bettermifitness.sync.diagnostics.LogCategory
import com.bettermifitness.sync.data.parse.MiFitnessParsers
import com.bettermifitness.sync.sync.HistoryProbeDecision
import com.bettermifitness.sync.sync.HistoryProbeKeyOutcome
import com.bettermifitness.sync.sync.HistoryProbeKeyResult
import com.mifitness.miclient.api.MiApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Older-data probe for entire-history backfill, extracted from
 * HealthRepository. [apiProvider] resolves the live session client per
 * fetch (the probe runs outside a sync run, serialized by the
 * coordinator and the repository single-flight guard), and
 * [fetchSemaphore] is the repository's process-global Mi request budget.
 */
internal class HistoryProbe(
    private val apiProvider: () -> MiDirectApi,
    private val fetchSemaphore: Semaphore,
) {
    /**
     * Older-data probe for entire-history backfill. Keys mirror what
     * each enabled metric fetches by time, so a period only counts as
     * the end of history when none of them has anything older. Every
     * key is probed (no early exit) and each outcome plus the final
     * decision is written to the debug log, so one device log capture
     * shows why a backfill stopped or kept going. Keys an account does
     * not support (open sleep, medical) are ignored; a failure on a
     * core key propagates when nothing proved older data exists, so
     * the run stops as failed instead of falsely reporting complete.
     */
    suspend fun hasHistoryDataBefore(
        endEpochSeconds: Long,
        enabled: Set<String>,
    ): Boolean {
        val probes = specs(enabled, endEpochSeconds)
        // Probe keys in parallel; probeKey bounds each request with the fetch
        // semaphore and logs its own outcome, and awaitAll keeps outcomes in
        // probe order so the decision logic below is unchanged.
        val outcomes = coroutineScope {
            probes.map { spec -> async { probeKey(spec) } }.awaitAll()
        }
        AppLog.info(LogCategory.HISTORY,
            HistoryProbeDecision.formatDecisionLine(endEpochSeconds, outcomes),
        )
        HistoryProbeDecision.fatalOutcome(outcomes)?.error?.let { throw it }
        return HistoryProbeDecision.hasOlder(outcomes)
    }

    /** Keys to probe for [enabled], in probe order; fetch lambdas are lazy. */
    internal fun specs(enabled: Set<String>, endEpochSeconds: Long): List<Spec> {
        val fitnessKeys = mutableSetOf<String>()
        if ("steps" in enabled || "distance" in enabled) fitnessKeys += "steps"
        if ("active_calories" in enabled) fitnessKeys += "calories"
        if ("heart_rate" in enabled) fitnessKeys += listOf("heart_rate", "single_heart_rate")
        if ("resting_heart_rate" in enabled) fitnessKeys += "resting_heart_rate"
        if ("sleep" in enabled || "hrv" in enabled) {
            fitnessKeys += listOf("sleep", "watch_night_sleep", "watch_daytime_sleep")
        }
        if ("spo2" in enabled) fitnessKeys += listOf("spo2", "single_spo2")
        if ("weight" in enabled) fitnessKeys += "weight"
        if ("blood_pressure" in enabled) fitnessKeys += "blood_pressure"
        if ("temperature" in enabled) {
            fitnessKeys += listOf("temperature_characteristic", "single_temperature")
        }
        if ("vo2_max" in enabled) fitnessKeys += "vo2_max"

        val probes = mutableListOf<Spec>()
        for (key in fitnessKeys) {
            probes += Spec(key, optional = false) {
                apiProvider().hasFitnessDataBefore(key, endEpochSeconds)
            }
        }
        if ("sleep" in enabled || "hrv" in enabled) {
            probes += Spec(MiFitnessParsers.OPEN_SLEEP_KEY, optional = true) {
                apiProvider().hasFitnessDataBefore(MiFitnessParsers.OPEN_SLEEP_KEY, endEpochSeconds)
            }
        }
        if ("blood_pressure" in enabled) {
            probes += Spec("mc_blood_pressure", optional = true) {
                apiProvider().hasMedicalDataBefore("mc_blood_pressure", endEpochSeconds)
            }
        }
        if ("workouts" in enabled) {
            probes += Spec("sport_records", optional = false) {
                apiProvider().hasSportRecordsBefore(endEpochSeconds)
            }
        }

        return probes
    }

    internal class Spec(
        val key: String,
        val optional: Boolean,
        val fetch: suspend () -> Boolean,
    )

    private suspend fun probeKey(spec: Spec): HistoryProbeKeyOutcome {
        val outcome = try {
            val found = fetchSemaphore.withPermit { spec.fetch() }
            HistoryProbeKeyOutcome(
                key = spec.key,
                result = if (found) {
                    HistoryProbeKeyResult.HAS_OLDER
                } else {
                    HistoryProbeKeyResult.EMPTY
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: MiApiException) {
            // Optional keys an account does not support reject with a
            // non-retryable server error: ignore those. Auth and
            // retryable failures (including 429) stay fatal so the
            // engine can back off or fail instead of completing early.
            if (spec.optional && e !is MiApiException.AuthExpired && !e.isRetryable) {
                HistoryProbeKeyOutcome(
                    spec.key,
                    HistoryProbeKeyResult.UNSUPPORTED,
                    e,
                )
            } else {
                HistoryProbeKeyOutcome(spec.key, HistoryProbeKeyResult.ERROR, e)
            }
        } catch (e: Exception) {
            if (spec.optional) {
                HistoryProbeKeyOutcome(
                    spec.key,
                    HistoryProbeKeyResult.UNSUPPORTED,
                    e,
                )
            } else {
                HistoryProbeKeyOutcome(spec.key, HistoryProbeKeyResult.ERROR, e)
            }
        }
        AppLog.info(LogCategory.HISTORY, HistoryProbeDecision.formatKeyLine(outcome))
        return outcome
    }
}
