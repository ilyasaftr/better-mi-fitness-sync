package com.bettermifitness.sync.data.localstore

import app.cash.sqldelight.db.QueryResult
import com.bettermifitness.sync.sync.SyncMethod
import kotlinx.coroutines.sync.withLock

/**
 * Store statistics, sync-run bookkeeping and explicit erase, split
 * out of [LocalHealthRecordStore] so the record/destination core
 * stays one readable class. Same mutex: every operation here is
 * serialized with ingest and destination writes.
 */

suspend fun LocalHealthRecordStore.recordCount(accountId: String): Long = mutex.withLock {
    queries.getRecordCount(accountId).executeAsOne()
}

/**
 * Logical size of the whole database in used pages,
 * `(page_count - freelist_count) * page_size`. Not the file size:
 * freed pages stay in the file until VACUUM, and the WAL sidecar
 * would make a file reading jump around. Whole-database, not
 * per-account, so callers must not label it as one account's size.
 */
suspend fun LocalHealthRecordStore.databaseSizeBytes(): Long = mutex.withLock {
    LocalHealthRecordStore.usedBytes(
        pageCount = pragmaLong("page_count"),
        pageSize = pragmaLong("page_size"),
        freelistCount = pragmaLong("freelist_count"),
    )
}

private fun LocalHealthRecordStore.pragmaLong(name: String): Long =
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

suspend fun LocalHealthRecordStore.pendingCount(
    accountId: String,
    destination: RecordDestination = RecordDestination.HEALTH,
): Long = mutex.withLock {
    queries.getPendingCount(accountId, destination.name).executeAsOne()
}

/** Pending records of one metric family; the workout progress total. */
suspend fun LocalHealthRecordStore.pendingCountForMetrics(
    accountId: String,
    metrics: Set<String>,
    destination: RecordDestination = RecordDestination.HEALTH,
): Long = mutex.withLock {
    if (metrics.isEmpty()) {
        0L
    } else {
        queries.getPendingCountForMetrics(
            accountId = accountId,
            destination = destination.name,
            metrics = metrics,
        ).executeAsOne()
    }
}

/** Newest stored data point; the boundary a method switch starts after. */
suspend fun LocalHealthRecordStore.latestRecordTimestamp(accountId: String): Long? = mutex.withLock {
    queries.getLatestRecordTimestamp(accountId).executeAsOne().latest
}

suspend fun LocalHealthRecordStore.startSyncRun(run: SyncRun) = mutex.withLock {
    queries.insertSyncRun(
        id = run.id,
        accountId = run.accountId,
        method = run.method.name,
        startedAtSeconds = run.startedAtSeconds,
    )
}

suspend fun LocalHealthRecordStore.finishSyncRun(run: SyncRun) = mutex.withLock {
    queries.finishSyncRun(
        finishedAtSeconds = run.finishedAtSeconds,
        insertedCount = run.insertedCount.toLong(),
        duplicateCount = run.duplicateCount.toLong(),
        correctedCount = run.correctedCount.toLong(),
        writtenCount = run.writtenCount.toLong(),
        failedCount = run.failedCount.toLong(),
        error = run.error?.take(LocalHealthRecordStore.MAX_ERROR_CHARS),
        id = run.id,
    )
}

suspend fun LocalHealthRecordStore.recentSyncRuns(accountId: String, limit: Int = 20): List<SyncRun> =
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
suspend fun LocalHealthRecordStore.clearAccount(accountId: String) = mutex.withLock {
    queries.transaction {
        queries.deleteAccountDestinations(accountId)
        queries.deleteAccountRecords(accountId)
        queries.deleteAccountSyncRuns(accountId)
    }
}

/** One diagnostics count row: records of [metric] in destination [state]. */
data class MetricStateCount(
    val metric: String,
    /** Null when the records have no destination row yet. */
    val destination: String?,
    /** Null when the records have no destination row yet. */
    val state: String?,
    val count: Long,
)

/**
 * Diagnostics counts per metric and destination state, across every
 * account on the device. Counts only: no account ID, fingerprint or
 * health value is read.
 */
suspend fun LocalHealthRecordStore.recordCountsByMetricAndState(): List<MetricStateCount> =
    mutex.withLock {
        queries.getRecordCountsByMetricAndState().executeAsList().map { row ->
            MetricStateCount(
                metric = row.metric,
                destination = row.destination,
                state = row.state,
                count = row.count,
            )
        }
    }

/** Total stored records across every account on the device. */
suspend fun LocalHealthRecordStore.totalRecordCount(): Long = mutex.withLock {
    queries.getTotalRecordCount().executeAsOne()
}

/**
 * Newest sync runs across every account on the device, for the
 * diagnostics bundle while signed out. The account ID on each run is
 * for store bookkeeping only and must not be emitted by callers.
 */
suspend fun LocalHealthRecordStore.recentSyncRunsAllAccounts(
    limit: Int = 20,
): List<SyncRun> = mutex.withLock {
    queries.getRecentSyncRunsAllAccounts(limit.toLong()).executeAsList().map { row ->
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
/**
 * Every live record of [accountId] for the local CSV export, oldest
 * first. Account-bound and read-only; retired tombstones stay out.
 */
suspend fun LocalHealthRecordStore.exportRecords(accountId: String): List<LocalHealthRecord> =
    mutex.withLock {
        queries.getExportRecords(accountId).executeAsList().map { it.toRecord(accountId, this) }
    }
