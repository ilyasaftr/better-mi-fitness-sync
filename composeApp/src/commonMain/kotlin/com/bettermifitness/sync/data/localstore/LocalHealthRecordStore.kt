package com.bettermifitness.sync.data.localstore

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import com.bettermifitness.sync.data.localstore.db.HealthRecordDatabase
import com.bettermifitness.sync.data.localstore.db.Health_record
import com.bettermifitness.sync.sync.SyncMethod
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Local-first record store: the single source of truth fed by the one
 * configured sync method (Mi Cloud or direct Bluetooth, never both).
 *
 * Ingest only upserts here, in one transaction per batch; destination
 * writers read pending records and record outcomes, so a failed Health
 * write retries from the store without refetching. Dedupe key is the
 * linked identity hash (see [RecordIdentity]): same identity with
 * changed content is a correction and returns the destination row to
 * pending, whatever source delivered it.
 *
 * Records stay bound to [accountId] and logout keeps local data
 * (credentials only are cleared); [clearAccount] is only for the
 * explicit erase action in Settings.
 */
class LocalHealthRecordStore(
    private val database: HealthRecordDatabase,
    private val driver: SqlDriver,
) {
    private val queries = database.healthRecordQueries
    private val mutex = Mutex()

    suspend fun upsert(
        accountId: String,
        records: List<LocalHealthRecord>,
        destination: RecordDestination = RecordDestination.HEALTH,
    ): UpsertResult = mutex.withLock {
        var inserted = 0
        var duplicates = 0
        var corrected = 0
        queries.transaction {
            for (record in records) {
                when (upsertOne(accountId, record, destination).outcome) {
                    UpsertOutcome.INSERTED -> inserted++
                    UpsertOutcome.DUPLICATE -> duplicates++
                    UpsertOutcome.CORRECTED -> corrected++
                }
            }
        }
        UpsertResult(inserted = inserted, duplicatesSkipped = duplicates, corrected = corrected)
    }

    private class UpsertOneResult(
        val outcome: UpsertOutcome,
        /** Stored fingerprint the record landed on. */
        val fingerprint: String,
    )

    private fun upsertOne(
        accountId: String,
        input: LocalHealthRecord,
        destination: RecordDestination,
        allowResurrectRetired: Boolean = false,
    ): UpsertOneResult {
        // Point samples have no interval; drop any stray end time so
        // identity and content comparison agree.
        val record = if (RecordIdentity.isPointMetric(input.metric)) {
            input.copy(endTimestampSeconds = null)
        } else {
            input
        }
        val identityHash = RecordIdentity.identityHash(accountId, record)
        val existing = queries.getRecordByIdentityHash(accountId, identityHash)
            .executeAsOneOrNull()
            ?: queries.getRecordByFingerprint(accountId, record.fingerprint)
                .executeAsOneOrNull()

        if (existing == null) {
            queries.insertRecord(
                accountId = accountId,
                fingerprint = record.fingerprint,
                identityHash = identityHash,
                deviceId = record.deviceId,
                fileId = record.fileId,
                ingestRunId = record.ingestRunId,
                metric = record.metric,
                timestampSeconds = record.timestampSeconds,
                endTimestampSeconds = record.endTimestampSeconds,
                timezoneQuarterHours = record.timezoneQuarterHours?.toLong(),
                metricValue = record.value,
                source = record.source.name,
                payloadJson = record.payloadJson,
                flags = record.flags,
                observedAtSeconds = record.observedAtSeconds,
            )
            queries.insertDestinationPending(accountId, record.fingerprint, destination.name)
            return UpsertOneResult(UpsertOutcome.INSERTED, record.fingerprint)
        }

        // A retired tombstone only comes back through an authoritative
        // range replacement containing it; a plain re-ingest, even with
        // a different value, must not resurrect it next to its
        // replacement (issue #106).
        if (!allowResurrectRetired) {
            val state = queries.getDestination(
                accountId,
                existing.fingerprint,
                destination.name,
            ).executeAsOneOrNull()?.state
                ?.let { DestinationState.fromStorage(it) }
            if (state == DestinationState.RETIRE_PENDING ||
                state == DestinationState.RETIRED
            ) {
                return UpsertOneResult(UpsertOutcome.DUPLICATE, existing.fingerprint)
            }
        }

        if (existing.toLocalHealthRecord().hasSameContentAs(record)) {
            // Make sure the destination row exists; INSERT OR IGNORE keeps
            // an already-written row written.
            queries.insertDestinationPending(accountId, existing.fingerprint, destination.name)
            return UpsertOneResult(UpsertOutcome.DUPLICATE, existing.fingerprint)
        }

        // Correction: keep the stored fingerprint as row identity (the
        // match may have come from the identity hash under a different
        // fingerprint), move the content, and send the destination back
        // to pending for rewrite.
        queries.updateRecord(
            identityHash = identityHash,
            deviceId = record.deviceId,
            fileId = record.fileId,
            ingestRunId = record.ingestRunId,
            metric = record.metric,
            timestampSeconds = record.timestampSeconds,
            endTimestampSeconds = record.endTimestampSeconds,
            timezoneQuarterHours = record.timezoneQuarterHours?.toLong(),
            metricValue = record.value,
            source = record.source.name,
            payloadJson = record.payloadJson,
            flags = record.flags,
            observedAtSeconds = record.observedAtSeconds,
            accountId = accountId,
            fingerprint = existing.fingerprint,
        )
        queries.insertDestinationPending(accountId, existing.fingerprint, destination.name)
        queries.resetDestinationToPending(accountId, existing.fingerprint, destination.name)
        return UpsertOneResult(UpsertOutcome.CORRECTED, existing.fingerprint)
    }


    /**
     * Authoritative replacement of one metric over a time range
     * (issue #106). [records] is the complete new set for the range
     * (records outside it are upserted but retire nothing); stored
     * records overlapping the range that the new set does not contain
     * are marked RETIRE_PENDING, so the destination writer deletes
     * their Health copies after the replacement write succeeds and
     * they stay as tombstones a duplicate re-ingest cannot resurrect.
     * [tombstones] are legacy-identity rows to create retire-pending
     * when no local row exists yet (pre-local-store Health records),
     * so their Health copies are deleted by ID as migration.
     * A record in the new set that matches a retired row un-retires
     * it: the replacement set is authoritative for the range.
     */
    suspend fun replaceRange(
        accountId: String,
        metric: String,
        rangeStartSeconds: Long,
        rangeEndExclusiveSeconds: Long,
        records: List<LocalHealthRecord>,
        tombstones: List<LocalHealthRecord> = emptyList(),
        destination: RecordDestination = RecordDestination.HEALTH,
    ): RangeReplaceResult = mutex.withLock {
        var inserted = 0
        var duplicates = 0
        var corrected = 0
        val retired = mutableListOf<PendingDestinationRecord>()
        queries.transaction {
            val overlapping = queries.getRecordsByMetricOverlapping(
                accountId = accountId,
                metric = metric,
                destination = destination.name,
                rangeEndExclusive = rangeEndExclusiveSeconds,
                rangeStart = rangeStartSeconds,
            ).executeAsList().map { row ->
                PendingDestinationRecord(
                    record = LocalHealthRecord(
                        fingerprint = row.fingerprint,
                        metric = row.metric,
                        timestampSeconds = row.timestampSeconds,
                        endTimestampSeconds = row.endTimestampSeconds,
                        timezoneQuarterHours = row.timezoneQuarterHours?.toInt(),
                        value = row.metricValue,
                        source = SyncMethod.fromStorage(row.source),
                        payloadJson = row.payloadJson,
                        observedAtSeconds = row.observedAtSeconds,
                        deviceId = row.deviceId,
                        fileId = row.fileId,
                        ingestRunId = row.ingestRunId,
                        flags = row.flags,
                        identityHash = row.identityHash,
                    ),
                    destination = destination,
                    state = DestinationState.fromStorage(row.destinationState),
                    needsRewrite = row.destinationNeedsRewrite != 0L,
                    externalId = row.destinationExternalId,
                    lastError = row.destinationLastError,
                )
            }
            val matched = mutableSetOf<String>()
            for (record in records) {
                val result = upsertOne(
                    accountId, record, destination, allowResurrectRetired = true,
                )
                matched += result.fingerprint
                val state = queries.getDestination(
                    accountId,
                    result.fingerprint,
                    destination.name,
                ).executeAsOneOrNull()?.state
                    ?.let { DestinationState.fromStorage(it) }
                val wasRetired = state == DestinationState.RETIRE_PENDING ||
                    state == DestinationState.RETIRED
                if (wasRetired) {
                    queries.resetDestinationToPending(
                        accountId,
                        result.fingerprint,
                        destination.name,
                    )
                }
                when {
                    result.outcome == UpsertOutcome.INSERTED -> inserted++
                    wasRetired || result.outcome == UpsertOutcome.CORRECTED ->
                        corrected++
                    else -> duplicates++
                }
            }
            for (existing in overlapping) {
                if (existing.record.fingerprint in matched) continue
                if (existing.state == DestinationState.RETIRED) continue
                queries.setDestinationState(
                    state = DestinationState.RETIRE_PENDING.name,
                    accountId = accountId,
                    recordFingerprint = existing.record.fingerprint,
                    destination = destination.name,
                )
                retired += existing.copy(state = DestinationState.RETIRE_PENDING)
            }
            for (tombstone in tombstones) {
                val identityHash = RecordIdentity.identityHash(accountId, tombstone)
                val existing = queries.getRecordByIdentityHash(accountId, identityHash)
                    .executeAsOneOrNull()
                    ?: queries.getRecordByFingerprint(accountId, tombstone.fingerprint)
                        .executeAsOneOrNull()
                if (existing != null) continue
                queries.insertRecord(
                    accountId = accountId,
                    fingerprint = tombstone.fingerprint,
                    identityHash = identityHash,
                    deviceId = tombstone.deviceId,
                    fileId = tombstone.fileId,
                    ingestRunId = tombstone.ingestRunId,
                    metric = tombstone.metric,
                    timestampSeconds = tombstone.timestampSeconds,
                    endTimestampSeconds = tombstone.endTimestampSeconds,
                    timezoneQuarterHours = tombstone.timezoneQuarterHours?.toLong(),
                    metricValue = tombstone.value,
                    source = tombstone.source.name,
                    payloadJson = tombstone.payloadJson,
                    flags = tombstone.flags,
                    observedAtSeconds = tombstone.observedAtSeconds,
                )
                queries.insertDestinationPending(
                    accountId,
                    tombstone.fingerprint,
                    destination.name,
                )
                queries.setDestinationExternalId(
                    externalId = tombstone.fingerprint,
                    accountId = accountId,
                    recordFingerprint = tombstone.fingerprint,
                    destination = destination.name,
                )
                queries.setDestinationState(
                    state = DestinationState.RETIRE_PENDING.name,
                    accountId = accountId,
                    recordFingerprint = tombstone.fingerprint,
                    destination = destination.name,
                )
                retired += PendingDestinationRecord(
                    record = tombstone,
                    destination = destination,
                    state = DestinationState.RETIRE_PENDING,
                    needsRewrite = false,
                    externalId = tombstone.fingerprint,
                    lastError = null,
                )
            }
        }
        RangeReplaceResult(
            upsert = UpsertResult(
                inserted = inserted,
                duplicatesSkipped = duplicates,
                corrected = corrected,
            ),
            retired = retired,
        )
    }

    /** Retired rows whose Health copy still has to be deleted. */
    suspend fun retirePending(
        accountId: String,
        metrics: Set<String>,
        destination: RecordDestination = RecordDestination.HEALTH,
    ): List<PendingDestinationRecord> = mutex.withLock {
        if (metrics.isEmpty()) {
            emptyList()
        } else {
            queries.getRetirePendingForDestination(
                accountId = accountId,
                destination = destination.name,
                metrics = metrics,
            ).executeAsList().map { row ->
                PendingDestinationRecord(
                    record = LocalHealthRecord(
                        fingerprint = row.fingerprint,
                        metric = row.metric,
                        timestampSeconds = row.timestampSeconds,
                        endTimestampSeconds = row.endTimestampSeconds,
                        timezoneQuarterHours = row.timezoneQuarterHours?.toInt(),
                        value = row.metricValue,
                        source = SyncMethod.fromStorage(row.source),
                        payloadJson = row.payloadJson,
                        observedAtSeconds = row.observedAtSeconds,
                        deviceId = row.deviceId,
                        fileId = row.fileId,
                        ingestRunId = row.ingestRunId,
                        flags = row.flags,
                        identityHash = row.identityHash,
                    ),
                    destination = destination,
                    state = DestinationState.fromStorage(row.destinationState),
                    needsRewrite = row.destinationNeedsRewrite != 0L,
                    externalId = row.destinationExternalId,
                    lastError = row.destinationLastError,
                )
            }
        }
    }

    /** Health copies deleted; rows stay as RETIRED tombstones. */
    suspend fun finalizeRetired(
        accountId: String,
        fingerprints: Collection<String>,
        destination: RecordDestination = RecordDestination.HEALTH,
    ) = mutex.withLock {
        queries.transaction {
            for (fingerprint in fingerprints) {
                queries.setDestinationState(
                    state = DestinationState.RETIRED.name,
                    accountId = accountId,
                    recordFingerprint = fingerprint,
                    destination = destination.name,
                )
            }
        }
    }

    suspend fun pendingForDestination(
        accountId: String,
        destination: RecordDestination = RecordDestination.HEALTH,
        limit: Int = DEFAULT_PENDING_LIMIT,
        metrics: Set<String>? = null,
    ): List<PendingDestinationRecord> = mutex.withLock {
        val rows = if (metrics == null) {
            queries.getPendingForDestination(accountId, destination.name, limit.toLong())
                .executeAsList()
                .map { row ->
                    PendingDestinationRecord(
                        record = LocalHealthRecord(
                            fingerprint = row.fingerprint,
                            metric = row.metric,
                            timestampSeconds = row.timestampSeconds,
                            endTimestampSeconds = row.endTimestampSeconds,
                            timezoneQuarterHours = row.timezoneQuarterHours?.toInt(),
                            value = row.metricValue,
                            source = SyncMethod.fromStorage(row.source),
                            payloadJson = row.payloadJson,
                            observedAtSeconds = row.observedAtSeconds,
                            deviceId = row.deviceId,
                            fileId = row.fileId,
                            ingestRunId = row.ingestRunId,
                            flags = row.flags,
                            identityHash = row.identityHash,
                        ),
                        destination = destination,
                        state = DestinationState.fromStorage(row.destinationState),
                        needsRewrite = row.destinationNeedsRewrite != 0L,
                        externalId = row.destinationExternalId,
                        lastError = row.destinationLastError,
                    )
                }
        } else {
            queries.getPendingForDestinationMetrics(
                accountId = accountId,
                destination = destination.name,
                metrics = metrics,
                limit = limit.toLong(),
            ).executeAsList().map { row ->
                PendingDestinationRecord(
                    record = LocalHealthRecord(
                        fingerprint = row.fingerprint,
                        metric = row.metric,
                        timestampSeconds = row.timestampSeconds,
                        endTimestampSeconds = row.endTimestampSeconds,
                        timezoneQuarterHours = row.timezoneQuarterHours?.toInt(),
                        value = row.metricValue,
                        source = SyncMethod.fromStorage(row.source),
                        payloadJson = row.payloadJson,
                        observedAtSeconds = row.observedAtSeconds,
                        deviceId = row.deviceId,
                        fileId = row.fileId,
                        ingestRunId = row.ingestRunId,
                        flags = row.flags,
                        identityHash = row.identityHash,
                    ),
                    destination = destination,
                    state = DestinationState.fromStorage(row.destinationState),
                    needsRewrite = row.destinationNeedsRewrite != 0L,
                    externalId = row.destinationExternalId,
                    lastError = row.destinationLastError,
                )
            }
        }
        rows
    }

    /** One record with its destination state, whatever that state is. */
    suspend fun recordWithDestination(
        accountId: String,
        fingerprint: String,
        destination: RecordDestination = RecordDestination.HEALTH,
    ): PendingDestinationRecord? = mutex.withLock {
        queries.getRecordWithDestination(
            accountId = accountId,
            fingerprint = fingerprint,
            destination = destination.name,
        ).executeAsOneOrNull()?.let { row ->
            PendingDestinationRecord(
                record = LocalHealthRecord(
                    fingerprint = row.fingerprint,
                    metric = row.metric,
                    timestampSeconds = row.timestampSeconds,
                    endTimestampSeconds = row.endTimestampSeconds,
                    timezoneQuarterHours = row.timezoneQuarterHours?.toInt(),
                    value = row.metricValue,
                    source = SyncMethod.fromStorage(row.source),
                    payloadJson = row.payloadJson,
                    observedAtSeconds = row.observedAtSeconds,
                    deviceId = row.deviceId,
                    fileId = row.fileId,
                    ingestRunId = row.ingestRunId,
                    flags = row.flags,
                    identityHash = row.identityHash,
                ),
                destination = destination,
                state = DestinationState.fromStorage(row.destinationState),
                needsRewrite = row.destinationNeedsRewrite != 0L,
                externalId = row.destinationExternalId,
                lastError = row.destinationLastError,
            )
        }
    }

    /** Sibling records of a metric family at [timestamps] (any state). */
    suspend fun recordsAtTimestamps(
        accountId: String,
        metrics: Set<String>,
        timestamps: Collection<Long>,
    ): List<LocalHealthRecord> = mutex.withLock {
        if (timestamps.isEmpty()) {
            emptyList()
        } else {
            queries.getRecordsByMetricsAtTimestamps(
                accountId = accountId,
                metrics = metrics,
                timestamps = timestamps,
            ).executeAsList().map { it.toLocalHealthRecord() }
        }
    }

    /** Records of one metric in a time range (any destination state). */
    suspend fun recordsInRange(
        accountId: String,
        metric: String,
        fromSeconds: Long,
        toSeconds: Long,
    ): List<LocalHealthRecord> = mutex.withLock {
        queries.getRecordsByMetricRange(
            accountId = accountId,
            metric = metric,
            fromSeconds = fromSeconds,
            toSeconds = toSeconds,
        ).executeAsList().map { it.toLocalHealthRecord() }
    }

    suspend fun markWritten(
        accountId: String,
        fingerprint: String,
        destination: RecordDestination = RecordDestination.HEALTH,
        externalId: String?,
        writtenAtSeconds: Long,
    ) = mutex.withLock {
        queries.markDestinationWritten(
            externalId = externalId,
            writtenAtSeconds = writtenAtSeconds,
            accountId = accountId,
            recordFingerprint = fingerprint,
            destination = destination.name,
        )
    }

    suspend fun markFailed(
        accountId: String,
        fingerprint: String,
        destination: RecordDestination = RecordDestination.HEALTH,
        error: String?,
    ) = mutex.withLock {
        queries.markDestinationFailed(
            lastError = error,
            accountId = accountId,
            recordFingerprint = fingerprint,
            destination = destination.name,
        )
    }

    /** Checkpoint a whole written batch in one transaction. */
    suspend fun markWrittenBatch(
        accountId: String,
        externalIdsByFingerprint: Map<String, String?>,
        destination: RecordDestination = RecordDestination.HEALTH,
        writtenAtSeconds: Long,
    ) = mutex.withLock {
        queries.transaction {
            for ((fingerprint, externalId) in externalIdsByFingerprint) {
                queries.markDestinationWritten(
                    externalId = externalId,
                    writtenAtSeconds = writtenAtSeconds,
                    accountId = accountId,
                    recordFingerprint = fingerprint,
                    destination = destination.name,
                )
            }
        }
    }

    suspend fun markFailedBatch(
        accountId: String,
        fingerprints: Collection<String>,
        destination: RecordDestination = RecordDestination.HEALTH,
        error: String?,
    ) = mutex.withLock {
        queries.transaction {
            for (fingerprint in fingerprints) {
                queries.markDestinationFailed(
                    lastError = error,
                    accountId = accountId,
                    recordFingerprint = fingerprint,
                    destination = destination.name,
                )
            }
        }
    }

    suspend fun recordCount(accountId: String): Long = mutex.withLock {
        queries.getRecordCount(accountId).executeAsOne()
    }

    /**
     * Logical size of the whole database in used pages,
     * `(page_count - freelist_count) * page_size`. Not the file size:
     * freed pages stay in the file until VACUUM, and the WAL sidecar
     * would make a file reading jump around. Whole-database, not
     * per-account, so callers must not label it as one account's size.
     */
    suspend fun databaseSizeBytes(): Long = mutex.withLock {
        usedBytes(
            pageCount = pragmaLong("page_count"),
            pageSize = pragmaLong("page_size"),
            freelistCount = pragmaLong("freelist_count"),
        )
    }

    private fun pragmaLong(name: String): Long =
        driver.executeQuery(
            identifier = null,
            sql = "PRAGMA $name",
            mapper = { cursor ->
                QueryResult.Value(
                    if (cursor.next().value) cursor.getLong(0) ?: 0L else 0L,
                )
            },
            parameters = 0,
        ).value

    suspend fun pendingCount(
        accountId: String,
        destination: RecordDestination = RecordDestination.HEALTH,
    ): Long = mutex.withLock {
        queries.getPendingCount(accountId, destination.name).executeAsOne()
    }

    /** Newest stored data point; the boundary a method switch starts after. */
    suspend fun latestRecordTimestamp(accountId: String): Long? = mutex.withLock {
        queries.getLatestRecordTimestamp(accountId).executeAsOne().latest
    }

    suspend fun startSyncRun(run: SyncRun) = mutex.withLock {
        queries.insertSyncRun(
            id = run.id,
            accountId = run.accountId,
            method = run.method.name,
            startedAtSeconds = run.startedAtSeconds,
        )
    }

    suspend fun finishSyncRun(run: SyncRun) = mutex.withLock {
        queries.finishSyncRun(
            finishedAtSeconds = run.finishedAtSeconds,
            insertedCount = run.insertedCount.toLong(),
            duplicateCount = run.duplicateCount.toLong(),
            correctedCount = run.correctedCount.toLong(),
            writtenCount = run.writtenCount.toLong(),
            failedCount = run.failedCount.toLong(),
            error = run.error,
            id = run.id,
        )
    }

    suspend fun recentSyncRuns(accountId: String, limit: Int = 20): List<SyncRun> =
        mutex.withLock {
            queries.getRecentSyncRuns(accountId, limit.toLong()).executeAsList().map { row ->
                SyncRun(
                    id = row.id,
                    accountId = row.accountId,
                    method = SyncMethod.fromStorage(row.method),
                    startedAtSeconds = row.startedAtSeconds,
                    finishedAtSeconds = row.finishedAtSeconds,
                    insertedCount = row.insertedCount.toInt(),
                    duplicateCount = row.duplicateCount.toInt(),
                    correctedCount = row.correctedCount.toInt(),
                    writtenCount = row.writtenCount.toInt(),
                    failedCount = row.failedCount.toInt(),
                    error = row.error,
                )
            }
        }

    /** Explicit erase of one account's local data; never called implicitly. */
    suspend fun clearAccount(accountId: String) = mutex.withLock {
        queries.transaction {
            queries.deleteAccountDestinations(accountId)
            queries.deleteAccountRecords(accountId)
            queries.deleteAccountSyncRuns(accountId)
        }
    }

    private enum class UpsertOutcome { INSERTED, DUPLICATE, CORRECTED }

    companion object {
        const val DEFAULT_PENDING_LIMIT = 1_000

        internal fun usedBytes(pageCount: Long, pageSize: Long, freelistCount: Long): Long =
            (pageCount - freelistCount).coerceAtLeast(0L) * pageSize.coerceAtLeast(0L)
    }
}

private fun Health_record.toLocalHealthRecord(): LocalHealthRecord = LocalHealthRecord(
    fingerprint = fingerprint,
    metric = metric,
    timestampSeconds = timestampSeconds,
    endTimestampSeconds = endTimestampSeconds,
    timezoneQuarterHours = timezoneQuarterHours?.toInt(),
    value = metricValue,
    source = SyncMethod.fromStorage(source),
    payloadJson = payloadJson,
    observedAtSeconds = observedAtSeconds,
    deviceId = deviceId,
    fileId = fileId,
    ingestRunId = ingestRunId,
    flags = flags,
    identityHash = identityHash,
)
