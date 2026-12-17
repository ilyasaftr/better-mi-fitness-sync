package com.bettermifitness.sync.data.repository

import com.bettermifitness.sync.data.localstore.CloudIngestor
import com.bettermifitness.sync.data.localstore.CloudRecordMapper
import com.bettermifitness.sync.data.localstore.HealthDestinationWriter
import com.bettermifitness.sync.data.localstore.LocalHealthRecord
import com.bettermifitness.sync.data.localstore.LocalHealthRecordStore
import com.bettermifitness.sync.diagnostics.AppLog
import com.bettermifitness.sync.diagnostics.LogCategory
import com.bettermifitness.sync.data.localstore.SyncRun
import com.bettermifitness.sync.data.localstore.UpsertResult
import com.bettermifitness.sync.health.HealthTimePolicy
import com.bettermifitness.sync.sync.SyncMethod
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock
import com.bettermifitness.sync.data.localstore.finishSyncRun
import com.bettermifitness.sync.data.localstore.startSyncRun

/**
 * Local-store ingest pipeline shared by every metric: parsed records
 * are upserted into the store, then Health is written from the store
 * by the destination writer, with sync-run log counts recorded either
 * into the run's [RunLogContext] or as a standalone run row when the
 * metric runs outside a logged run. Stateless apart from its ports;
 * per-run state arrives as [SyncRunState].
 */
internal class IngestPipeline(
    private val localStore: LocalHealthRecordStore,
    private val ingestor: CloudIngestor,
    private val destinationWriter: HealthDestinationWriter,
    private val activeUserId: () -> String?,
) {
    fun newRunId(): String =
        "run-" + HealthTimePolicy.nowEpochSeconds() + "-" +
            kotlin.random.Random.nextLong().toULong().toString(16)

    /**
     * Ingest one metric into the local store, then write Health from the
     * store via the destination writer. Pending records from earlier
     * failed writes ride along, so they retry without refetching. A
     * destination failure fails the metric and leaves the records
     * FAILED in the store for the next sync.
     */
    suspend fun ingestAndDestinationWrite(
        run: SyncRunState,
        metricKey: String,
        fetchedCount: Int,
        records: List<LocalHealthRecord>,
    ) = ingestAndWrite(run, metricKey, fetchedCount, records) { accountId, runId ->
        ingestor.ingest(
            accountId = accountId,
            metricKey = metricKey,
            fetchedCount = fetchedCount,
            records = records.map { it.copy(ingestRunId = runId) },
            source = run.source,
        )
    }

    /**
     * Range-replacement variant for background activity (issue #106):
     * the records are the authoritative set for the range, omitted
     * stored rows retire, and legacy tombstones migrate old Health
     * IDs. The destination writer deletes retired Health copies
     * after the replacement write succeeds.
     */
    suspend fun ingestReplacementAndDestinationWrite(
        run: SyncRunState,
        metricKey: String,
        fetchedCount: Int,
        records: List<LocalHealthRecord>,
        rangeStartSeconds: Long,
        rangeEndExclusiveSeconds: Long,
        tombstones: List<LocalHealthRecord>,
    ) = ingestReplacementFamilyAndDestinationWrite(
        run = run,
        metricKey = metricKey,
        fetchedCount = fetchedCount,
        replacements = listOf(metricKey to records),
        rangeStartSeconds = rangeStartSeconds,
        rangeEndExclusiveSeconds = rangeEndExclusiveSeconds,
        tombstones = tombstones,
    )

    /**
     * Authoritative replacement for a whole metric family: every
     * store metric in [replacements] is replaced over the range,
     * including ones whose new set is empty, so a companion value
     * that disappeared from the source (a blood-pressure pulse, a
     * body-composition field) retires instead of lingering. Callers
     * only use this when the fetch is provably complete for the
     * range; an absent record then means the source deleted it,
     * never that a page or a sub-stream went missing. One
     * destination write for the family runs after all replacements
     * land, so sibling records rewrite together.
     */
    suspend fun ingestReplacementFamilyAndDestinationWrite(
        run: SyncRunState,
        metricKey: String,
        fetchedCount: Int,
        replacements: List<Pair<String, List<LocalHealthRecord>>>,
        rangeStartSeconds: Long,
        rangeEndExclusiveSeconds: Long,
        tombstones: List<LocalHealthRecord> = emptyList(),
    ) {
        val records = replacements.flatMap { it.second }
        ingestAndWrite(run, metricKey, fetchedCount, records) { accountId, runId ->
            var total = UpsertResult()
            for ((storeMetric, storeRecords) in replacements) {
                val result = ingestor.ingestReplacement(
                    accountId = accountId,
                    metricKey = storeMetric,
                    fetchedCount = storeRecords.size,
                    records = storeRecords.map { it.copy(ingestRunId = runId) },
                    source = run.source,
                    rangeStartSeconds = rangeStartSeconds,
                    rangeEndExclusiveSeconds = rangeEndExclusiveSeconds,
                    tombstones = if (storeMetric == metricKey) {
                        tombstones.map { it.copy(ingestRunId = runId) }
                    } else {
                        emptyList()
                    },
                )
                total = UpsertResult(
                    inserted = total.inserted + result.inserted,
                    duplicatesSkipped = total.duplicatesSkipped + result.duplicatesSkipped,
                    corrected = total.corrected + result.corrected,
                )
            }
            total
        }
    }

    private suspend fun ingestAndWrite(
        run: SyncRunState,
        metricKey: String,
        fetchedCount: Int,
        records: List<LocalHealthRecord>,
        ingest: suspend (accountId: String, runId: String) -> UpsertResult,
    ) {
        val accountId = run.boundUserId ?: activeUserId()
            ?: throw IllegalStateException("Not logged in — call activate() first")
        // Logout fence (issue #71): nothing is stored for a session
        // that already ended while the fetch was in flight.
        run.requireSessionCurrent()
        val context = run.logContext?.takeIf { it.accountId == accountId }
        val runId = context?.id ?: newRunId()
        val startedAt = HealthTimePolicy.nowEpochSeconds()
        if (context == null) {
            localStore.startSyncRun(
                SyncRun(runId, accountId, run.source, startedAt),
            )
        }
        var inserted = 0
        var duplicates = 0
        var corrected = 0
        var written = 0
        var failed = 0
        var error: String? = null
        try {
            val result = ingest(accountId, runId)
            inserted = result.inserted
            duplicates = result.duplicatesSkipped
            corrected = result.corrected
            // Fence between ingest and destination write: records
            // ingested just before logout stay pending under their
            // account and land on the next same-account sign-in.
            run.requireSessionCurrent()
            val destination = destinationWriter.writePending(
                accountId = accountId,
                familyMetrics = CloudRecordMapper.familyMetrics(metricKey),
                sessionFence = { run.isSessionCurrent },
            )
            written = destination.written
            failed = destination.failed
            if (destination.sessionChanged) {
                throw SessionChangedDuringSyncException()
            }
            AppLog.info(LogCategory.DESTINATION,
                "destination metric=$metricKey mapped=${records.size} " +
                    "healthWritten=$written healthFailed=$failed " +
                    "healthUnsupported=${destination.unsupported}",
            )
            if (destination.failed > 0) {
                throw IllegalStateException(
                    destination.firstError ?: "Health write failed for $metricKey",
                )
            }
        } catch (e: SessionChangedDuringSyncException) {
            // Clean stop: counts already recorded stand, no error.
            throw e
        } catch (e: CancellationException) {
            error = e.message
            throw e
        } catch (e: Exception) {
            if (failed == 0 && written == 0) failed = records.size
            error = e.message
            AppLog.warn(LogCategory.DESTINATION,
                "destination metric=$metricKey mapped=${records.size} " +
                    "healthWritten=$written healthFailed=$failed error=${e.message}",
            )
            throw e
        } finally {
            recordRunCounts(
                context, runId, accountId, run.source, startedAt,
                inserted, duplicates, corrected, written, failed, error,
            )
        }
    }

    suspend fun recordRunCounts(
        context: RunLogContext?,
        runId: String,
        accountId: String,
        source: SyncMethod,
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
                        method = source,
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
}
