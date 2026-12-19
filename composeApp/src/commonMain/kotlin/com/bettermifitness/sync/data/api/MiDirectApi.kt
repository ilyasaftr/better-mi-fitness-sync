package com.bettermifitness.sync.data.api

import com.bettermifitness.sync.health.WorkoutWritePlanner
import com.mifitness.miclient.api.MiDataClient
import com.mifitness.miclient.api.MiApiException
import com.mifitness.miclient.fds.FdsClient
import com.mifitness.miclient.fds.FdsKeys
import com.mifitness.miclient.gps.GpsPoint
import com.mifitness.miclient.gps.SportGpsBinary
import com.mifitness.miclient.gps.SportRecordBinary
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

internal object WeightUploadPayload {
    fun hasComposition(measurement: WeightMeasurement): Boolean =
        measurement.bodyFatPercent != null ||
            measurement.leanBodyMassKg != null ||
            measurement.bmi != null ||
            measurement.bodyWaterMassKg != null ||
            measurement.bodyWaterPercent != null ||
            measurement.boneMassKg != null ||
            measurement.basalMetabolismKcal != null ||
            measurement.fatMassKg != null ||
            measurement.muscleValuesForMi() != null

    fun valueJson(measurement: WeightMeasurement, includeComposition: Boolean = true): String {
        val waterPercent = measurement.bodyWaterPercent
            ?: measurement.bodyWaterMassKg?.let { mass ->
                measurement.weightKg.takeIf { it > 0.0 }?.let { mass / it * 100.0 }
            }
        val fatMass = measurement.fatMassKg
            ?: measurement.bodyFatPercent?.let { measurement.weightKg * it / 100.0 }
        val muscle = measurement.muscleValuesForMi()
        return buildString {
            append("""{"weight":${measurement.weightKg},"time":${measurement.timestamp}""")
            measurement.tzIn15Min?.let { append(""","timezone":$it""") }
            if (includeComposition) {
                listOf(
                    "body_fat_rate" to measurement.bodyFatPercent,
                    "fat_free_body" to measurement.leanBodyMassKg,
                    "bmi" to measurement.bmi,
                    "body_moisture_mass" to measurement.bodyWaterMassKg,
                    "moisture_rate" to waterPercent,
                    "bone_mass" to measurement.boneMassKg,
                    "muscle_mass" to muscle?.massKg,
                    "muscle_rate" to muscle?.percent,
                    "basal_metabolism" to measurement.basalMetabolismKcal,
                    "fat_mass" to fatMass,
                ).forEach { (key, value) ->
                    value?.let {
                        // Mi's Weight.basal_metabolism is int32; a fractional
                        // value (e.g. openScale 2141.75) rejects the whole
                        // composition payload, so always send an integer.
                        val serialized = if (key == "basal_metabolism") {
                            kotlin.math.floor(it + 0.5).toLong().toString()
                        } else {
                            it.toString()
                        }
                        append(""","$key":$serialized""")
                    }
                }
            }
            append("}")
        }
    }

    fun shouldRetryWithoutComposition(result: JsonElement): Boolean = !isAccepted(result)

    /** Composition field names present in the payload, for diagnostics (never values). */
    fun compositionFieldNames(measurement: WeightMeasurement): List<String> = listOfNotNull(
        "body_fat_rate".takeIf { measurement.bodyFatPercent != null },
        "fat_free_body".takeIf { measurement.leanBodyMassKg != null },
        "bmi".takeIf { measurement.bmi != null },
        "body_moisture_mass".takeIf { measurement.bodyWaterMassKg != null },
        "moisture_rate".takeIf {
            measurement.bodyWaterPercent != null || measurement.bodyWaterMassKg != null
        },
        "bone_mass".takeIf { measurement.boneMassKg != null },
        "basal_metabolism".takeIf { measurement.basalMetabolismKcal != null },
        "fat_mass".takeIf {
            measurement.fatMassKg != null || measurement.bodyFatPercent != null
        },
        "muscle_mass".takeIf { measurement.muscleValuesForMi() != null },
        "muscle_rate".takeIf { measurement.muscleValuesForMi() != null },
    )

    fun rejectionCode(result: JsonElement): Int? = try {
        result.jsonObject["code"]?.jsonPrimitive?.content?.toIntOrNull()
    } catch (_: Exception) {
        null
    }

    fun rejectionMessage(result: JsonElement): String? = try {
        val obj = result.jsonObject
        (obj["message"] ?: obj["msg"])?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
    }

    fun isAccepted(result: JsonElement): Boolean {
        val code = try {
            result.jsonObject["code"]?.jsonPrimitive?.content?.toIntOrNull()
        } catch (_: Exception) {
            null
        }
        return code == null || code == 0
    }
}

sealed interface WeightUploadResult {
    data object Accepted : WeightUploadResult

    /** Weight was stored, but Mi rejected the body composition fields. */
    data class AcceptedWithoutComposition(
        val fields: List<String>,
        val rejectionCode: Int?,
        val rejectionMessage: String?,
    ) : WeightUploadResult

    data class Rejected(val code: Int?, val message: String?) : WeightUploadResult
}

/**
 * Direct-to-Mi implementation of the data API. Uses [MiDataClient] to make
 * encrypted calls to Mi's health endpoints — no Go proxy needed.
 *
 * Exposes the same [getDataByTime] and [getLatest] methods that
 * [HealthRepository] depends on, returning the same [FitnessResponse] shapes.
 */
class MiDirectApi(private val client: MiDataClient) {
    private val json = Json { ignoreUnknownKeys = true }

    /** Exposed for shared FDS downloads (session owns the underlying HTTP client). */
    fun dataClient(): MiDataClient = client

    /**
     * Fetches paginated fitness data by time range (newest-first).
     * Maps Mi's raw encrypted response to [FitnessResponse].
     */
    suspend fun getDataByTime(
        key: String,
        from: String,
        to: String,
        nextKey: String? = null,
    ): FitnessResponse<HeartRateEntry> {
        val payload = buildMap<String, Any?> {
            put("key", key)
            put("start_time", parseToUnix(from))
            put("end_time", parseToUnix(to))
            put("reverse", true)
            if (!nextKey.isNullOrEmpty()) put("next_key", nextKey)
        }
        val result = client.post(
            path = "/app/v1/data/get_fitness_data_by_time",
            payload = payload,
        )
        return parseDataListResponse(result)
    }

    /**
     * Fetches the latest N records for one or more keys.
     */
    suspend fun getLatest(keys: String, limit: Int = 10): FitnessResponse<SleepEntry> {
        val params = keys.split(",").map { k ->
            mapOf("key" to k.trim(), "limit" to limit)
        }
        val result = client.post(
            path = "/app/v1/data/get_latest_fitness_data",
            payload = mapOf("params" to params),
        )
        return parseLatestResponse(result)
    }

    /**
     * Medical by-time rows (APK `getMedicalDataByTime`). Same payload shape as
     * fitness by-time; used for `mc_blood_pressure` / `mc_ecg`.
     */
    suspend fun getMedicalDataByTime(
        key: String,
        from: String,
        to: String,
        nextKey: String? = null,
    ): FitnessResponse<HeartRateEntry> {
        val payload = buildMap<String, Any?> {
            put("key", key)
            put("start_time", parseToUnix(from))
            put("end_time", parseToUnix(to))
            put("reverse", true)
            if (!nextKey.isNullOrEmpty()) put("next_key", nextKey)
        }
        val result = client.post(
            path = "/app/v1/data/get_medical_data_by_time",
            payload = payload,
        )
        return parseDataListResponse(result)
    }

    /**
     * Medical latest rows (APK `getLatestMedicalData`). Same shape as fitness latest.
     */
    suspend fun getLatestMedical(keys: String, limit: Int = 10): FitnessResponse<SleepEntry> {
        val params = keys.split(",").map { k ->
            mapOf("key" to k.trim(), "limit" to limit)
        }
        val result = client.post(
            path = "/app/v1/data/get_latest_medical_data",
            payload = mapOf("params" to params),
        )
        return parseLatestResponse(result)
    }

    /**
     * Sport / workout sessions (paginated). Separate from fitness-by-time keys.
     * Endpoint used by mi-fitness-data-bridge and Mi Fitness cloud.
     */
    suspend fun getSportRecordsByTime(
        from: String,
        to: String,
    ): List<SportRecordEntry> {
        val all = mutableListOf<SportRecordEntry>()
        var next: String? = null
        // No page cap, same as the official app: limit 50 per page and
        // follow next_key until the server says there is no more. A
        // repeated cursor is the only stop besides has_more, so a
        // misbehaving server cannot loop forever.
        while (true) {
            val payload = buildMap<String, Any?> {
                put("start_time", parseToUnix(from))
                put("end_time", parseToUnix(to))
                put("limit", 50)
                if (!next.isNullOrEmpty()) put("next_key", next)
            }
            val result = client.post(
                path = "/app/v1/data/get_sport_records_by_time",
                payload = payload,
            )
            val resultObj = result.jsonObject["result"]?.jsonObject ?: break
            val list = resultObj["sport_records"]?.jsonArray.orEmpty()
            for (item in list) {
                val obj = item.jsonObject
                all += SportRecordEntry(
                    key = obj["key"].asStringOrNull(),
                    time = obj["time"].asLongOrNull() ?: 0,
                    value = obj["value"].asValueString(),
                    category = obj["category"].asStringOrNull(),
                    sid = obj["sid"].asStringOrNull(),
                )
            }
            val hasMore = resultObj["has_more"].asBooleanOrFalse()
            val nextKey = resultObj["next_key"].asStringOrNull()
            if (!hasMore || nextKey.isNullOrEmpty() || nextKey == next) break
            next = nextKey
        }
        return all
    }

    /**
     * Outcome of [enrichWorkoutDetails]: the enriched [session] and
     * whether enrichment is [complete]. Incomplete means a GPS, record,
     * or recover download failed in a way a later sync could succeed
     * at, so the workout must not be marked synced yet. A file that
     * definitively does not exist on the server (never uploaded) does
     * not make enrichment incomplete.
     */
    data class WorkoutEnrichment(
        val session: WorkoutSession,
        val complete: Boolean,
    )

    /**
     * Downloads FDS sport files (GPS + record + recover) and merges into [base].
     * Failures are non-fatal — returns [base] with whatever could be filled,
     * flagged incomplete when a retryable download failed.
     * Reuses one [FdsClient] for all three files so engine/TLS setup happens once.
     */
    suspend fun enrichWorkoutDetails(
        base: WorkoutSession,
        fds: FdsClient = FdsClient(client),
        closeFds: Boolean = true,
    ): WorkoutEnrichment {
        val sid = base.gpsDeviceSid ?: return WorkoutEnrichment(base, complete = true)
        val ts = base.gpsTimestampSec ?: return WorkoutEnrichment(base, complete = true)
        val tz = base.gpsTzIn15Min ?: base.tzIn15Min
            ?: return WorkoutEnrichment(base, complete = true)
        val proto = base.gpsProtoType ?: return WorkoutEnrichment(base, complete = true)
        return try {
            var out = base
            var retryableFailure = false
            // GPS route (indoor workouts have no GPS file; skip the
            // guaranteed-failing request)
            if (!WorkoutWritePlanner.shouldSkipGpsFile(base)) try {
                val gpsBytes = fds.downloadSportFile(
                    FdsClient.SportFileRequest(sid, ts, tz, proto, FdsKeys.FILE_TYPE_GPS),
                )
                val fixes = SportGpsBinary.parsePoints(gpsBytes)
                val points = fixes.map { it.toRoutePoint() }
                // A downloaded file the parser rejects yields no
                // points without throwing; keep it incomplete so a
                // repaired file is retried, like the record file.
                if (points.isEmpty()) retryableFailure = true
                if (points.size >= 2) {
                    out = out.copy(
                        route = points,
                        speedSeries = mergeSeries(out.speedSeries, measuredGpsSpeed(gpsBytes, fixes)),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e !is MiApiException.NotFound) retryableFailure = true
            }

            // Only skip the detailed record when the cloud already covers each second.
            val cloudDense = hasPerSecondHr(out.heartRateSeries, base.startTime, base.endTime)
            if (!cloudDense) {
                // In-workout record series
                try {
                    val recBytes = fds.downloadSportFile(
                        FdsClient.SportFileRequest(sid, ts, tz, proto, FdsKeys.FILE_TYPE_RECORD),
                    )
                    val series = SportRecordBinary.parseSeries(recBytes, base.startTime)
                    // A downloaded file the parser rejects (too short,
                    // unknown layout) yields an empty series without
                    // throwing. Keep it incomplete so a repaired file
                    // is retried instead of skipped by a synced mark.
                    val parsedNothing = listOf(
                        series.heartRate,
                        series.paceSecPerKm,
                        series.cadenceSpm,
                        series.speedMps,
                        series.elevationM,
                        series.kmSplits,
                        series.calorieTicks,
                    ).all { it.isEmpty() }
                    if (parsedNothing) retryableFailure = true
                    out = out.copy(
                        heartRateSeries = preferHeartRate(
                            out.heartRateSeries, series.heartRate.toTimed(), base.startTime, base.endTime,
                        ),
                        paceSeries = mergeSeries(out.paceSeries, series.paceSecPerKm.toTimed()),
                        cadenceSeries = mergeSeries(out.cadenceSeries, series.cadenceSpm.toTimed()),
                        speedSeries = mergeSeries(out.speedSeries, series.speedMps.toTimed()),
                        elevationSeries = mergeSeries(out.elevationSeries, series.elevationM.toTimed()),
                        kmSplits = if (series.kmSplits.isNotEmpty()) {
                            series.kmSplits.map { WorkoutKmSplit(it.kilometer, it.timeSec, it.paceSecPerKm) }
                        } else {
                            out.kmSplits
                        },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e !is MiApiException.NotFound) retryableFailure = true
                }
            }

            // Recover HR after workout
            try {
                val recovBytes = fds.downloadSportFile(
                    FdsClient.SportFileRequest(sid, ts, tz, proto, FdsKeys.FILE_TYPE_RECOVER_RATE),
                )
                val recover = SportRecordBinary.parseRecoverHr(recovBytes, base.endTime)
                    .map { WorkoutTimedSample(it.timeSec, it.value) }
                if (recover.isEmpty()) retryableFailure = true
                if (recover.isNotEmpty()) out = out.copy(recoverHeartRateSeries = recover)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e !is MiApiException.NotFound) retryableFailure = true
            }

            WorkoutEnrichment(out, complete = !retryableFailure)
        } finally {
            if (closeFds) fds.close()
        }
    }

    /** Downloads and parses sport GPS only. */
    suspend fun downloadSportGpsRoute(
        sid: String,
        timeSec: Long,
        tzIn15Min: Int,
        protoType: Int,
    ): List<WorkoutRoutePoint> {
        val fds = FdsClient(client)
        return try {
            val bytes = fds.downloadSportFile(
                FdsClient.SportFileRequest(sid, timeSec, tzIn15Min, protoType, FdsKeys.FILE_TYPE_GPS),
            )
            SportGpsBinary.parsePoints(bytes).map { it.toRoutePoint() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        } finally {
            fds.close()
        }
    }

    private fun GpsPoint.toRoutePoint(): WorkoutRoutePoint = WorkoutRoutePoint(
        timeSec = timeSec,
        latitude = latitude,
        longitude = longitude,
        altitudeMeters = altitude?.toDouble(),
        horizontalAccuracyMeters = accuracy?.toDouble(),
    )

    private fun List<SportRecordBinary.TimedValue>.toTimed(): List<WorkoutTimedSample> =
        map { WorkoutTimedSample(it.timeSec, it.value) }

    private fun mergeSeries(
        preferred: List<WorkoutTimedSample>,
        extra: List<WorkoutTimedSample>,
    ): List<WorkoutTimedSample> {
        if (preferred.size >= extra.size && preferred.isNotEmpty()) return preferred
        if (extra.isEmpty()) return preferred
        if (preferred.isEmpty()) return extra
        // Prefer denser series
        return if (extra.size > preferred.size) extra else preferred
    }

    companion object {
        // Only the v2/v3 layouts have a verified packed GPS speed field.
        internal fun measuredGpsSpeed(data: ByteArray, fixes: List<GpsPoint>): List<WorkoutTimedSample> {
            val version = SportGpsBinary.parseHeader(data)?.version ?: return emptyList()
            if (version !in 2..3) return emptyList()
            return fixes.mapNotNull { fix ->
                fix.speedMps?.takeIf { it in 0.1f..30f }?.let { WorkoutTimedSample(fix.timeSec, it.toDouble()) }
            }
        }

        private fun validHrSeconds(samples: List<WorkoutTimedSample>, start: Long, end: Long): Set<Long> =
            samples.asSequence()
                .filter { it.timeSec in start..end && it.value in 30.0..250.0 }
                .map { it.timeSec }
                .toSet()

        internal fun preferHeartRate(
            cloud: List<WorkoutTimedSample>,
            record: List<WorkoutTimedSample>,
            start: Long,
            end: Long,
        ): List<WorkoutTimedSample> {
            if (record.isEmpty()) return cloud
            // Prefer the measured file on ties. Never blend or interpolate the two series.
            val measured = validHrSeconds(record, start, end)
            return if (measured.isNotEmpty() && measured.size >= validHrSeconds(cloud, start, end).size) {
                record
            } else {
                cloud
            }
        }

        internal fun hasPerSecondHr(samples: List<WorkoutTimedSample>, startTime: Long, endTime: Long): Boolean {
            if (!isCloudHrDense(samples.size, startTime, endTime)) return false
            // Either endpoint may be exclusive. A missing interior second still needs the file.
            val seconds = validHrSeconds(samples, startTime, endTime)
            val duration = endTime - startTime
            return seconds.size.toLong() > duration ||
                (seconds.size.toLong() == duration && (startTime !in seconds || endTime !in seconds))
        }

        internal fun isCloudHrDense(count: Int, startTime: Long, endTime: Long): Boolean =
            WorkoutWritePlanner.isCloudHrDense(count, startTime, endTime)
    }

    /**
     * Uploads a single weight measurement to Mi cloud (Health Connect / HealthKit -> Mi).
     * Uses `data/up_fitness_data` with `phone_id` from [MiDataClient.phoneId] and `sid=xiaomiwear_app_manually`.
     * Mirrors APK `FitnessDataRequest.uploadFitnessData` + `FitnessDataModel` shape.
     */
    suspend fun uploadWeight(
        measurement: WeightMeasurement,
        phoneIdOverride: String? = null,
    ): WeightUploadResult {
        val phoneId = phoneIdOverride?.takeIf { it.isNotBlank() } ?: client.phoneId
        val tzUnits = measurement.tzIn15Min
        val offsetSec = tzUnits?.let {
            com.bettermifitness.sync.data.time.MiTimezone.fromPayloadOrNull(it)?.offsetSeconds()
        } ?: 0
        val hasComposition = WeightUploadPayload.hasComposition(measurement)
        val result = try {
            postWeight(phoneId, measurement, offsetSec, includeComposition = true)
        } catch (e: MiApiException.Server) {
            if (!hasComposition || e.httpOrBusinessCode !in 400..499) throw e
            return retryWeightOnly(
                phoneId,
                measurement,
                offsetSec,
                rejectionCode = e.httpOrBusinessCode,
                rejectionMessage = e.message,
            )
        }
        if (hasComposition && WeightUploadPayload.shouldRetryWithoutComposition(result)) {
            return retryWeightOnly(
                phoneId,
                measurement,
                offsetSec,
                rejectionCode = WeightUploadPayload.rejectionCode(result),
                rejectionMessage = WeightUploadPayload.rejectionMessage(result),
            )
        }
        return if (WeightUploadPayload.isAccepted(result)) {
            WeightUploadResult.Accepted
        } else {
            WeightUploadResult.Rejected(
                code = WeightUploadPayload.rejectionCode(result),
                message = WeightUploadPayload.rejectionMessage(result),
            )
        }
    }

    /**
     * Mi refused the payload with body composition: keep the weight by
     * retrying without it, but report the drop instead of plain success
     * so the sync result shows a partial failure with Mi's reason.
     */
    private suspend fun retryWeightOnly(
        phoneId: String,
        measurement: WeightMeasurement,
        offsetSec: Int,
        rejectionCode: Int?,
        rejectionMessage: String?,
    ): WeightUploadResult {
        val retry = postWeight(phoneId, measurement, offsetSec, includeComposition = false)
        return if (WeightUploadPayload.isAccepted(retry)) {
            WeightUploadResult.AcceptedWithoutComposition(
                fields = WeightUploadPayload.compositionFieldNames(measurement),
                rejectionCode = rejectionCode,
                rejectionMessage = rejectionMessage,
            )
        } else {
            WeightUploadResult.Rejected(
                code = WeightUploadPayload.rejectionCode(retry),
                message = WeightUploadPayload.rejectionMessage(retry),
            )
        }
    }

    private suspend fun postWeight(
        phoneId: String,
        measurement: WeightMeasurement,
        offsetSec: Int,
        includeComposition: Boolean,
    ): JsonElement = client.post(
        path = "/app/v1/data/up_fitness_data",
        payload = mapOf(
            "phone_id" to phoneId,
            "data_list" to listOf(
                mapOf(
                    "sid" to "xiaomiwear_app_manually",
                    "key" to "weight",
                    "time" to measurement.timestamp,
                    "value" to WeightUploadPayload.valueJson(measurement, includeComposition),
                    "zone_offset" to offsetSec,
                    "zone_name" to "",
                ),
            ),
        ),
    )

    /**
     * Fetches user profile (decrypted from Mi's endpoint).
     */
    suspend fun getMe(): MeResponse {
        val result = client.encryptedPost(
            host = client.healthHost,
            path = "/healthapp/user/get_miot_user_profile",
            signPath = "/user/get_miot_user_profile",
            payload = "{}",
        )
        val obj = result.jsonObject
        return MeResponse(
            code = obj["code"]?.jsonPrimitive?.content?.toIntOrNull(),
            message = obj["message"]?.jsonPrimitive?.content,
            result = parseUserProfile(obj["result"]),
        )
    }

    /**
     * Type-tolerant row field readers (issue #52): Mi rows occasionally
     * carry numeric strings, float timestamps, or an object `value`
     * instead of a JSON string, and one such row must not throw away the
     * whole metric fetch.
     */
    private fun JsonElement?.asStringOrNull(): String? = try {
        this?.jsonPrimitive?.content
    } catch (_: Exception) {
        null
    }

    private fun JsonElement?.asLongOrNull(): Long? = try {
        val primitive = this?.jsonPrimitive ?: return null
        primitive.longOrNull
            ?: primitive.content.toLongOrNull()
            ?: primitive.doubleOrNull?.toLong()
    } catch (_: Exception) {
        null
    }

    private fun JsonElement?.asBooleanOrFalse(): Boolean = try {
        val primitive = this?.jsonPrimitive ?: return false
        primitive.booleanOrNull ?: primitive.content.toBooleanStrictOrNull() ?: false
    } catch (_: Exception) {
        false
    }

    private fun JsonElement?.asValueString(): String = try {
        when {
            this == null -> ""
            jsonPrimitive.isString -> jsonPrimitive.content
            else -> toString()
        }
    } catch (_: Exception) {
        toString()
    }

    private fun parseDataListResponse(json: JsonElement): FitnessResponse<HeartRateEntry> {
        val obj = json.jsonObject
        val resultObj = obj["result"]?.jsonObject ?: return FitnessResponse()
        val dataList = resultObj["data_list"]?.jsonArray?.map { item ->
            val entry = item.jsonObject
            HeartRateEntry(
                key = entry["key"].asStringOrNull(),
                time = entry["time"].asLongOrNull() ?: 0,
                value = entry["value"].asValueString(),
                sid = entry["sid"].asStringOrNull(),
            )
        } ?: emptyList()
        return FitnessResponse(
            result = FitnessResult(
                dataList = dataList,
                hasMore = resultObj["has_more"].asBooleanOrFalse(),
                nextKey = resultObj["next_key"].asStringOrNull(),
            ),
            code = obj["code"]?.jsonPrimitive?.content?.toIntOrNull(),
            message = obj["message"]?.jsonPrimitive?.content,
        )
    }

    private fun parseLatestResponse(json: JsonElement): FitnessResponse<SleepEntry> {
        val obj = json.jsonObject
        val resultObj = obj["result"]?.jsonObject ?: return FitnessResponse()
        val dataList = resultObj["data_list"]?.jsonArray?.map { item ->
            val entry = item.jsonObject
            SleepEntry(
                key = entry["key"].asStringOrNull(),
                time = entry["time"].asLongOrNull() ?: 0,
                value = entry["value"].asValueString(),
                sid = entry["sid"].asStringOrNull(),
            )
        } ?: emptyList()
        return FitnessResponse(
            result = FitnessResult(dataList = dataList),
            code = obj["code"]?.jsonPrimitive?.content?.toIntOrNull(),
            message = obj["message"]?.jsonPrimitive?.content,
        )
    }

    private fun parseUserProfile(element: JsonElement?): UserProfile? {
        val obj = element?.jsonObject ?: return null
        return UserProfile(
            name = obj["name"]?.jsonPrimitive?.content,
            icon = obj["icon"]?.jsonPrimitive?.content,
            sex = obj["sex"]?.jsonPrimitive?.content,
            age = obj["age"]?.jsonPrimitive?.content?.toIntOrNull(),
            height = obj["height"]?.jsonPrimitive?.content?.toIntOrNull(),
            dailyStepGoal = obj["daily_step_goal"]?.jsonPrimitive?.content?.toIntOrNull(),
        )
    }

    /** Parses ISO-8601, YYYY-MM-DD, or unix seconds string to unix timestamp. */
    private fun parseToUnix(dateStr: String): Long {
        return try {
            kotlin.time.Instant.parse(dateStr).epochSeconds
        } catch (_: Exception) {
            try {
                // YYYY-MM-DD → treat as midnight UTC via Instant.parse with time suffix
                val parts = dateStr.split("-")
                if (parts.size == 3) {
                    kotlin.time.Instant.parse("${dateStr}T00:00:00Z").epochSeconds
                } else dateStr.toLongOrNull() ?: 0L
            } catch (_: Exception) { dateStr.toLongOrNull() ?: 0L }
        }
    }

    fun close() { client.close() }
    /**
     * Official full-pull shape (APK CrossYearSyncController): no
     * start_time bound, end_time set, reverse, first page only. True
     * when any record exists at or before [endEpochSeconds].
     */
    suspend fun hasFitnessDataBefore(key: String, endEpochSeconds: Long): Boolean {
        val result = client.post(
            path = "/app/v1/data/get_fitness_data_by_time",
            payload = mapOf(
                "key" to key,
                "end_time" to endEpochSeconds,
                "reverse" to true,
            ),
        )
        return parseDataListResponse(result).result?.dataList?.isNotEmpty() == true
    }

    /** Medical-key variant of [hasFitnessDataBefore]. */
    suspend fun hasMedicalDataBefore(key: String, endEpochSeconds: Long): Boolean {
        val result = client.post(
            path = "/app/v1/data/get_medical_data_by_time",
            payload = mapOf(
                "key" to key,
                "end_time" to endEpochSeconds,
                "reverse" to true,
            ),
        )
        return parseDataListResponse(result).result?.dataList?.isNotEmpty() == true
    }

    /**
     * Sport variant: official request omits start_time, sets reverse
     * and limit 50 (APK GetSportReportByTime secondary constructor).
     */
    suspend fun hasSportRecordsBefore(endEpochSeconds: Long): Boolean {
        val result = client.post(
            path = "/app/v1/data/get_sport_records_by_time",
            payload = mapOf(
                "end_time" to endEpochSeconds,
                "reverse" to true,
                "limit" to 50,
            ),
        )
        val list = result.jsonObject["result"]?.jsonObject
            ?.get("sport_records")?.jsonArray
        return !list.isNullOrEmpty()
    }
}
