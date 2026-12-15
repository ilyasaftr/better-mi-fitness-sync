package com.bettermifitness.sync.data.localstore

/**
 * Cloud ingest into the local store: chunked transactional upserts with
 * a per-metric count comparison in the debug log.
 *
 * [fetchedCount] is the parsed sample count before normalization;
 * [records] is the normalized mapped set. The comparison that must hold
 * exactly is mapped == inserted + duplicates + corrected. A mismatch is
 * logged loudly: it means records were lost or double-counted between
 * parse and store.
 */
class CloudIngestor(
    private val store: LocalHealthRecordStore,
) {
    suspend fun ingest(
        accountId: String,
        metricKey: String,
        fetchedCount: Int,
        records: List<LocalHealthRecord>,
    ): UpsertResult {
        var total = UpsertResult()
        for (chunk in records.chunked(INGEST_CHUNK_SIZE)) {
            val result = store.upsert(accountId, chunk)
            total = UpsertResult(
                inserted = total.inserted + result.inserted,
                duplicatesSkipped = total.duplicatesSkipped + result.duplicatesSkipped,
                corrected = total.corrected + result.corrected,
            )
        }
        val accounted = total.inserted + total.duplicatesSkipped + total.corrected
        val line = "ingest metric=$metricKey fetched=$fetchedCount mapped=${records.size} " +
            "inserted=${total.inserted} duplicate=${total.duplicatesSkipped} " +
            "corrected=${total.corrected}"
        if (accounted != records.size) {
            LocalStoreLog.warn("MISMATCH $line accounted=$accounted")
        } else {
            LocalStoreLog.info(line)
        }
        return total
    }

    companion object {
        /** Records per upsert transaction; bounds lock time on huge windows. */
        const val INGEST_CHUNK_SIZE = 1_000
    }
}
