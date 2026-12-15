package com.bettermifitness.sync.data.repository

import com.bettermifitness.sync.data.MiSessionManager
import com.bettermifitness.sync.data.SessionRefreshResult
import com.bettermifitness.sync.data.api.HeartRateEntry
import com.bettermifitness.sync.data.api.MiDirectApi
import com.bettermifitness.sync.data.api.WeightUploadResult
import com.bettermifitness.sync.data.api.SleepEntry
import com.bettermifitness.sync.data.api.WeightMeasurement
import com.bettermifitness.sync.data.api.WorkoutSession
import com.bettermifitness.sync.data.parse.MiFitnessParsers
import com.bettermifitness.sync.data.parse.RawFitnessEntry
import com.bettermifitness.sync.data.parse.toRaw
import com.bettermifitness.sync.data.preferences.NoOpSyncedWorkoutStore
import com.bettermifitness.sync.data.preferences.SyncedWorkoutState
import com.bettermifitness.sync.data.preferences.SyncedWorkoutStore
import com.bettermifitness.sync.health.HealthDataNormalizer
import com.bettermifitness.sync.health.HealthStore
import com.bettermifitness.sync.health.HealthTimePolicy
import com.bettermifitness.sync.health.WeightCompositionSync
import com.bettermifitness.sync.health.WeightSyncDirection
import com.bettermifitness.sync.health.WorkoutWritePlanner
import com.bettermifitness.sync.i18n.L10n
import com.mifitness.miclient.api.MiApiException
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout

data class SyncProgress(
    val heartRate: SyncState = SyncState.Idle,
    val restingHeartRate: SyncState = SyncState.Idle,
    val sleep: SyncState = SyncState.Idle,
    val hrv: SyncState = SyncState.Idle,
    val steps: SyncState = SyncState.Idle,
    val distance: SyncState = SyncState.Idle,
    val activeCalories: SyncState = SyncState.Idle,
    val spo2: SyncState = SyncState.Idle,
    val weight: SyncState = SyncState.Idle,
    val workouts: SyncState = SyncState.Idle,
    val bloodPressure: SyncState = SyncState.Idle,
    val temperature: SyncState = SyncState.Idle,
    val vo2Max: SyncState = SyncState.Idle,
)

sealed class SyncState {
    data object Idle : SyncState()
    data object InProgress : SyncState()
    data class Progress(val done: Int, val total: Int) : SyncState()
    data class Success(val count: Int) : SyncState()
    data class Error(val message: String) : SyncState()
}

private fun SyncProgress.withMetric(metric: String, state: SyncState): SyncProgress = when (metric) {
    "heartRate" -> copy(heartRate = state)
    "restingHeartRate" -> copy(restingHeartRate = state)
    "sleep" -> copy(sleep = state)
    "hrv" -> copy(hrv = state)
    "steps" -> copy(steps = state)
    "distance" -> copy(distance = state)
    "activeCalories" -> copy(activeCalories = state)
    "spo2" -> copy(spo2 = state)
    "weight" -> copy(weight = state)
    "workouts" -> copy(workouts = state)
    "bloodPressure" -> copy(bloodPressure = state)
    "temperature" -> copy(temperature = state)
    "vo2Max" -> copy(vo2Max = state)
    else -> this
}

/**
 * Orchestrates Mi fetch → parse → platform health write.
 * Each metric fails independently; one bad metric does not abort the rest.
 * On [MiApiException.AuthExpired], attempts a single passToken refresh for the whole run.
 *
 * Weight and available body-composition values sync bidirectionally, latest-only
 * (sparse weigh-ins); other metrics remain window-based.
 */
class HealthRepository(
    private val session: MiSessionManager,
    private val healthWriter: HealthStore,
    private val syncedWorkouts: SyncedWorkoutStore = NoOpSyncedWorkoutStore,
) : HealthSyncRunner {
    override val syncProgress: StateFlow<SyncProgress>
        field = MutableStateFlow(SyncProgress())
    private var boundApi: MiDirectApi? = null
    private var boundUserId: String? = null
    // Resolve per access so a same-account refresh (which replaces the
    // client) is picked up by retries; on account mismatch keep the
    // captured client rather than falling back to the successor account.
    private val api
        get() = boundUserId?.let { session.apiFor(it) ?: boundApi } ?: session.api

    private var sawAuthFailure = false
    private var lastRefreshUserMessage: String? = null
    private var lastRefreshRetryable: Boolean = false
    private val retryableFailures = mutableListOf<Boolean>()
    private val stateMutex = Mutex()
    private val sharedRefresh = SharedAuthRefresh {
        // Never refresh a successor account on behalf of a bound run.
        if (boundUserId != null && session.activeUserIdOrNull != boundUserId) {
            SessionRefreshResult.NeedsReLogin("Account changed during sync")
        } else {
            session.refreshSessionDetailed()
        }
    }
    // Bound concurrent Mi requests so parallel metrics cannot trigger rate limits.
    private val fetchSemaphore = Semaphore(MAX_CONCURRENT_FETCHES)

    override suspend fun syncAll(
        from: String,
        to: String,
        enabled: Set<String>,
        expectedUserId: String?,
        windowBound: Boolean,
    ): SyncRunResult {
        // Bind every fetch in this run to one account's client,
        // even when the caller did not name the account: an
        // unbound run would read the live client, so a successor
        // sign-in mid-run could redirect fetches to the new
        // account while the mark snapshot still belongs to the
        // old one, and its marks could skip the successor's
        // workouts. Binding both to the account active at start
        // keeps snapshot and data source on the same session.
        val runUserId = expectedUserId ?: session.activeUserIdOrNull
        if (runUserId != null) {
            boundApi = session.apiFor(runUserId)
                ?: return SyncRunResult(0, 0, 0, 0, false, false, emptyList())
            boundUserId = runUserId
        }
        // Bind the synced-workout marks to the account generation
        // before any fetch starts, alongside the account client:
        // if logout commits first and a successor signs in, this
        // run must not capture the new generation and recreate
        // the previous account's marks. A read failure is carried
        // to the workouts metric, which stops before any
        // destructive rewrite; other metrics still run.
        val syncedState = if ("workouts" in enabled) {
            captureSyncedWorkoutState(runUserId)
        } else {
            null
        }
        try {
            return syncAllBound(from, to, enabled, syncedState, windowBound)
        } finally {
            boundApi = null
            boundUserId = null
        }
    }

    private suspend fun syncAllBound(
        from: String,
        to: String,
        enabled: Set<String>,
        syncedState: Result<BoundSyncedWorkoutState>?,
        windowBound: Boolean = false,
    ): SyncRunResult {
        sharedRefresh.reset()
        sawAuthFailure = false
        lastRefreshUserMessage = null
        lastRefreshRetryable = false
        retryableFailures.clear()
        syncProgress.value = SyncProgress()

        supervisorScope {
            val resting = if ("resting_heart_rate" in enabled) {
                async { syncRestingHeartRate(from, to, windowBound) }
            } else null
            // Sleep rows are fetched once and shared with HRV (derived from sleep payloads).
            // SharedFetch caches success (and non-auth failure) but not AuthExpired, so
            // executeWithAuthRetry's post-refresh retry performs a fresh fetch instead of
            // re-awaiting a failed Deferred.
            val sleepRows = if ("sleep" in enabled || "hrv" in enabled) {
                SharedFetch { fetchSemaphore.withPermit { fetchSleepRows(from, to, windowBound) } }
            } else null
            // Steps rows are fetched once and shared with distance (same minute stream).
            val stepsRows = if ("steps" in enabled || "distance" in enabled) {
                async {
                    fetchSemaphore.withPermit { fetchAllByTime("steps", from, to) }
                }
            } else null
            // Workouts parsed once for the steps/distance/calories overlap correction
            // (issue #51): the hourly streams already contain workout-period values.
            // Isolated failure: a fetch error only skips the correction, and the
            // workouts metric still fetches independently below.
            val overlapWorkouts = if ("workouts" in enabled &&
                ("steps" in enabled || "distance" in enabled || "active_calories" in enabled)
            ) {
                async {
                    try {
                        fetchSemaphore.withPermit {
                            MiFitnessParsers.parseWorkouts(api.getSportRecordsByTime(activityFrom(from), to))
                        }
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
            } else null
            // HR rows (continuous plus manual spot checks) fetched once, shared with workouts.
            val hrRows = if ("heart_rate" in enabled || "workouts" in enabled) {
                async {
                    fetchSemaphore.withPermit {
                        try {
                            fetchAllByTime("heart_rate", from, to)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            emptyList()
                        }
                    }
                }
            } else null
            val hrManualRows = if ("heart_rate" in enabled || "workouts" in enabled) {
                async {
                    fetchSemaphore.withPermit {
                        try {
                            fetchAllByTime("single_heart_rate", from, to)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            emptyList()
                        }
                    }
                }
            } else null
            val hrManualLatest = if ("heart_rate" in enabled) {
                async {
                    if (windowBound) {
                        emptyList()
                    } else {
                        try {
                            fetchSemaphore.withPermit {
                                api.getLatest("single_heart_rate", limit = 30)
                            }.result?.dataList.orEmpty()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            emptyList()
                        }
                    }
                }
            } else null
            val heartRate = if ("heart_rate" in enabled) {
                async { syncHeartRate(hrRows!!, hrManualRows!!, hrManualLatest!!) }
            } else null
            val sleep = if ("sleep" in enabled) {
                async { syncSleep(sleepRows!!) }
            } else null
            // HRV is derived from sleep payloads (no separate Mi key); empty = non-capable device.
            val hrv = if ("hrv" in enabled) {
                async { syncHrv(sleepRows!!) }
            } else null
            val steps = if ("steps" in enabled) {
                async { syncSteps(stepsRows!!, overlapWorkouts) }
            } else null
            val distance = if ("distance" in enabled) {
                async { syncDistance(stepsRows!!, overlapWorkouts) }
            } else null
            val calories = if ("active_calories" in enabled) {
                async { syncActiveCalories(from, to, overlapWorkouts) }
            } else null
            val spo2 = if ("spo2" in enabled) {
                async { syncSpO2(from, to, windowBound) }
            } else null
            val weight = if ("weight" in enabled) {
                async { if (windowBound) syncWeightWindow(from, to) else syncWeightBidirectional() }
            } else null
            val workouts = if ("workouts" in enabled) {
                async { syncWorkouts(from, to, hrRows!!, hrManualRows!!, syncedState!!) }
            } else null
            val bloodPressure = if ("blood_pressure" in enabled) {
                async { syncBloodPressure(from, to, windowBound) }
            } else null
            val temperature = if ("temperature" in enabled) {
                async { syncTemperature(from, to, windowBound) }
            } else null
            val vo2Max = if ("vo2_max" in enabled) {
                async { syncVo2Max(from, to, windowBound) }
            } else null
            listOfNotNull(
                resting,
                heartRate,
                sleep,
                hrv,
                steps,
                distance,
                calories,
                spo2,
                weight,
                workouts,
                bloodPressure,
                temperature,
                vo2Max,
            ).forEach { it.await() }
            // No producer awaits here: metric failures are already recorded by
            // runMetric, and re-awaiting a failed producer would throw outside
            // aggregation, masking partial success. supervisorScope still
            // waits for child jobs before returning.
            overlapWorkouts?.await()
            hrRows?.await()
            hrManualRows?.await()
            hrManualLatest?.await()
        }

        return SyncRunResult.from(
            progress = syncProgress.value,
            metricKeys = enabled,
            retryableFlags = retryableFailures.toList(),
            authFailure = sawAuthFailure,
        )
    }

    suspend fun syncRestingHeartRate(from: String, to: String, windowBound: Boolean = false) {
        runMetric("restingHeartRate") {
            // Regular sync uses latest (daily values, sparse). History
            // periods must stay inside their window, so fetch by time.
            val rows = if (windowBound) {
                fetchSemaphore.withPermit { fetchAllByTime("resting_heart_rate", from, to) }
                    .map { it.toRaw() }
            } else {
                val response = fetchSemaphore.withPermit {
                    api.getLatest("resting_heart_rate", limit = 30)
                }
                response.result?.dataList.orEmpty().map { it.toRaw() }
            }
            val samples = MiFitnessParsers.parseRestingHeartRateSamples(rows)
            if (samples.isNotEmpty()) healthWriter.writeRestingHeartRate(samples)
            samples.size
        }
    }

    suspend fun syncHeartRate(from: String, to: String) {
        runMetric("heartRate") {
            // Continuous stream plus manual spot checks (APK ManualHr = single_heart_rate,
            // same HrItem shape, merged in FitnessSummaryConnector.TABLE_HEART_RATE).
            val byTime = fetchAllByTime("heart_rate", from, to).map { it.toRaw() }
            val manualByTime = try {
                fetchAllByTime("single_heart_rate", from, to).map { it.toRaw() }
            } catch (_: Exception) {
                emptyList()
            }
            val manualLatest = try {
                api.getLatest("single_heart_rate", limit = 30).result?.dataList.orEmpty()
                    .map { it.toRaw() }
            } catch (_: Exception) {
                emptyList()
            }
            val samples = MiFitnessParsers.parseHeartRateSamples(byTime + manualByTime + manualLatest)
            if (samples.isNotEmpty()) healthWriter.writeHeartRate(samples)
            samples.size
        }
    }

    private suspend fun syncHeartRate(
        hrRows: kotlinx.coroutines.Deferred<List<HeartRateEntry>>,
        hrManualRows: kotlinx.coroutines.Deferred<List<HeartRateEntry>>,
        hrManualLatest: kotlinx.coroutines.Deferred<List<SleepEntry>>,
    ) {
        runMetric("heartRate") {
            val samples = MiFitnessParsers.parseHeartRateSamples(
                hrRows.await().map { it.toRaw() } +
                    hrManualRows.await().map { it.toRaw() } +
                    hrManualLatest.await().map { it.toRaw() },
            )
            if (samples.isNotEmpty()) healthWriter.writeHeartRate(samples)
            samples.size
        }
    }

    suspend fun syncSleep(from: String, to: String) {
        runMetric("sleep") {
            val sessions = MiFitnessParsers.parseSleepSessions(fetchSleepRows(from, to))
            if (sessions.isNotEmpty()) healthWriter.writeSleep(sessions)
            sessions.size
        }
    }

    private suspend fun syncSleep(
        sleepRows: SharedFetch<List<RawFitnessEntry>>,
    ) {
        runMetric("sleep") {
            val sessions = MiFitnessParsers.parseSleepSessions(sleepRows.get())
            if (sessions.isNotEmpty()) healthWriter.writeSleep(sessions)
            sessions.size
        }
    }

    /**
     * Sleep rows from latest + by-time, merged (issue #62).
     *
     * `getLatest` alone can be dominated by phone-inferred `hlth.gen_*`
     * rows on CN accounts (limit is shared across `sid` streams), crowding
     * out the wearable's staged sessions. Fetching `sleep` by time for the
     * sync window guarantees the wearable rows are present; the parser
     * deduplicates the overlap and drops phone sleep that overlaps a
     * wearable session. Modern segments plus legacy watch reports
     * (APK FitnessPersistKey) still come from latest.
     *
     * The HealthKit-open key (`com.xiaomi.sleep.health`, issue #52) is
     * fetched separately and guarded: Wear OS watches sync sleep only
     * under that key, but accounts without open-platform data may reject
     * or empty it, and that must not fail the whole sleep metric.
     */
    private suspend fun fetchSleepRows(
        from: String,
        to: String,
        windowBound: Boolean = false,
    ): List<RawFitnessEntry> {
        // Latest rows are always recent; history periods skip them so an
        // old period does not rewrite recent sleep and look non-empty.
        val latest = if (windowBound) {
            emptyList()
        } else {
            api.getLatest("sleep,watch_night_sleep,watch_daytime_sleep", limit = 30)
                .result?.dataList.orEmpty().map { it.toRaw() }
        }
        val byTime = fetchAllByTime("sleep", from, to).map { it.toRaw() }
        // Legacy watch keys only came from latest, which history periods
        // skip; fetch them by time so older watch sleep is not missed.
        val watchByTime = if (windowBound) {
            listOf("watch_night_sleep", "watch_daytime_sleep").flatMap { key ->
                try {
                    fetchAllByTime(key, from, to).map { it.toRaw() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }
        } else {
            emptyList()
        }
        // Unsupported-key rejections (non-retryable Server errors) stay
        // suppressed, but transient/auth failures must not masquerade as
        // empty data: if nothing usable was retrieved, propagate so the
        // run reports failure/retry instead of Success(0).
        var openFailure: MiApiException? = null
        suspend fun guardedOpen(block: suspend () -> List<RawFitnessEntry>): List<RawFitnessEntry> =
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: MiApiException) {
                if (e is MiApiException.AuthExpired || e.isRetryable) {
                    // AuthExpired wins over an earlier transient error so
                    // executeWithAuthRetry can refresh the session.
                    if (openFailure == null || e is MiApiException.AuthExpired) {
                        openFailure = e
                    }
                }
                emptyList()
            } catch (_: Exception) {
                emptyList()
            }
        val open = (if (windowBound) {
            emptyList()
        } else {
            guardedOpen {
                api.getLatest(MiFitnessParsers.OPEN_SLEEP_KEY, limit = 30)
                    .result?.dataList.orEmpty().map { it.toRaw() }
            }
        }) + guardedOpen {
            fetchAllByTime(MiFitnessParsers.OPEN_SLEEP_KEY, from, to).map { it.toRaw() }
        }
        val rows = latest + byTime + watchByTime + open
        if (openFailure != null) {
            // Rows alone are not success: a stageless phone session is
            // dropped in normalization, so only suppress the failure when
            // the retrieved data can actually serve sleep or HRV.
            val usable = MiFitnessParsers.parseSleepSessions(rows).any {
                it.stages.isNotEmpty() || it.avgHrvMs != null
            }
            if (!usable) throw openFailure
        }
        return rows
    }

    /**
     * Overnight HRV from sleep JSON (`avg_hrv`). Queries the same merged sleep
     * keys — devices without HRV simply yield 0 samples (success).
     */
    suspend fun syncHrv(from: String, to: String) {
        runMetric("hrv") {
            val samples = MiFitnessParsers.parseHrvSamples(fetchSleepRows(from, to))
            if (samples.isNotEmpty()) healthWriter.writeHrv(samples)
            samples.size
        }
    }

    private suspend fun syncHrv(
        sleepRows: SharedFetch<List<RawFitnessEntry>>,
    ) {
        runMetric("hrv") {
            val samples = MiFitnessParsers.parseHrvSamples(sleepRows.get())
            if (samples.isNotEmpty()) healthWriter.writeHrv(samples)
            samples.size
        }
    }

    suspend fun syncSteps(from: String, to: String) {
        runMetric("steps") {
            val records = MiFitnessParsers.parseHourlySteps(
                fetchAllByTime("steps", from, to).map { it.toRaw() },
            )
            if (records.isNotEmpty()) healthWriter.writeSteps(records)
            records.size
        }
    }

    private suspend fun syncSteps(
        stepsRows: kotlinx.coroutines.Deferred<List<HeartRateEntry>>,
        overlapWorkouts: kotlinx.coroutines.Deferred<List<WorkoutSession>>? = null,
    ) {
        runMetric("steps") {
            val records = MiFitnessParsers.parseHourlySteps(
                stepsRows.await().map { it.toRaw() },
            )
            // Hourly stream already contains workout-period steps; subtract the overlap
            // so Health totals don't double-count the per-workout step records (issue #51).
            val adjusted = HealthDataNormalizer.subtractWorkoutSteps(
                records,
                overlapWorkouts?.await().orEmpty(),
            )
            if (adjusted.isNotEmpty()) healthWriter.writeSteps(adjusted)
            adjusted.size
        }
    }

    suspend fun syncDistance(from: String, to: String) {
        runMetric("distance") {
            // Distance is embedded on the steps minute stream (bridge parity).
            val samples = MiFitnessParsers.parseHourlyDistanceFromSteps(
                fetchAllByTime("steps", from, to).map { it.toRaw() },
            )
            if (samples.isNotEmpty()) healthWriter.writeDistance(samples)
            samples.size
        }
    }

    private suspend fun syncDistance(
        stepsRows: kotlinx.coroutines.Deferred<List<HeartRateEntry>>,
        overlapWorkouts: kotlinx.coroutines.Deferred<List<WorkoutSession>>? = null,
    ) {
        runMetric("distance") {
            // Distance is embedded on the steps minute stream (bridge parity).
            val samples = MiFitnessParsers.parseHourlyDistanceFromSteps(
                stepsRows.await().map { it.toRaw() },
            )
            val adjusted = HealthDataNormalizer.subtractWorkoutDistance(
                samples,
                overlapWorkouts?.await().orEmpty(),
            )
            if (adjusted.isNotEmpty()) healthWriter.writeDistance(adjusted)
            adjusted.size
        }
    }

    private suspend fun syncActiveCalories(
        from: String,
        to: String,
        overlapWorkouts: kotlinx.coroutines.Deferred<List<WorkoutSession>>? = null,
    ) {
        runMetric("activeCalories") {
            val samples = MiFitnessParsers.parseHourlyActiveCalories(
                fetchSemaphore.withPermit { fetchAllByTime("calories", from, to) }
                    .map { it.toRaw() },
            )
            val adjusted = HealthDataNormalizer.subtractWorkoutCalories(
                samples,
                overlapWorkouts?.await().orEmpty(),
            )
            if (adjusted.isNotEmpty()) healthWriter.writeActiveCalories(adjusted)
            adjusted.size
        }
    }

    suspend fun syncSpO2(from: String, to: String, windowBound: Boolean = false) {
        runMetric("spo2") {
            // Continuous stream plus legacy manual spot checks (APK ManualSpo2).
            val byTime = fetchSemaphore.withPermit { fetchAllByTime("spo2", from, to) }
                .map { it.toRaw() }
            val manualByTime = try {
                fetchSemaphore.withPermit { fetchAllByTime("single_spo2", from, to) }
                    .map { it.toRaw() }
            } catch (_: Exception) {
                emptyList()
            }
            val manualLatest = if (windowBound) {
                emptyList()
            } else {
                try {
                    fetchSemaphore.withPermit { api.getLatest("single_spo2", limit = 30) }
                        .result?.dataList.orEmpty().map { it.toRaw() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }
            val samples = MiFitnessParsers.parseSpO2Samples(byTime + manualByTime + manualLatest)
            if (samples.isNotEmpty()) healthWriter.writeSpO2(samples)
            samples.size
        }
    }

    /**
     * History-period weight: every weigh-in inside the window, Mi to
     * Health only. The bidirectional latest-only path stays for regular
     * sync; running it per history period would repeat the same latest
     * measurement and could upload during a backfill.
     */
    private suspend fun syncWeightWindow(from: String, to: String) {
        runMetric("weight") {
            val rows = fetchSemaphore.withPermit { fetchAllByTime("weight", from, to) }
                .map { it.toRaw() }
            val measurements = HealthDataNormalizer.normalizeWeight(
                MiFitnessParsers.parseWeightMeasurements(rows),
            )
            if (measurements.isNotEmpty()) healthWriter.writeWeight(measurements)
            measurements.size
        }
    }

    private suspend fun syncWeightBidirectional() {
        runMetric("weight") {
            val miLatest = getMiLatestWeight()
            val hcLatest = try {
                healthWriter.readLatestWeight()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            when (
                WeightCompositionSync.direction(
                    miLatest,
                    hcLatest,
                    healthWriter.supportedWeightCompositionFields(),
                )
            ) {
                WeightSyncDirection.NONE -> 0
                WeightSyncDirection.MI_TO_HEALTH -> {
                    healthWriter.writeWeight(listOfNotNull(miLatest))
                    1
                }
                WeightSyncDirection.HEALTH_TO_MI -> {
                    val healthMeasurement = hcLatest
                        ?: throw IllegalStateException("Health weight unexpectedly missing")
                    val upload = if (miLatest != null &&
                        WeightCompositionSync.sameMeasurement(miLatest, healthMeasurement)
                    ) {
                        WeightCompositionSync.mergeHealthCompositionIntoMi(miLatest, healthMeasurement)
                    } else {
                        healthMeasurement
                    }
                    when (val result = api.uploadWeight(upload)) {
                        WeightUploadResult.Accepted -> 1
                        is WeightUploadResult.AcceptedWithoutComposition -> {
                            // Weight is stored; surface the composition
                            // drop as a partial failure instead of plain
                            // success. The next sync sees the composition
                            // difference again and retries it.
                            val reason = listOfNotNull(
                                result.rejectionCode?.let { "code $it" },
                                result.rejectionMessage,
                                result.fields.joinToString(", ").takeIf { it.isNotEmpty() },
                            ).joinToString(": ")
                            throw IllegalStateException(
                                L10n.textFmt(L10n.weightCompositionRejected, reason),
                            )
                        }
                        is WeightUploadResult.Rejected ->
                            throw IllegalStateException("Mi weight upload failed")
                    }
                }
            }
        }
    }

    /** Legacy window-based weight (kept for tests); now delegates to bidirectional. */
    suspend fun syncWeight(from: String, to: String) { syncWeightBidirectional() }

    private suspend fun getMiLatestWeight(): WeightMeasurement? {
        // Primary: getLatest (server-side latest regardless of time)
        val latestViaLatest = try {
            val res = fetchSemaphore.withPermit { api.getLatest("weight", limit = 5) }
            val list = MiFitnessParsers.parseWeightMeasurements(res.result?.dataList.orEmpty().map { it.toRaw() })
            HealthDataNormalizer.normalizeWeight(list).maxByOrNull { it.timestamp }
        } catch (_: Exception) { null }
        if (latestViaLatest != null) return latestViaLatest
        // Fallback: broad by-time window (covers legacy / CN quirks)
        return try {
            val nowSec = HealthTimePolicy.nowEpochSeconds()
            val from = "1970-01-01T00:00:00Z"
            val to = Clock.System.now().toString()
            val list = MiFitnessParsers.parseWeightMeasurements(
                fetchSemaphore.withPermit { fetchAllByTime("weight", from, to) }.map { it.toRaw() },
            )
            HealthDataNormalizer.normalizeWeight(list).maxByOrNull { it.timestamp }
        } catch (_: Exception) { null }
    }

    suspend fun syncWorkouts(from: String, to: String) {
        runMetric("workouts") {
            val syncedState = captureSyncedWorkoutState(session.activeUserIdOrNull)
            val parsed = MiFitnessParsers.parseWorkouts(
                api.getSportRecordsByTime(activityFrom(from), to),
            )
            // HR samples in range — attach as series when FDS record is sparse.
            // Include manual spot checks (single_heart_rate) like the main HR sync.
            val hrRaw = try {
                fetchAllByTime("heart_rate", from, to).map { it.toRaw() }
            } catch (_: Exception) {
                emptyList()
            }
            val hrManualRaw = try {
                fetchAllByTime("single_heart_rate", from, to).map { it.toRaw() }
            } catch (_: Exception) {
                emptyList()
            }
            val hrSamples = MiFitnessParsers.parseHeartRateSamples(hrRaw + hrManualRaw)
            processWorkouts(parsed, hrSamples, syncedState)
        }
    }

    private suspend fun syncWorkouts(
        from: String,
        to: String,
        hrRows: kotlinx.coroutines.Deferred<List<HeartRateEntry>>,
        hrManualRows: kotlinx.coroutines.Deferred<List<HeartRateEntry>>,
        syncedState: Result<BoundSyncedWorkoutState>,
    ) {
        runMetric("workouts") {
            val parsed = MiFitnessParsers.parseWorkouts(
                fetchSemaphore.withPermit { api.getSportRecordsByTime(activityFrom(from), to) },
            )
            // Shared HR rows including manual spot checks — attach when FDS is sparse.
            val hrSamples = MiFitnessParsers.parseHeartRateSamples(
                hrRows.await().map { it.toRaw() } + hrManualRows.await().map { it.toRaw() },
            )
            processWorkouts(parsed, hrSamples, syncedState)
        }
    }

    /** Synced-mark snapshot bound to the account it was captured for. */
    private data class BoundSyncedWorkoutState(
        val state: SyncedWorkoutState,
        val userId: String?,
    )

    /**
     * Reads the synced-workout marks with their account generation.
     * Captured before fetching account data, for [userId], so the
     * snapshot and the bound data source belong to the same
     * session. If the active session is not [userId] before or
     * after the read, the snapshot could belong to another
     * account and is rejected. Failures are returned, not
     * thrown, so other metrics still run; the workouts metric
     * rethrows before writing or skipping anything.
     */
    private suspend fun captureSyncedWorkoutState(
        userId: String?,
    ): Result<BoundSyncedWorkoutState> =
        try {
            if (!WorkoutWritePlanner.isMarkSnapshotCurrent(
                    userId,
                    session.activeUserIdOrNull,
                )
            ) {
                throw IllegalStateException("Account changed during sync")
            }
            val state = syncedWorkouts.syncedWorkoutState()
            if (!WorkoutWritePlanner.isMarkSnapshotCurrent(
                    userId,
                    session.activeUserIdOrNull,
                )
            ) {
                throw IllegalStateException("Account changed during sync")
            }
            Result.success(BoundSyncedWorkoutState(state, userId))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }

    /**
     * Enriches and writes only workouts that are new or changed since the
     * last successful write. Unchanged workouts skip FDS downloads and the
     * Health write entirely; rewriting tens of thousands of per-second
     * samples on every sync is what made workout sync look stuck.
     * Returns the number of workouts in range.
     */
    private suspend fun processWorkouts(
        parsed: List<WorkoutSession>,
        hrSamples: List<com.bettermifitness.sync.data.api.HeartRateSample>,
        syncedState: Result<BoundSyncedWorkoutState>,
    ): Int {
        if (parsed.isEmpty()) return 0
        // Marks and generation were captured before fetching: if
        // logout or an account change lands mid-sync, the
        // generation advances and this run's mark writes are
        // rejected instead of recreating the previous account's
        // history. If the read failed, stop before any destructive
        // rewrite: without the marks I cannot invalidate them
        // first, and a failed replacement could leave a stale mark
        // skipping the restore.
        val boundState = syncedState.getOrThrow()
        // The generation check guards mark mutations, not the
        // skip path: re-verify the snapshot still belongs to the
        // active session before letting it suppress an import.
        // A stale snapshot fails the metric; the next sync, bound
        // to the successor, imports without the old marks.
        // Re-read the generation too: logout clears marks and
        // advances it, so a same-account sign-out/sign-in during
        // the fetch makes this snapshot stale even though the
        // user id matches again.
        val currentGeneration = syncedWorkouts.syncedWorkoutState().generation
        if (!WorkoutWritePlanner.isMarkSnapshotCurrent(
                boundState.userId,
                session.activeUserIdOrNull,
                boundState.state.generation,
                currentGeneration,
            )
        ) {
            throw IllegalStateException("Account changed during sync")
        }
        val storedState = boundState.state
        val stored = storedState.entries
        // Destination ids are keyed by start alone; collapse
        // same-start workouts to the batch winner first so a
        // displaced workout is never written or marked synced.
        // Attach cloud HR next: it is part of the fingerprint.
        val withCloud = WorkoutWritePlanner.dedupeByDestination(parsed)
            .map { attachCloudHeartRate(it, hrSamples) }
        val pending = withCloud.filterNot {
            WorkoutWritePlanner.isUnchanged(it, stored)
        }
        if (pending.isEmpty()) return parsed.size

        // Invalidate existing marks for pending workouts before the
        // destructive rewrite: if the replacement write fails after
        // deleting the old records, a stale mark would skip restoring
        // the workout on the next sync.
        val staleIds = pending.map { WorkoutWritePlanner.identity(it) }
            .filter { it in stored }
            .toSet()
        if (staleIds.isNotEmpty()) {
            syncedWorkouts.removeSyncedWorkouts(staleIds, storedState.generation)
        }

        val enriched = enrichWorkouts(pending, hrSamples)
        val failures = mutableListOf<Exception>()
        enriched.forEachIndexed { index, enrichment ->
            val session = enrichment.session
            setState("workouts", SyncState.Progress(index, enriched.size))
            // Capture before the write: writers normalize (clamp) at
            // write start, so checking the clock afterward could mark
            // a shortened interval once time catches up during a long
            // write.
            val writeStartedSec = HealthTimePolicy.nowEpochSeconds()
            try {
                val writeComplete = withTimeout(WORKOUT_WRITE_TIMEOUT_MS) {
                    healthWriter.writeWorkouts(listOf(session))
                }
                // Only mark after a complete write, only when
                // enrichment got the detail a later sync could still
                // add, and only when normalization did not clamp the
                // interval to a shortened copy. A partial write
                // (route failed transiently) stays unmarked so the
                // next sync retries the missing part.
                if (enrichment.complete && writeComplete &&
                    !WorkoutWritePlanner.isTimeClamped(session, writeStartedSec)
                ) {
                    // Persist each confirmed mark before the next
                    // write: cancelling during a later workout
                    // must not lose marks for workouts Health
                    // already confirmed.
                    try {
                        syncedWorkouts.markWorkoutsSynced(
                            mapOf(
                                WorkoutWritePlanner.identity(session) to
                                    WorkoutWritePlanner.entryFor(pending[index], session),
                            ),
                            storedState.generation,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Marks are an optimization; failing to
                        // persist one only means the next sync
                        // rewrites this workout.
                    }
                }
                if (!writeComplete) {
                    // Partial write: core workout saved, part of it
                    // (route, recover HR, or a confirmed replacement)
                    // did not land. Stay unmarked for retry, and
                    // report the run as a partial failure instead
                    // of success. Remaining workouts still run and
                    // successful marks flush below before throwing.
                    failures += IllegalStateException(
                        "Workout write incomplete; will retry on next sync",
                    )
                }
            } catch (e: TimeoutCancellationException) {
                failures += IllegalStateException(
                    "Workout write timed out after " +
                        "${WORKOUT_WRITE_TIMEOUT_MS / 1000}s",
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures += e
            }
        }
        setState("workouts", SyncState.Progress(enriched.size, enriched.size))
        if (failures.isNotEmpty()) {
            throw IllegalStateException(
                "${failures.size} of ${enriched.size} workout writes failed: " +
                    (failures.first().message ?: "unknown error"),
            )
        }
        return parsed.size
    }

    /**
     * FDS GPS/record/recover + cloud HR overlap. Failures leave partial detail so summary still syncs.
     * One shared FDS client per sync (engine/TLS setup once, not per workout).
     */
    private suspend fun enrichWorkouts(
        sessions: List<WorkoutSession>,
        hrSamples: List<com.bettermifitness.sync.data.api.HeartRateSample>,
    ): List<MiDirectApi.WorkoutEnrichment> {
        if (sessions.isEmpty()) return emptyList()
        val fds = com.mifitness.miclient.fds.FdsClient(api.dataClient())
        try {
            return sessions.map { session ->
                enrichOneWorkout(session, hrSamples, fds)
            }
        } finally {
            fds.close()
        }
    }

    private fun attachCloudHeartRate(
        session: WorkoutSession,
        hrSamples: List<com.bettermifitness.sync.data.api.HeartRateSample>,
    ): WorkoutSession {
        val fromCloud = MiFitnessParsers.heartRateInWindow(
            hrSamples,
            session.startTime,
            session.endTime,
        )
        return if (fromCloud.size > session.heartRateSeries.size) {
            session.copy(heartRateSeries = fromCloud)
        } else {
            session
        }
    }

    private suspend fun enrichOneWorkout(
        session: WorkoutSession,
        hrSamples: List<com.bettermifitness.sync.data.api.HeartRateSample>,
        fds: com.mifitness.miclient.fds.FdsClient,
    ): MiDirectApi.WorkoutEnrichment {
        var out = session
        // Cloud HR overlapping the workout window
        val fromCloud = MiFitnessParsers.heartRateInWindow(
            hrSamples,
            session.startTime,
            session.endTime,
        )
        if (fromCloud.size > out.heartRateSeries.size) {
            out = out.copy(heartRateSeries = fromCloud)
        }
        // FDS GPS + record + recover. A failure here keeps the workout
        // unmarked so the next sync retries enrichment.
        var complete = true
        if (!session.gpsDeviceSid.isNullOrBlank()) {
            try {
                val enrichment = api.enrichWorkoutDetails(out, fds, closeFds = false)
                out = enrichment.session
                complete = enrichment.complete
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                complete = false
            }
        }
        // Prefer denser HR after FDS
        if (fromCloud.size > out.heartRateSeries.size) {
            out = out.copy(heartRateSeries = fromCloud)
        }
        return MiDirectApi.WorkoutEnrichment(out, complete)
    }

    suspend fun syncBloodPressure(from: String, to: String, windowBound: Boolean = false) {
        runMetric("bloodPressure") {
            // Fitness key plus medical key (APK BloodPressureBiz merges both; medical rows
            // live behind get_medical_data_by_time / get_latest_medical_data, same
            // BloodPressureItem shape). Medical endpoints may 404 for regions/users
            // without medical data — fall back to fitness-only.
            val fitness = fetchSemaphore.withPermit { fetchAllByTime("blood_pressure", from, to) }
                .map { it.toRaw() }
            val medicalByTime = try {
                fetchSemaphore.withPermit { fetchAllMedicalByTime("mc_blood_pressure", from, to) }
                    .map { it.toRaw() }
            } catch (_: Exception) {
                emptyList()
            }
            val medicalLatest = if (windowBound) {
                emptyList()
            } else {
                try {
                    fetchSemaphore.withPermit {
                        api.getLatestMedical("mc_blood_pressure", limit = 30)
                    }.result?.dataList.orEmpty().map { it.toRaw() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }
            val samples = MiFitnessParsers.parseBloodPressureSamples(fitness + medicalByTime + medicalLatest)
            if (samples.isNotEmpty()) healthWriter.writeBloodPressure(samples)
            samples.size
        }
    }

    suspend fun syncTemperature(from: String, to: String, windowBound: Boolean = false) {
        runMetric("temperature") {
            // Prefer by-time series; also merge manual single_temperature latest if present.
            val byTime = fetchSemaphore.withPermit {
                fetchAllByTime("temperature_characteristic", from, to)
            }.map { it.toRaw() }
            // Manual spot checks by time in history windows (latest
            // would only return recent rows and miss older ones).
            val manual: List<RawFitnessEntry> = try {
                fetchSemaphore.withPermit {
                    if (windowBound) {
                        fetchAllByTime("single_temperature", from, to).map { it.toRaw() }
                    } else {
                        api.getLatest("single_temperature", limit = 30)
                            .result?.dataList.orEmpty().map { it.toRaw() }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            val samples = MiFitnessParsers.parseTemperatureSamples(byTime + manual)
            if (samples.isNotEmpty()) healthWriter.writeTemperature(samples)
            samples.size
        }
    }

    suspend fun syncVo2Max(from: String, to: String, windowBound: Boolean = false) {
        runMetric("vo2Max") {
            val byTime = fetchSemaphore.withPermit {
                fetchAllByTime("vo2_max", from, to)
            }.map { it.toRaw() }
            val latest = if (windowBound) {
                emptyList()
            } else {
                try {
                    fetchSemaphore.withPermit {
                        api.getLatest("vo2_max", limit = 30)
                    }.result?.dataList.orEmpty().map { it.toRaw() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }
            val samples = MiFitnessParsers.parseVo2MaxSamples(byTime + latest)
            if (samples.isNotEmpty()) healthWriter.writeVo2Max(samples)
            samples.size
        }
    }

    override fun resetProgress() {
        syncProgress.value = SyncProgress()
    }

    private suspend fun fetchAllByTime(
        key: String,
        from: String,
        to: String,
    ): List<HeartRateEntry> {
        // Fetch the complete oldest hour before replacing legacy hourly activity records.
        val activity = key == "steps" || key == "calories"
        val queryFrom = if (activity) activityFrom(from) else from
        val all = mutableListOf<HeartRateEntry>()
        var next: String? = null
        // No page cap, same as the official app: follow next_key until
        // the server says there is no more. A repeated cursor stops the
        // loop so a misbehaving server cannot spin forever; activity
        // data treats that as incomplete instead of silently truncating.
        while (true) {
            val res = api.getDataByTime(key, queryFrom, to, next).result
            if (res == null) {
                check(!activity) { "Missing $key data page" }
                return all
            }
            all += res.dataList
            if (!res.hasMore) return all
            if (res.nextKey.isNullOrEmpty() || res.nextKey == next) {
                check(!activity) { "Missing $key page cursor" }
                return all
            }
            next = res.nextKey
        }
    }

    private fun activityFrom(from: String): String {
        val start = Instant.parse(from).epochSeconds
        return Instant.fromEpochSeconds(start - start.mod(3600L)).toString()
    }

    private suspend fun fetchAllMedicalByTime(
        key: String,
        from: String,
        to: String,
    ): List<HeartRateEntry> {
        val all = mutableListOf<HeartRateEntry>()
        var next: String? = null
        while (true) {
            val res = api.getMedicalDataByTime(key, from, to, next).result ?: break
            all += res.dataList
            if (!res.hasMore || res.nextKey.isNullOrEmpty() || res.nextKey == next) break
            next = res.nextKey
        }
        return all
    }

    /**
     * Older-data probe for entire-history backfill. Keys mirror what
     * each enabled metric fetches by time, so a period only counts as
     * the end of history when none of them has anything older. Keys an
     * account does not support (open sleep, medical) are ignored; a
     * failure on a core key propagates so the run stops as failed
     * instead of falsely reporting history complete.
     */
    override suspend fun hasHistoryDataBefore(
        endEpochSeconds: Long,
        enabled: Set<String>,
    ): Boolean {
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

        for (key in fitnessKeys) {
            val found = fetchSemaphore.withPermit {
                api.hasFitnessDataBefore(key, endEpochSeconds)
            }
            if (found) return true
        }
        if ("sleep" in enabled || "hrv" in enabled) {
            val found = try {
                fetchSemaphore.withPermit {
                    api.hasFitnessDataBefore(MiFitnessParsers.OPEN_SLEEP_KEY, endEpochSeconds)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: MiApiException) {
                if (e is MiApiException.AuthExpired || e.isRetryable) throw e
                false
            } catch (_: Exception) {
                false
            }
            if (found) return true
        }
        if ("blood_pressure" in enabled) {
            val found = try {
                fetchSemaphore.withPermit {
                    api.hasMedicalDataBefore("mc_blood_pressure", endEpochSeconds)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: MiApiException) {
                if (e is MiApiException.AuthExpired || e.isRetryable) throw e
                false
            } catch (_: Exception) {
                false
            }
            if (found) return true
        }
        if ("workouts" in enabled) {
            val found = fetchSemaphore.withPermit {
                api.hasSportRecordsBefore(endEpochSeconds)
            }
            if (found) return true
        }
        return false
    }

    private suspend fun runMetric(metric: String, block: suspend () -> Int) {
        setState(metric, SyncState.InProgress)
        try {
            setState(metric, SyncState.Success(executeWithAuthRetry(block)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            recordFailure(e)
            setState(metric, SyncState.Error(friendlyMessage(e)))
        }
    }

    /**
     * Runs [block], healing an expired session once per sync run.
     *
     * Every metric that observes [MiApiException.AuthExpired] joins the same shared
     * refresh: on success each of them retries once against the renewed session instead
     * of only the first failure recovering while the rest report auth errors.
     */
    private suspend fun executeWithAuthRetry(block: suspend () -> Int): Int {
        return try {
            block()
        } catch (e: MiApiException.AuthExpired) {
            // Do not mark sawAuthFailure yet: if refresh succeeds and the
            // retry fails for a retryable reason, the run must stay
            // retryable. recordFailure marks terminal auth failures.
            when (val refresh = sharedRefresh.refreshOnce()) {
                SessionRefreshResult.Success -> {
                    stateMutex.withLock {
                        lastRefreshUserMessage = null
                        lastRefreshRetryable = false
                    }
                    return block()
                }
                else -> {
                    noteRefreshOutcome(refresh)
                    throw e
                }
            }
        }
    }

    private suspend fun noteRefreshOutcome(refresh: SessionRefreshResult) {
        val message = if (refresh is SessionRefreshResult.NeedsVerification) {
            // Include verification URL so UI can open Xiaomi WebView directly,
            // matching Mi Fitness behavior where 70016 shows “Verify” link.
            val url = refresh.notificationUrl?.takeIf { it.isNotBlank() }
            if (url != null) "${refresh.reason} — Verify at: $url" else refresh.userMessage
        } else {
            refresh.userMessage
        }
        val retryable = refresh is SessionRefreshResult.TransientFailure
        stateMutex.withLock {
            lastRefreshUserMessage = message
            lastRefreshRetryable = retryable
        }
    }

    private suspend fun recordFailure(e: Exception) {
        stateMutex.withLock {
            when (e) {
                is MiApiException.AuthExpired -> {
                    sawAuthFailure = true
                    retryableFailures += lastRefreshRetryable
                }
                is MiApiException -> retryableFailures += e.isRetryable
                else -> retryableFailures += true
            }
        }
    }

    private fun friendlyMessage(e: Exception): String {
        return when (e) {
            is MiApiException.AuthExpired ->
                lastRefreshUserMessage
                    ?: e.message?.takeIf { it.isNotBlank() }
                    ?: "Session expired — sign in again"
            is MiApiException.Network ->
                e.message?.takeIf { it.isNotBlank() } ?: "Network error"
            is MiApiException.RateLimited ->
                "Mi cloud rate limited — try again later"
            is MiApiException.Server ->
                e.message?.takeIf { it.isNotBlank() } ?: "Mi cloud error (${e.httpOrBusinessCode})"
            is MiApiException.Unexpected ->
                e.message?.takeIf { it.isNotBlank() } ?: "Unexpected Mi API error"
            else -> e.message ?: e::class.simpleName ?: "Unknown error"
        }
    }

    private suspend fun setState(metric: String, state: SyncState) {
        stateMutex.withLock {
            syncProgress.value = syncProgress.value.withMetric(metric, state)
        }
    }

    companion object {
        /** Max concurrent Mi cloud requests during parallel sync (rate-limit safety). */
        const val MAX_CONCURRENT_FETCHES = 3
        private const val WORKOUT_WRITE_TIMEOUT_MS = 180_000L
    }
}

/**
 * Fetch-once sharing between metrics (sleep/HRV) with auth-retry semantics.
 *
 * A successful result is cached and shared. A non-auth failure is cached too,
 * so the second metric reports the same recorded failure without a duplicate
 * request. [MiApiException.AuthExpired] is deliberately not cached: after
 * `executeWithAuthRetry` refreshes the session, the retry must fetch again
 * rather than observe the pre-refresh failure.
 */
private class SharedFetch<T>(private val fetch: suspend () -> T) {
    private val mutex = Mutex()
    private var cached: T? = null
    private var failure: Exception? = null

    suspend fun get(): T = mutex.withLock {
        cached?.let { return it }
        failure?.let { throw it }
        try {
            fetch().also { cached = it }
        } catch (e: MiApiException.AuthExpired) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e
            throw e
        }
    }
}
