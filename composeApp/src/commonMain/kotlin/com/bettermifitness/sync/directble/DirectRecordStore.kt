package com.bettermifitness.sync.directble

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.first

/**
 * Local-first record store for direct BLE sync.
 *
 * Band files are a queue, not an archive: once a file is acknowledged the
 * band may delete it. Parsed records are stored here first, Health writes
 * happen from this store, and acknowledgement is only allowed after both
 * succeed. Records are account-bound and removed on logout.
 */
internal data class DirectRecord(
    val type: String,
    val timestampSeconds: Long,
    val value: Double,
    val writtenToHealth: Boolean = false,
) {
    val fingerprint: String get() = "$type|$timestampSeconds|$value"
}

internal data class DirectStoreSummary(
    val total: Int,
    val newlyStored: Int,
    val unwritten: Int,
    val stepsLast7Days: Int,
    val latestHeartRate: Int?,
    val latestSpo2: Int?,
    val latestStress: Int?,
) {
    fun summaryLine(): String =
        "local-db total=$total new=$newlyStored unwritten=$unwritten " +
            "steps-7d=$stepsLast7Days latest-hr=${latestHeartRate ?: "none"} " +
            "latest-spo2=${latestSpo2 ?: "none"} latest-stress=${latestStress ?: "none"}"
}

class DirectRecordStore(private val dataStore: DataStore<Preferences>) {

    internal suspend fun storePreview(accountId: String, preview: MiWearActivityPreview): DirectStoreSummary {
        val incoming = extractRecords(preview)
        var summary: DirectStoreSummary? = null
        dataStore.edit { prefs ->
            val existing = if (prefs[ACCOUNT_KEY] == accountId) decode(prefs[RECORDS_KEY]) else emptyList()
            val byFingerprint = LinkedHashMap<String, DirectRecord>()
            existing.forEach { byFingerprint[it.fingerprint] = it }
            var newly = 0
            incoming.forEach { record ->
                if (record.fingerprint !in byFingerprint) {
                    byFingerprint[record.fingerprint] = record
                    newly++
                }
            }
            val pruned = prune(byFingerprint.values.toList())
            prefs[ACCOUNT_KEY] = accountId
            prefs[RECORDS_KEY] = encode(pruned)
            summary = summarize(pruned, newly)
        }
        return summary ?: summarize(emptyList(), 0)
    }

    internal suspend fun markWritten(accountId: String, types: Set<String>): DirectStoreSummary {
        var summary: DirectStoreSummary? = null
        dataStore.edit { prefs ->
            if (prefs[ACCOUNT_KEY] != accountId) {
                summary = summarize(emptyList(), 0)
                return@edit
            }
            val updated = decode(prefs[RECORDS_KEY]).map { record ->
                if (record.type in types) record.copy(writtenToHealth = true) else record
            }
            prefs[RECORDS_KEY] = encode(updated)
            summary = summarize(updated, 0)
        }
        return summary ?: summarize(emptyList(), 0)
    }

    internal suspend fun summary(accountId: String): DirectStoreSummary {
        val prefs = dataStore.data.first()
        if (prefs[ACCOUNT_KEY] != accountId) return summarize(emptyList(), 0)
        return summarize(decode(prefs[RECORDS_KEY]), 0)
    }

    internal fun MutablePreferences.removeDirectRecords() {
        remove(ACCOUNT_KEY)
        remove(RECORDS_KEY)
    }

    internal suspend fun clear() {
        dataStore.edit { prefs -> with(this) { prefs.removeDirectRecords() } }
    }

    companion object {
        const val MAX_RECORDS = 20_000
        private val ACCOUNT_KEY = stringPreferencesKey("direct_records_account")
        private val RECORDS_KEY = stringPreferencesKey("direct_records")

        internal fun extractRecords(preview: MiWearActivityPreview): List<DirectRecord> {
            val records = mutableListOf<DirectRecord>()
            preview.parsedFiles.forEach { file ->
                file.minuteSamples.forEach { sample ->
                    sample.steps?.takeIf { it > 0 }?.let {
                        records += DirectRecord("steps", sample.timestampSeconds, it.toDouble())
                    }
                    sample.distanceMeters?.takeIf { it > 0 }?.let {
                        records += DirectRecord("distance", sample.timestampSeconds, it.toDouble())
                    }
                    sample.activeCaloriesKcal?.takeIf { it > 0 }?.let {
                        records += DirectRecord("active-calories", sample.timestampSeconds, it.toDouble())
                    }
                }
                file.heartRates.forEach {
                    records += DirectRecord("heart-rate", it.timestampSeconds, it.value.toDouble())
                }
                file.spo2Values.forEach {
                    records += DirectRecord("spo2", it.timestampSeconds, it.value.toDouble())
                }
                file.stressValues.forEach {
                    records += DirectRecord("stress", it.timestampSeconds, it.value.toDouble())
                }
                file.dailySummary?.restingHeartRateBpm?.let {
                    records += DirectRecord("resting-heart-rate", file.fileId.timestampSeconds, it.toDouble())
                }
                file.sleep?.let {
                    records += DirectRecord("sleep", it.startSeconds, (it.endSeconds - it.startSeconds).toDouble())
                }
                file.workout?.let {
                    records += DirectRecord("workout", it.startSeconds, (it.endSeconds - it.startSeconds).toDouble())
                }
            }
            return records.distinctBy { it.fingerprint }
        }

        internal fun encode(records: List<DirectRecord>): String =
            records.joinToString("\n") {
                "${it.type},${it.timestampSeconds},${it.value},${if (it.writtenToHealth) 1 else 0}"
            }

        internal fun decode(raw: String?): List<DirectRecord> =
            raw.orEmpty().lineSequence().mapNotNull { line ->
                val parts = line.split(",")
                if (parts.size != 4) return@mapNotNull null
                val timestamp = parts[1].toLongOrNull() ?: return@mapNotNull null
                val value = parts[2].toDoubleOrNull() ?: return@mapNotNull null
                DirectRecord(parts[0], timestamp, value, parts[3] == "1")
            }.toList()

        internal fun prune(records: List<DirectRecord>): List<DirectRecord> {
            if (records.size <= MAX_RECORDS) return records
            val sorted = records.sortedBy { it.timestampSeconds }
            val excess = sorted.size - MAX_RECORDS
            var dropped = 0
            return sorted.filter { record ->
                if (dropped < excess && record.writtenToHealth) {
                    dropped++
                    false
                } else {
                    true
                }
            }.let { kept ->
                if (kept.size <= MAX_RECORDS) kept else kept.takeLast(MAX_RECORDS)
            }
        }

        internal fun summarize(records: List<DirectRecord>, newlyStored: Int): DirectStoreSummary {
            val latestTimestamp = records.maxOfOrNull { it.timestampSeconds } ?: 0L
            val weekStart = latestTimestamp - 7L * 24 * 60 * 60
            fun latest(type: String): Int? =
                records.filter { it.type == type }.maxByOrNull { it.timestampSeconds }?.value?.toInt()
            return DirectStoreSummary(
                total = records.size,
                newlyStored = newlyStored,
                unwritten = records.count { !it.writtenToHealth },
                stepsLast7Days = records
                    .filter { it.type == "steps" && it.timestampSeconds >= weekStart }
                    .sumOf { it.value }.toInt(),
                latestHeartRate = latest("heart-rate"),
                latestSpo2 = latest("spo2"),
                latestStress = latest("stress"),
            )
        }
    }
}
