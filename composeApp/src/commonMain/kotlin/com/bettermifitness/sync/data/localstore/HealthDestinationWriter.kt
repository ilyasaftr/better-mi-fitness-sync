package com.bettermifitness.sync.data.localstore

import com.bettermifitness.sync.diagnostics.AppLog
import com.bettermifitness.sync.diagnostics.LogCategory

import com.bettermifitness.sync.health.HealthRecordDeleter
import com.bettermifitness.sync.health.HealthRecordIds
import com.bettermifitness.sync.health.HealthRecordRef
import com.bettermifitness.sync.health.HealthSampleWriter
import com.bettermifitness.sync.health.HealthTimePolicy
import com.bettermifitness.sync.health.WorkoutOverlapGeometry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/** Outcome of one destination-writer pass. */
data class DestinationWriteResult(
    val written: Int = 0,
    val failed: Int = 0,
    /** Records the platform cannot represent; never counted as written. */
    val unsupported: Int = 0,
    val writtenFingerprints: Set<String> = emptySet(),
    val failedFingerprints: Set<String> = emptySet(),
    val unsupportedFingerprints: Set<String> = emptySet(),
    val firstError: String? = null,
    /**
     * The caller's session fence tripped mid-pass (logout): the pass
     * stopped before the next batch/workout/retirement and the
     * remaining records stay pending under their account.
     */
    val sessionChanged: Boolean = false,
) {
    operator fun plus(other: DestinationWriteResult): DestinationWriteResult =
        DestinationWriteResult(
            written = written + other.written,
            failed = failed + other.failed,
            unsupported = unsupported + other.unsupported,
            writtenFingerprints = writtenFingerprints + other.writtenFingerprints,
            failedFingerprints = failedFingerprints + other.failedFingerprints,
            unsupportedFingerprints = unsupportedFingerprints + other.unsupportedFingerprints,
            firstError = firstError ?: other.firstError,
            sessionChanged = sessionChanged || other.sessionChanged,
        )
}

/**
 * Writes pending local-store records to Health, one metric family at a
 * time, checkpointing each batch in the store.
 *
 * Records are read in [BATCH_SIZE] batches (the platform writers chunk
 * further for HealthKit / Health Connect transport), marked WRITTEN with
 * their external ID after a successful write, and marked FAILED on
 * error so a later sync retries them from the store without refetching
 * from the cloud. A correction (needsRewrite) deletes the old Health
 * record by external ID before inserting the new one.
 *
 * Sibling records are pulled in where Health writes are not one-to-one
 * with store records: weight composition, blood pressure, and
 * temperature recombine by timestamp, and heart rate rewrites the whole
 * 5-minute Android window a corrected sample belongs to instead of
 * replacing the window with that one sample.
 */
class HealthDestinationWriter(
    private val store: LocalHealthRecordStore,
    private val healthWriter: HealthSampleWriter,
    private val deleter: HealthRecordDeleter,
) {
    /**
     * Writes every pending record of [familyMetrics] (store metric names,
     * see [CloudRecordMapper.familyMetrics]). Workouts are written one by
     * one with [workoutTimeoutMs] and progress callbacks, matching the
     * per-workout failure isolation sync has always had; other families
     * write in batches and stop at the first failed batch.
     */
    suspend fun writePending(
        accountId: String,
        familyMetrics: Set<String>,
        workoutTimeoutMs: Long = DEFAULT_WORKOUT_TIMEOUT_MS,
        onWorkoutProgress: (suspend (done: Int, total: Int) -> Unit)? = null,
        sessionFence: () -> Boolean = { true },
    ): DestinationWriteResult {
        // Logout fence (issue #71): a run whose session ended must not
        // mutate the store or Health at all, not even requeueing.
        if (!sessionFence()) return DestinationWriteResult(sessionChanged = true)
        // Records marked UNSUPPORTED by an earlier pass write now if
        // the platform gained support for their metric. Still-
        // unsupported metrics stay out of pending reads entirely.
        store.requeueUnsupported(
            accountId = accountId,
            familyMetrics = familyMetrics,
            stillUnsupportedMetrics = healthWriter.unsupportedMetrics +
                healthWriter.metricsShadowedBySibling.keys,
        )
        var result = DestinationWriteResult()
        val attempted = mutableSetOf<String>()
        // Workout payloads can be megabytes each (issue #135), so
        // workouts page in small batches instead of loading a whole
        // backlog of payloads into memory at once. Progress still
        // reports against the full pending count.
        val isWorkouts = CloudRecordMapper.METRIC_WORKOUTS in familyMetrics
        val batchSize = if (isWorkouts) WORKOUT_BATCH_SIZE else BATCH_SIZE
        val workoutTotal = if (isWorkouts) {
            store.pendingCountForMetrics(accountId, familyMetrics).toInt()
        } else {
            0
        }
        var workoutsAttempted = 0
        while (true) {
            // Cursor paging over pending rows, oldest first. The
            // cursor advances past every row read, attempted or
            // not, so a failed record never blocks the backlog and
            // no bind list grows with the pass (SQLite before 3.32
            // caps bind variables at 999).
            var afterTimestamp = Long.MIN_VALUE
            var afterFingerprint = ""
            while (true) {
                // Rechecked per batch: a long backlog stops at the next
                // batch boundary after logout; the rest stays pending.
                if (!sessionFence()) {
                    result += DestinationWriteResult(sessionChanged = true)
                    break
                }
                val page = store.pendingForDestination(
                    accountId = accountId,
                    limit = batchSize,
                    metrics = familyMetrics,
                    afterTimestamp = afterTimestamp,
                    afterFingerprint = afterFingerprint,
                )
                if (page.isEmpty()) break
                afterTimestamp = page.last().record.timestampSeconds
                afterFingerprint = page.last().record.fingerprint
                val pending = page.filterNot {
                    it.record.fingerprint in attempted
                }
                if (pending.isEmpty()) {
                    if (page.size < batchSize) break else continue
                }
                attempted += pending.map { it.record.fingerprint }
                val batchResult = writeBatch(
                    accountId,
                    pending,
                    workoutTimeoutMs,
                    onWorkoutProgress,
                    sessionFence,
                    workoutProgressOffset = workoutsAttempted,
                    workoutProgressTotal = workoutTotal,
                )
                if (isWorkouts) workoutsAttempted += pending.size
                result += batchResult
                // A failed batch stays FAILED for the next sync; do not spin
                // on it here. Other families still get their turn because the
                // caller invokes this per metric.
                if (batchResult.failed > 0 && CloudRecordMapper.METRIC_WORKOUTS !in familyMetrics) {
                    break
                }
                if (page.size < batchSize) break
            }
            // Range-replacement retirements (issue #106) delete their
            // Health copies only after the replacement records are
            // written; a failed write keeps the old records until the
            // retry lands. This also runs when nothing was pending, so a
            // process death between write and delete still migrates.
            if (result.failed > 0 || result.sessionChanged) break
            if (!sessionFence()) {
                result += DestinationWriteResult(sessionChanged = true)
                break
            }
            val retirements = processRetirements(accountId, familyMetrics, sessionFence)
            if (retirements.sessionChanged) {
                result += DestinationWriteResult(sessionChanged = true)
                break
            }
            // A confirmed heart-rate retirement delete removes the
            // whole Android window record; its surviving samples were
            // requeued and rewrite the window in the next loop turn.
            // They may already have been attempted in this pass, so
            // their fingerprints leave the attempted set. The loop
            // ends when a retirement pass requeues nothing, which is
            // the steady state: rewritten windows retire nothing.
            if (retirements.requeuedFingerprints.isEmpty()) break
            attempted -= retirements.requeuedFingerprints
        }
        if (result.written > 0 || result.failed > 0 || result.unsupported > 0) {
            AppLog.info(LogCategory.DESTINATION,
                "destination-write metrics=${familyMetrics.sorted()} " +
                    "written=${result.written} failed=${result.failed} " +
                    "unsupported=${result.unsupported}",
            )
        }
        return result
    }

    private suspend fun writeBatch(
        accountId: String,
        pending: List<PendingDestinationRecord>,
        workoutTimeoutMs: Long,
        onWorkoutProgress: (suspend (done: Int, total: Int) -> Unit)?,
        sessionFence: () -> Boolean,
        workoutProgressOffset: Int = 0,
        workoutProgressTotal: Int = 0,
    ): DestinationWriteResult {
        val families = pending.groupBy { CloudRecordMapper.familyOf(it.record.metric) }
        var result = DestinationWriteResult()
        for ((family, familyPending) in families) {
            if (!sessionFence()) {
                result += DestinationWriteResult(sessionChanged = true)
                break
            }
            result += if (family == CloudRecordMapper.METRIC_WORKOUTS) {
                writeWorkouts(
                    accountId,
                    familyPending,
                    workoutTimeoutMs,
                    onWorkoutProgress,
                    sessionFence,
                    progressOffset = workoutProgressOffset,
                    progressTotal = workoutProgressTotal,
                )
            } else {
                writeFamilyBatch(accountId, family, familyPending, sessionFence)
            }
            if (result.sessionChanged) break
        }
        return result
    }

    private suspend fun writeFamilyBatch(
        accountId: String,
        family: String,
        pending: List<PendingDestinationRecord>,
        sessionFence: () -> Boolean,
    ): DestinationWriteResult {
        if (!sessionFence()) return DestinationWriteResult(sessionChanged = true)
        var writable = pending
        var unsupportedResult = DestinationWriteResult()
        var unreadableResult = DestinationWriteResult()
        return try {
            val records = withSiblings(accountId, family, pending)
            // Records the platform cannot represent are marked
            // UNSUPPORTED, never WRITTEN and never counted as written:
            // metrics with no Health record type, and metrics shadowed
            // by a sibling the writer prefers (iOS skin temperature
            // next to body temperature). Their values still ride along
            // as siblings in the family write below; the platform
            // writer ignores what it cannot represent.
            val siblingMetricsByTimestamp = records
                .groupBy { it.timestampSeconds }
                .mapValues { (_, siblings) -> siblings.map { it.metric }.toSet() }
            val unsupported = pending.filter { item ->
                val metric = item.record.metric
                val shadowedBy = healthWriter.metricsShadowedBySibling[metric]
                metric in healthWriter.unsupportedMetrics ||
                    (shadowedBy != null &&
                        shadowedBy in siblingMetricsByTimestamp[item.record.timestampSeconds].orEmpty())
            }
            if (unsupported.isNotEmpty()) {
                store.markUnsupportedBatch(
                    accountId,
                    unsupported.map { it.record.fingerprint },
                )
                unsupportedResult = DestinationWriteResult(
                    unsupported = unsupported.size,
                    unsupportedFingerprints = unsupported.map { it.record.fingerprint }.toSet(),
                )
                writable = pending.filterNot {
                    it.record.fingerprint in unsupportedResult.unsupportedFingerprints
                }
            }
            // Records that cannot produce a Health sample (undecodable
            // payload, missing sibling/value) fail on their own; they
            // are never marked WRITTEN and never block the rest of the
            // batch. Their old Health copy is not deleted either.
            val reasons = CloudRecordMapper.unreadableReasons(
                family,
                writable.map { it.record },
                records,
            )
            if (reasons.isNotEmpty()) {
                val unreadable = writable.filter { it.record.fingerprint in reasons }
                writable = writable.filterNot { it.record.fingerprint in reasons }
                for (item in unreadable) {
                    val reason = reasons.getValue(item.record.fingerprint)
                    store.markFailed(accountId, item.record.fingerprint, error = reason)
                    AppLog.warn(LogCategory.DESTINATION,
                        "destination-write unreadable family=$family " +
                            "metric=${item.record.metric} " +
                            "fingerprint=${item.record.fingerprint} error=$reason",
                    )
                }
                unreadableResult = DestinationWriteResult(
                    failed = unreadable.size,
                    failedFingerprints = unreadable.map { it.record.fingerprint }.toSet(),
                    firstError = reasons.values.first(),
                )
            }
            if (writable.isEmpty()) return unsupportedResult + unreadableResult
            // Last check before the Health mutation itself: marking
            // unsupported/unreadable above is store bookkeeping, but
            // the delete + insert below must not land after logout.
            if (!sessionFence()) {
                return unsupportedResult + unreadableResult +
                    DestinationWriteResult(sessionChanged = true)
            }
            deleteCorrections(writable)
            writeFamily(
                family,
                records.filterNot { it.fingerprint in reasons },
            )
            store.markWrittenBatch(
                accountId = accountId,
                externalIdsByFingerprint = writable.associate {
                    it.record.fingerprint to CloudRecordMapper.externalId(it.record)
                },
                writtenAtSeconds = HealthTimePolicy.nowEpochSeconds(),
            )
            unsupportedResult + unreadableResult + DestinationWriteResult(
                written = writable.size,
                writtenFingerprints = writable.map { it.record.fingerprint }.toSet(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            store.markFailedBatch(
                accountId = accountId,
                fingerprints = writable.map { it.record.fingerprint },
                error = e.message,
            )
            AppLog.warn(LogCategory.DESTINATION,
                "destination-write failed family=$family count=${writable.size} error=${e.message}",
            )
            unsupportedResult + unreadableResult + DestinationWriteResult(
                failed = writable.size,
                failedFingerprints = writable.map { it.record.fingerprint }.toSet(),
                firstError = e.message,
            )
        }
    }

    private suspend fun writeWorkouts(
        accountId: String,
        pending: List<PendingDestinationRecord>,
        workoutTimeoutMs: Long,
        onWorkoutProgress: (suspend (done: Int, total: Int) -> Unit)?,
        sessionFence: () -> Boolean,
        progressOffset: Int = 0,
        progressTotal: Int = 0,
    ): DestinationWriteResult {
        // Progress counts the whole pending backlog, not this batch.
        val total = maxOf(progressTotal, progressOffset + pending.size)
        var result = DestinationWriteResult()
        for ((index, item) in pending.withIndex()) {
            // Rechecked per workout: each write is its own Health
            // mutation, so logout stops the next one, not the batch.
            if (!sessionFence()) {
                return result + DestinationWriteResult(sessionChanged = true)
            }
            onWorkoutProgress?.invoke(progressOffset + index, total)
            val payload = CloudRecordMapper.toWorkoutPayload(item.record)
            if (payload == null) {
                store.markFailed(
                    accountId,
                    item.record.fingerprint,
                    error = "Unreadable workout payload",
                )
                result += DestinationWriteResult(
                    failed = 1,
                    failedFingerprints = setOf(item.record.fingerprint),
                    firstError = "Unreadable workout payload",
                )
                continue
            }
            try {
                if (!sessionFence()) {
                    return result + DestinationWriteResult(sessionChanged = true)
                }
                deleteCorrections(listOf(item))
                val complete = withTimeout(workoutTimeoutMs) {
                    healthWriter.writeWorkouts(listOf(payload.session))
                }
                if (complete) {
                    store.markWritten(
                        accountId = accountId,
                        fingerprint = item.record.fingerprint,
                        externalId = CloudRecordMapper.externalId(item.record),
                        writtenAtSeconds = HealthTimePolicy.nowEpochSeconds(),
                    )
                    result += DestinationWriteResult(
                        written = 1,
                        writtenFingerprints = setOf(item.record.fingerprint),
                    )
                } else {
                    // Partial write (route/recover detail missing): stay
                    // FAILED so the next sync retries from the store.
                    val message = "Workout write incomplete; will retry on next sync"
                    store.markFailed(accountId, item.record.fingerprint, error = message)
                    result += DestinationWriteResult(
                        failed = 1,
                        failedFingerprints = setOf(item.record.fingerprint),
                        firstError = message,
                    )
                }
            } catch (e: TimeoutCancellationException) {
                val message = "Workout write timed out after ${workoutTimeoutMs / 1000}s"
                store.markFailed(accountId, item.record.fingerprint, error = message)
                result += DestinationWriteResult(
                    failed = 1,
                    failedFingerprints = setOf(item.record.fingerprint),
                    firstError = message,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                store.markFailed(accountId, item.record.fingerprint, error = e.message)
                result += DestinationWriteResult(
                    failed = 1,
                    failedFingerprints = setOf(item.record.fingerprint),
                    firstError = e.message,
                )
            }
        }
        onWorkoutProgress?.invoke(progressOffset + pending.size, total)
        return result
    }

    /**
     * Deletes Health copies of records retired by a range replacement
     * and finalizes them as tombstones. Only confirmed deletions
     * finalize (already-gone counts as confirmed); a delete that
     * could not be confirmed stays RETIRE_PENDING and retries on the
     * next sync instead of orphaning the Health copy.
     */
    private class RetirementOutcome(
        val sessionChanged: Boolean,
        val requeuedFingerprints: Set<String> = emptySet(),
    )

    private suspend fun processRetirements(
        accountId: String,
        familyMetrics: Set<String>,
        sessionFence: () -> Boolean,
    ): RetirementOutcome {
        val retirePending = store.retirePending(accountId, familyMetrics)
        if (retirePending.isEmpty()) return RetirementOutcome(sessionChanged = false)
        // Deleting Health copies after logout is still a write for
        // the signed-out session; retirements stay RETIRE_PENDING.
        if (!sessionFence()) return RetirementOutcome(sessionChanged = true)
        val refs = retirePending.map { item ->
            HealthRecordRef(
                metric = item.record.metric,
                timestampSeconds = item.record.timestampSeconds,
                externalId = item.externalId
                    ?: CloudRecordMapper.externalId(item.record),
                candidateIds = CloudRecordMapper.deleteCandidateIds(item.record),
            )
        }
        var deleteError: String? = null
        val failedRefs = try {
            deleter.deleteRecords(refs).toSet()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A deleter that throws confirms nothing: every retirement
            // stays RETIRE_PENDING and retries on the next sync. The
            // writes that already landed are not failed by this.
            deleteError = e.message ?: e::class.simpleName ?: "delete failed"
            AppLog.warn(LogCategory.DESTINATION,
                "destination-retire metrics=${familyMetrics.sorted()} " +
                    "delete failed error=$deleteError; will retry next sync",
            )
            refs.toSet()
        }
        val confirmed = retirePending.zip(refs)
            .filter { (_, ref) -> ref !in failedRefs }
            .map { (item, _) -> item }
        if (confirmed.isNotEmpty()) {
            store.finalizeRetired(
                accountId,
                confirmed.map { it.record.fingerprint },
            )
        }
        if (failedRefs.isNotEmpty()) {
            val failedItems = retirePending.zip(refs)
                .filter { (_, ref) -> ref in failedRefs }
                .map { (item, _) -> item }
            store.markRetireDeleteFailed(
                accountId = accountId,
                fingerprints = failedItems.map { it.record.fingerprint },
                error = deleteError
                    ?: "Health delete unconfirmed; will retry on next sync",
            )
            AppLog.warn(LogCategory.DESTINATION,
                "destination-retire metrics=${familyMetrics.sorted()} " +
                    "delete unconfirmed=${failedRefs.size}; will retry next sync",
            )
        }
        AppLog.info(LogCategory.DESTINATION,
            "destination-retire metrics=${familyMetrics.sorted()} " +
                "retired=${confirmed.size} pending=${retirePending.size - confirmed.size}",
        )
        return RetirementOutcome(
            sessionChanged = false,
            requeuedFingerprints = requeueRetirementSiblings(
                accountId,
                familyMetrics,
                confirmed,
            ),
        )
    }

    /**
     * Requeues surviving siblings of confirmed retirements whose
     * Health record is shared: the Android heart-rate window a
     * retired sample belonged to, and the combined blood-pressure,
     * temperature, or weight record a retired companion value was
     * deleted with. Only groups whose retirements all confirmed
     * requeue: rewriting while a retired record still shares the
     * Health record would race the retry of its delete, which
     * would then remove the rewritten record. The old record still
     * holds the siblings until then.
     */
    private suspend fun requeueRetirementSiblings(
        accountId: String,
        familyMetrics: Set<String>,
        confirmed: List<PendingDestinationRecord>,
    ): Set<String> {
        if (confirmed.isEmpty()) return emptySet()
        val stillPending = store.retirePending(accountId, familyMetrics)
        val requeued = mutableSetOf<String>()
        if (CloudRecordMapper.METRIC_HEART_RATE in familyMetrics) {
            val stillPendingWindows = stillPending
                .filter { it.record.metric == CloudRecordMapper.METRIC_HEART_RATE }
                .map { HealthRecordIds.heartRateWindowStart(it.record.timestampSeconds) }
                .toSet()
            val windows = confirmed
                .filter { it.record.metric == CloudRecordMapper.METRIC_HEART_RATE }
                .map { HealthRecordIds.heartRateWindowStart(it.record.timestampSeconds) }
                .filterNot { it in stillPendingWindows }
            if (windows.isNotEmpty()) {
                requeued += store.requeueWrittenHeartRateWindows(accountId, windows)
            }
        }
        val stillPendingTimestamps = stillPending
            .groupBy { CloudRecordMapper.familyOf(it.record.metric) }
            .mapValues { (_, items) ->
                items.map { it.record.timestampSeconds }.toSet()
            }
        val combinedFamilies = setOf(
            CloudRecordMapper.METRIC_WEIGHT,
            CloudRecordMapper.METRIC_BLOOD_PRESSURE,
            CloudRecordMapper.METRIC_TEMPERATURE,
        )
        val confirmedByFamily = confirmed
            .filter {
                CloudRecordMapper.familyOf(it.record.metric) in combinedFamilies
            }
            .groupBy { CloudRecordMapper.familyOf(it.record.metric) }
        for ((family, items) in confirmedByFamily) {
            val timestamps = items.map { it.record.timestampSeconds }
                .filterNot {
                    it in stillPendingTimestamps[family].orEmpty()
                }
            if (timestamps.isNotEmpty()) {
                requeued += store.requeueWrittenSiblings(
                    accountId = accountId,
                    metrics = CloudRecordMapper.familyMetrics(family),
                    timestamps = timestamps,
                )
            }
        }
        return requeued
    }

    /**
     * Reconciles background heart-rate samples in a range against
     * the heart-rate series of stored workouts overlapping it.
     * Samples inside a workout series window retire flagged
     * [CloudRecordMapper.FLAG_SUPPRESSED_BY_WORKOUT_HR] so the
     * workout copy is the only one Health aggregation weights;
     * flagged samples no stored workout covers any more (series
     * shrank, workout corrected away) come back. Source-deleted
     * tombstones carry no flag and never come back here. The
     * retirement deletes, sibling window rewrites, and restored
     * writes all run through [writePending] for the heart-rate
     * family, so both insertion orders converge: background first
     * retires after the workout lands, workout first keeps the
     * background samples from ever being written.
     */
    suspend fun reconcileWorkoutHeartRate(
        accountId: String,
        rangeStartSeconds: Long,
        rangeEndExclusiveSeconds: Long,
        sessionFence: () -> Boolean = { true },
    ): DestinationWriteResult {
        if (!sessionFence()) return DestinationWriteResult(sessionChanged = true)
        val workouts = store.recordsWithDestinationInRange(
            accountId = accountId,
            metric = CloudRecordMapper.METRIC_WORKOUTS,
            rangeStartSeconds = rangeStartSeconds,
            rangeEndExclusiveSeconds = rangeEndExclusiveSeconds,
        ).filter {
            it.state != DestinationState.RETIRED &&
                it.state != DestinationState.RETIRE_PENDING
        }.mapNotNull { CloudRecordMapper.toWorkoutPayload(it.record)?.session }
        val windows = WorkoutOverlapGeometry.heartRateWindows(workouts)
        val heartRate = store.recordsWithDestinationInRange(
            accountId = accountId,
            metric = CloudRecordMapper.METRIC_HEART_RATE,
            rangeStartSeconds = rangeStartSeconds,
            rangeEndExclusiveSeconds = rangeEndExclusiveSeconds,
        )
        val suppress = heartRate.filter { item ->
            item.state != DestinationState.RETIRED &&
                item.state != DestinationState.RETIRE_PENDING &&
                windows.any { it.contains(item.record.timestampSeconds) }
        }.map { it.record.fingerprint }
        val restore = heartRate.filter { item ->
            (item.state == DestinationState.RETIRED ||
                item.state == DestinationState.RETIRE_PENDING) &&
                item.record.flags and
                CloudRecordMapper.FLAG_SUPPRESSED_BY_WORKOUT_HR != 0L &&
                windows.none { it.contains(item.record.timestampSeconds) }
        }.map { it.record.fingerprint }
        if (suppress.isEmpty() && restore.isEmpty()) {
            // Still run the family pass: retirements marked at ingest
            // and pending samples from a failed write land here even
            // when the stored set already agrees with the workouts.
            return writePending(
                accountId = accountId,
                familyMetrics = setOf(CloudRecordMapper.METRIC_HEART_RATE),
                sessionFence = sessionFence,
            )
        }
        if (!sessionFence()) return DestinationWriteResult(sessionChanged = true)
        if (suppress.isNotEmpty()) {
            store.retireRecords(
                accountId = accountId,
                fingerprints = suppress,
                flagToSet = CloudRecordMapper.FLAG_SUPPRESSED_BY_WORKOUT_HR,
            )
        }
        if (restore.isNotEmpty()) {
            store.unretireRecords(
                accountId = accountId,
                fingerprints = restore,
                flagToClear = CloudRecordMapper.FLAG_SUPPRESSED_BY_WORKOUT_HR,
            )
        }
        AppLog.info(LogCategory.DESTINATION,
            "destination-hr-reconcile suppressed=${suppress.size} restored=${restore.size} " +
                "windows=${windows.size}",
        )
        return writePending(
            accountId = accountId,
            familyMetrics = setOf(CloudRecordMapper.METRIC_HEART_RATE),
            sessionFence = sessionFence,
        )
    }

    /** Deletes the previous Health copy of corrected records first. */
    private suspend fun deleteCorrections(pending: List<PendingDestinationRecord>) {
        val refs = pending
            .filter { it.needsRewrite && it.externalId != null }
            .map { item ->
                HealthRecordRef(
                    metric = item.record.metric,
                    timestampSeconds = item.record.timestampSeconds,
                    externalId = item.externalId!!,
                    candidateIds = CloudRecordMapper.deleteCandidateIds(item.record),
                )
            }
        if (refs.isNotEmpty()) {
            val failed = try {
                deleter.deleteRecords(refs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.warn(LogCategory.DESTINATION,
                    "destination-write correction delete failed error=${e.message}",
                )
                refs
            }
            if (failed.isNotEmpty()) {
                // The replacement insert upserts by the same ID, so an
                // unconfirmed correction delete does not block the write.
                AppLog.warn(LogCategory.DESTINATION,
                    "destination-write correction delete unconfirmed=${failed.size}",
                )
            }
        }
    }

    /**
     * Pending records plus already-written siblings a Health write needs:
     * companion values at the same timestamp, and the full heart-rate
     * windows pending samples belong to.
     */
    private suspend fun withSiblings(
        accountId: String,
        family: String,
        pending: List<PendingDestinationRecord>,
    ): List<LocalHealthRecord> {
        val pendingRecords = pending.map { it.record }
        val siblings = when (family) {
            CloudRecordMapper.METRIC_WEIGHT,
            CloudRecordMapper.METRIC_BLOOD_PRESSURE,
            CloudRecordMapper.METRIC_TEMPERATURE,
            -> store.recordsAtTimestamps(
                accountId = accountId,
                metrics = CloudRecordMapper.familyMetrics(family),
                timestamps = pendingRecords.map { it.timestampSeconds }.distinct(),
            )
            CloudRecordMapper.METRIC_HEART_RATE -> {
                val from = pendingRecords.minOf { it.timestampSeconds } - HR_WINDOW_SEC
                val to = pendingRecords.maxOf { it.timestampSeconds } + HR_WINDOW_SEC
                val windows = pendingRecords
                    .map {
                        HealthRecordIds.heartRateWindowStart(it.timestampSeconds)
                    }
                    .toSet()
                store.recordsInRange(
                    accountId = accountId,
                    metric = CloudRecordMapper.METRIC_HEART_RATE,
                    fromSeconds = from,
                    toSeconds = to,
                ).filter {
                    HealthRecordIds.heartRateWindowStart(it.timestampSeconds) in windows
                }
            }
            else -> emptyList()
        }
        // Pending copy wins over the sibling read of the same row.
        return (siblings.associateBy { it.fingerprint } +
            pendingRecords.associateBy { it.fingerprint }).values.toList()
    }

    private suspend fun writeFamily(family: String, records: List<LocalHealthRecord>) {
        when (family) {
            CloudRecordMapper.METRIC_HEART_RATE ->
                healthWriter.writeHeartRate(CloudRecordMapper.toHeartRateSamples(records))
            CloudRecordMapper.METRIC_RESTING_HEART_RATE ->
                healthWriter.writeRestingHeartRate(CloudRecordMapper.toHeartRateSamples(records))
            CloudRecordMapper.METRIC_SLEEP ->
                healthWriter.writeSleep(CloudRecordMapper.toSleepSessions(records))
            CloudRecordMapper.METRIC_HRV ->
                healthWriter.writeHrv(CloudRecordMapper.toHrvSamples(records))
            CloudRecordMapper.METRIC_STEPS ->
                healthWriter.writeSteps(CloudRecordMapper.toStepsRecords(records))
            CloudRecordMapper.METRIC_DISTANCE ->
                healthWriter.writeDistance(CloudRecordMapper.toDistanceSamples(records))
            CloudRecordMapper.METRIC_ACTIVE_CALORIES ->
                healthWriter.writeActiveCalories(
                    CloudRecordMapper.toActiveCaloriesSamples(records),
                )
            CloudRecordMapper.METRIC_SPO2 ->
                healthWriter.writeSpO2(CloudRecordMapper.toSpO2Samples(records))
            CloudRecordMapper.METRIC_WEIGHT ->
                healthWriter.writeWeight(CloudRecordMapper.toWeightMeasurements(records))
            CloudRecordMapper.METRIC_BLOOD_PRESSURE ->
                healthWriter.writeBloodPressure(
                    CloudRecordMapper.toBloodPressureSamples(records),
                )
            CloudRecordMapper.METRIC_TEMPERATURE ->
                healthWriter.writeTemperature(CloudRecordMapper.toTemperatureSamples(records))
            CloudRecordMapper.METRIC_VO2_MAX ->
                healthWriter.writeVo2Max(CloudRecordMapper.toVo2MaxSamples(records))
            else -> throw IllegalArgumentException("Unknown metric family: $family")
        }
    }

    companion object {
        /** Pending records per checkpointed batch. */
        const val BATCH_SIZE = 1_000

        /**
         * Pending workouts per batch. Workout payloads carry the
         * route and per-second series and can reach megabytes, so a
         * backlog pages through in small batches (issue #135).
         */
        const val WORKOUT_BATCH_SIZE = 5
        const val DEFAULT_WORKOUT_TIMEOUT_MS = 180_000L
        private const val HR_WINDOW_SEC = HealthRecordIds.HEART_RATE_WINDOW_SEC
    }
}
