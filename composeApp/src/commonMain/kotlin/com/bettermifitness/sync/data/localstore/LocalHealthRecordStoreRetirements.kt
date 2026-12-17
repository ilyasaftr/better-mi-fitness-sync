package com.bettermifitness.sync.data.localstore

import com.bettermifitness.sync.health.HealthRecordIds
import com.bettermifitness.sync.sync.SyncMethod
import kotlinx.coroutines.sync.withLock

/**
 * Retirement bookkeeping split out of [LocalHealthRecordStore]:
 * range reads with destination state, flagged retire/restore for
 * workout heart-rate suppression, and heart-rate window requeue
 * after a retirement delete. Same mutex as ingest and destination
 * writes, so every move here is serialized with them.
 */

/**
 * Records of one metric overlapping a range, with destination
 * state whatever it is, retired tombstones included. The
 * workout heart-rate reconciliation reads stored workouts and
 * background heart-rate samples through this.
 */
suspend fun LocalHealthRecordStore.recordsWithDestinationInRange(
    accountId: String,
    metric: String,
    rangeStartSeconds: Long,
    rangeEndExclusiveSeconds: Long,
    destination: RecordDestination = RecordDestination.HEALTH,
): List<PendingDestinationRecord> = mutex.withLock {
    queries.getRecordsByMetricOverlapping(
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
}

/**
 * Marks existing records RETIRE_PENDING and ORs [flagToSet] into
 * their ingest flags, in one transaction. Missing fingerprints
 * and already-retired rows keep their state; the flag still
 * lands on a retired row the caller proves was suppressed, so a
 * later reversal can tell it from a source deletion. Returns
 * how many rows moved to RETIRE_PENDING.
 */
suspend fun LocalHealthRecordStore.retireRecords(
    accountId: String,
    fingerprints: Collection<String>,
    flagToSet: Long,
    destination: RecordDestination = RecordDestination.HEALTH,
): Int = mutex.withLock {
    var moved = 0
    queries.transaction {
        for (fingerprint in fingerprints) {
            val record = queries.getRecordByFingerprint(accountId, fingerprint)
                .executeAsOneOrNull() ?: continue
            if (record.flags and flagToSet != flagToSet) {
                queries.updateRecordFlags(
                    flags = record.flags or flagToSet,
                    accountId = accountId,
                    fingerprint = fingerprint,
                )
            }
            val state = queries.getDestination(
                accountId,
                fingerprint,
                destination.name,
            ).executeAsOneOrNull()?.state
                ?.let { DestinationState.fromStorage(it) }
            if (state != null &&
                state != DestinationState.RETIRE_PENDING &&
                state != DestinationState.RETIRED
            ) {
                queries.setDestinationState(
                    state = DestinationState.RETIRE_PENDING.name,
                    accountId = accountId,
                    recordFingerprint = fingerprint,
                    destination = destination.name,
                )
                moved++
            }
        }
    }
    moved
}

/**
 * Reverses a flagged retirement: clears [flagToClear] and sends
 * the record back to PENDING with needsRewrite, so the writer
 * deletes any Health copy that survived and rewrites the record
 * with its siblings.
 */
suspend fun LocalHealthRecordStore.unretireRecords(
    accountId: String,
    fingerprints: Collection<String>,
    flagToClear: Long,
    destination: RecordDestination = RecordDestination.HEALTH,
) = mutex.withLock {
    queries.transaction {
        for (fingerprint in fingerprints) {
            val record = queries.getRecordByFingerprint(accountId, fingerprint)
                .executeAsOneOrNull() ?: continue
            queries.updateRecordFlags(
                flags = record.flags and flagToClear.inv(),
                accountId = accountId,
                fingerprint = fingerprint,
            )
            queries.insertDestinationPending(accountId, fingerprint, destination.name)
            queries.resetDestinationToPending(accountId, fingerprint, destination.name)
        }
    }
}

/**
 * Requeues WRITTEN heart-rate samples in the given 5-minute
 * windows. A confirmed retirement delete on Android removes the
 * whole window record, so the surviving samples must rewrite
 * their window or they vanish from Health with the retired one.
 * Returns the requeued fingerprints.
 */
suspend fun LocalHealthRecordStore.requeueWrittenHeartRateWindows(
    accountId: String,
    windowStarts: Collection<Long>,
    destination: RecordDestination = RecordDestination.HEALTH,
): List<String> = mutex.withLock {
    val requeued = mutableListOf<String>()
    queries.transaction {
        for (windowStart in windowStarts.distinct()) {
            val fingerprints = queries.getWrittenFingerprintsByMetricRange(
                accountId = accountId,
                metric = CloudRecordMapper.METRIC_HEART_RATE,
                destination = destination.name,
                fromSeconds = windowStart,
                toExclusiveSeconds = windowStart +
                    HealthRecordIds.HEART_RATE_WINDOW_SEC,
            ).executeAsList()
            for (fingerprint in fingerprints) {
                queries.resetDestinationToPending(
                    accountId,
                    fingerprint,
                    destination.name,
                )
                requeued += fingerprint
            }
        }
    }
    requeued
}

/**
 * Requeues WRITTEN sibling records of a metric family at the given
 * timestamps. Combined Health records (one blood-pressure record
 * for systolic, diastolic and pulse) are deleted by the shared ID
 * when one companion retires, so the surviving companions must
 * rewrite the record without it. Returns the requeued fingerprints.
 */
suspend fun LocalHealthRecordStore.requeueWrittenSiblings(
    accountId: String,
    metrics: Set<String>,
    timestamps: Collection<Long>,
    destination: RecordDestination = RecordDestination.HEALTH,
): List<String> = mutex.withLock {
    if (metrics.isEmpty() || timestamps.isEmpty()) {
        emptyList()
    } else {
        val fingerprints = queries.getWrittenFingerprintsByMetricsAtTimestamps(
            accountId = accountId,
            metrics = metrics,
            destination = destination.name,
            timestamps = timestamps.distinct(),
        ).executeAsList()
        queries.transaction {
            for (fingerprint in fingerprints) {
                queries.resetDestinationToPending(
                    accountId,
                    fingerprint,
                    destination.name,
                )
            }
        }
        fingerprints
    }
}
