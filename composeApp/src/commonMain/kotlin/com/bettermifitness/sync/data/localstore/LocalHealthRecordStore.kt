package com.bettermifitness.sync.data.localstore

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import com.bettermifitness.sync.data.localstore.db.GetExportRecords
import com.bettermifitness.sync.data.localstore.db.GetPendingForDestination
import com.bettermifitness.sync.data.localstore.db.GetPendingForDestinationMetrics
import com.bettermifitness.sync.data.localstore.db.GetRecordByFingerprint
import com.bettermifitness.sync.data.localstore.db.GetRecordByIdentityHash
import com.bettermifitness.sync.data.localstore.db.GetRecordWithDestination
import com.bettermifitness.sync.data.localstore.db.GetRecordsByMetricOverlapping
import com.bettermifitness.sync.data.localstore.db.GetRecordsByMetricRange
import com.bettermifitness.sync.data.localstore.db.GetRecordsByMetricsAtTimestamps
import com.bettermifitness.sync.data.localstore.db.GetRetirePendingForDestination
import com.bettermifitness.sync.data.localstore.db.HealthRecordDatabase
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
    internal val driver: SqlDriver,
) {
    internal val queries = database.healthRecordQueries
    internal val mutex = Mutex()

    init {
        // Repair rows written before the store-boundary error cap:
        // one oversized lastError/error value makes any Android
        // batch read containing it throw CursorWindow errors
        // (issue #135 follow-up). Read queries also cap these
        // columns in SQL, so this is belt and braces.
        runCatching {
            queries.transaction {
                queries.truncateOversizedLastErrors()
                queries.truncateOversizedExternalIds()
                queries.truncateOversizedSyncRunErrors()
            }
        }
    }

    /**
     * Reassembles one record payload from substr() chunks (issue
     * #135). Record queries select only length(payloadJson); the
     * payload itself is never selected whole, because a long GPS
     * workout payload exceeds Android's ~2 MB SQLite CursorWindow
     * and one such row blocked every pending record behind it.
     * Chunk size is in characters; even 4-byte UTF-8 characters
     * keep a chunk well under the window. Callers already hold
     * [mutex] (or a transaction inside it), like every other query
     * here.
     */
    internal fun readPayload(
        accountId: String,
        fingerprint: String,
        payloadLength: Long,
    ): String {
        if (payloadLength <= 0L) return ""
        val payload = StringBuilder(payloadLength.toInt())
        var offset = 1L
        while (offset <= payloadLength) {
            // SQLDelight types substr() parameters as String; the
            // CASTs in the query convert them back to integers.
            val chunk = queries.getPayloadChunk(
                accountId = accountId,
                fingerprint = fingerprint,
                offset = offset.toString(),
                length = PAYLOAD_CHUNK_CHARS.toString(),
            ).executeAsOneOrNull().orEmpty()
            if (chunk.isEmpty()) break
            payload.append(chunk)
            // SQLite length()/substr() count Unicode code points;
            // Kotlin String.length counts UTF-16 units. Advance by
            // code points or astral characters (emoji) before a
            // chunk boundary corrupt the reassembly.
            offset += chunk.length - chunk.count { it.isHighSurrogate() }
        }
        return payload.toString()
    }

    /** One metadata row plus its chunked payload, as a record. */
    internal fun recordFromRow(
        accountId: String,
        fingerprint: String,
        identityHash: String,
        deviceId: String?,
        fileId: String?,
        ingestRunId: String?,
        metric: String,
        timestampSeconds: Long,
        endTimestampSeconds: Long?,
        timezoneQuarterHours: Long?,
        metricValue: Double?,
        source: String,
        payloadLength: Long,
        flags: Long,
        observedAtSeconds: Long,
    ): LocalHealthRecord = LocalHealthRecord(
        fingerprint = fingerprint,
        metric = metric,
        timestampSeconds = timestampSeconds,
        endTimestampSeconds = endTimestampSeconds,
        timezoneQuarterHours = timezoneQuarterHours?.toInt(),
        value = metricValue,
        source = SyncMethod.fromStorage(source),
        payloadJson = readPayload(accountId, fingerprint, payloadLength),
        observedAtSeconds = observedAtSeconds,
        deviceId = deviceId,
        fileId = fileId,
        ingestRunId = ingestRunId,
        flags = flags,
        identityHash = identityHash,
    )

    /** One metadata row with destination state, as a pending record. */
    internal fun pendingFromRow(
        accountId: String,
        fingerprint: String,
        identityHash: String,
        deviceId: String?,
        fileId: String?,
        ingestRunId: String?,
        metric: String,
        timestampSeconds: Long,
        endTimestampSeconds: Long?,
        timezoneQuarterHours: Long?,
        metricValue: Double?,
        source: String,
        payloadLength: Long,
        flags: Long,
        observedAtSeconds: Long,
        destination: RecordDestination,
        destinationState: String,
        destinationNeedsRewrite: Long,
        destinationExternalId: String?,
        destinationLastError: String?,
    ): PendingDestinationRecord = PendingDestinationRecord(
        record = recordFromRow(
            accountId = accountId,
            fingerprint = fingerprint,
            identityHash = identityHash,
            deviceId = deviceId,
            fileId = fileId,
            ingestRunId = ingestRunId,
            metric = metric,
            timestampSeconds = timestampSeconds,
            endTimestampSeconds = endTimestampSeconds,
            timezoneQuarterHours = timezoneQuarterHours,
            metricValue = metricValue,
            source = source,
            payloadLength = payloadLength,
            flags = flags,
            observedAtSeconds = observedAtSeconds,
        ),
        destination = destination,
        state = DestinationState.fromStorage(destinationState),
        needsRewrite = destinationNeedsRewrite != 0L,
        externalId = destinationExternalId,
        lastError = destinationLastError,
    )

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
            .executeAsOneOrNull()?.toRecord(accountId, this)
            ?: queries.getRecordByFingerprint(accountId, record.fingerprint)
                .executeAsOneOrNull()?.toRecord(accountId, this)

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

        if (existing.hasSameContentAs(record)) {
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
                row.toPending(accountId, destination, this@LocalHealthRecordStore)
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
                        .executeAsOneOrNull()?.let { it.fingerprint }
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
                row.toPending(accountId, destination, this)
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
        afterTimestamp: Long = Long.MIN_VALUE,
        afterFingerprint: String = "",
    ): List<PendingDestinationRecord> = mutex.withLock {
        val rows = if (metrics == null) {
            queries.getPendingForDestination(accountId, destination.name, limit.toLong())
                .executeAsList()
                .map { row ->
                    row.toPending(accountId, destination, this)
                }
        } else {
            queries.getPendingForDestinationMetrics(
                accountId = accountId,
                destination = destination.name,
                metrics = metrics,
                afterTimestamp = afterTimestamp,
                afterFingerprint = afterFingerprint,
                limit = limit.toLong(),
            ).executeAsList().map { row ->
                row.toPending(accountId, destination, this)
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
            row.toPending(accountId, destination, this)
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
            // Chunked: one bind variable per timestamp, and SQLite
            // before 3.32 (Android 9-11) caps binds at 999.
            timestamps.distinct().chunked(IN_LIST_CHUNK).flatMap { chunk ->
                queries.getRecordsByMetricsAtTimestamps(
                    accountId = accountId,
                    metrics = metrics,
                    timestamps = chunk,
                ).executeAsList().map { it.toRecord(accountId, this) }
            }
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
        ).executeAsList().map { it.toRecord(accountId, this) }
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
            lastError = error?.take(MAX_ERROR_CHARS),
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
                    lastError = error?.take(MAX_ERROR_CHARS),
                    accountId = accountId,
                    recordFingerprint = fingerprint,
                    destination = destination.name,
                )
            }
        }
    }

    /** Checkpoint a batch the destination platform cannot represent. */
    suspend fun markUnsupportedBatch(
        accountId: String,
        fingerprints: Collection<String>,
        destination: RecordDestination = RecordDestination.HEALTH,
    ) = mutex.withLock {
        queries.transaction {
            for (fingerprint in fingerprints) {
                queries.markDestinationUnsupported(
                    accountId = accountId,
                    recordFingerprint = fingerprint,
                    destination = destination.name,
                )
            }
        }
    }

    /**
     * Requeues UNSUPPORTED records whose metric the platform can now
     * represent (support or permissions changed), so this pass writes
     * them. Metrics in [stillUnsupportedMetrics] stay UNSUPPORTED and
     * are not rescanned as pending work.
     */
    suspend fun requeueUnsupported(
        accountId: String,
        familyMetrics: Set<String>,
        stillUnsupportedMetrics: Set<String>,
        destination: RecordDestination = RecordDestination.HEALTH,
    ) = mutex.withLock {
        if (familyMetrics.isNotEmpty()) {
            queries.requeueUnsupportedForDestination(
                accountId = accountId,
                destination = destination.name,
                familyMetrics = familyMetrics,
                // SQLDelight cannot bind an empty NOT IN list.
                stillUnsupportedMetrics = stillUnsupportedMetrics.ifEmpty { setOf("") },
            )
        }
    }

    /** Records why a retirement delete is still unconfirmed. */
    suspend fun markRetireDeleteFailed(
        accountId: String,
        fingerprints: Collection<String>,
        error: String,
        destination: RecordDestination = RecordDestination.HEALTH,
    ) = mutex.withLock {
        queries.transaction {
            for (fingerprint in fingerprints) {
                queries.markRetireDeleteFailed(
                    lastError = error.take(MAX_ERROR_CHARS),
                    accountId = accountId,
                    recordFingerprint = fingerprint,
                    destination = destination.name,
                )
            }
        }
    }

    private enum class UpsertOutcome { INSERTED, DUPLICATE, CORRECTED }

    companion object {
        const val DEFAULT_PENDING_LIMIT = 1_000

        /** Payload chunk size in characters; see [readPayload]. */
        const val PAYLOAD_CHUNK_CHARS = 131_072L

        /**
         * Stored error text cap. lastError/sync_run.error are
         * returned whole by metadata queries, so an unbounded
         * exception message must never recreate an oversized row.
         */
        const val MAX_ERROR_CHARS = 500

        /** IN-list chunk size, under the old 999 bind-variable cap. */
        const val IN_LIST_CHUNK = 500

        internal fun usedBytes(pageCount: Long, pageSize: Long, freelistCount: Long): Long =
            (pageCount - freelistCount).coerceAtLeast(0L) * pageSize.coerceAtLeast(0L)
    }
}

/**
 * Generated metadata rows to records. Every mapper reads the payload
 * through [LocalHealthRecordStore.readPayload] chunks; no query
 * selects payloadJson whole (issue #135).
 */
internal fun GetRecordByIdentityHash.toRecord(
    accountId: String,
    store: LocalHealthRecordStore,
): LocalHealthRecord = store.recordFromRow(
    accountId, fingerprint, identityHash, deviceId, fileId, ingestRunId,
    metric, timestampSeconds, endTimestampSeconds, timezoneQuarterHours,
    metricValue, source, payloadLength, flags, observedAtSeconds,
)

internal fun GetRecordByFingerprint.toRecord(
    accountId: String,
    store: LocalHealthRecordStore,
): LocalHealthRecord = store.recordFromRow(
    accountId, fingerprint, identityHash, deviceId, fileId, ingestRunId,
    metric, timestampSeconds, endTimestampSeconds, timezoneQuarterHours,
    metricValue, source, payloadLength, flags, observedAtSeconds,
)

internal fun GetRecordsByMetricsAtTimestamps.toRecord(
    accountId: String,
    store: LocalHealthRecordStore,
): LocalHealthRecord = store.recordFromRow(
    accountId, fingerprint, identityHash, deviceId, fileId, ingestRunId,
    metric, timestampSeconds, endTimestampSeconds, timezoneQuarterHours,
    metricValue, source, payloadLength, flags, observedAtSeconds,
)

internal fun GetRecordsByMetricRange.toRecord(
    accountId: String,
    store: LocalHealthRecordStore,
): LocalHealthRecord = store.recordFromRow(
    accountId, fingerprint, identityHash, deviceId, fileId, ingestRunId,
    metric, timestampSeconds, endTimestampSeconds, timezoneQuarterHours,
    metricValue, source, payloadLength, flags, observedAtSeconds,
)

internal fun GetExportRecords.toRecord(
    accountId: String,
    store: LocalHealthRecordStore,
): LocalHealthRecord = store.recordFromRow(
    accountId, fingerprint, identityHash, deviceId, fileId, ingestRunId,
    metric, timestampSeconds, endTimestampSeconds, timezoneQuarterHours,
    metricValue, source, payloadLength, flags, observedAtSeconds,
)

internal fun GetPendingForDestination.toPending(
    accountId: String,
    destination: RecordDestination,
    store: LocalHealthRecordStore,
): PendingDestinationRecord = store.pendingFromRow(
    accountId, fingerprint, identityHash, deviceId, fileId, ingestRunId,
    metric, timestampSeconds, endTimestampSeconds, timezoneQuarterHours,
    metricValue, source, payloadLength, flags, observedAtSeconds,
    destination, destinationState, destinationNeedsRewrite,
    destinationExternalId, destinationLastError,
)

internal fun GetPendingForDestinationMetrics.toPending(
    accountId: String,
    destination: RecordDestination,
    store: LocalHealthRecordStore,
): PendingDestinationRecord = store.pendingFromRow(
    accountId, fingerprint, identityHash, deviceId, fileId, ingestRunId,
    metric, timestampSeconds, endTimestampSeconds, timezoneQuarterHours,
    metricValue, source, payloadLength, flags, observedAtSeconds,
    destination, destinationState, destinationNeedsRewrite,
    destinationExternalId, destinationLastError,
)

internal fun GetRecordWithDestination.toPending(
    accountId: String,
    destination: RecordDestination,
    store: LocalHealthRecordStore,
): PendingDestinationRecord = store.pendingFromRow(
    accountId, fingerprint, identityHash, deviceId, fileId, ingestRunId,
    metric, timestampSeconds, endTimestampSeconds, timezoneQuarterHours,
    metricValue, source, payloadLength, flags, observedAtSeconds,
    destination, destinationState, destinationNeedsRewrite,
    destinationExternalId, destinationLastError,
)

internal fun GetRecordsByMetricOverlapping.toPending(
    accountId: String,
    destination: RecordDestination,
    store: LocalHealthRecordStore,
): PendingDestinationRecord = store.pendingFromRow(
    accountId, fingerprint, identityHash, deviceId, fileId, ingestRunId,
    metric, timestampSeconds, endTimestampSeconds, timezoneQuarterHours,
    metricValue, source, payloadLength, flags, observedAtSeconds,
    destination, destinationState, destinationNeedsRewrite,
    destinationExternalId, destinationLastError,
)

internal fun GetRetirePendingForDestination.toPending(
    accountId: String,
    destination: RecordDestination,
    store: LocalHealthRecordStore,
): PendingDestinationRecord = store.pendingFromRow(
    accountId, fingerprint, identityHash, deviceId, fileId, ingestRunId,
    metric, timestampSeconds, endTimestampSeconds, timezoneQuarterHours,
    metricValue, source, payloadLength, flags, observedAtSeconds,
    destination, destinationState, destinationNeedsRewrite,
    destinationExternalId, destinationLastError,
)
