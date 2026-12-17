package com.bettermifitness.sync.data.repository

import com.bettermifitness.sync.data.api.HeartRateSample
import com.bettermifitness.sync.data.api.MiDirectApi
import com.bettermifitness.sync.data.api.WorkoutSession
import com.bettermifitness.sync.data.localstore.CloudIngestor
import com.bettermifitness.sync.data.localstore.CloudRecordMapper
import com.bettermifitness.sync.data.localstore.DestinationState
import com.bettermifitness.sync.data.localstore.HealthDestinationWriter
import com.bettermifitness.sync.data.localstore.LocalHealthRecordStore
import com.bettermifitness.sync.diagnostics.AppLog
import com.bettermifitness.sync.diagnostics.LogCategory
import com.bettermifitness.sync.data.localstore.SyncRun
import com.bettermifitness.sync.data.parse.MiFitnessParsers
import com.bettermifitness.sync.data.preferences.SyncedWorkoutState
import com.bettermifitness.sync.data.preferences.SyncedWorkoutStore
import com.bettermifitness.sync.health.HealthDataNormalizer
import com.bettermifitness.sync.health.HealthTimePolicy
import com.bettermifitness.sync.health.WorkoutWritePlanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import com.bettermifitness.sync.data.localstore.startSyncRun

/** Synced-mark snapshot bound to the account it was captured for. */
internal data class BoundSyncedWorkoutState(
    val state: SyncedWorkoutState,
    val userId: String?,
)

/**
 * Workout metric extracted from HealthRepository: synced-mark capture,
 * skip-unchanged, stale-mark invalidation, order-preserving parallel
 * FDS enrichment under the shared fetch semaphore, store ingest, and
 * destination write with mark-after-complete-write. The ordering
 * invariants are documented at each step in [processWorkouts]; this
 * class is stateless apart from its ports, with per-run state passed
 * in as [SyncRunState].
 */
internal class WorkoutSyncer(
    private val activeUserId: () -> String?,
    private val syncedWorkouts: SyncedWorkoutStore,
    private val localStore: LocalHealthRecordStore,
    private val ingestor: CloudIngestor,
    private val destinationWriter: HealthDestinationWriter,
    private val pipeline: IngestPipeline,
    private val fetchSemaphore: Semaphore,
    private val onWorkoutProgress: suspend (done: Int, total: Int) -> Unit,
) {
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
    suspend fun captureSyncedWorkoutState(
        userId: String?,
    ): Result<BoundSyncedWorkoutState> =
        try {
            if (!WorkoutWritePlanner.isMarkSnapshotCurrent(
                    userId,
                    activeUserId(),
                )
            ) {
                throw IllegalStateException("Account changed during sync")
            }
            val state = syncedWorkouts.syncedWorkoutState()
            if (!WorkoutWritePlanner.isMarkSnapshotCurrent(
                    userId,
                    activeUserId(),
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
    suspend fun processWorkouts(
        run: SyncRunState,
        parsed: List<WorkoutSession>,
        hrSamples: List<HeartRateSample>,
        syncedState: Result<BoundSyncedWorkoutState>,
    ): Int {
        // Logout fence (issue #71): a session that ended during the
        // fetch stops here as Skipped, before marks, ingest, or writes.
        run.requireSessionCurrent()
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
                activeUserId(),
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
        val accountId = run.boundUserId ?: activeUserId()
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
        AppLog.info(LogCategory.SYNC,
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
            run.requireSessionCurrent()
            syncedWorkouts.removeSyncedWorkouts(staleIds, storedState.generation)
        }

        run.requireSessionCurrent()
        val enriched = enrichWorkouts(run, pending, hrSamples)
        val context = run.logContext?.takeIf { it.accountId == accountId }
        val runId = context?.id ?: pipeline.newRunId()
        val runStartedAt = HealthTimePolicy.nowEpochSeconds()
        if (context == null) {
            localStore.startSyncRun(SyncRun(runId, accountId, run.source, runStartedAt))
        }
        val ingestNow = HealthTimePolicy.nowEpochSeconds()
        val workoutRecordsByIndex = enriched.mapIndexed { index, enrichment ->
            CloudRecordMapper.workout(
                session = enrichment.session,
                summaryFingerprint = WorkoutWritePlanner.summaryFingerprint(pending[index]),
                complete = enrichment.complete &&
                    !WorkoutWritePlanner.isTimeClamped(enrichment.session, ingestNow),
                observedAtSeconds = ingestNow,
                ingestRunId = runId,
                source = run.source,
            )
        }
        val workoutRecords = workoutRecordsByIndex.filterNotNull()
        // Normalization-rejected workouts (e.g. over 24 hours) never
        // enter the store; they count as incomplete, as before.
        val rejectedCount = enriched.size - workoutRecords.size
        // Enrichment fetches with the bound client; if logout landed
        // meanwhile, nothing enriched is stored for that session.
        run.requireSessionCurrent()
        val ingestResult = try {
            ingestor.ingest(
                accountId = accountId,
                metricKey = CloudRecordMapper.METRIC_WORKOUTS,
                fetchedCount = pending.size,
                records = workoutRecords,
                source = run.source,
            )
        } catch (e: Exception) {
            pipeline.recordRunCounts(
                context, runId, accountId, run.source, runStartedAt,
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
            run.requireSessionCurrent()
            val destination = destinationWriter.writePending(
                accountId = accountId,
                familyMetrics = setOf(CloudRecordMapper.METRIC_WORKOUTS),
                workoutTimeoutMs = WORKOUT_WRITE_TIMEOUT_MS,
                onWorkoutProgress = { done, total ->
                    onWorkoutProgress(done, total)
                },
                sessionFence = { run.isSessionCurrent },
            )
            writtenWorkouts = destination.written
            failedWorkouts += destination.failed
            if (destination.sessionChanged) {
                throw SessionChangedDuringSyncException()
            }
            // Keep the synced marks in step during the transition: only
            // after a complete write, only when enrichment got the
            // detail a later sync could still add, and only when
            // normalization did not clamp the interval.
            run.requireSessionCurrent()
            enriched.forEachIndexed { index, enrichment ->
                run.requireSessionCurrent()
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
        } catch (e: SessionChangedDuringSyncException) {
            // Clean stop: written counts stand, marks stay unwritten
            // (the WRITTEN store records suppress any re-import).
            throw e
        } catch (e: Exception) {
            workoutError = e.message
            throw e
        } finally {
            AppLog.info(LogCategory.DESTINATION,
                "destination metric=workouts mapped=${workoutRecords.size} " +
                    "healthWritten=$writtenWorkouts healthFailed=$failedWorkouts",
            )
            pipeline.recordRunCounts(
                context, runId, accountId, run.source, runStartedAt,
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
        hrSamples: List<HeartRateSample>,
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
        hrSamples: List<HeartRateSample>,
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
        hrSamples: List<HeartRateSample>,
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

    companion object {
        private const val WORKOUT_WRITE_TIMEOUT_MS = 180_000L
    }
}
