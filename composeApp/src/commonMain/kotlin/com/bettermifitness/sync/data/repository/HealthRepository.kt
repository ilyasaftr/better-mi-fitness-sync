package com.bettermifitness.sync.data.repository

import com.bettermifitness.sync.data.MiSessionManager
import com.bettermifitness.sync.data.SessionRefreshResult
import com.bettermifitness.sync.data.api.HeartRateEntry
import com.bettermifitness.sync.data.api.WeightUploadResult
import com.bettermifitness.sync.data.api.SleepEntry
import com.bettermifitness.sync.data.api.WeightMeasurement
import com.bettermifitness.sync.data.api.WorkoutSession
import com.bettermifitness.sync.data.parse.MiFitnessParsers
import com.bettermifitness.sync.data.parse.RawFitnessEntry
import com.bettermifitness.sync.data.localstore.CloudIngestor
import com.bettermifitness.sync.data.localstore.HealthDestinationWriter
import com.bettermifitness.sync.data.localstore.CloudRecordMapper
import com.bettermifitness.sync.data.localstore.LocalHealthRecord
import com.bettermifitness.sync.data.localstore.LocalHealthRecordStore
import com.bettermifitness.sync.diagnostics.AppLog
import com.bettermifitness.sync.diagnostics.LogCategory
import com.bettermifitness.sync.data.localstore.retireRecords
import com.bettermifitness.sync.data.localstore.SyncRun
import com.bettermifitness.sync.data.parse.toRaw
import com.bettermifitness.sync.data.preferences.NoOpSyncedWorkoutStore
import com.bettermifitness.sync.data.preferences.SyncedWorkoutStore
import com.bettermifitness.sync.health.BackgroundActivityMetric
import com.bettermifitness.sync.health.HealthDataNormalizer
import com.bettermifitness.sync.health.HealthRecordIds
import com.bettermifitness.sync.health.WorkoutExclusionWindow
import com.bettermifitness.sync.health.WorkoutOverlapGeometry
import com.bettermifitness.sync.health.HealthWeightReader
import com.bettermifitness.sync.health.HealthTimePolicy
import com.bettermifitness.sync.health.WeightCompositionSync
import com.bettermifitness.sync.health.WeightSyncDirection
import com.bettermifitness.sync.i18n.L10n
import com.bettermifitness.sync.sync.SyncMethod
import com.mifitness.miclient.api.MiApiException
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import com.bettermifitness.sync.data.localstore.finishSyncRun
import com.bettermifitness.sync.data.localstore.startSyncRun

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

    private val pipeline = IngestPipeline(
        localStore = localStore,
        ingestor = ingestor,
        destinationWriter = destinationWriter,
        activeUserId = { session.activeUserIdOrNull },
    )

    private val workoutSyncer = WorkoutSyncer(
        activeUserId = { session.activeUserIdOrNull },
        syncedWorkouts = syncedWorkouts,
        localStore = localStore,
        ingestor = ingestor,
        destinationWriter = destinationWriter,
        pipeline = pipeline,
        fetchSemaphore = fetchSemaphore,
        onWorkoutProgress = { done, total ->
            setState("workouts", SyncState.Progress(done, total))
        },
    )

    private val historyProbe = HistoryProbe(
        apiProvider = { session.api },
        fetchSemaphore = fetchSemaphore,
    )

    // Internal single-flight guard for direct callers. The coordinator
    // already serializes runs (and now the probe), so this is never
    // contended on that path; a contended direct call fails fast
    // instead of interleaving two runs over shared progress. Only the
    // entry points (syncAll, hasHistoryDataBefore) acquire it.
    private val runMutex = Mutex()

    override suspend fun syncAll(
        from: String,
        to: String,
        enabled: Set<String>,
        expectedUserId: String?,
        windowBound: Boolean,
        source: SyncMethod,
    ): SyncRunResult {
        if (!runMutex.tryLock()) {
            throw IllegalStateException("A sync run is already in progress")
        }
        try {
            // Bind every fetch in this run to one account's client,
            // even when the caller did not name the account: an
            // unbound run would read the live client, so a successor
            // sign-in mid-run could redirect fetches to the new
            // account while the mark snapshot still belongs to the
            // old one, and its marks could skip the successor's
            // workouts. Binding both to the account active at start
            // keeps snapshot and data source on the same session.
            // Atomic bind (issue #71): account, client, and session
            // generation captured together. No bindable session (signed
            // out, or a successor account is active) means Skipped,
            // never an unbound run against whoever signs in next.
            val bound = session.bindSession(expectedUserId)
                ?: return SyncRunResult(
                    attempted = 0,
                    succeeded = 0,
                    failed = 0,
                    totalRecords = 0,
                    hadRetryableFailure = false,
                    hadAuthFailure = false,
                    errorMessages = emptyList(),
                    sessionChanged = expectedUserId != null,
                )
            val runUserId = bound.userId
            val boundApi = bound.api
            // Bind the synced-workout marks to the account generation
            // before any fetch starts, alongside the account client:
            // if logout commits first and a successor signs in, this
            // run must not capture the new generation and recreate
            // the previous account's marks. A read failure is carried
            // to the workouts metric, which stops before any
            // destructive rewrite; other metrics still run.
            val syncedState = if ("workouts" in enabled) {
                workoutSyncer.captureSyncedWorkoutState(runUserId)
            } else {
                null
            }
            // Logout during the mark capture: the whole run is a clean
            // Skipped before any metric starts or progress resets.
            if (!session.isSessionCurrent(bound)) {
                return SyncRunResult(
                    attempted = 0,
                    succeeded = 0,
                    failed = 0,
                    totalRecords = 0,
                    hadRetryableFailure = false,
                    hadAuthFailure = false,
                    errorMessages = emptyList(),
                    sessionChanged = true,
                )
            }
            // Fresh per-run state, created only after binding and the mark
            // capture above: the early return for a missing client and a
            // capture cancellation both leave progress untouched, exactly
            // as the old hand-reset fields did. The refresh closure captures
            // runUserId by value, so it can never refresh a successor
            // account on behalf of this bound run.
            val run = SyncRunState(
                source = source,
                boundUserId = runUserId,
                boundApi = boundApi,
                resolveApi = { session.apiFor(runUserId) ?: boundApi },
                sharedRefresh = SharedAuthRefresh {
                    if (!session.isSessionCurrent(bound)) {
                        SessionRefreshResult.NeedsReLogin("Account changed during sync")
                    } else {
                        session.refreshSessionDetailed()
                    }
                },
                sessionCurrent = { session.isSessionCurrent(bound) },
            )
            return syncAllBound(run, from, to, enabled, syncedState, windowBound)
        } finally {
            runMutex.unlock()
        }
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
            RunLogContext(
                pipeline.newRunId(),
                it,
                run.source,
                HealthTimePolicy.nowEpochSeconds(),
            )
        }
        run.logContext = context
        if (context != null) {
            try {
                localStore.startSyncRun(
                    SyncRun(
                        id = context.id,
                        accountId = context.accountId,
                        method = context.method,
                        startedAtSeconds = context.startedAtSeconds,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.warn(LogCategory.SYNC, "sync-run start failed: ${e.message}")
            }
        }
        try {
            return syncAllBoundInner(run, from, to, enabled, syncedState, context, windowBound)
        } finally {
            run.logContext = null
        }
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
            // Sport records fetched once, shared by the steps/distance/
            // calories workout-window carve-out (issue #106: background
            // minutes inside a workout are dropped before bucketing so
            // background pieces never overlap workout summaries) and the
            // workouts metric. SharedFetch keeps AuthExpired uncached so
            // auth retry refetches instead of observing the stale failure.
            // A sport fetch failure fails the activity metrics too:
            // ingesting background without known workout windows would
            // retire pieces and reintroduce the overlap.
            val sportWorkouts = if ("workouts" in enabled) {
                SharedFetch {
                    fetchSemaphore.withPermit {
                        MiFitnessParsers.parseWorkouts(run.api.getSportRecordsByTime(activityFrom(from), to))
                    }
                }
            } else null
            // HR rows (continuous plus manual spot checks) fetched once, shared with workouts.
            val hrRows = if ("heart_rate" in enabled || "workouts" in enabled) {
                async {
                    fetchSemaphore.withPermit {
                        guardedTracked { fetchAllByTimeTracked(run, "heart_rate", from, to) }
                    }
                }
            } else null
            val hrManualRows = if ("heart_rate" in enabled || "workouts" in enabled) {
                async {
                    fetchSemaphore.withPermit {
                        guardedTracked {
                            fetchAllByTimeTracked(run, "single_heart_rate", from, to)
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
                async {
                    syncHeartRate(
                        run, hrRows!!, hrManualRows!!, hrManualLatest!!, sportWorkouts, from, to,
                    )
                }
            } else null
            val sleep = if ("sleep" in enabled) {
                async { syncSleep(run, sleepRows!!) }
            } else null
            // HRV is derived from sleep payloads (no separate Mi key); empty = non-capable device.
            val hrv = if ("hrv" in enabled) {
                async { syncHrv(run, sleepRows!!) }
            } else null
            val steps = if ("steps" in enabled) {
                async { syncSteps(run, stepsRows!!, sportWorkouts, from, to) }
            } else null
            val distance = if ("distance" in enabled) {
                async { syncDistance(run, stepsRows!!, sportWorkouts, from, to) }
            } else null
            val calories = if ("active_calories" in enabled) {
                async { syncActiveCalories(run, from, to, sportWorkouts) }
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
            hrRows?.await()
            hrManualRows?.await()
            hrManualLatest?.await()
        }

        if (context != null) {
            retryPendingWrites(run, enabled, context)
            reconcileWorkoutHeartRate(run, enabled, context, from, to)
        }

        val failures = run.failures.snapshot()
        val result = SyncRunResult.from(
            progress = syncProgress.value,
            metricKeys = enabled,
            retryableFlags = failures.retryableFlags,
            authFailure = failures.authFailure,
            definitiveAuthFailure = failures.definitiveAuthFailure,
            rateLimitFailure = failures.rateLimitFailure,
            rateLimitRetryAfterSeconds = failures.rateLimitRetryAfterSeconds,
            sessionChanged = !run.isSessionCurrent,
        )
        if (context != null) {
            try {
                localStore.finishSyncRun(
                    SyncRun(
                        id = context.id,
                        accountId = context.accountId,
                        method = context.method,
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
                AppLog.warn(LogCategory.SYNC, "sync-run finish failed: ${e.message}")
            }
            AppLog.info(LogCategory.SYNC,
                "sync-run id=${context.id} inserted=${context.inserted} " +
                    "duplicate=${context.duplicates} corrected=${context.corrected} " +
                    "written=${context.written} failed=${context.failed}",
            )
        }
        return result
    }

    /**
     * Retry pending Health writes for metrics whose fetch failed:
     * the records are already in the store, so no refetch is needed
     * to land them. Workouts are excluded here; their per-workout
     * timeout and progress belong to the workouts metric itself.
     * Fenced on the bound session like every other Health write.
     */
    private suspend fun retryPendingWrites(
        run: SyncRunState,
        enabled: Set<String>,
        context: RunLogContext,
    ) {
        for (key in enabled) {
            if (key == CloudRecordMapper.METRIC_WORKOUTS) continue
            if (!run.isSessionCurrent) break
            val state = syncProgress.value.stateForKey(key)
            if (state !is SyncState.Error) continue
            try {
                val retry = destinationWriter.writePending(
                    accountId = context.accountId,
                    familyMetrics = CloudRecordMapper.familyMetrics(key),
                    sessionFence = { run.isSessionCurrent },
                )
                if (retry.written > 0 || retry.failed > 0 || retry.unsupported > 0) {
                    context.mutex.withLock {
                        context.written += retry.written
                        context.failed += retry.failed
                    }
                    AppLog.info(LogCategory.DESTINATION,
                        "destination-retry metric=$key written=${retry.written} " +
                            "failed=${retry.failed} unsupported=${retry.unsupported}",
                    )
                }
                // Fence tripped during this retry: counts above
                // stand, remaining metrics do not retry.
                if (retry.sessionChanged) break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.warn(LogCategory.DESTINATION, "destination-retry metric=$key error=${e.message}")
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
            var complete = false
            val rows = if (windowBound) {
                val tracked = fetchSemaphore.withPermit {
                    fetchAllByTimeTracked(run, "resting_heart_rate", from, to)
                }
                complete = tracked.complete
                tracked.rows.map { it.toRaw() }
            } else {
                // Latest-30 is a recency sample, never proof that an
                // older value was deleted, so it never replaces.
                val response = fetchSemaphore.withPermit {
                    run.api.getLatest("resting_heart_rate", limit = 30)
                }
                response.result?.dataList.orEmpty().map { it.toRaw() }
            }
            val samples = MiFitnessParsers.parseRestingHeartRateSamples(rows)
            ingestMaybeReplacement(
                run = run,
                metricKey = CloudRecordMapper.METRIC_RESTING_HEART_RATE,
                fetchedCount = samples.size,
                records = CloudRecordMapper.restingHeartRate(
                    samples, observedAt(), null, source = run.source,
                ),
                complete = complete,
                from = from,
                to = to,
            )
            samples.size
        }
    }
    private suspend fun syncHeartRate(
        run: SyncRunState,
        hrRows: kotlinx.coroutines.Deferred<TrackedRows>,
        hrManualRows: kotlinx.coroutines.Deferred<TrackedRows>,
        hrManualLatest: kotlinx.coroutines.Deferred<List<SleepEntry>>,
        sportWorkouts: SharedFetch<List<WorkoutSession>>?,
        from: String,
        to: String,
    ) {
        runMetric(run, "heartRate") {
            val continuous = hrRows.await()
            val manual = hrManualRows.await()
            val samples = MiFitnessParsers.parseHeartRateSamples(
                continuous.rows.map { it.toRaw() } +
                    manual.rows.map { it.toRaw() } +
                    hrManualLatest.await().map { it.toRaw() },
            )
            // Carve background samples a workout heart-rate series
            // covers, the same geometry rule as steps/distance/
            // calories: same-type records never overlap, or Health
            // aggregation weights the workout minutes twice. The
            // sport fetch is shared with the workouts metric; when
            // it fails, heart rate still syncs uncarved and the
            // end-of-run reconciliation against stored workouts
            // retires the overlap once a workout lands. An expired
            // session still propagates so the auth retry refetches.
            val windows = try {
                sportWorkouts?.let {
                    WorkoutOverlapGeometry.cloudHeartRateWindows(it.get(), samples)
                }.orEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (e: MiApiException.AuthExpired) {
                throw e
            } catch (e: Exception) {
                AppLog.warn(LogCategory.SYNC,
                    "heart-rate carve skipped, sport fetch failed: ${e.message}",
                )
                emptyList()
            }
            val normalized = HealthDataNormalizer.normalizeHeartRate(samples)
            val carved = normalized.filter { sample ->
                windows.any { it.contains(sample.timestamp) }
            }
            if (carved.isNotEmpty()) {
                // Retire copies written before the workout was known;
                // the destination pass below deletes them and
                // rewrites their windows without them. Samples not
                // stored yet simply never ingest.
                run.requireSessionCurrent()
                val accountId = run.boundUserId ?: session.activeUserIdOrNull
                if (accountId != null) {
                    localStore.retireRecords(
                        accountId = accountId,
                        fingerprints = carved.map {
                            HealthRecordIds.heartRateSample(it.timestamp)
                        },
                        flagToSet = CloudRecordMapper.FLAG_SUPPRESSED_BY_WORKOUT_HR,
                    )
                }
            }
            val kept = normalized.filterNot { sample ->
                windows.any { it.contains(sample.timestamp) }
            }
            // Deletion propagation: only when both by-time streams
            // paginated to completion is the kept set authoritative
            // for the window, so a sample the source deleted (or a
            // carved sample) retires. The manual latest rows are
            // extras on top and never weaken that proof. A failed
            // or truncated stream ingests plainly and deletes
            // nothing.
            ingestMaybeReplacement(
                run = run,
                metricKey = CloudRecordMapper.METRIC_HEART_RATE,
                fetchedCount = samples.size,
                records = CloudRecordMapper.heartRate(
                    kept, observedAt(), null, source = run.source,
                ),
                complete = continuous.complete && manual.complete,
                from = from,
                to = to,
            )
            samples.size
        }
    }

    /**
     * End-of-run heart-rate reconciliation against stored workouts,
     * covering the orders ingest carving cannot: background samples
     * written before their workout arrived, a denser device series
     * found in enrichment, heart rate disabled while workouts sync,
     * and overlap written before this fix inside the synced window.
     * The range expands a day each side so a workout crossing the
     * window boundary reconciles whole. A failure here does not
     * fail the run; the next sync reconciles again.
     */
    private suspend fun reconcileWorkoutHeartRate(
        run: SyncRunState,
        enabled: Set<String>,
        context: RunLogContext,
        from: String,
        to: String,
    ) {
        if ("heart_rate" !in enabled && "workouts" !in enabled) return
        if (!run.isSessionCurrent) return
        try {
            val result = destinationWriter.reconcileWorkoutHeartRate(
                accountId = context.accountId,
                rangeStartSeconds = Instant.parse(from).epochSeconds - 86_400L,
                rangeEndExclusiveSeconds = Instant.parse(to).epochSeconds + 86_400L,
                sessionFence = { run.isSessionCurrent },
            )
            if (result.written > 0 || result.failed > 0) {
                context.mutex.withLock {
                    context.written += result.written
                    context.failed += result.failed
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.warn(LogCategory.SYNC, "heart-rate reconcile failed: ${e.message}")
        }
    }
    private suspend fun syncSleep(
        run: SyncRunState,
        sleepRows: SharedFetch<List<RawFitnessEntry>>,
    ) {
        runMetric(run, "sleep") {
            val sessions = MiFitnessParsers.parseSleepSessions(sleepRows.get())
            pipeline.ingestAndDestinationWrite(run,
                CloudRecordMapper.METRIC_SLEEP,
                sessions.size,
                CloudRecordMapper.sleep(sessions, observedAt(), null, source = run.source),
            )
            sessions.size
        }
    }

    /**
     * Sleep rows from latest + by-time, merged (issues #62, #140).
     *
     * `getLatest` alone can be dominated by phone-inferred `hlth.gen_*`
     * rows on CN accounts (limit is shared across `sid` streams), crowding
     * out the wearable's staged sessions. Fetching `sleep` by time for the
     * sync window guarantees the wearable rows are present; the parser
     * deduplicates the overlap and drops phone sleep that overlaps a
     * wearable session. The legacy watch reports (APK FitnessPersistKey)
     * get the same by-time coverage in both modes: a daytime nap may
     * exist only under `watch_daytime_sleep`, where latest-only coverage
     * can crowd it out the same way (issue #140). Latest is kept in
     * normal sync because a row's time can precede the window start.
     *
     * Legacy watch keys and the HealthKit-open key
     * (`com.xiaomi.sleep.health`, issue #52) are fetched guarded:
     * accounts or devices without that data may reject or empty them,
     * and that must not fail the whole sleep metric.
     */
    private suspend fun fetchSleepRows(
        run: SyncRunState,
        from: String,
        to: String,
        windowBound: Boolean = false,
    ): List<RawFitnessEntry> {
        // Unsupported-key rejections (non-retryable Server errors) stay
        // suppressed, but transient/auth failures must not masquerade as
        // empty data: if nothing usable was retrieved, propagate so the
        // run reports failure/retry instead of Success(0).
        var optionalFailure: MiApiException? = null
        suspend fun guardedOptional(block: suspend () -> List<RawFitnessEntry>): List<RawFitnessEntry> =
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: MiApiException) {
                if (e is MiApiException.AuthExpired || e.isRetryable) {
                    // AuthExpired wins over an earlier transient error so
                    // executeWithAuthRetry can refresh the session.
                    if (optionalFailure == null || e is MiApiException.AuthExpired) {
                        optionalFailure = e
                    }
                }
                emptyList()
            } catch (_: Exception) {
                emptyList()
            }
        suspend fun fetchStep(step: SleepFetchStep): List<RawFitnessEntry> = when (step.kind) {
            SleepFetchKind.LATEST ->
                run.api.getLatest(step.keys.joinToString(","), limit = 30)
                    .result?.dataList.orEmpty().map { it.toRaw() }
            SleepFetchKind.BY_TIME ->
                step.keys.flatMap { key -> fetchAllByTime(run, key, from, to).map { it.toRaw() } }
            SleepFetchKind.GUARDED_LATEST ->
                step.keys.flatMap { key ->
                    guardedOptional {
                        run.api.getLatest(key, limit = 30)
                            .result?.dataList.orEmpty().map { it.toRaw() }
                    }
                }
            SleepFetchKind.GUARDED_BY_TIME ->
                step.keys.flatMap { key ->
                    guardedOptional { fetchAllByTime(run, key, from, to).map { it.toRaw() } }
                }
        }
        // Latest rows are always recent; history periods skip them so an
        // old period does not rewrite recent sleep and look non-empty.
        val rows = sleepFetchPlan(windowBound).flatMap { step -> fetchStep(step) }
        if (optionalFailure != null) {
            // Rows alone are not success: a stageless phone session is
            // dropped in normalization, so only suppress the failure when
            // the retrieved data can actually serve sleep or HRV.
            val usable = MiFitnessParsers.parseSleepSessions(rows).any {
                it.stages.isNotEmpty() || it.avgHrvMs != null
            }
            if (!usable) throw optionalFailure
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
            pipeline.ingestAndDestinationWrite(run,
                CloudRecordMapper.METRIC_HRV,
                samples.size,
                CloudRecordMapper.hrv(samples, observedAt(), null, source = run.source),
            )
            samples.size
        }
    }

    /** Bucket-aligned authoritative range for activity replacement. */
    private class ActivityRange(val startSec: Long, val endExclusiveSec: Long)

    private fun activityRange(from: String, to: String): ActivityRange {
        val start = Instant.parse(activityFrom(from)).epochSeconds
        val toSec = Instant.parse(to).epochSeconds
        val bucket = WorkoutOverlapGeometry.BUCKET_SEC
        val end = if (toSec.mod(bucket) == 0L) {
            toSec
        } else {
            toSec - toSec.mod(bucket) + bucket
        }
        return ActivityRange(start, maxOf(end, start))
    }

    private suspend fun exclusionWindows(
        sportWorkouts: SharedFetch<List<WorkoutSession>>?,
        metric: BackgroundActivityMetric,
    ): List<WorkoutExclusionWindow> =
        if (sportWorkouts == null) {
            emptyList()
        } else {
            WorkoutOverlapGeometry.windows(sportWorkouts.get(), metric)
        }

    /**
     * Legacy :15m tombstones for workout-affected buckets whose new
     * set holds pieces (or nothing) instead of the legacy bucket, so
     * pre-#106 Health records are deleted by ID after the write.
     */
    private fun legacyTombstones(
        run: SyncRunState,
        metricKey: String,
        windows: List<WorkoutExclusionWindow>,
        range: ActivityRange,
        records: List<LocalHealthRecord>,
    ): List<LocalHealthRecord> {
        val activeLegacyBuckets = records
            .filter { it.flags and CloudRecordMapper.FLAG_WORKOUT_ADJUSTED == 0L }
            .map { WorkoutOverlapGeometry.bucketStart(it.timestampSeconds) }
            .toSet()
        return WorkoutOverlapGeometry.affectedBucketStarts(
            windows,
            range.startSec,
            range.endExclusiveSec,
        ).filter { it !in activeLegacyBuckets }.map { bucketStart ->
            CloudRecordMapper.legacyActivityTombstone(
                metric = metricKey,
                bucketStartSeconds = bucketStart,
                observedAtSeconds = observedAt(),
                ingestRunId = null,
                source = run.source,
            )
        }
    }

    private suspend fun syncSteps(
        run: SyncRunState,
        stepsRows: kotlinx.coroutines.Deferred<List<HeartRateEntry>>,
        sportWorkouts: SharedFetch<List<WorkoutSession>>? = null,
        from: String,
        to: String,
    ) {
        runMetric(run, "steps") {
            val windows = exclusionWindows(
                sportWorkouts,
                BackgroundActivityMetric.STEPS,
            )
            val records = MiFitnessParsers.parseHourlySteps(
                stepsRows.await().map { it.toRaw() },
                windows,
            )
            val range = activityRange(from, to)
            val mapped = CloudRecordMapper.steps(
                records, observedAt(), null, source = run.source,
            )
            pipeline.ingestReplacementAndDestinationWrite(
                run,
                CloudRecordMapper.METRIC_STEPS,
                records.size,
                mapped,
                range.startSec,
                range.endExclusiveSec,
                legacyTombstones(
                    run, CloudRecordMapper.METRIC_STEPS, windows, range, mapped,
                ),
            )
            records.size
        }
    }
    private suspend fun syncDistance(
        run: SyncRunState,
        stepsRows: kotlinx.coroutines.Deferred<List<HeartRateEntry>>,
        sportWorkouts: SharedFetch<List<WorkoutSession>>? = null,
        from: String,
        to: String,
    ) {
        runMetric(run, "distance") {
            val windows = exclusionWindows(
                sportWorkouts,
                BackgroundActivityMetric.DISTANCE,
            )
            // Distance is embedded on the steps minute stream (bridge parity).
            val samples = MiFitnessParsers.parseHourlyDistanceFromSteps(
                stepsRows.await().map { it.toRaw() },
                windows,
            )
            val range = activityRange(from, to)
            val mapped = CloudRecordMapper.distance(
                samples, observedAt(), null, source = run.source,
            )
            pipeline.ingestReplacementAndDestinationWrite(
                run,
                CloudRecordMapper.METRIC_DISTANCE,
                samples.size,
                mapped,
                range.startSec,
                range.endExclusiveSec,
                legacyTombstones(
                    run, CloudRecordMapper.METRIC_DISTANCE, windows, range, mapped,
                ),
            )
            samples.size
        }
    }

    private suspend fun syncActiveCalories(
        run: SyncRunState,
        from: String,
        to: String,
        sportWorkouts: SharedFetch<List<WorkoutSession>>? = null,
    ) {
        runMetric(run, "activeCalories") {
            val windows = exclusionWindows(
                sportWorkouts,
                BackgroundActivityMetric.ACTIVE_CALORIES,
            )
            val samples = MiFitnessParsers.parseHourlyActiveCalories(
                fetchSemaphore.withPermit { fetchAllByTime(run, "calories", from, to) }
                    .map { it.toRaw() },
                windows,
            )
            val range = activityRange(from, to)
            val mapped = CloudRecordMapper.activeCalories(
                samples, observedAt(), null, source = run.source,
            )
            pipeline.ingestReplacementAndDestinationWrite(
                run,
                CloudRecordMapper.METRIC_ACTIVE_CALORIES,
                samples.size,
                mapped,
                range.startSec,
                range.endExclusiveSec,
                legacyTombstones(
                    run,
                    CloudRecordMapper.METRIC_ACTIVE_CALORIES,
                    windows,
                    range,
                    mapped,
                ),
            )
            samples.size
        }
    }

    private suspend fun syncSpO2(run: SyncRunState, from: String, to: String, windowBound: Boolean = false) {
        runMetric(run, "spo2") {
            // Continuous stream plus legacy manual spot checks (APK ManualSpo2).
            val byTime = fetchSemaphore.withPermit {
                fetchAllByTimeTracked(run, "spo2", from, to)
            }
            val manualByTime = fetchSemaphore.withPermit {
                guardedTracked { fetchAllByTimeTracked(run, "single_spo2", from, to) }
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
            val samples = MiFitnessParsers.parseSpO2Samples(
                byTime.rows.map { it.toRaw() } +
                    manualByTime.rows.map { it.toRaw() } + manualLatest,
            )
            ingestMaybeReplacement(
                run = run,
                metricKey = CloudRecordMapper.METRIC_SPO2,
                fetchedCount = samples.size,
                records = CloudRecordMapper.spo2(
                    samples, observedAt(), null, source = run.source,
                ),
                complete = byTime.complete && manualByTime.complete,
                from = from,
                to = to,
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
            val tracked = fetchSemaphore.withPermit {
                fetchAllByTimeTracked(run, "weight", from, to)
            }
            val measurements = HealthDataNormalizer.normalizeWeight(
                MiFitnessParsers.parseWeightMeasurements(tracked.rows.map { it.toRaw() }),
            )
            ingestMaybeReplacement(
                run = run,
                metricKey = CloudRecordMapper.METRIC_WEIGHT,
                fetchedCount = measurements.size,
                records = CloudRecordMapper.weight(
                    measurements, observedAt(), null, source = run.source,
                ),
                complete = tracked.complete,
                from = from,
                to = to,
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
                    pipeline.ingestAndDestinationWrite(run,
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
                    pipeline.ingestAndDestinationWrite(run,
                        CloudRecordMapper.METRIC_WEIGHT,
                        fetchedCount = 1,
                        records = CloudRecordMapper.weight(
                            listOfNotNull(miLatest),
                            observedAt(),
                            null,
                            source = run.source,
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
                    // Uploading to Mi is a write for the bound session:
                    // fence it like the Health writes (issue #71).
                    run.requireSessionCurrent()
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
        hrRows: kotlinx.coroutines.Deferred<TrackedRows>,
        hrManualRows: kotlinx.coroutines.Deferred<TrackedRows>,
        syncedState: Result<BoundSyncedWorkoutState>,
    ) {
        runMetric(run, "workouts") {
            val parsed = sportWorkouts.get()
            // Shared HR rows including manual spot checks — attach when FDS is sparse.
            // No deletion propagation for workouts: the sport fetch
            // paginates without a completeness signal the caller can
            // trust, unchanged workouts are skipped by mark, and a
            // workout's Health copies span sub-records (heart rate,
            // steps, distance) the deleter cannot yet remove as one.
            // Absence here is not proof of deletion.
            val hrSamples = MiFitnessParsers.parseHeartRateSamples(
                hrRows.await().rows.map { it.toRaw() } +
                    hrManualRows.await().rows.map { it.toRaw() },
            )
            workoutSyncer.processWorkouts(run, parsed, hrSamples, syncedState)
        }
    }

    private suspend fun syncBloodPressure(run: SyncRunState, from: String, to: String, windowBound: Boolean = false) {
        runMetric(run, "bloodPressure") {
            // Fitness key plus medical key (APK BloodPressureBiz merges both; medical rows
            // live behind get_medical_data_by_time / get_latest_medical_data, same
            // BloodPressureItem shape). Medical endpoints may 404 for regions/users
            // without medical data — fall back to fitness-only.
            val fitness = fetchSemaphore.withPermit {
                fetchAllByTimeTracked(run, "blood_pressure", from, to)
            }
            val medicalByTime = fetchSemaphore.withPermit {
                guardedTracked {
                    fetchAllMedicalByTimeTracked(run, "mc_blood_pressure", from, to)
                }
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
            val samples = MiFitnessParsers.parseBloodPressureSamples(
                fitness.rows.map { it.toRaw() } +
                    medicalByTime.rows.map { it.toRaw() } + medicalLatest,
            )
            // A medical endpoint that rejects (regions without
            // medical data) makes the fetch incomplete, so medical
            // records never retire on its absence.
            ingestMaybeReplacement(
                run = run,
                metricKey = CloudRecordMapper.METRIC_BLOOD_PRESSURE,
                fetchedCount = samples.size,
                records = CloudRecordMapper.bloodPressure(
                    samples, observedAt(), null, source = run.source,
                ),
                complete = fitness.complete && medicalByTime.complete,
                from = from,
                to = to,
            )
            samples.size
        }
    }

    private suspend fun syncTemperature(run: SyncRunState, from: String, to: String, windowBound: Boolean = false) {
        runMetric(run, "temperature") {
            // Prefer by-time series; also merge manual single_temperature latest if present.
            val byTime = fetchSemaphore.withPermit {
                fetchAllByTimeTracked(run, "temperature_characteristic", from, to)
            }
            // Manual spot checks by time in every window, with the
            // latest rows as extras on regular sync: absence in a
            // latest-30 sample proves nothing, so deletion needs
            // the by-time stream complete like the other metrics.
            val manualByTime = fetchSemaphore.withPermit {
                guardedTracked {
                    fetchAllByTimeTracked(run, "single_temperature", from, to)
                }
            }
            val manualLatest: List<RawFitnessEntry> = if (windowBound) {
                emptyList()
            } else {
                try {
                    fetchSemaphore.withPermit {
                        run.api.getLatest("single_temperature", limit = 30)
                            .result?.dataList.orEmpty().map { it.toRaw() }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }
            val samples = MiFitnessParsers.parseTemperatureSamples(
                byTime.rows.map { it.toRaw() } +
                    manualByTime.rows.map { it.toRaw() } + manualLatest,
            )
            ingestMaybeReplacement(
                run = run,
                metricKey = CloudRecordMapper.METRIC_TEMPERATURE,
                fetchedCount = samples.size,
                records = CloudRecordMapper.temperature(
                    samples, observedAt(), null, source = run.source,
                ),
                complete = byTime.complete && manualByTime.complete,
                from = from,
                to = to,
            )
            samples.size
        }
    }

    private suspend fun syncVo2Max(run: SyncRunState, from: String, to: String, windowBound: Boolean = false) {
        runMetric(run, "vo2Max") {
            val byTime = fetchSemaphore.withPermit {
                fetchAllByTimeTracked(run, "vo2_max", from, to)
            }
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
            val samples = MiFitnessParsers.parseVo2MaxSamples(
                byTime.rows.map { it.toRaw() } + latest,
            )
            ingestMaybeReplacement(
                run = run,
                metricKey = CloudRecordMapper.METRIC_VO2_MAX,
                fetchedCount = samples.size,
                records = CloudRecordMapper.vo2Max(
                    samples, observedAt(), null, source = run.source,
                ),
                complete = byTime.complete,
                from = from,
                to = to,
            )
            samples.size
        }
    }

    override fun resetProgress() {
        syncProgress.value = SyncProgress()
    }

    /**
     * Rows from one by-time stream plus whether pagination proved
     * the stream complete for the window. Deletion propagation
     * trusts absence only when [complete] is true for every stream
     * feeding a metric; a failed or truncated stream still ingests
     * what it got and deletes nothing.
     */
    private class TrackedRows(
        val rows: List<HeartRateEntry>,
        val complete: Boolean,
    )

    /** A guarded sub-stream: failure means empty and incomplete. */
    private suspend fun guardedTracked(
        block: suspend () -> TrackedRows,
    ): TrackedRows = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        TrackedRows(emptyList(), complete = false)
    }

    /**
     * Ingests [records] as the authoritative set for the window
     * when the fetch was provably complete, retiring stored records
     * the source no longer returns; otherwise ingests plainly.
     * The replacement range is the open interval (from, to): the
     * server boundary inclusivity is not documented, so a record
     * exactly on either edge never retires on this run and is
     * judged again once a later window puts it in the interior.
     * Sleep, HRV, and workouts never come through here: their
     * fetches merge latest samples, guarded sub-streams, and
     * parser dedupe, so absence is not proof of deletion.
     */
    private suspend fun ingestMaybeReplacement(
        run: SyncRunState,
        metricKey: String,
        fetchedCount: Int,
        records: List<LocalHealthRecord>,
        complete: Boolean,
        from: String,
        to: String,
    ) {
        if (!complete) {
            pipeline.ingestAndDestinationWrite(run, metricKey, fetchedCount, records)
            return
        }
        pipeline.ingestReplacementFamilyAndDestinationWrite(
            run = run,
            metricKey = metricKey,
            fetchedCount = fetchedCount,
            replacements = CloudRecordMapper.familyMetrics(metricKey).map { storeMetric ->
                storeMetric to records.filter { it.metric == storeMetric }
            },
            rangeStartSeconds = Instant.parse(from).epochSeconds + 1,
            rangeEndExclusiveSeconds = Instant.parse(to).epochSeconds,
        )
    }

    private suspend fun fetchAllByTime(
        run: SyncRunState,
        key: String,
        from: String,
        to: String,
    ): List<HeartRateEntry> = fetchAllByTimeTracked(run, key, from, to).rows

    private suspend fun fetchAllByTimeTracked(
        run: SyncRunState,
        key: String,
        from: String,
        to: String,
    ): TrackedRows {
        // Fetch the complete oldest hour before replacing legacy hourly activity records.
        val activity = key == "steps" || key == "calories"
        val queryFrom = if (activity) activityFrom(from) else from
        val all = mutableListOf<HeartRateEntry>()
        var next: String? = null
        // No page cap, same as the official app: follow next_key until
        // the server says there is no more. A repeated cursor stops the
        // loop so a misbehaving server cannot spin forever; activity
        // data treats that as incomplete instead of silently truncating,
        // and every other stream reports itself incomplete so absence
        // in it never deletes a stored record.
        while (true) {
            val res = run.api.getDataByTime(key, queryFrom, to, next).result
            if (res == null) {
                check(!activity) { "Missing $key data page" }
                return TrackedRows(all, complete = false)
            }
            all += res.dataList
            if (!res.hasMore) return TrackedRows(all, complete = true)
            if (res.nextKey.isNullOrEmpty() || res.nextKey == next) {
                check(!activity) { "Missing $key page cursor" }
                return TrackedRows(all, complete = false)
            }
            next = res.nextKey
        }
    }

    private fun activityFrom(from: String): String {
        val start = Instant.parse(from).epochSeconds
        return Instant.fromEpochSeconds(start - start.mod(3600L)).toString()
    }

    private suspend fun fetchAllMedicalByTimeTracked(
        run: SyncRunState,
        key: String,
        from: String,
        to: String,
    ): TrackedRows {
        val all = mutableListOf<HeartRateEntry>()
        var next: String? = null
        while (true) {
            val res = run.api.getMedicalDataByTime(key, from, to, next).result
                ?: return TrackedRows(all, complete = false)
            all += res.dataList
            if (!res.hasMore) return TrackedRows(all, complete = true)
            if (res.nextKey.isNullOrEmpty() || res.nextKey == next) {
                return TrackedRows(all, complete = false)
            }
            next = res.nextKey
        }
    }

    override suspend fun hasHistoryDataBefore(
        endEpochSeconds: Long,
        enabled: Set<String>,
    ): Boolean {
        if (!runMutex.tryLock()) {
            throw IllegalStateException("A sync run is already in progress")
        }
        try {
            return historyProbe.hasHistoryDataBefore(endEpochSeconds, enabled)
        } finally {
            runMutex.unlock()
        }
    }

    private suspend fun runMetric(run: SyncRunState, metric: String, block: suspend () -> Int) {
        setState(metric, SyncState.InProgress)
        try {
            setState(metric, SyncState.Success(run.authRetry.execute(block)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: SessionChangedDuringSyncException) {
            // Clean stop, not a failure: no failure is recorded, so
            // retry/auth classification stays exactly as it was.
            setState(metric, SyncState.Skipped)
        } catch (e: Exception) {
            if (!run.isSessionCurrent) {
                // The failure surfaced because the session ended
                // (auth refresh rejected after logout, stale workout
                // snapshot, ...): same clean Skipped outcome.
                setState(metric, SyncState.Skipped)
            } else {
                run.failures.recordFailure(e)
                setState(metric, SyncState.Error(run.failures.friendlyMessage(e)))
            }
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

        internal enum class SleepFetchKind { LATEST, BY_TIME, GUARDED_LATEST, GUARDED_BY_TIME }

        internal data class SleepFetchStep(val kind: SleepFetchKind, val keys: List<String>)

        /**
         * Sleep fetch coverage per mode, in execution order. Guarded steps
         * are fetched per key so one unsupported key cannot fail the
         * metric; unguarded steps are the required `sleep` coverage.
         */
        internal fun sleepFetchPlan(windowBound: Boolean): List<SleepFetchStep> {
            val watchKeys = listOf("watch_night_sleep", "watch_daytime_sleep")
            val openKey = MiFitnessParsers.OPEN_SLEEP_KEY
            val byTime = listOf(
                SleepFetchStep(SleepFetchKind.BY_TIME, listOf("sleep")),
                SleepFetchStep(SleepFetchKind.GUARDED_BY_TIME, watchKeys),
            )
            if (windowBound) {
                return byTime + SleepFetchStep(SleepFetchKind.GUARDED_BY_TIME, listOf(openKey))
            }
            return listOf(
                SleepFetchStep(SleepFetchKind.LATEST, listOf("sleep") + watchKeys),
            ) + byTime + listOf(
                SleepFetchStep(SleepFetchKind.GUARDED_LATEST, listOf(openKey)),
                SleepFetchStep(SleepFetchKind.GUARDED_BY_TIME, listOf(openKey)),
            )
        }
    }
}
