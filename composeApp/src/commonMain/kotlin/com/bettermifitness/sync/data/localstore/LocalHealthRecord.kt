package com.bettermifitness.sync.data.localstore

import com.bettermifitness.sync.sync.SyncMethod

/**
 * One health record as ingested from the configured sync method.
 *
 * [fingerprint] is the source-stable identity within an account.
 * Dedupe identity is [identityHash] (see [RecordIdentity]): a
 * source-independent hash of account, metric, and canonical start/end,
 * so the same record re-delivered with a corrected value, or by the
 * other source after a method switch, updates the same row.
 * Typed columns ([value], timestamps) carry point samples; [payloadJson]
 * is only for sessions and workouts, never point samples.
 */
data class LocalHealthRecord(
    val fingerprint: String,
    val metric: String,
    val timestampSeconds: Long,
    val endTimestampSeconds: Long? = null,
    val timezoneQuarterHours: Int? = null,
    val value: Double? = null,
    val source: SyncMethod,
    val payloadJson: String,
    val observedAtSeconds: Long,
    val deviceId: String? = null,
    val fileId: String? = null,
    val ingestRunId: String? = null,
    /** Ingest flags (see CloudRecordMapper.FLAG_*); part of record content. */
    val flags: Long = 0L,
    /** Filled by the store on read; recomputed on upsert, input ignored. */
    val identityHash: String? = null,
) {
    /** Content identity for dedupe: same content refetched is a duplicate. */
    internal fun hasSameContentAs(other: LocalHealthRecord): Boolean =
        metric == other.metric &&
            timestampSeconds == other.timestampSeconds &&
            endTimestampSeconds == other.endTimestampSeconds &&
            timezoneQuarterHours == other.timezoneQuarterHours &&
            value == other.value &&
            payloadJson == other.payloadJson &&
            flags == other.flags
}

/** Where a stored record still has to go. Health today; export later. */
enum class RecordDestination {
    HEALTH,
}

enum class DestinationState {
    PENDING,
    WRITTEN,
    FAILED,

    /**
     * The destination platform cannot represent this record (no
     * record type for the metric, e.g. muscle mass in Health Connect
     * / HealthKit, or shadowed by a sibling the writer prefers).
     * Never counted as written and excluded from pending reads, so
     * it is not reprocessed every sync. The destination writer
     * requeues it to PENDING if platform support appears.
     */
    UNSUPPORTED,

    /**
     * Retired by a range replacement (issue #106); the Health copy is
     * deleted once the replacement write succeeds, then the row stays
     * as a RETIRED tombstone so duplicate re-ingest cannot resurrect it.
     */
    RETIRE_PENDING,
    RETIRED,
    ;

    companion object {
        fun fromStorage(value: String): DestinationState =
            entries.firstOrNull { it.name == value } ?: PENDING
    }
}

/** A record waiting on one destination, with its write state. */
data class PendingDestinationRecord(
    val record: LocalHealthRecord,
    val destination: RecordDestination,
    val state: DestinationState,
    /** True when a correction rewrote a record already at the destination. */
    val needsRewrite: Boolean,
    /** Destination-side ID of the previous write, for delete-before-rewrite. */
    val externalId: String?,
    val lastError: String?,
)

/** Outcome of a range replacement: upsert counts plus retired rows. */
data class RangeReplaceResult(
    val upsert: UpsertResult,
    val retired: List<PendingDestinationRecord>,
)

/** Outcome of one upsert batch: new, duplicate, and corrected counts. */
data class UpsertResult(
    val inserted: Int = 0,
    val duplicatesSkipped: Int = 0,
    val corrected: Int = 0,
)

/** One ingest run, logged for the debug log and sync history. */
data class SyncRun(
    val id: String,
    val accountId: String,
    val method: SyncMethod,
    val startedAtSeconds: Long,
    val finishedAtSeconds: Long? = null,
    val insertedCount: Int = 0,
    val duplicateCount: Int = 0,
    val correctedCount: Int = 0,
    val writtenCount: Int = 0,
    val failedCount: Int = 0,
    val error: String? = null,
)

/**
 * Linked identity hash: deterministic, source-independent record identity.
 *
 * `identityHash = hash(accountId, metric, canonicalStart, canonicalEnd)`,
 * unique per account in the schema. The value is not part of identity, so
 * a corrected value updates the same record; the source is not part of
 * identity either, so after a method switch the new source re-delivering
 * the same record dedupes instead of double-counting. Honest limit:
 * different intervals for the same activity (cloud 15-minute buckets vs
 * finer band data) hash differently; the switch boundary is the second
 * layer against overlap.
 *
 * Canonicalization per metric class: point samples use start = end =
 * sample timestamp; interval aggregates and sessions use start/end as
 * delivered (a missing end canonicalizes to the start).
 *
 * Two independent 64-bit hashes (FNV-1a and a splitmix-style mixer) over
 * a length-prefixed canonical string, hex-encoded. Identity only, not a
 * security primitive; deterministic across Android and iOS.
 */
object RecordIdentity {
    private val POINT_METRICS = setOf(
        "heart_rate",
        "resting_heart_rate",
        "hrv",
        "spo2",
        "weight",
        "blood_pressure",
        "blood_pressure_systolic",
        "blood_pressure_diastolic",
        "blood_pressure_pulse",
        "temperature",
        "body_temperature",
        "skin_temperature",
        "vo2_max",
        // Weight-composition companions, split one typed record per value.
        "body_fat_percent",
        "bmi",
        "lean_body_mass",
        "body_water_mass",
        "body_water_percent",
        "muscle_mass",
        "muscle_percent",
        "bone_mass",
        "basal_metabolism",
        "visceral_fat",
        "protein_percent",
        "protein_mass",
        "fat_mass",
    )

    fun isPointMetric(metric: String): Boolean = metric in POINT_METRICS

    fun canonicalStart(record: LocalHealthRecord): Long = record.timestampSeconds

    fun canonicalEnd(record: LocalHealthRecord): Long =
        if (record.metric in POINT_METRICS) {
            record.timestampSeconds
        } else {
            record.endTimestampSeconds ?: record.timestampSeconds
        }

    fun identityHash(accountId: String, record: LocalHealthRecord): String {
        val canonical = buildString {
            appendField(accountId)
            appendField(record.metric)
            appendField(canonicalStart(record).toString())
            appendField(canonicalEnd(record).toString())
        }
        return hex64(fnv1a(canonical)) + hex64(mix(canonical))
    }

    private fun StringBuilder.appendField(value: String) {
        append(value.length)
        append(':')
        append(value)
        append('|')
    }

    private fun fnv1a(value: String): Long {
        var hash = -3750763034362895579L // FNV-1a 64 offset basis
        for (char in value) {
            hash = hash xor char.code.toLong()
            hash *= 1099511628211L // FNV prime; overflow is defined for Long
        }
        return hash
    }

    private fun mix(value: String): Long {
        var hash = 0x243F6A8885A308D3L
        for (char in value) {
            hash += char.code.toLong() * -7046029254386353131L
            hash = hash xor (hash ushr 29)
            hash *= -4658895280553007687L
            hash = hash xor (hash ushr 32)
        }
        return hash
    }

    private fun hex64(value: Long): String =
        value.toULong().toString(16).padStart(16, '0')
}
