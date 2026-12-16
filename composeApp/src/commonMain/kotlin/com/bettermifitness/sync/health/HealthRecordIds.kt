package com.bettermifitness.sync.health

/**
 * Stable Health Connect [clientRecordId] / HealthKit [HKMetadataKeySyncIdentifier] values.
 *
 * Same logical Mi sample → same id on every sync so platforms **upsert** instead of duplicating.
 * Prefix `mifit-` is kept for backward compatibility with records already written.
 *
 * [version] must be a positive Long. Prefer content-derived versions so identical re-syncs
 * are no-ops; when source values change, a different version triggers an update (HC requires
 * greater-or-equal; HK prefers higher version — we always use a positive content fingerprint).
 */
object HealthRecordIds {

    /** 5-minute windows for batched HR series on Android. */
    const val HEART_RATE_WINDOW_SEC = 5 * 60L

    /**
     * Version epoch for background pieces split around workouts (issue
     * #106). The previous subtraction scheme (issue #51) wrote adjusted
     * 15-minute buckets at counterVersion + 1e12; pieces carry a new
     * epoch above that so a corrected piece with a lower value still
     * wins if the delete-before-rewrite of its predecessor fails.
     * 2e12 exceeds any counterVersion under the normalizer caps.
     */
    const val GEOMETRY_VERSION_EPOCH_BUMP = 2_000_000_000_000L

    fun heartRateWindow(windowStartEpochSec: Long): String =
        "mifit-hr-$windowStartEpochSec"

    fun heartRateSample(timestampSec: Long): String =
        "mifit-hr-$timestampSec"

    fun restingHeartRate(timestampSec: Long): String =
        "mifit-rhr-$timestampSec"

    fun sleepSession(startSec: Long): String =
        "mifit-sleep-$startSec"

    fun sleepInBed(inBedStartSec: Long): String =
        "mifit-sleep-inbed-$inBedStartSec"

    fun sleepStage(startSec: Long): String =
        "mifit-sleep-stage-$startSec"

    fun steps(hourStartSec: Long): String =
        "mifit-steps-$hourStartSec"

    fun distance(startSec: Long): String =
        "mifit-dist-$startSec"

    fun activeCalories(startSec: Long): String =
        "mifit-kcal-$startSec"

    /** Untouched 15-minute background bucket ID (pre-#106 geometry). */
    fun stepsBucket(bucketStartSec: Long): String = steps(bucketStartSec) + ":15m"

    fun distanceBucket(bucketStartSec: Long): String = distance(bucketStartSec) + ":15m"

    fun activeCaloriesBucket(bucketStartSec: Long): String =
        activeCalories(bucketStartSec) + ":15m"

    /**
     * Background piece split around a workout (issue #106). The ID is
     * deterministic from the piece bounds ([endSec] end-inclusive, as
     * stored), so a boundary correction produces a new ID and the old
     * piece is retired by ID instead of silently overlapping.
     */
    fun stepsPiece(startSec: Long, endSec: Long): String =
        "mifit-steps-$startSec-$endSec:piece"

    fun distancePiece(startSec: Long, endSec: Long): String =
        "mifit-dist-$startSec-$endSec:piece"

    fun activeCaloriesPiece(startSec: Long, endSec: Long): String =
        "mifit-kcal-$startSec-$endSec:piece"

    fun legacyActivityIds(starts: List<Long>, idOf: (Long) -> String): List<String> =
        starts.map { idOf(it - it.mod(3600L)) }.distinct()

    fun spo2(timestampSec: Long): String =
        "mifit-spo2-$timestampSec"

    fun weight(timestampSec: Long): String =
        "mifit-weight-$timestampSec"

    fun bodyFat(timestampSec: Long): String =
        "mifit-bodyfat-$timestampSec"

    fun leanBodyMass(timestampSec: Long): String =
        "mifit-lean-mass-$timestampSec"

    fun bodyWaterMass(timestampSec: Long): String =
        "mifit-water-mass-$timestampSec"

    fun boneMass(timestampSec: Long): String =
        "mifit-bone-mass-$timestampSec"

    fun basalMetabolicRate(timestampSec: Long): String =
        "mifit-basal-metabolic-rate-$timestampSec"

    fun bodyMassIndex(timestampSec: Long): String =
        "mifit-bmi-$timestampSec"

    fun workout(startSec: Long): String =
        "mifit-workout-$startSec"

    fun bloodPressure(timestampSec: Long): String =
        "mifit-bp-$timestampSec"

    fun bodyTemperature(timestampSec: Long): String =
        "mifit-bodytemp-$timestampSec"

    fun skinTemperature(timestampSec: Long): String =
        "mifit-skintemp-$timestampSec"

    fun vo2Max(timestampSec: Long): String =
        "mifit-vo2max-$timestampSec"

    fun hrv(timestampSec: Long): String =
        "mifit-hrv-$timestampSec"

    /** Floor epoch seconds to the HR batch window start. */
    fun heartRateWindowStart(timestampSec: Long): Long =
        (timestampSec / HEART_RATE_WINDOW_SEC) * HEART_RATE_WINDOW_SEC

    /**
     * Stable positive content version for upsert metadata.
     * Identical inputs → identical version (idempotent re-sync).
     */
    fun version(vararg parts: Any?): Long {
        var h = 0xcbf29ce484222325uL // FNV-1a 64 offset
        val prime = 0x100000001b3uL
        for (part in parts) {
            val s = part?.toString() ?: "null"
            for (ch in s) {
                h = h xor ch.code.toULong()
                h *= prime
            }
            h = h xor 0x9euL
            h *= prime
        }
        // Health platforms want signed positive longs.
        val signed = (h and 0x7FFFFFFFFFFFFFFFuL).toLong()
        return if (signed == 0L) 1L else signed
    }

    /**
     * Version that grows with a natural counter (e.g. step count) so mid-day updates
     * usually win over earlier smaller values. Falls back to [version] mix-in.
     */
    fun counterVersion(counter: Long, vararg salt: Any?): Long {
        val base = counter.coerceAtLeast(0L)
        val mix = version(*salt) % 1_000_000L
        // Keep in positive range; prioritize counter in high bits-ish without overflow.
        val combined = base * 1_000_000L + mix
        return if (combined > 0) combined else version(base, *salt)
    }
}
