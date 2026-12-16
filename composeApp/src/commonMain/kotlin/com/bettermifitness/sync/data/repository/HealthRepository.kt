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
import com.bettermifitness.sync.data.localstore.CloudIngestor
import com.bettermifitness.sync.data.localstore.DestinationState
import com.bettermifitness.sync.data.localstore.HealthDestinationWriter
import com.bettermifitness.sync.data.localstore.CloudRecordMapper
import com.bettermifitness.sync.data.localstore.LocalHealthRecord
import com.bettermifitness.sync.data.localstore.LocalHealthRecordStore
import com.bettermifitness.sync.data.localstore.LocalStoreLog
import com.bettermifitness.sync.data.localstore.SyncRun
import com.bettermifitness.sync.data.parse.toRaw
import com.bettermifitness.sync.data.preferences.NoOpSyncedWorkoutStore
import com.bettermifitness.sync.data.preferences.SyncedWorkoutState
import com.bettermifitness.sync.data.preferences.SyncedWorkoutStore
import com.bettermifitness.sync.health.HealthDataNormalizer
import com.bettermifitness.sync.health.HealthWeightReader
import com.bettermifitness.sync.health.HealthTimePolicy
import com.bettermifitness.sync.health.WeightCompositionSync
import com.bettermifitness.sync.health.WeightSyncDirection
import com.bettermifitness.sync.health.WorkoutWritePlanner
import com.bettermifitness.sync.i18n.L10n
import com.bettermifitness.sync.sync.SyncMethod
import com.bettermifitness.sync.sync.HistoryProbeDecision
import com.bettermifitness.sync.sync.HistoryProbeKeyOutcome
import com.bettermifitness.sync.sync.HistoryProbeKeyResult
import com.mifitness.miclient.api.MiApiException
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/**
 * Orchestrates Mi fetch → parse → local-store ingest → platform health write.
 * Each metric fails independently; one bad metric does not abort the rest.
 * On [MiApiException.AuthExpired], attempts a single passToken refresh for the whole run.
 *
 * Local-store cutover (PR B): parsed records are upserted into the local
 * store and Health is written only from the store by the destination
 * writer, so a failed Health write retries from the store on a later
 * sync without refetching. Per-metric counts are compared in the debug
 * log (fetched vs inserted/duplicate/corrected vs Health written).
 *
 * Weight and available body-composition values sync bidirectionally, latest-only
 * (sparse weigh-ins); other metrics remain window-based.
 */
class HealthRepository(
    private val session: MiSessionManager,
    private val healthWeightReader: HealthWeightReader,
    private val syncedWorkouts: SyncedWorkoutStore = NoOpSyncedWorkoutStore,
    private val localStore: LocalHealthRecordStore,
    private val ingestor: CloudIngestor,
    private val destinationWriter: HealthDestinationWriter,
) : HealthSyncRunner {
    override val syncProgress: StateFlow<SyncProgress>
        field = MutableStateFlow(SyncProgress())
    // Serializes syncProgress updates from parallel metrics.
    private val progressMutex = Mutex()

    // Bound concurrent Mi requests so parallel metrics cannot trigger rate
    // limits. Process-global on purpose: the cap is about the Mi account's
    // request rate, so every run (and the history probe) shares one budget
    // instead of each run getting its own.
    private val fetchSemaphore = Semaphore(MAX_CONCURRENT_FETCHES)

    private fun newRunId(): String =
        "run-" + HealthTimePolicy.nowEpochSeconds() + "-" +
            kotlin.random.Random.nextLong().toULong().toString(16)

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
        val boundApi = if (runUserId != null) {
            session.apiFor(runUserId)
                ?: return SyncRunResult(0, 0, 0, 0, false, false, emptyList())
        } else {
            null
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
        // Fresh per-run state, created only after binding and the mark
        // capture above: the early return for a missing client and a
        // capture cancellation both leave progress untouched, exactly
        // as the old hand-reset fields did. The refresh closure captures
        // runUserId by value, so it can never refresh a successor
        // account on behalf of this bound run.
        val run = SyncRunState(
            boundUserId = runUserId,
            boundApi = boundApi,
            resolveApi = {
                runUserId?.let { session.apiFor(it) ?: boundApi } ?: session.api
            },
            sharedRefresh = SharedAuthRefresh {
                if (runUserId != null && session.activeUserIdOrNull != runUserId) {
                    SessionRefreshResult.NeedsReLogin("Account changed during sync")
                } else {
                    session.refreshSessionDetailed()
                }
            },
        )
        return syncAllBound(run, from, to, enabled, syncedState, windowBound)
    }

    private suspend fun syncAllBound(
        run: SyncRunState,
        from: String,
        to: String,
        enabled: Set<String>,
        syncedState: Result<BoundSyncedWorkoutState>?,
        windowBound: Boolean = false,
    ): SyncRunResult {
        val accountId = run.boundUserId ?: session.activeUserIdOrNull
        val context = accountId?.let {
            RunLogContext(newRunId(), it, HealthTimePolicy.nowEpochSeconds())
        }
        run.logContext = context
        if (context != null) {
            try {
                localStore.startSyncRun(
                    SyncRun(
                        id = context.id,
                        accountId = context.accountId,
                        method = SyncMethod.MI_CLOUD,
                        startedAtSeconds = context.startedAtSeconds,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LocalStoreLog.warn("sync-run start failed: ${e.message}")
            }
        }
        try {
            return syncAllBoundInner(run, from, to, enabled, syncedState, context, windowBound)
        } finally {
            run.logContext = null
        }
    }

    private fun needsOverlapCorrection(enabled: Set<String>): Boolean =
        "steps" in enabled || "distance" in enabled || "active_calories" in enabled

    private suspend fun SharedFetch<List<WorkoutSession>>.getOrEmpty(): List<WorkoutSession> =
        try {
            get()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }

    private suspend fun syncAllBoundInner(
        run: SyncRunState,
        from: String,
        to: String,
        enabled: Set<String>,
        syncedState: Result<BoundSyncedWorkoutState>?,
        context: RunLogContext?,
        windowBound: Boolean = false,
    ): SyncRunResult {
        // Failure/refresh state is fresh with the run; only the shared
        // progress observable resets here, after binding and capture.
        syncProgress.value = SyncProgress()

        supervisorScope {
            val resting = if ("resting_heart_rate" in enabled) {
                async { syncRestingHeartRate(run, from, to, windowBound) }
            } else null
            // Sleep rows are fetched once and shared with HRV (derived from sleep payloads).
            // SharedFetch caches success (and non-auth failure) but not AuthExpired, so
            // executeWithAuthRetry's post-refresh retry performs a fresh fetch instead of
            // re-awaiting a failed Deferred.
            val sleepRows = if ("sleep" in enabled || "hrv" in enabled) {
                SharedFetch { fetchSemaphore.withPermit { fetchSleepRows(run, from, to, windowBound) } }
            } else null
            // Steps rows are fetched once and shared with distance (same minute stream).
            val stepsRows = if ("steps" in enabled || "distance" in enabled) {
                async {
                    fetchSemaphore.withPermit { fetchAllByTime(run, "steps", from, to) }
                }
            } else null
            // Sport records fetched once, shared by the steps/distance/calories
            // overlap correction (issue #51: the hourly streams already contain
            // workout-period values) and the workouts metric. SharedFetch keeps
            // AuthExpired uncached so the workouts metric's auth retry refetches
            // after a session refresh instead of observing the stale failure.
            val sportWorkouts = if ("workouts" in enabled) {
                SharedFetch {
                    fetchSemaphore.withPermit {
                        MiFitnessParsers.parseWorkouts(run.api.getSportRecordsByTime(activityFrom(from), to))
                    }
                }
            } else null
            // Isolated failure: a fetch error only skips the correction; the
            // workouts metric still observes (and reports) the same failure.
            val overlapWorkouts = if (sportWorkouts != null && needsOverlapCorrection(enabled)) {
                async { sportWorkouts.getOrEmpty() }
            } else null
            // HR rows (continuous plus manual spot checks) fetched once, shared with workouts.
            val hrRows = if ("heart_rate" in enabled || "workouts" in enabled) {
                async {
                    fetchSemaphore.withPermit {
                        try {
                            fetchAllByTime(run, "heart_rate", from, to)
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
                            fetchAllByTime(run, "single_heart_rate", from, to)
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
                                run.api.getLatest("single_heart_rate", limit = 30)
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
                async { syncHeartRate(run, hrRows!!, hrManualRows!!, hrManualLatest!!) }
            } else null
            val sleep = if ("sleep" in enabled) {
                async { syncSleep(run, sleepRows!!) }
            } else null
            // HRV is derived from sleep payloads (no separate Mi key); empty = non-capable device.
            val hrv = if ("hrv" in enabled) {
                async { syncHrv(run, sleepRows!!) }
            } else null
            val steps = if ("steps" in enabled) {
                async { syncSteps(run, stepsRows!!, overlapWorkouts) }
            } else null
            val distance = if ("distance" in enabled) {
                async { syncDistance(run, stepsRows!!, overlapWorkouts) }
            } else null
            val calories = if ("active_calories" in enabled) {
                async { syncActiveCalories(run, from, to, overlapWorkouts) }
            } else null
            val spo2 = if ("spo2" in enabled) {
                async { syncSpO2(run, from, to, windowBound) }
            } else null
            val weight = if ("weight" in enabled) {
                async { if (windowBound) syncWeightWindow(run, from, to) else syncWeightBidirectional(run) }
            } else null
            val workouts = if ("workouts" in enabled) {
                async { syncWorkouts(run, sportWorkouts!!, hrRows!!, hrManualRows!!, syncedState!!) }
            } else null
            val bloodPressure = if ("blood_pressure" in enabled) {
                async { syncBloodPressure(run, from, to, windowBound) }
            } else null
            val temperature = if ("temperature" in enabled) {
                async { syncTemperature(run, from, to, windowBound) }
            } else null
            val vo2Max = if ("vo2_max" in enabled) {
                async { syncVo2Max(run, from, to, windowBound) }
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

        // Retry pending Health writes for metrics whose fetch failed:
        // the records are already in the store, so no refetch is needed
        // to land them. Workouts are excluded here; their per-workout
        // timeout and progress belong to the workouts metric itself.
        if (context != null) {
            for (key in enabled) {
                if (key == CloudRecordMapper.METRIC_WORKOUTS) continue
                val state = syncProgress.value.stateForKey(key)
                if (state !is SyncState.Error) continue
                try {
                    val retry = destinationWriter.writePending(
                        accountId = context.accountId,
                        familyMetrics = CloudRecordMapper.familyMetrics(key),
                    )
                    if (retry.written > 0 || retry.failed > 0) {
                        context.mutex.withLock {
                            context.written += retry.written
                            context.failed += retry.failed
                        }
                        LocalStoreLog.info(
                            "destination-retry metric=$key written=${retry.written} " +
                                "failed=${retry.failed}",
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LocalStoreLog.warn("destination-retry metric=$key error=${e.message}")
                }
            }
        }

        val failures = run.failures.snapshot()
        val result = SyncRunResult.from(
            progress = syncProgress.value,
            metricKeys = enabled,
            retryableFlags = failures.retryableFlags,
            authFailure = failures.authFailure,
            rateLimitFailure = failures.rateLimitFailure,
            rateLimitRetryAfterSeconds = failures.rateLimitRetryAfterSeconds,
        )
        if (context != null) {
            try {
                localStore.finishSyncRun(
                    SyncRun(
                        id = context.id,
                        accountId = context.accountId,
                        method = SyncMethod.MI_CLOUD,
                        startedAtSeconds = context.startedAtSeconds,
                        finishedAtSeconds = HealthTimePolicy.nowEpochSeconds(),
                        insertedCount = context.inserted,
                        duplicateCount = context.duplicates,
                        correctedCount = context.corrected,
                        writtenCount = context.written,
                        failedCount = context.failed,
                        error = result.errorMessages.firstOrNull(),
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LocalStoreLog.warn("sync-run finish failed: ${e.message}")
            }
            LocalStoreLog.info(
                "sync-run id=${context.id} inserted=${context.inserted} " +
                    "duplicate=${context.duplicates} corrected=${context.corrected} " +
                    "written=${context.written} failed=${context.failed}",
            )
        }
        return result
    }

    /**
     * Ingest one metric into the local store, then write Health from the
     * store via the destination writer. Pending records from earlier
     * failed writes ride along, so they retry without refetching. A
     * destination failure fails the metric and leaves the records
     * FAILED in the store for the next sync.
     */
    private suspend fun ingestAndDestinationWrite(
        run: SyncRunState,
        metricKey: String,
        fetchedCount: Int,
        records: List<LocalHealthRecord>,
    ) {
        val accountId = run.boundUserId ?: session.activeUserIdOrNull
            ?: throw IllegalStateException("Not logged in — call activate() first")
        val context = run.logContext?.takeIf { it.accountId == accountId }
        val runId = context?.id ?: newRunId()
        val startedAt = HealthTimePolicy.nowEpochSeconds()
        if (context == null) {
            localStore.startSyncRun(
                SyncRun(runId, accountId, SyncMethod.MI_CLOUD, startedAt),
            )
        }
        var inserted = 0
        var duplicates = 0
        var corrected = 0
        var written = 0
        var failed = 0
        var error: String? = null
        try {
            val result = ingestor.ingest(
                accountId = accountId,
                metricKey = metricKey,
                fetchedCount = fetchedCount,
                records = records.map { it.copy(ingestRunId = runId) },
            )
            inserted = result.inserted
            duplicates = result.duplicatesSkipped
            corrected = result.corrected
            val destination = destinationWriter.writePending(
                accountId = accountId,
                familyMetrics = CloudRecordMapper.familyMetrics(metricKey),
            )
            written = destination.written
            failed = destination.failed
            LocalStoreLog.info(
                "destination metric=$metricKey mapped=${records.size} " +
                    "healthWritten=$written healthFailed=$failed",
            )
            if (destination.failed > 0) {
                throw IllegalStateException(
                    destination.firstError ?: "Health write failed for $metricKey",
                )
            }
        } catch (e: CancellationException) {
            error = e.message
            throw e
        } catch (e: Exception) {
            if (failed == 0 && written == 0) failed = records.size
            error = e.message
            LocalStoreLog.warn(
                "destination metric=$metricKey mapped=${records.size} " +
                    "healthWritten=$written healthFailed=$failed error=${e.message}",
            )
            throw e
        } finally {
            recordRunCounts(
                context, runId, accountId, startedAt,
                inserted, duplicates, corrected, written, failed, error,
            )
        }
    }

    private suspend fun recordRunCounts(
        context: RunLogContext?,
        runId: String,
        accountId: String,
        startedAtSeconds: Long,
        inserted: Int,
        duplicates: Int,
        corrected: Int,
        written: Int,
        failed: Int,
        error: String?,
    ) {
        if (context != null) {
            context.mutex.withLock {
                context.inserted += inserted
                context.duplicates += duplicates
                context.corrected += corrected
                context.written += written
                context.failed += failed
            }
        } else {
            try {
                localStore.finishSyncRun(
                    SyncRun(
                        id = runId,
                        accountId = accountId,
                        method = SyncMethod.MI_CLOUD,
                        startedAtSeconds = startedAtSeconds,
                        finishedAtSeconds = HealthTimePolicy.nowEpochSeconds(),
                        insertedCount = inserted,
                        duplicateCount = duplicates,
                        correctedCount = corrected,
                        writtenCount = written,
                        failedCount = failed,
                        error = error,
                    ),
                )
            } catch (_: Exception) {
                // The metric outcome is authoritative.
            }
        }
    }

    private fun observedAt(): Long = HealthTimePolicy.nowEpochSeconds()

    private suspend fun syncRestingHeartRate(run: SyncRunState, from: String, to: String, windowBound: Boolean = false) {
        runMetric(run, "restingHeartRate") {
            // Regular sync uses latest (daily values, sparse). History
            // periods must stay inside their window, so fetch by time.
            // Either way records ingest into the local store and Health
            // is written from the store, never directly.
            val rows = if (windowBound) {
                fetchSemaphore.withPermit { fetchAllByTime(run, "resting_heart_rate", from, to) }
                    .map { it.toRaw() }
            } else {
                val response = fetchSemaphore.withPermit {
                    run.api.getLatest("resting_heart_rate", limit = 30)
                }
                response.result?.dataList.orEmpty().map { it.toRaw() }
            }
            val samples = MiFitnessParsers.parseRestingHeartRateSamples(rows)
            ingestAndDestinationWrite(run,
                CloudRecordMapper.METRIC_RESTING_HEART_RATE,
                samples.size,
                CloudRecordMapper.restingHeartRate(samples, observedAt(), null),
            )
            samples.size
        }
    }
    private suspend fun syncHeartRate(
        run: SyncRunState,
        hrRows: kotlinx.coroutines.Deferred<List<HeartRateEntry>>,
        hrManualRows: kotlinx.coroutines.Deferred<List<HeartRateEntry>>,
        hrManualLatest: kotlinx.coroutines.Deferred<List<SleepEntry>>,
    ) {
        runMetric(run, "heartRate") {
            val samples = MiFitnessParsers.parseHeartRateSamples(
                hrRows.await().map { it.toRaw() } +
                    hrManualRows.await().map { it.toRaw() } +
                    hrManualLatest.await().map { it.toRaw() },
            )
            ingestAndDestinationWrite(run,
                CloudRecordMapper.METRIC_HEART_RATE,
                samples.size,
                CloudRecordMapper.heartRate(samples, observedAt(), null),
            )
            samples.size
        }
    }
    private suspend fun syncSleep(
        run: SyncRunState,
        sleepRows: SharedFetch<List<RawFitnessEntry>>,
    ) {
        runMetric(run, "sleep") {
            val sessions = MiFitnessParsers.parseSleepSessions(sleepRows.get())
            ingestAndDestinationWrite(run,
                CloudRecordMapper.METRIC_SLEEP,
                sessions.size,
                CloudRecordMapper.sleep(sessions, observedAt(), null),
            )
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
        run: SyncRunState,
        from: String,
        to: String,
        windowBound: Boolean = false,
    ): List<RawFitnessEntry> {
        // Latest rows are always recent; history periods skip them so an
        // old period does not rewrite recent sleep and look non-empty.
        val latest = if (windowBound) {
            emptyList()
        } else {
            run.api.getLatest("sleep,watch_night_sleep,watch_daytime_sleep", limit = 30)
                .result?.dataList.orEmpty().map { it.toRaw() }
        }
        val byTime = fetchAllByTime(run, "sleep", from, to).map { it.toRaw() }
        // Legacy watch keys only came from latest, which history periods
        // skip; fetch them by time so older watch sleep is not missed.
        val watchByTime = if (windowBound) {
            listOf("watch_night_sleep", "watch_daytime_sleep").flatMap { key ->
                try {
                    fetchAllByTime(run, key, from, to).map { it.toRaw() }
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
                run.api.getLatest(MiFitnessParsers.OPEN_SLEEP_KEY, limit = 30)
                    .result?.dataList.orEmpty().map { it.toRaw() }
            }
        }) + guardedOpen {
            fetchAllByTime(run, MiFitnessParsers.OPEN_SLEEP_KEY, from, to).map { it.toRaw() }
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
    private suspend fun syncHrv(
        run: SyncRunState,
        sleepRows: SharedFetch<List<RawFitnessEntry>>,
    ) {
        runMetric(run, "hrv") {
            val samples = MiFitnessParsers.parseHrvSamples(sleepRows.get())
            ingestAndDestinationWrite(run,
                CloudRecordMapper.METRIC_HRV,
                samples.size,
                CloudRecordMapper.hrv(samples, observedAt(), null),
            )
            samples.size
        }
    }
    private suspend fun syncSteps(
        run: SyncRunState,
        stepsRows: kotlinx.coroutines.Deferred<List<HeartRateEntry>>,
        overlapWorkouts: kotlinx.coroutines.Deferred<List<WorkoutSession>>? = null,
    ) {
        runMetric(run, "steps") {
            val records = MiFitnessParsers.parseHourlySteps(
                stepsRows.await().map { it.toRaw() },
            )
            // Hourly stream already contains workout-period steps; subtract the overlap
            // so Health totals don't double-count the per-workout step records (issue #51).
            val adjusted = HealthDataNormalizer.subtractWorkoutSteps(
                records,
                overlapWorkouts?.await().orEmpty(),
            )
            ingestAndDestinationWrite(run,
                CloudRecordMapper.METRIC_STEPS,
                adjusted.size,
                CloudRecordMapper.steps(adjusted, observedAt(), null),
            )
            adjusted.size
        }
    }
    private suspend fun syncDistance(
        run: SyncRunState,
        stepsRows: kotlinx.coroutines.Deferred<List<HeartRateEntry>>,
        overlapWorkouts: kotlinx.coroutines.Deferred<List<WorkoutSession>>? = null,
    ) {
        runMetric(run, "distance") {
            // Distance is embedded on the steps minute stream (bridge parity).
            val samples = MiFitnessParsers.parseHourlyDistanceFromSteps(
                stepsRows.await().map { it.toRaw() },
            )
            val adjusted = HealthDataNormalizer.subtractWorkoutDistance(
                samples,
                overlapWorkouts?.await().orEmpty(),
            )
            ingestAndDestinationWrite(run,
                CloudRecordMapper.METRIC_DISTANCE,
                adjusted.size,
                CloudRecordMapper.distance(adjusted, observedAt(), null),
            )
            adjusted.size
        }
    }

    private suspend fun syncActiveCalories(
        run: SyncRunState,
        from: String,
        to: String,
        overlapWorkouts: kotlinx.coroutines.Deferred<List<WorkoutSession>>? = null,
    ) {
        runMetric(run, "activeCalories") {
            val samples = MiFitnessParsers.parseHourlyActiveCalories(
                fetchSemaphore.withPermit { fetchAllByTime(run, "calories", from, to) }
                    .map { it.toRaw() },
            )
            val adjusted = HealthDataNormalizer.subtractWorkoutCalories(
                samples,
                overlapWorkouts?.await().orEmpty(),
            )
            ingestAndDestinationWrite(run,
                CloudRecordMapper.METRIC_ACTIVE_CALORIES,
                adjusted.size,
                CloudRecordMapper.activeCalories(adjusted, observedAt(), null),
            )
            adjusted.size
        }
    }

    private suspend fun syncSpO2(run: SyncRunState, from: String, to: String, windowBound: Boolean = false) {
        runMetric(run, "spo2") {
            // Continuous stream plus legacy manual spot checks (APK ManualSpo2).
            val byTime = fetchSemaphore.withPermit { fetchAllByTime(run, "spo2", from, to) }
                .map { it.toRaw() }
            val manualByTime = try {
                fetchSemaphore.withPermit { fetchAllByTime(run, "single_spo2", from, to) }
                    .map { it.toRaw() }
            } catch (_: Exception) {
                emptyList()
            }
            val manualLatest = if (windowBound) {
                emptyList()
            } else {
                try {
                    fetchSemaphore.withPermit { run.api.getLatest("single_spo2", limit = 30) }
                        .result?.dataList.orEmpty().map { it.toRaw() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }
            val samples = MiFitnessParsers.parseSpO2Samples(byTime + manualByTime + manualLatest)
            ingestAndDestinationWrite(run,
                CloudRecordMapper.METRIC_SPO2,
                samples.size,
                CloudRecordMapper.spo2(samples, observedAt(), null),
            )
            samples.size
        }
    }

    /**
     * History-period weight: every weigh-in inside the window, Mi to
     * Health only. The bidirectional latest-only path stays for regular
     * sync; running it per history period would repeat the same latest
     * measurement and could upload during a backfill.
     */
    private suspend fun syncWeightWindow(run: SyncRunState, from: String, to: String) {
        runMetric(run, "weight") {
            val rows = fetchSemaphore.withPermit { fetchAllByTime(run, "weight", from, to) }
                .map { it.toRaw() }
            val measurements = HealthDataNormalizer.normalizeWeight(
                MiFitnessParsers.parseWeightMeasurements(rows),
            )
            ingestAndDestinationWrite(run,
                CloudRecordMapper.METRIC_WEIGHT,
                measurements.size,
                CloudRecordMapper.weight(measurements, observedAt(), null),
            )
            measurements.size
        }
    }

    private suspend fun syncWeightBidirectional(run: SyncRunState) {
        runMetric(run, "weight") {
            val miLatest = getMiLatestWeight(run)
            val hcLatest = try {
                healthWeightReader.readLatestWeight()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            when (
                WeightCompositionSync.direction(
                    miLatest,
                    hcLatest,
                    healthWeightReader.supportedWeightCompositionFields(),
                )
            ) {
                WeightSyncDirection.NONE -> {
                    // No new measurement to ingest, but a pending
                    // weight record from an earlier failed write still
                    // retries from the store.
                    ingestAndDestinationWrite(run,
                        CloudRecordMapper.METRIC_WEIGHT,
                        fetchedCount = 0,
                        records = emptyList(),
                    )
                    0
                }
                WeightSyncDirection.MI_TO_HEALTH -> {
                    // Only the Mi-to-Health direction ingests: a
                    // Health-originated measurement uploaded to Mi is
                    // already in Health and is not cloud data.
                    ingestAndDestinationWrite(run,
                        CloudRecordMapper.METRIC_WEIGHT,
                        fetchedCount = 1,
                        records = CloudRecordMapper.weight(
                            listOfNotNull(miLatest),
                            observedAt(),
                            null,
                        ),
                    )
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
                    when (val result = run.api.uploadWeight(upload)) {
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

    private suspend fun getMiLatestWeight(run: SyncRunState): WeightMeasurement? {
        // Primary: getLatest (server-side latest regardless of time)
        val latestViaLatest = try {
            val res = fetchSemaphore.withPermit { run.api.getLatest("weight", limit = 5) }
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
                fetchSemaphore.withPermit { fetchAllByTime(run, "weight", from, to) }.map { it.toRaw() },
            )
            HealthDataNormalizer.normalizeWeight(list).maxByOrNull { it.timestamp }
        } catch (_: Exception) { null }
    }
    private suspend fun syncWorkouts(
        run: SyncRunState,
        sportWorkouts: SharedFetch<List<WorkoutSession>>,
        hrRows: kotlinx.coroutines.Deferred<List<HeartRateEntry>>,
        hrManualRows: kotlinx.coroutines.Deferred<List<HeartRateEntry>>,
        syncedState: Result<BoundSyncedWorkoutState>,
    ) {
        runMetric(run, "workouts") {
            val parsed = sportWorkouts.get()
            // Shared HR rows including manual spot checks — attach when FDS is sparse.
            val hrSamples = MiFitnessParsers.parseHeartRateSamples(
                hrRows.await().map { it.toRaw() } + hrManualRows.await().map { it.toRaw() },
            )
            processWorkouts(run, parsed, hrSamples, syncedState)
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
        run: SyncRunState,
        parsed: List<WorkoutSession>,
        hrSamples: List<com.bettermifitness.sync.data.api.HeartRateSample>,
        syncedState: Result<BoundSyncedWorkoutState>,
    ): Int {
        // No early return on an empty fetch: FAILED workouts from
        // earlier syncs still retry from the store below.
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
        val accountId = run.boundUserId ?: session.activeUserIdOrNull
            ?: throw IllegalStateException("Not logged in — call activate() first")
        // Skip-unchanged: synced marks from before the local store, or a
        // WRITTEN store record whose summary fingerprint still matches
        // and whose enrichment was complete. The store state subsumes
        // the marks for store-ingested workouts; marks keep working for
        // workouts written before the store existed.
        val pending = withCloud.filterNot { session ->
            WorkoutWritePlanner.isUnchanged(session, stored) ||
                isWorkoutWrittenInStore(accountId, session)
        }
        // Unchanged workouts are not ingested: their enriched detail is
        // already in Health, and re-downloading it to fill the store is
        // the cost the synced marks exist to avoid. They enter the store
        // when they next change (or after erasing local data, which also
        // clears the marks).
        LocalStoreLog.info(
            "ingest metric=workouts fetched=${parsed.size} deduped=${withCloud.size} " +
                "skippedUnchanged=${withCloud.size - pending.size} pending=${pending.size}",
        )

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

        val enriched = enrichWorkouts(run, pending, hrSamples)
        val context = run.logContext?.takeIf { it.accountId == accountId }
        val runId = context?.id ?: newRunId()
        val runStartedAt = HealthTimePolicy.nowEpochSeconds()
        if (context == null) {
            localStore.startSyncRun(SyncRun(runId, accountId, SyncMethod.MI_CLOUD, runStartedAt))
        }
        val ingestNow = observedAt()
        val workoutRecordsByIndex = enriched.mapIndexed { index, enrichment ->
            CloudRecordMapper.workout(
                session = enrichment.session,
                summaryFingerprint = WorkoutWritePlanner.summaryFingerprint(pending[index]),
                complete = enrichment.complete &&
                    !WorkoutWritePlanner.isTimeClamped(enrichment.session, ingestNow),
                observedAtSeconds = ingestNow,
                ingestRunId = runId,
            )
        }
        val workoutRecords = workoutRecordsByIndex.filterNotNull()
        // Normalization-rejected workouts (e.g. over 24 hours) never
        // enter the store; they count as incomplete, as before.
        val rejectedCount = enriched.size - workoutRecords.size
        val ingestResult = try {
            ingestor.ingest(
                accountId = accountId,
                metricKey = CloudRecordMapper.METRIC_WORKOUTS,
                fetchedCount = pending.size,
                records = workoutRecords,
            )
        } catch (e: Exception) {
            recordRunCounts(
                context, runId, accountId, runStartedAt,
                0, 0, 0, 0, workoutRecords.size, e.message,
            )
            throw e
        }
        var writtenWorkouts = 0
        var failedWorkouts = rejectedCount
        var workoutError: String? = null
        try {
            // Capture before the writes: writers normalize (clamp) at
            // write start, so checking the clock afterward could mark
            // a shortened interval once time catches up during a long
            // write.
            val writeStartedSec = HealthTimePolicy.nowEpochSeconds()
            // Health writes come from the store, including FAILED
            // workouts from earlier syncs that are no longer fetched.
            val destination = destinationWriter.writePending(
                accountId = accountId,
                familyMetrics = setOf(CloudRecordMapper.METRIC_WORKOUTS),
                workoutTimeoutMs = WORKOUT_WRITE_TIMEOUT_MS,
                onWorkoutProgress = { done, total ->
                    setState("workouts", SyncState.Progress(done, total))
                },
            )
            writtenWorkouts = destination.written
            failedWorkouts += destination.failed
            // Keep the synced marks in step during the transition: only
            // after a complete write, only when enrichment got the
            // detail a later sync could still add, and only when
            // normalization did not clamp the interval.
            enriched.forEachIndexed { index, enrichment ->
                val fingerprint = workoutRecordsByIndex[index]?.fingerprint
                    ?: return@forEachIndexed
                if (fingerprint !in destination.writtenFingerprints) return@forEachIndexed
                if (!enrichment.complete ||
                    WorkoutWritePlanner.isTimeClamped(enrichment.session, writeStartedSec)
                ) {
                    return@forEachIndexed
                }
                try {
                    syncedWorkouts.markWorkoutsSynced(
                        mapOf(
                            WorkoutWritePlanner.identity(enrichment.session) to
                                WorkoutWritePlanner.entryFor(pending[index], enrichment.session),
                        ),
                        storedState.generation,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Marks are an optimization; the WRITTEN store
                    // record still suppresses the re-import.
                }
            }
            if (failedWorkouts > 0) {
                throw IllegalStateException(
                    "$failedWorkouts of ${writtenWorkouts + failedWorkouts} " +
                        "workout writes failed: " +
                        (destination.firstError ?: "workout normalization rejected"),
                )
            }
        } catch (e: Exception) {
            workoutError = e.message
            throw e
        } finally {
            LocalStoreLog.info(
                "destination metric=workouts mapped=${workoutRecords.size} " +
                    "healthWritten=$writtenWorkouts healthFailed=$failedWorkouts",
            )
            recordRunCounts(
                context, runId, accountId, runStartedAt,
                ingestResult.inserted,
                ingestResult.duplicatesSkipped,
                ingestResult.corrected,
                writtenWorkouts,
                failedWorkouts,
                workoutError,
            )
        }
        return parsed.size
    }

    /**
     * True when the store already holds this workout WRITTEN to Health
     * with the same summary fingerprint and complete enrichment, so it
     * can skip FDS downloads and the Health write like a synced mark.
     */
    private suspend fun isWorkoutWrittenInStore(
        accountId: String,
        session: WorkoutSession,
    ): Boolean {
        val fingerprint = com.bettermifitness.sync.health.HealthRecordIds.workout(
            HealthDataNormalizer.toEpochSeconds(session.startTime),
        )
        val stored = localStore.recordWithDestination(accountId, fingerprint)
            ?: return false
        if (stored.state != DestinationState.WRITTEN) return false
        val payload = CloudRecordMapper.toWorkoutPayload(stored.record) ?: return false
        return payload.complete &&
            payload.summaryFingerprint == WorkoutWritePlanner.summaryFingerprint(session)
    }

    /**
     * FDS GPS/record/recover + cloud HR overlap. Failures leave partial detail so summary still syncs.
     * One shared FDS client per sync (engine/TLS setup once, not per workout);
     * FdsClient/MiDataClient hold no per-request mutable state (immutable
     * credentials, per-request signer state, Ktor clients), so concurrent
     * downloads on one client are safe.
     *
     * Enrichment runs parallel under the shared fetch semaphore: total Mi
     * concurrency stays at [MAX_CONCURRENT_FETCHES] across metric fetches and
     * FDS downloads combined, so parallelizing cannot raise the request rate
     * the semaphore exists to bound. Results stay in session order, which
     * processWorkouts relies on to pair enrichment with its pending workout.
     */
    private suspend fun enrichWorkouts(
        run: SyncRunState,
        sessions: List<WorkoutSession>,
        hrSamples: List<com.bettermifitness.sync.data.api.HeartRateSample>,
    ): List<MiDirectApi.WorkoutEnrichment> {
        if (sessions.isEmpty()) return emptyList()
        val fds = com.mifitness.miclient.fds.FdsClient(run.api.dataClient())
        try {
            return sessions.mapConcurrent(fetchSemaphore) { session ->
                enrichOneWorkout(run, session, hrSamples, fds)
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
        run: SyncRunState,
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
                val enrichment = run.api.enrichWorkoutDetails(out, fds, closeFds = false)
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

    private suspend fun syncBloodPressure(run: SyncRunState, from: String, to: String, windowBound: Boolean = false) {
        runMetric(run, "bloodPressure") {
            // Fitness key plus medical key (APK BloodPressureBiz merges both; medical rows
            // live behind get_medical_data_by_time / get_latest_medical_data, same
            // BloodPressureItem shape). Medical endpoints may 404 for regions/users
            // without medical data — fall back to fitness-only.
            val fitness = fetchSemaphore.withPermit { fetchAllByTime(run, "blood_pressure", from, to) }
                .map { it.toRaw() }
            val medicalByTime = try {
                fetchSemaphore.withPermit { fetchAllMedicalByTime(run, "mc_blood_pressure", from, to) }
                    .map { it.toRaw() }
            } catch (_: Exception) {
                emptyList()
            }
            val medicalLatest = if (windowBound) {
                emptyList()
            } else {
                try {
                    fetchSemaphore.withPermit {
                        run.api.getLatestMedical("mc_blood_pressure", limit = 30)
                    }.result?.dataList.orEmpty().map { it.toRaw() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }
            val samples = MiFitnessParsers.parseBloodPressureSamples(fitness + medicalByTime + medicalLatest)
            ingestAndDestinationWrite(run,
                CloudRecordMapper.METRIC_BLOOD_PRESSURE,
                samples.size,
                CloudRecordMapper.bloodPressure(samples, observedAt(), null),
            )
            samples.size
        }
    }

    private suspend fun syncTemperature(run: SyncRunState, from: String, to: String, windowBound: Boolean = false) {
        runMetric(run, "temperature") {
            // Prefer by-time series; also merge manual single_temperature latest if present.
            val byTime = fetchSemaphore.withPermit {
                fetchAllByTime(run, "temperature_characteristic", from, to)
            }.map { it.toRaw() }
            // Manual spot checks by time in history windows (latest
            // would only return recent rows and miss older ones).
            val manual: List<RawFitnessEntry> = try {
                fetchSemaphore.withPermit {
                    if (windowBound) {
                        fetchAllByTime(run, "single_temperature", from, to).map { it.toRaw() }
                    } else {
                        run.api.getLatest("single_temperature", limit = 30)
                            .result?.dataList.orEmpty().map { it.toRaw() }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            val samples = MiFitnessParsers.parseTemperatureSamples(byTime + manual)
            ingestAndDestinationWrite(run,
                CloudRecordMapper.METRIC_TEMPERATURE,
                samples.size,
                CloudRecordMapper.temperature(samples, observedAt(), null),
            )
            samples.size
        }
    }

    private suspend fun syncVo2Max(run: SyncRunState, from: String, to: String, windowBound: Boolean = false) {
        runMetric(run, "vo2Max") {
            val byTime = fetchSemaphore.withPermit {
                fetchAllByTime(run, "vo2_max", from, to)
            }.map { it.toRaw() }
            val latest = if (windowBound) {
                emptyList()
            } else {
                try {
                    fetchSemaphore.withPermit {
                        run.api.getLatest("vo2_max", limit = 30)
                    }.result?.dataList.orEmpty().map { it.toRaw() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }
            val samples = MiFitnessParsers.parseVo2MaxSamples(byTime + latest)
            ingestAndDestinationWrite(run,
                CloudRecordMapper.METRIC_VO2_MAX,
                samples.size,
                CloudRecordMapper.vo2Max(samples, observedAt(), null),
            )
            samples.size
        }
    }

    override fun resetProgress() {
        syncProgress.value = SyncProgress()
    }

    private suspend fun fetchAllByTime(
        run: SyncRunState,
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
            val res = run.api.getDataByTime(key, queryFrom, to, next).result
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
        run: SyncRunState,
        key: String,
        from: String,
        to: String,
    ): List<HeartRateEntry> {
        val all = mutableListOf<HeartRateEntry>()
        var next: String? = null
        while (true) {
            val res = run.api.getMedicalDataByTime(key, from, to, next).result ?: break
            all += res.dataList
            if (!res.hasMore || res.nextKey.isNullOrEmpty() || res.nextKey == next) break
            next = res.nextKey
        }
        return all
    }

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

        val probes = mutableListOf<HistoryProbeSpec>()
        for (key in fitnessKeys) {
            probes += HistoryProbeSpec(key, optional = false) {
                session.api.hasFitnessDataBefore(key, endEpochSeconds)
            }
        }
        if ("sleep" in enabled || "hrv" in enabled) {
            probes += HistoryProbeSpec(MiFitnessParsers.OPEN_SLEEP_KEY, optional = true) {
                session.api.hasFitnessDataBefore(MiFitnessParsers.OPEN_SLEEP_KEY, endEpochSeconds)
            }
        }
        if ("blood_pressure" in enabled) {
            probes += HistoryProbeSpec("mc_blood_pressure", optional = true) {
                session.api.hasMedicalDataBefore("mc_blood_pressure", endEpochSeconds)
            }
        }
        if ("workouts" in enabled) {
            probes += HistoryProbeSpec("sport_records", optional = false) {
                session.api.hasSportRecordsBefore(endEpochSeconds)
            }
        }

        // Probe keys in parallel; probeKey bounds each request with the fetch
        // semaphore and logs its own outcome, and awaitAll keeps outcomes in
        // probe order so the decision logic below is unchanged.
        val outcomes = coroutineScope {
            probes.map { spec -> async { probeKey(spec) } }.awaitAll()
        }
        LocalStoreLog.info(
            HistoryProbeDecision.formatDecisionLine(endEpochSeconds, outcomes),
        )
        HistoryProbeDecision.fatalOutcome(outcomes)?.error?.let { throw it }
        return HistoryProbeDecision.hasOlder(outcomes)
    }

    private class HistoryProbeSpec(
        val key: String,
        val optional: Boolean,
        val fetch: suspend () -> Boolean,
    )

    private suspend fun probeKey(spec: HistoryProbeSpec): HistoryProbeKeyOutcome {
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
        LocalStoreLog.info(HistoryProbeDecision.formatKeyLine(outcome))
        return outcome
    }

    private suspend fun runMetric(run: SyncRunState, metric: String, block: suspend () -> Int) {
        setState(metric, SyncState.InProgress)
        try {
            setState(metric, SyncState.Success(run.authRetry.execute(block)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            run.failures.recordFailure(e)
            setState(metric, SyncState.Error(run.failures.friendlyMessage(e)))
        }
    }
    private suspend fun setState(metric: String, state: SyncState) {
        progressMutex.withLock {
            syncProgress.value = syncProgress.value.withMetric(metric, state)
        }
    }

    companion object {
        /** Max concurrent Mi cloud requests during parallel sync (rate-limit safety). */
        const val MAX_CONCURRENT_FETCHES = 3
        private const val WORKOUT_WRITE_TIMEOUT_MS = 180_000L
    }
}
