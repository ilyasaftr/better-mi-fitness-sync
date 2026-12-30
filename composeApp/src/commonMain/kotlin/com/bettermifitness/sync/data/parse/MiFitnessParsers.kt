package com.bettermifitness.sync.data.parse

import com.bettermifitness.sync.data.api.ActiveCaloriesSample
import com.bettermifitness.sync.data.api.BloodPressureSample
import com.bettermifitness.sync.data.api.DistanceSample
import com.bettermifitness.sync.data.api.HeartRateEntry
import com.bettermifitness.sync.data.api.HeartRateSample
// HeartRateSample used by heartRateInWindow
import com.bettermifitness.sync.data.api.HrvSample
import com.bettermifitness.sync.data.api.SleepEntry
import com.bettermifitness.sync.data.api.SleepSession
import com.bettermifitness.sync.data.api.SleepStage
import com.bettermifitness.sync.data.api.SpO2Sample
import com.bettermifitness.sync.data.api.SportRecordEntry
import com.bettermifitness.sync.data.api.StepsRecord
import com.bettermifitness.sync.data.api.TemperatureSample
import com.bettermifitness.sync.data.api.Vo2MaxSample
import com.bettermifitness.sync.data.api.WeightMeasurement
import com.bettermifitness.sync.data.api.WorkoutSession
import com.bettermifitness.sync.data.api.WorkoutTimedSample
import com.bettermifitness.sync.health.WorkoutExclusionWindow
import com.bettermifitness.sync.health.WorkoutOverlapGeometry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull

/**
 * Normalized raw fitness row from Mi list/latest endpoints.
 * Decouples parsers from DTO type aliases (HeartRateEntry / SleepEntry).
 */
data class RawFitnessEntry(
    val key: String? = null,
    val time: Long = 0,
    val value: String = "",
    /** Mi source id (`sid`); `hlth.gen_*` is the phone-generated mirror stream (issue #62). */
    val sid: String? = null,
)

fun HeartRateEntry.toRaw(): RawFitnessEntry = RawFitnessEntry(key, time, value, sid)
fun SleepEntry.toRaw(): RawFitnessEntry = RawFitnessEntry(key, time, value, sid)

/**
 * Pure Mi API JSON → domain sample converters.
 * No I/O, no platform APIs — safe for unit tests on both Android and iOS.
 */
// Keep pure metric parsers together so callers share one stable Mi-data boundary.
@Suppress("LargeClass")
object MiFitnessParsers {

    private val json = Json { ignoreUnknownKeys = true }

    /** Plausible overnight wrist HRV in milliseconds (Mi UI unit). */
    private const val HRV_MS_MIN = 5
    private const val HRV_MS_MAX = 300

    /** 2100-01-01 UTC; larger epoch values are milliseconds, not seconds. */
    internal const val MAX_EPOCH_SECONDS = 4_102_444_800L

    /**
     * HealthKit-open sleep key (`FitnessOpenPersistKey.Sleep_Open` in the
     * official app). Wear OS watches sync sleep through the open platform
     * under this key instead of the legacy watch keys (issue #52).
     */
    const val OPEN_SLEEP_KEY = "com.xiaomi.sleep.health"

    /**
     * Mi sleep persist keys from the official app: modern segments
     * (`sleep`), legacy watch reports (`watch_night_sleep`,
     * `watch_daytime_sleep`), plus the HealthKit-open key above. These are
     * the four keys `SleepBiz.convertToSleepSegmentList` reads.
     */
    private val SLEEP_KEYS = setOf(
        "sleep",
        "watch_night_sleep",
        "watch_daytime_sleep",
        OPEN_SLEEP_KEY,
    )

    fun parseHeartRateSamples(entries: List<RawFitnessEntry>): List<HeartRateSample> =
        entries.mapNotNull { entry ->
            try {
                val obj = json.parseToJsonElement(entry.value).jsonObject
                HeartRateSample(
                    timestamp = obj["time"]?.jsonPrimitive?.long ?: entry.time,
                    // APK HrItem serializes as `bpm`; accept `hr` alias for robustness.
                    bpm = obj["bpm"]?.jsonPrimitive?.int
                        ?: obj["hr"]?.jsonPrimitive?.int
                        ?: return@mapNotNull null,
                    tzIn15Min = obj.miTimezoneOrNull(),
                )
            } catch (_: Exception) {
                null
            }
        }

    /**
     * Resting HR lives on the "latest" endpoint; payload uses `date_time` not `time`.
     */
    fun parseRestingHeartRateSamples(entries: List<RawFitnessEntry>): List<HeartRateSample> =
        entries.mapNotNull { entry ->
            try {
                val obj = json.parseToJsonElement(entry.value).jsonObject
                HeartRateSample(
                    timestamp = obj["date_time"]?.jsonPrimitive?.long ?: entry.time,
                    bpm = obj["bpm"]?.jsonPrimitive?.int ?: return@mapNotNull null,
                    tzIn15Min = obj.miTimezoneOrNull(),
                )
            } catch (_: Exception) {
                null
            }
        }

    fun parseSpO2Samples(entries: List<RawFitnessEntry>): List<SpO2Sample> =
        entries.mapNotNull { entry ->
            try {
                val obj = json.parseToJsonElement(entry.value).jsonObject
                SpO2Sample(
                    // APK Spo2Item serializes as `time`; ReportSpo2Item carries both
                    // `date_time` (day anchor, ITimeData.getTimestamp) and `time`
                    // (point timestamp, toSpo2Item target). Prefer `time`.
                    timestamp = obj["time"]?.jsonPrimitive?.longOrNull
                        ?: obj["date_time"]?.jsonPrimitive?.longOrNull
                        ?: entry.time,
                    percentage = obj["spo2"]?.jsonPrimitive?.int ?: return@mapNotNull null,
                    tzIn15Min = obj.miTimezoneOrNull(),
                )
            } catch (_: Exception) {
                null
            }
        }

    /**
     * Phone-generated mirror stream (`SID_PHONE_PREFIX` in the official app's
     * `FitnessDataConstants`). On CN HyperOS it duplicates the wearable's
     * per-minute steps/distance and adds phone-inferred sleep, so summing
     * every `sid` double-counts (issue #62).
     */
    private const val PHONE_SID_PREFIX = "hlth.gen_"

    internal fun RawFitnessEntry.isPhoneStream(): Boolean =
        sid?.startsWith(PHONE_SID_PREFIX) == true

    /** One parsed per-minute row, before sid-aware deduplication. */
    private class MinuteRow(
        val time: Long,
        val phone: Boolean,
        val obj: JsonObject,
    )

    /**
     * Collapse parallel `sid` streams to one row per minute timestamp.
     *
     * Mi Cloud keys rows by (sid, key, time) and the by-time/latest endpoints
     * have no sid filter, so a wearable and the phone mirror return the same
     * minute twice. A non-phone row wins its minute; the phone row only
     * fills minutes no wearable recorded, so phone-only users keep their
     * data. [valueOf] extracts the metric being bucketed: rows without a
     * usable value do not claim the minute, and among same-tier duplicates
     * (e.g. two wearables) the largest value wins instead of summing.
     */
    private fun dedupeMinuteRows(
        entries: List<RawFitnessEntry>,
        fallbackToEntryTime: Boolean = false,
        valueOf: (JsonObject) -> Double?,
    ): List<Pair<MinuteRow, Double>> {
        val byTime = HashMap<Long, MutableList<Pair<MinuteRow, Double>>>()
        for (entry in entries) {
            try {
                val obj = json.parseToJsonElement(entry.value).jsonObject
                val time = obj["time"]?.jsonPrimitive?.long
                    ?: entry.time.takeIf { fallbackToEntryTime && it > 0 }
                    ?: continue
                val value = valueOf(obj) ?: continue
                val row = MinuteRow(time, entry.isPhoneStream(), obj)
                byTime.getOrPut(time) { mutableListOf() }.add(row to value)
            } catch (_: Exception) {
                /* skip bad entry */
            }
        }
        return byTime.values.map { candidates ->
            val wearable = candidates.filter { !it.first.phone }
            (wearable.ifEmpty { candidates }).maxBy { it.second }
        }
    }

    /** One background piece: true bounds, summed minute values. */
    private class ActivityPiece(
        val startSec: Long,
        /** End-inclusive, matching the stored interval convention. */
        val endSec: Long,
        val value: Double,
        val tzIn15Min: Int?,
        /** True when split around a workout window (issue #106). */
        val split: Boolean,
    )

    /**
     * Bucket per-minute rows into 15-minute background records, carving
     * out [exclusionWindows] (issue #106). A bucket no workout touches
     * keeps its legacy bounds and identity. A touched bucket becomes
     * pieces of the minutes outside every window: minute rows whose
     * [time, time + 60) intersects a window are dropped, never
     * subtracted or prorated, and pieces split at minute gaps so their
     * bounds never span a workout. The workout summary record carries
     * the workout-period value, so background + workout neither overlap
     * nor double-count.
     */
    private fun bucketActivity(
        rows: List<Pair<MinuteRow, Double>>,
        exclusionWindows: List<WorkoutExclusionWindow>,
    ): List<ActivityPiece> {
        val bucketSec = WorkoutOverlapGeometry.BUCKET_SEC
        val minuteSec = WorkoutOverlapGeometry.MINUTE_SEC
        val pieces = mutableListOf<ActivityPiece>()
        val byBucket = rows.sortedBy { it.first.time }
            .groupBy { (row, _) -> WorkoutOverlapGeometry.bucketStart(row.time) }
        for ((bucketStart, bucketRows) in byBucket.entries.sortedBy { it.key }) {
            val bucketEndExclusive = bucketStart + bucketSec
            val touched = exclusionWindows.any {
                it.intersects(bucketStart, bucketEndExclusive)
            }
            if (!touched) {
                pieces += ActivityPiece(
                    startSec = bucketStart,
                    endSec = bucketEndExclusive - 1,
                    value = bucketRows.sumOf { it.second },
                    tzIn15Min = bucketRows.firstNotNullOfOrNull {
                        it.first.obj.miTimezoneOrNull()
                    },
                    split = false,
                )
                continue
            }
            val kept = bucketRows.filter { (row, _) ->
                exclusionWindows.none {
                    it.intersects(row.time, row.time + minuteSec)
                }
            }
            var pieceRows = mutableListOf<Pair<MinuteRow, Double>>()
            fun flushPiece() {
                if (pieceRows.isEmpty()) return
                val start = pieceRows.first().first.time
                val endExclusive = minOf(
                    bucketEndExclusive,
                    pieceRows.last().first.time + minuteSec,
                )
                pieces += ActivityPiece(
                    startSec = start,
                    // A minute starting in the bucket last second would
                    // otherwise produce a zero-length interval.
                    endSec = maxOf(start + 1, endExclusive - 1),
                    value = pieceRows.sumOf { it.second },
                    tzIn15Min = pieceRows.firstNotNullOfOrNull {
                        it.first.obj.miTimezoneOrNull()
                    },
                    split = true,
                )
                pieceRows = mutableListOf()
            }
            for (entry in kept) {
                val previous = pieceRows.lastOrNull()
                if (previous != null &&
                    entry.first.time > previous.first.time + minuteSec
                ) {
                    flushPiece()
                }
                pieceRows += entry
            }
            flushPiece()
        }
        return pieces.filter { it.value > 0 }.sortedBy { it.startSec }
    }

    /**
     * Mi records per-minute step deltas; bucket into 15-minute samples.
     * Parallel phone-mirror rows are deduplicated per minute first
     * (issue #62), and minutes inside [exclusionWindows] are dropped
     * before bucketing (issue #106).
     */
    fun parseHourlySteps(
        entries: List<RawFitnessEntry>,
        exclusionWindows: List<WorkoutExclusionWindow> = emptyList(),
    ): List<StepsRecord> {
        val rows = dedupeMinuteRows(entries) { obj ->
            obj["steps"]?.jsonPrimitive?.int?.toDouble()
        }
        return bucketActivity(rows, exclusionWindows).map { piece ->
            StepsRecord(
                date = piece.startSec.toString(),
                steps = piece.value.toInt(),
                endTime = piece.endSec,
                tzIn15Min = piece.tzIn15Min,
                workoutAdjusted = piece.split,
            )
        }.filter { it.steps > 0 }
    }

    /**
     * Distance often rides on the same per-minute `steps` stream
     * (`distance` field, meters). Bucket into 15-minute intervals for
     * Health writes. Deduplicated per minute across `sid` streams like
     * steps (issue #62); workout minutes dropped like steps (#106).
     */
    fun parseHourlyDistanceFromSteps(
        entries: List<RawFitnessEntry>,
        exclusionWindows: List<WorkoutExclusionWindow> = emptyList(),
    ): List<DistanceSample> {
        val rows = dedupeMinuteRows(entries) { obj ->
            obj.doubleField("distance")?.takeIf { it > 0 }
        }
        return bucketActivity(rows, exclusionWindows).map { piece ->
            DistanceSample(
                startTime = piece.startSec,
                endTime = piece.endSec,
                meters = piece.value,
                tzIn15Min = piece.tzIn15Min,
                workoutAdjusted = piece.split,
            )
        }
    }

    /**
     * Active energy from the dedicated `calories` key (kcal).
     * Deduplicated per minute across `sid` streams like steps (issue
     * #62): the phone mirror can carry the same minute calories as the
     * wearable. Workout minutes dropped like steps (issue #106).
     */
    fun parseHourlyActiveCalories(
        entries: List<RawFitnessEntry>,
        exclusionWindows: List<WorkoutExclusionWindow> = emptyList(),
    ): List<ActiveCaloriesSample> {
        val rows = dedupeMinuteRows(entries, fallbackToEntryTime = true) { obj ->
            obj.doubleField("calories")?.takeIf { it > 0 }
        }
        return bucketActivity(rows, exclusionWindows).map { piece ->
            ActiveCaloriesSample(
                startTime = piece.startSec,
                endTime = piece.endSec,
                kilocalories = piece.value,
                tzIn15Min = piece.tzIn15Min,
                workoutAdjusted = piece.split,
            )
        }
    }

    fun parseWeightMeasurements(entries: List<RawFitnessEntry>): List<WeightMeasurement> =
        entries.mapNotNull { entry ->
            try {
                val o = json.parseToJsonElement(entry.value).jsonObject
                val kg = o.doubleField("weight") ?: return@mapNotNull null
                if (kg <= 0 || kg > 500) return@mapNotNull null
                WeightMeasurement(
                    timestamp = entry.time.takeIf { it > 0 } ?: o["time"]?.jsonPrimitive?.long ?: 0L,
                    weightKg = kg,
                    bodyFatPercent = o.doubleField("body_fat_rate"),
                    bmi = o.doubleField("bmi"),
                    leanBodyMassKg = o.doubleField("fat_free_body"),
                    bodyWaterMassKg = o.doubleField("body_moisture_mass"),
                    bodyWaterPercent = o.doubleField("moisture_rate"),
                    muscleMassKg = o.doubleField("muscle_mass"),
                    musclePercent = o.doubleField("muscle_rate"),
                    boneMassKg = o.doubleField("bone_mass"),
                    basalMetabolismKcal = o.doubleField("basal_metabolism"),
                    visceralFat = o.doubleField("visceral_fat"),
                    proteinPercent = o.doubleField("protein_rate"),
                    proteinMassKg = o.doubleField("protein_mass"),
                    fatMassKg = o.doubleField("fat_mass"),
                    tzIn15Min = o.miTimezoneOrNull(),
                )
            } catch (_: Exception) {
                null
            }
        }

    /**
     * Mi [BloodPressureItem]: systolic_pressure / diastolic_pressure (mmHg).
     * Also accepts high_pressure/low_pressure aliases if present.
     */
    fun parseBloodPressureSamples(entries: List<RawFitnessEntry>): List<BloodPressureSample> =
        entries.mapNotNull { entry ->
            try {
                val o = json.parseToJsonElement(entry.value).jsonObject
                val systolic = o["systolic_pressure"]?.jsonPrimitive?.intOrNull
                    ?: o["high_pressure"]?.jsonPrimitive?.intOrNull
                    ?: return@mapNotNull null
                val diastolic = o["diastolic_pressure"]?.jsonPrimitive?.intOrNull
                    ?: o["low_pressure"]?.jsonPrimitive?.intOrNull
                    ?: return@mapNotNull null
                BloodPressureSample(
                    timestamp = o["time"]?.jsonPrimitive?.longOrNull
                        ?: entry.time.takeIf { it > 0 }
                        ?: return@mapNotNull null,
                    systolicMmhg = systolic,
                    diastolicMmhg = diastolic,
                    pulseBpm = o["pulse"]?.jsonPrimitive?.intOrNull,
                    tzIn15Min = o.miTimezoneOrNull(),
                )
            } catch (_: Exception) {
                null
            }
        }

    /**
     * Mi [TemperatureItem]: body_temperature / skin_temperature (°C).
     * At least one temperature field required.
     */
    fun parseTemperatureSamples(entries: List<RawFitnessEntry>): List<TemperatureSample> =
        entries.mapNotNull { entry ->
            try {
                val o = json.parseToJsonElement(entry.value).jsonObject
                val body = o.doubleField("body_temperature")
                val skin = o.doubleField("skin_temperature")
                if (body == null && skin == null) return@mapNotNull null
                TemperatureSample(
                    timestamp = o["time"]?.jsonPrimitive?.longOrNull
                        ?: entry.time.takeIf { it > 0 }
                        ?: return@mapNotNull null,
                    bodyCelsius = body,
                    skinCelsius = skin,
                    tzIn15Min = o.miTimezoneOrNull(),
                )
            } catch (_: Exception) {
                null
            }
        }

    /**
     * Mi [Vo2MaxItem]: field `vo2_max` (integer mL·kg⁻¹·min⁻¹ in APK).
     */
    fun parseVo2MaxSamples(entries: List<RawFitnessEntry>): List<Vo2MaxSample> =
        entries.mapNotNull { entry ->
            try {
                val o = json.parseToJsonElement(entry.value).jsonObject
                val vo2 = o.doubleField("vo2_max")
                    ?: o["vo2Max"]?.jsonPrimitive?.doubleOrNull
                    ?: return@mapNotNull null
                if (vo2 <= 0 || vo2 > 100) return@mapNotNull null
                Vo2MaxSample(
                    timestamp = o["time"]?.jsonPrimitive?.longOrNull
                        ?: entry.time.takeIf { it > 0 }
                        ?: return@mapNotNull null,
                    mlPerKgMin = vo2,
                    tzIn15Min = o.miTimezoneOrNull(),
                )
            } catch (_: Exception) {
                null
            }
        }

    fun parseWorkouts(entries: List<SportRecordEntry>): List<WorkoutSession> =
        entries.mapNotNull { entry -> parseWorkout(entry) }

    fun parseWorkout(entry: SportRecordEntry): WorkoutSession? {
        return try {
            val payload = json.parseToJsonElement(entry.value).jsonObject
            val startTs = payload["start_time"]?.jsonPrimitive?.longOrNull
                ?: entry.time.takeIf { it > 0 }
                ?: return null
            val durationSec = payload["duration"]?.jsonPrimitive?.longOrNull ?: 0L
            val endTs = payload["end_time"]?.jsonPrimitive?.longOrNull
                ?: (startTs + durationSec).takeIf { durationSec > 0 }
                ?: return null
            if (endTs <= startTs) return null
            // Prefer string category / key from APK sport reports; sport_type may be int or string.
            val sportTypeEl = payload["sport_type"]
            val sportTypeStr = try {
                sportTypeEl?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it.toIntOrNull() == null }
            } catch (_: Exception) {
                null
            }
            val activity = entry.category?.takeIf { it.isNotBlank() }
                ?: entry.key?.takeIf { it.isNotBlank() && it != "sport" }
                ?: sportTypeStr
                ?: payload["type"]?.jsonPrimitive?.content
                ?: payload["sport_name"]?.jsonPrimitive?.content
                ?: "workout"
            val version = payload["version"]?.jsonPrimitive?.intOrNull ?: 0
            val protoType = payload["proto_type"]?.jsonPrimitive?.intOrNull
                ?: payload["sport_type"]?.jsonPrimitive?.intOrNull
            // Outdoor workouts name their device in the value JSON; indoor ones only on the record row.
            // The phone-mirror stream is not a device, so its sid must not be used to fetch FDS files.
            val did = payload["did"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                ?: entry.sid?.takeIf { it.isNotBlank() && !it.startsWith(PHONE_SID_PREFIX) }
            val tz = payload.miTimezoneOrNull()
            val gpsTime = payload["time"]?.jsonPrimitive?.longOrNull ?: startTs
            // FDS files exist when report version > 0 (Mi FitnessFDSDataGetter).
            val canFetchFds = version > 0 && !did.isNullOrBlank() && protoType != null && tz != null
            val maxH = payload.doubleField("max_height")
            val minH = payload.doubleField("min_height")
            val avgH = payload.doubleField("avg_height")
            WorkoutSession(
                startTime = startTs,
                endTime = endTs,
                activityType = activity,
                distanceMeters = payload.doubleField("distance")
                    ?: payload.doubleField("corrected_distance"),
                caloriesKcal = payload.doubleField("calories")
                    ?: payload.doubleField("total_cal"),
                avgHeartRateBpm = payload["avg_hrm"]?.jsonPrimitive?.intOrNull,
                maxHeartRateBpm = payload["max_hrm"]?.jsonPrimitive?.intOrNull,
                minHeartRateBpm = payload["min_hrm"]?.jsonPrimitive?.intOrNull,
                totalSteps = payload["steps"]?.jsonPrimitive?.intOrNull
                    ?: payload["total_steps"]?.jsonPrimitive?.intOrNull,
                avgPaceSecPerKm = payload.doubleField("avg_pace"),
                maxPaceSecPerKm = payload.doubleField("max_pace"),
                minPaceSecPerKm = payload.doubleField("min_pace"),
                avgCadenceSpm = payload.doubleField("avg_cadence"),
                maxCadenceSpm = payload.doubleField("max_cadence"),
                maxSpeedMps = payload.doubleField("max_speed"),
                avgStrideCm = payload.doubleField("avg_stride"),
                avgPowerWatts = payload.doubleField("avg_power")
                    ?: payload.doubleField("running_power")
                    ?: payload.doubleField("power"),
                maxPowerWatts = payload.doubleField("max_power"),
                avgGroundContactMs = payload.doubleField("avg_touchdown_time")
                    ?: payload.doubleField("touchdown_time")
                    ?: payload.doubleField("ground_contact_time"),
                avgVerticalOscillationCm = payload.doubleField("avg_vertical_amplitude")
                    ?: payload.doubleField("vertical_amplitude")
                    ?: payload.doubleField("vertical_oscillation"),
                maxElevationM = maxH?.takeIf { it != 0.0 },
                minElevationM = minH?.takeIf { it != 0.0 },
                avgElevationM = avgH?.takeIf { it != 0.0 },
                elevationGainM = elevationGain(minH, maxH, avgH),
                hrZoneWarmupSec = payload["hrm_warm_up_duration"]?.jsonPrimitive?.intOrNull,
                hrZoneFatBurnSec = payload["hrm_fat_burning_duration"]?.jsonPrimitive?.intOrNull,
                hrZoneAerobicSec = payload["hrm_aerobic_duration"]?.jsonPrimitive?.intOrNull,
                hrZoneAnaerobicSec = payload["hrm_anaerobic_duration"]?.jsonPrimitive?.intOrNull,
                hrZoneExtremeSec = payload["hrm_extreme_duration"]?.jsonPrimitive?.intOrNull,
                trainEffect = payload.doubleField("train_effect"),
                trainLoad = payload.doubleField("train_load"),
                recoverMinutes = payload["recover_time"]?.jsonPrimitive?.intOrNull,
                vo2Max = payload.doubleField("vo2_max")?.takeIf { it > 0 },
                tzIn15Min = tz,
                gpsDeviceSid = did.takeIf { canFetchFds },
                gpsTimestampSec = gpsTime.takeIf { canFetchFds },
                gpsTzIn15Min = tz.takeIf { canFetchFds },
                gpsProtoType = protoType.takeIf { canFetchFds },
            )
        } catch (_: Exception) {
            null
        }
    }

    internal fun JsonObject.doubleField(name: String): Double? {
        val el = this[name] ?: return null
        return try {
            el.jsonPrimitive.doubleOrNull
                ?: el.jsonPrimitive.content.toDoubleOrNull()
        } catch (_: Exception) {
            null
        }
    }

    internal fun JsonObject.intField(name: String): Int? {
        val el = this[name] ?: return null
        return try {
            el.jsonPrimitive.intOrNull
                ?: el.jsonPrimitive.doubleOrNull?.toInt()
                ?: el.jsonPrimitive.content.toIntOrNull()
        } catch (_: Exception) {
            null
        }
    }

    internal fun JsonObject.longField(name: String): Long? {
        val el = this[name] ?: return null
        return try {
            el.jsonPrimitive.longOrNull
                ?: el.jsonPrimitive.doubleOrNull?.toLong()
                ?: el.jsonPrimitive.content.toLongOrNull()
        } catch (_: Exception) {
            null
        }
    }

    /** Mi `timezone` field: offset in units of 15 minutes (28 → UTC+7). */
    internal fun JsonObject.miTimezoneOrNull(): Int? =
        this["timezone"]?.jsonPrimitive?.intOrNull

    /**
     * Epoch seconds from a payload field that may carry milliseconds
     * (HealthKit-open rows use ms) or a numeric string. Values past
     * 2100-01-01 in seconds are treated as milliseconds.
     */
    internal fun JsonObject.epochField(vararg names: String): Long? {
        for (name in names) {
            val raw = longField(name) ?: continue
            return if (raw > MAX_EPOCH_SECONDS) raw / 1000 else raw
        }
        return null
    }

    /** Rough elevation gain from min/max when Mi does not send ascent explicitly. */
    private fun elevationGain(minH: Double?, maxH: Double?, avgH: Double?): Double? {
        if (minH != null && maxH != null && maxH > minH && maxH != 0.0) {
            return maxH - minH
        }
        return null
    }

    /** Maps raw HR entries into timed samples for a workout window. */
    fun heartRateInWindow(
        entries: List<HeartRateSample>,
        startSec: Long,
        endSec: Long,
    ): List<WorkoutTimedSample> =
        entries
            .filter { it.timestamp in startSec..endSec && it.bpm in 30..250 }
            .sortedBy { it.timestamp }
            .map { WorkoutTimedSample(it.timestamp, it.bpm.toDouble()) }
            .distinctBy { it.timeSec }

    /**
     * Mi Cloud sleep rows are daily-report envelopes: aggregates live at the top level
     * (`total_duration`, `sleep_score`, ...) while per-segment fields (`bedtime`,
     * `wake_up_time`, `items`, ...) sit inside `segment_details[]` (issue #52).
     * A day can carry several segments (night sleep plus naps), so each row expands
     * to one session per segment.
     */
    fun parseSleepSessions(entries: List<RawFitnessEntry>): List<SleepSession> =
        dedupeSleepSessions(
            entries
                .filter { it.key in SLEEP_KEYS }
                .flatMap { entry -> parseSegmentSessions(entry) },
        )

    fun parseSleepSession(entry: RawFitnessEntry): SleepSession? =
        parseSegmentSessions(entry).firstOrNull()?.session

    /** A parsed sleep session plus the signals used to resolve `sid` duplicates. */
    internal class ParsedSleep(
        val session: SleepSession,
        val phone: Boolean,
        val rich: Boolean,
    )

    /**
     * Resolve parallel sleep streams (issue #62). CN HyperOS stores
     * phone-inferred sleep under `hlth.gen_*` (no stages, no HR, longer
     * screen-off span) next to the wearable's staged session, and merging
     * latest + by-time fetches returns the same row twice. A phone or
     * stageless session that overlaps a wearable/staged one is dropped;
     * same-tier sessions overlapping by at least half the shorter span are
     * duplicates and only the richer one is kept. Phone-only or
     * stageless-only sleep (no wearable) is preserved.
     */
    private fun dedupeSleepSessions(parsed: List<ParsedSleep>): List<SleepSession> {
        val ranked = parsed.sortedWith(
            compareBy<ParsedSleep> { it.phone }
                .thenBy { !it.rich }
                .thenByDescending { it.session.stages.size },
        )
        val kept = mutableListOf<ParsedSleep>()
        for (candidate in ranked) {
            val duplicateOf = kept.firstOrNull { existing ->
                val overlap = sleepOverlapFraction(existing.session, candidate.session)
                overlap > 0.0 && (
                    (candidate.phone && !existing.phone) ||
                        (!candidate.rich && existing.rich) ||
                        overlap >= 0.5
                    )
            }
            if (duplicateOf == null) {
                kept.add(candidate)
            } else {
                // Preserve HRV from the discarded duplicate (legacy night).
                kept[kept.indexOf(duplicateOf)] = OpenSleepParser.mergeHrv(duplicateOf, candidate)
            }
        }
        return kept.map { it.session }.sortedBy { it.startTime }
    }

    /** Overlap of two sessions as a fraction of the shorter span (0.0–1.0). */
    private fun sleepOverlapFraction(a: SleepSession, b: SleepSession): Double {
        fun endOf(session: SleepSession): Long = maxOf(
            session.endTime,
            session.inBedEnd,
            session.stages.maxOfOrNull { it.endTime } ?: 0L,
        )
        val overlap = minOf(endOf(a), endOf(b)) - maxOf(a.startTime, b.startTime)
        if (overlap <= 0) return 0.0
        val shorter = minOf(endOf(a) - a.startTime, endOf(b) - b.startTime)
        return if (shorter > 0) overlap.toDouble() / shorter.toDouble() else 1.0
    }

    private fun parseSegmentSessions(entry: RawFitnessEntry): List<ParsedSleep> {
        return try {
            val root = json.parseToJsonElement(entry.value).jsonObject
            if (entry.key == OPEN_SLEEP_KEY) {
                return listOfNotNull(OpenSleepParser.parse(root, entry))
            }
            val segments = root["segment_details"]?.jsonArray
                ?.mapNotNull {
                    try {
                        it.jsonObject
                    } catch (_: Exception) {
                        null
                    }
                }
                .orEmpty()
            if (segments.isEmpty()) {
                // Legacy flat rows carry their fields at the top level (no
                // segment_details envelope): parse the root as a single
                // segment, as 1.0.5 did. Without this, such rows silently
                // yield zero sessions.
                return listOfNotNull(parseSegmentSession(root, entry))
            }
            segments.mapNotNull { segment -> parseSegmentSession(segment, entry) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** Resolved session span: explicit anchors or stage items, never invented. */
    private data class SleepBounds(val start: Long, val end: Long)

    /**
     * Session bounds for a segment or flat row (issue #140). Explicit
     * bed/wake anchors win when they form a valid interval. The official
     * daytime model (`watch_daytime_sleep`) is flat duration + items with
     * no bed/wake anchors, so valid stage items define the span there.
     * Duration or row time alone cannot place a session, so a row with
     * neither anchors nor valid items yields no session.
     */
    private fun resolveSleepBounds(obj: JsonObject, rawStages: List<SleepStage>): SleepBounds? {
        val bedtime = obj.epochField("bedtime")?.takeIf { it > 0 }
        val wakeUp = obj.epochField("wake_up_time", "wakeup_time")?.takeIf { it > 0 }
        if (bedtime != null && wakeUp != null && wakeUp > bedtime) {
            return SleepBounds(bedtime, wakeUp)
        }
        val validStages = rawStages.filter { it.startTime > 0 && it.endTime > it.startTime }
        val start = validStages.minOfOrNull { it.startTime } ?: return null
        return SleepBounds(start, validStages.maxOf { it.endTime })
    }

    private fun parseSegmentSession(obj: JsonObject, entry: RawFitnessEntry): ParsedSleep? {
        return try {
            val items = obj["items"]?.jsonArray
            // SleepStateItem accepts start/end alternates for
            // start_time/end_time in the official app (issue #52).
            val rawStages = items?.map { item ->
                val stageObj = item.jsonObject
                SleepStage(
                    startTime = stageObj.epochField("start_time", "start") ?: 0L,
                    endTime = stageObj.epochField("end_time", "end") ?: 0L,
                    stage = stageObj.intField("state")
                        ?: stageObj.intField("sleep_state") ?: 0,
                )
            }?.sortedBy { it.startTime } ?: emptyList()
            val bounds = resolveSleepBounds(obj, rawStages) ?: return null
            // Envelope rows carry sid=default; the segment itself
            // names its source sid (issue #52 sample).
            val phone = entry.isPhoneStream() ||
                obj["sid"]?.jsonPrimitive?.content
                    ?.startsWith(PHONE_SID_PREFIX) == true

            // Clip stages to the bounds before ranking/dedupe, as
            // OpenSleepParser does: stages wholly outside the bounds must
            // not make this session look staged, only to be dropped later
            // in normalization.
            val usableStages = rawStages.mapNotNull { stage ->
                val start = maxOf(stage.startTime, bounds.start)
                val end = minOf(stage.endTime, bounds.end)
                if (end > start) SleepStage(start, end, stage.stage) else null
            }
            // Band naps are stageless by design (issue #140): a wearable
            // session with no usable items keeps one unknown stage spanning
            // its bounds, else normalization deletes it. Phone-inferred
            // stageless sessions get no synthesis, so their downstream
            // drop stays (issue #62).
            val stages = if (phone) {
                fillAwakeGaps(usableStages)
            } else {
                fillAwakeGapsOrUnknown(usableStages, bounds.start, bounds.end)
            }
            val awakeDuration = obj.longField("sleep_awake_duration") ?: 0L
            if (stages.none { it.stage == 5 } && awakeDuration > 0 && usableStages.isNotEmpty()) {
                OpenSleepParser.appendInferredAwake(stages, bounds.end, awakeDuration)
            }

            val avgHrv = obj.intField("avg_hrv")
                ?: obj.intField("avgHrv")
            val minHrv = obj.intField("min_hrv")
                ?: obj.intField("minHrv")
            val maxHrv = obj.intField("max_hrv")
                ?: obj.intField("maxHrv")
            val hrvAnalysis = obj.longField("hrv_analysis_timestamp")
                ?: obj.longField("hrvAnalysisTimestamp")

            // Phone-inferred sleep has zero deep/light/REM, no avg HR and no
            // real stage items; wearable sessions carry at least one (issue #62).
            val stageDuration = listOf(
                "sleep_deep_duration",
                "sleep_light_duration",
                "sleep_rem_duration",
            ).sumOf { obj.longField(it) ?: 0L }
            val rich = stageDuration > 0 ||
                obj.intField("avg_hr") != null ||
                usableStages.any { it.stage in 2..4 }

            ParsedSleep(
                session = SleepSession(
                    startTime = bounds.start,
                    endTime = bounds.end,
                    inBedStart = obj.epochField("bed_timestamp")?.takeIf { it > 0 }
                        ?: bounds.start,
                    inBedEnd = obj.epochField("out_bed_timestamp")?.takeIf { it > 0 }
                        ?: bounds.end,
                    stages = stages,
                    avgHrvMs = avgHrv,
                    minHrvMs = minHrv,
                    maxHrvMs = maxHrv,
                    hrvAnalysisTimeSec = hrvAnalysis,
                    tzIn15Min = obj.miTimezoneOrNull(),
                ),
                phone = phone,
                rich = rich,
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Overnight HRV samples from sleep payloads.
     * Devices without HRV simply omit `avg_hrv` — returns empty (not an error).
     */
    fun parseHrvSamples(entries: List<RawFitnessEntry>): List<HrvSample> =
        hrvSamplesFromSessions(parseSleepSessions(entries))

    fun hrvSamplesFromSessions(sessions: List<SleepSession>): List<HrvSample> =
        sessions.mapNotNull { session ->
            val ms = session.avgHrvMs ?: return@mapNotNull null
            if (ms !in HRV_MS_MIN..HRV_MS_MAX) return@mapNotNull null
            val t = session.hrvAnalysisTimeSec
                ?.takeIf { it > 0 }
                ?: session.endTime.takeIf { it > 0 }
                ?: return@mapNotNull null
            HrvSample(timestamp = t, hrvMs = ms.toDouble(), tzIn15Min = session.tzIn15Min)
        }

    /**
     * Insert explicit awake stages for gaps ≥ 60s between reported sleep stages.
     */
    internal fun fillAwakeGaps(rawStages: List<SleepStage>): MutableList<SleepStage> {
        val stages = mutableListOf<SleepStage>()
        for (i in rawStages.indices) {
            if (i > 0) {
                val gap = rawStages[i].startTime - rawStages[i - 1].endTime
                if (gap >= 60) {
                    stages.add(
                        SleepStage(
                            startTime = rawStages[i - 1].endTime,
                            endTime = rawStages[i].startTime,
                            stage = 5,
                        ),
                    )
                }
            }
            stages.add(rawStages[i])
        }
        return stages
    }

    /**
     * [fillAwakeGaps], plus one unknown stage spanning the session when no
     * stage detail survives. Normalization deletes stageless sessions, so
     * without this a stageless session (open-key night, Band nap in
     * issue #140) would vanish instead of syncing as unknown-stage sleep.
     */
    internal fun fillAwakeGapsOrUnknown(
        rawStages: List<SleepStage>,
        start: Long,
        end: Long,
    ): MutableList<SleepStage> =
        fillAwakeGaps(rawStages).ifEmpty {
            mutableListOf(SleepStage(start, end, stage = 0))
        }
}
