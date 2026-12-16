package com.bettermifitness.sync.data.localstore

import com.bettermifitness.sync.data.api.ActiveCaloriesSample
import com.bettermifitness.sync.data.api.BloodPressureSample
import com.bettermifitness.sync.data.api.DistanceSample
import com.bettermifitness.sync.data.api.HeartRateSample
import com.bettermifitness.sync.data.api.HrvSample
import com.bettermifitness.sync.data.api.SleepSession
import com.bettermifitness.sync.data.api.SpO2Sample
import com.bettermifitness.sync.data.api.StepsRecord
import com.bettermifitness.sync.data.api.TemperatureSample
import com.bettermifitness.sync.data.api.Vo2MaxSample
import com.bettermifitness.sync.data.api.WeightMeasurement
import com.bettermifitness.sync.data.api.WorkoutSession
import com.bettermifitness.sync.health.HealthDataNormalizer
import com.bettermifitness.sync.health.HealthRecordIds
import com.bettermifitness.sync.sync.SyncMethod
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Maps parsed Mi Cloud records to local-store records and back.
 *
 * Ingest stores the *normalized* record (the same canonical form the
 * platform writers produce from the parsed samples), so the store never
 * holds records Health would reject, and a value clamped to "now" on a
 * first sync comes back as a correction once time catches up.
 *
 * Typed columns carry point samples and interval aggregates; payloadJson
 * is only for sleep and workout sessions. Multi-value measurements are
 * split into one typed record per value (weight composition, blood
 * pressure, body/skin temperature) so no companion value needs a payload;
 * the destination writer recombines siblings sharing a timestamp.
 *
 * Fingerprints reuse [HealthRecordIds] where a record maps to one Health
 * record, so the fingerprint doubles as the destination external ID.
 */
object CloudRecordMapper {

    /** Interval value was reduced by workout-overlap subtraction (issue #51). */
    const val FLAG_WORKOUT_ADJUSTED = 1L

    const val METRIC_HEART_RATE = "heart_rate"
    const val METRIC_RESTING_HEART_RATE = "resting_heart_rate"
    const val METRIC_SLEEP = "sleep"
    const val METRIC_HRV = "hrv"
    const val METRIC_STEPS = "steps"
    const val METRIC_DISTANCE = "distance"
    const val METRIC_ACTIVE_CALORIES = "active_calories"
    const val METRIC_SPO2 = "spo2"
    const val METRIC_WEIGHT = "weight"
    const val METRIC_WORKOUTS = "workouts"
    const val METRIC_BLOOD_PRESSURE = "blood_pressure"
    const val METRIC_TEMPERATURE = "temperature"
    const val METRIC_VO2_MAX = "vo2_max"

    private const val METRIC_BP_SYSTOLIC = "blood_pressure_systolic"
    private const val METRIC_BP_DIASTOLIC = "blood_pressure_diastolic"
    private const val METRIC_BP_PULSE = "blood_pressure_pulse"
    private const val METRIC_BODY_TEMPERATURE = "body_temperature"
    private const val METRIC_SKIN_TEMPERATURE = "skin_temperature"

    private val json = Json { ignoreUnknownKeys = true }

    /** Store metrics that make up one sync metric's destination family. */
    fun familyMetrics(syncMetricKey: String): Set<String> = when (syncMetricKey) {
        METRIC_WEIGHT -> WEIGHT_FAMILY.map { it.metric }.toSet()
        METRIC_BLOOD_PRESSURE -> setOf(METRIC_BP_SYSTOLIC, METRIC_BP_DIASTOLIC, METRIC_BP_PULSE)
        METRIC_TEMPERATURE -> setOf(METRIC_BODY_TEMPERATURE, METRIC_SKIN_TEMPERATURE)
        else -> setOf(syncMetricKey)
    }

    /** Sync metric key a stored record belongs to (for grouping writes). */
    fun familyOf(recordMetric: String): String = when (recordMetric) {
        in WEIGHT_FAMILY.map { it.metric } -> METRIC_WEIGHT
        METRIC_BP_SYSTOLIC, METRIC_BP_DIASTOLIC, METRIC_BP_PULSE -> METRIC_BLOOD_PRESSURE
        METRIC_BODY_TEMPERATURE, METRIC_SKIN_TEMPERATURE -> METRIC_TEMPERATURE
        else -> recordMetric
    }

    // --- Encode: parsed cloud samples -> store records ---

    fun heartRate(
        samples: List<HeartRateSample>,
        observedAtSeconds: Long,
        ingestRunId: String?,
    ): List<LocalHealthRecord> = HealthDataNormalizer.normalizeHeartRate(samples).map { sample ->
        point(
            fingerprint = HealthRecordIds.heartRateSample(sample.timestamp),
            metric = METRIC_HEART_RATE,
            timestampSeconds = sample.timestamp,
            timezoneQuarterHours = sample.tzIn15Min,
            value = sample.bpm.toDouble(),
            observedAtSeconds = observedAtSeconds,
            ingestRunId = ingestRunId,
        )
    }

    fun restingHeartRate(
        samples: List<HeartRateSample>,
        observedAtSeconds: Long,
        ingestRunId: String?,
    ): List<LocalHealthRecord> = HealthDataNormalizer.normalizeHeartRate(samples).map { sample ->
        point(
            fingerprint = HealthRecordIds.restingHeartRate(sample.timestamp),
            metric = METRIC_RESTING_HEART_RATE,
            timestampSeconds = sample.timestamp,
            timezoneQuarterHours = sample.tzIn15Min,
            value = sample.bpm.toDouble(),
            observedAtSeconds = observedAtSeconds,
            ingestRunId = ingestRunId,
        )
    }

    fun spo2(
        samples: List<SpO2Sample>,
        observedAtSeconds: Long,
        ingestRunId: String?,
    ): List<LocalHealthRecord> = HealthDataNormalizer.normalizeSpO2(samples).map { sample ->
        point(
            fingerprint = HealthRecordIds.spo2(sample.timestamp),
            metric = METRIC_SPO2,
            timestampSeconds = sample.timestamp,
            timezoneQuarterHours = sample.tzIn15Min,
            value = sample.percentage.toDouble(),
            observedAtSeconds = observedAtSeconds,
            ingestRunId = ingestRunId,
        )
    }

    fun hrv(
        samples: List<HrvSample>,
        observedAtSeconds: Long,
        ingestRunId: String?,
    ): List<LocalHealthRecord> = HealthDataNormalizer.normalizeHrv(samples).map { sample ->
        point(
            fingerprint = HealthRecordIds.hrv(sample.timestamp),
            metric = METRIC_HRV,
            timestampSeconds = sample.timestamp,
            timezoneQuarterHours = sample.tzIn15Min,
            value = sample.hrvMs,
            observedAtSeconds = observedAtSeconds,
            ingestRunId = ingestRunId,
        )
    }

    fun vo2Max(
        samples: List<Vo2MaxSample>,
        observedAtSeconds: Long,
        ingestRunId: String?,
    ): List<LocalHealthRecord> = HealthDataNormalizer.normalizeVo2Max(samples).map { sample ->
        point(
            fingerprint = HealthRecordIds.vo2Max(sample.timestamp),
            metric = METRIC_VO2_MAX,
            timestampSeconds = sample.timestamp,
            timezoneQuarterHours = sample.tzIn15Min,
            value = sample.mlPerKgMin,
            observedAtSeconds = observedAtSeconds,
            ingestRunId = ingestRunId,
        )
    }

    fun steps(
        records: List<StepsRecord>,
        observedAtSeconds: Long,
        ingestRunId: String?,
    ): List<LocalHealthRecord> = HealthDataNormalizer.normalizeSteps(records).map { record ->
        val start = record.date.toLong()
        interval(
            fingerprint = HealthRecordIds.steps(start) + ":15m",
            metric = METRIC_STEPS,
            startSeconds = start,
            endSeconds = record.endTime ?: start + STEP_BUCKET_END_OFFSET_SEC,
            timezoneQuarterHours = record.tzIn15Min,
            value = record.steps.toDouble(),
            workoutAdjusted = record.workoutAdjusted,
            observedAtSeconds = observedAtSeconds,
            ingestRunId = ingestRunId,
        )
    }

    fun distance(
        samples: List<DistanceSample>,
        observedAtSeconds: Long,
        ingestRunId: String?,
    ): List<LocalHealthRecord> = HealthDataNormalizer.normalizeDistance(samples).map { sample ->
        interval(
            fingerprint = HealthRecordIds.distance(sample.startTime) + ":15m",
            metric = METRIC_DISTANCE,
            startSeconds = sample.startTime,
            endSeconds = sample.endTime,
            timezoneQuarterHours = sample.tzIn15Min,
            value = sample.meters,
            workoutAdjusted = sample.workoutAdjusted,
            observedAtSeconds = observedAtSeconds,
            ingestRunId = ingestRunId,
        )
    }

    fun activeCalories(
        samples: List<ActiveCaloriesSample>,
        observedAtSeconds: Long,
        ingestRunId: String?,
    ): List<LocalHealthRecord> = HealthDataNormalizer.normalizeActiveCalories(samples).map { sample ->
        interval(
            fingerprint = HealthRecordIds.activeCalories(sample.startTime) + ":15m",
            metric = METRIC_ACTIVE_CALORIES,
            startSeconds = sample.startTime,
            endSeconds = sample.endTime,
            timezoneQuarterHours = sample.tzIn15Min,
            value = sample.kilocalories,
            workoutAdjusted = sample.workoutAdjusted,
            observedAtSeconds = observedAtSeconds,
            ingestRunId = ingestRunId,
        )
    }

    fun sleep(
        sessions: List<SleepSession>,
        observedAtSeconds: Long,
        ingestRunId: String?,
    ): List<LocalHealthRecord> = HealthDataNormalizer.normalizeSleep(sessions).map { session ->
        LocalHealthRecord(
            fingerprint = HealthRecordIds.sleepSession(session.startTime),
            metric = METRIC_SLEEP,
            timestampSeconds = session.startTime,
            endTimestampSeconds = session.endTime,
            timezoneQuarterHours = session.tzIn15Min,
            value = (session.endTime - session.startTime) / 60.0,
            source = SyncMethod.MI_CLOUD,
            payloadJson = encodePayload(SleepSession.serializer(), session),
            observedAtSeconds = observedAtSeconds,
            ingestRunId = ingestRunId,
        )
    }

    /**
     * One enriched workout. [summaryFingerprint] is the pre-enrichment
     * fingerprint the skip-unchanged check compares against, and
     * [complete] is false when enrichment, the Health write, or time
     * clamping left detail a later sync can still add; an incomplete
     * record never suppresses a re-import.
     */
    fun workout(
        session: WorkoutSession,
        summaryFingerprint: Long,
        complete: Boolean,
        observedAtSeconds: Long,
        ingestRunId: String?,
    ): LocalHealthRecord? {
        val normalized = HealthDataNormalizer.normalizeWorkouts(listOf(session)).singleOrNull()
            ?: return null
        return LocalHealthRecord(
            fingerprint = HealthRecordIds.workout(normalized.startTime),
            metric = METRIC_WORKOUTS,
            timestampSeconds = normalized.startTime,
            endTimestampSeconds = normalized.endTime,
            timezoneQuarterHours = normalized.tzIn15Min,
            value = (normalized.endTime - normalized.startTime).toDouble(),
            source = SyncMethod.MI_CLOUD,
            payloadJson = encodePayload(
                WorkoutPayload.serializer(),
                WorkoutPayload(summaryFingerprint, complete, normalized),
            ),
            observedAtSeconds = observedAtSeconds,
            ingestRunId = ingestRunId,
        )
    }

    fun weight(
        measurements: List<WeightMeasurement>,
        observedAtSeconds: Long,
        ingestRunId: String?,
    ): List<LocalHealthRecord> =
        HealthDataNormalizer.normalizeWeight(measurements).flatMap { measurement ->
            WEIGHT_FAMILY.mapNotNull { field ->
                val value = field.valueOf(measurement) ?: return@mapNotNull null
                point(
                    fingerprint = field.fingerprint(measurement.timestamp),
                    metric = field.metric,
                    timestampSeconds = measurement.timestamp,
                    timezoneQuarterHours = measurement.tzIn15Min,
                    value = value,
                    observedAtSeconds = observedAtSeconds,
                    ingestRunId = ingestRunId,
                )
            }
        }

    fun bloodPressure(
        samples: List<BloodPressureSample>,
        observedAtSeconds: Long,
        ingestRunId: String?,
    ): List<LocalHealthRecord> =
        HealthDataNormalizer.normalizeBloodPressure(samples).flatMap { sample ->
            val base = HealthRecordIds.bloodPressure(sample.timestamp)
            listOfNotNull(
                point(
                    fingerprint = "$base:sys",
                    metric = METRIC_BP_SYSTOLIC,
                    timestampSeconds = sample.timestamp,
                    timezoneQuarterHours = sample.tzIn15Min,
                    value = sample.systolicMmhg.toDouble(),
                    observedAtSeconds = observedAtSeconds,
                    ingestRunId = ingestRunId,
                ),
                point(
                    fingerprint = "$base:dia",
                    metric = METRIC_BP_DIASTOLIC,
                    timestampSeconds = sample.timestamp,
                    timezoneQuarterHours = sample.tzIn15Min,
                    value = sample.diastolicMmhg.toDouble(),
                    observedAtSeconds = observedAtSeconds,
                    ingestRunId = ingestRunId,
                ),
                sample.pulseBpm?.let { pulse ->
                    point(
                        fingerprint = "$base:pulse",
                        metric = METRIC_BP_PULSE,
                        timestampSeconds = sample.timestamp,
                        timezoneQuarterHours = sample.tzIn15Min,
                        value = pulse.toDouble(),
                        observedAtSeconds = observedAtSeconds,
                        ingestRunId = ingestRunId,
                    )
                },
            )
        }

    fun temperature(
        samples: List<TemperatureSample>,
        observedAtSeconds: Long,
        ingestRunId: String?,
    ): List<LocalHealthRecord> =
        HealthDataNormalizer.normalizeTemperature(samples).flatMap { sample ->
            listOfNotNull(
                sample.bodyCelsius?.let { body ->
                    point(
                        fingerprint = HealthRecordIds.bodyTemperature(sample.timestamp),
                        metric = METRIC_BODY_TEMPERATURE,
                        timestampSeconds = sample.timestamp,
                        timezoneQuarterHours = sample.tzIn15Min,
                        value = body,
                        observedAtSeconds = observedAtSeconds,
                        ingestRunId = ingestRunId,
                    )
                },
                sample.skinCelsius?.let { skin ->
                    point(
                        fingerprint = HealthRecordIds.skinTemperature(sample.timestamp),
                        metric = METRIC_SKIN_TEMPERATURE,
                        timestampSeconds = sample.timestamp,
                        timezoneQuarterHours = sample.tzIn15Min,
                        value = skin,
                        observedAtSeconds = observedAtSeconds,
                        ingestRunId = ingestRunId,
                    )
                },
            )
        }

    // --- Decode: store records -> samples for the destination writer ---

    fun toHeartRateSamples(records: List<LocalHealthRecord>): List<HeartRateSample> =
        records.mapNotNull { record ->
            record.value?.let {
                HeartRateSample(record.timestampSeconds, it.toInt(), record.timezoneQuarterHours)
            }
        }.sortedBy { it.timestamp }

    fun toSpO2Samples(records: List<LocalHealthRecord>): List<SpO2Sample> =
        records.mapNotNull { record ->
            record.value?.let {
                SpO2Sample(record.timestampSeconds, it.toInt(), record.timezoneQuarterHours)
            }
        }.sortedBy { it.timestamp }

    fun toHrvSamples(records: List<LocalHealthRecord>): List<HrvSample> =
        records.mapNotNull { record ->
            record.value?.let { HrvSample(record.timestampSeconds, it, record.timezoneQuarterHours) }
        }.sortedBy { it.timestamp }

    fun toVo2MaxSamples(records: List<LocalHealthRecord>): List<Vo2MaxSample> =
        records.mapNotNull { record ->
            record.value?.let {
                Vo2MaxSample(record.timestampSeconds, it, record.timezoneQuarterHours)
            }
        }.sortedBy { it.timestamp }

    fun toStepsRecords(records: List<LocalHealthRecord>): List<StepsRecord> =
        records.mapNotNull { record ->
            record.value?.let { value ->
                StepsRecord(
                    date = record.timestampSeconds.toString(),
                    steps = value.toInt(),
                    tzIn15Min = record.timezoneQuarterHours,
                    workoutAdjusted = record.flags and FLAG_WORKOUT_ADJUSTED != 0L,
                    endTime = record.endTimestampSeconds,
                )
            }
        }.sortedBy { it.date.toLong() }

    fun toDistanceSamples(records: List<LocalHealthRecord>): List<DistanceSample> =
        records.mapNotNull { record ->
            val end = record.endTimestampSeconds ?: return@mapNotNull null
            record.value?.let { value ->
                DistanceSample(
                    startTime = record.timestampSeconds,
                    endTime = end,
                    meters = value,
                    tzIn15Min = record.timezoneQuarterHours,
                    workoutAdjusted = record.flags and FLAG_WORKOUT_ADJUSTED != 0L,
                )
            }
        }.sortedBy { it.startTime }

    fun toActiveCaloriesSamples(records: List<LocalHealthRecord>): List<ActiveCaloriesSample> =
        records.mapNotNull { record ->
            val end = record.endTimestampSeconds ?: return@mapNotNull null
            record.value?.let { value ->
                ActiveCaloriesSample(
                    startTime = record.timestampSeconds,
                    endTime = end,
                    kilocalories = value,
                    tzIn15Min = record.timezoneQuarterHours,
                    workoutAdjusted = record.flags and FLAG_WORKOUT_ADJUSTED != 0L,
                )
            }
        }.sortedBy { it.startTime }

    fun toSleepSessions(records: List<LocalHealthRecord>): List<SleepSession> =
        records.mapNotNull { record ->
            runCatching {
                decodePayload(SleepSession.serializer(), record.payloadJson)
            }.getOrNull()
        }.sortedBy { it.startTime }

    fun toWorkoutPayload(record: LocalHealthRecord): WorkoutPayload? =
        runCatching {
            decodePayload(WorkoutPayload.serializer(), record.payloadJson)
        }.getOrNull()

    fun unreadableReasons(
        family: String,
        pending: List<LocalHealthRecord>,
        records: List<LocalHealthRecord>,
    ): Map<String, String> = RecordPayloads.unreadableReasons(family, pending, records)

    private fun <T> encodePayload(serializer: KSerializer<T>, value: T): String =
        RecordPayloads.encodePayload(serializer, value)

    private fun <T> decodePayload(serializer: KSerializer<T>, payloadJson: String): T =
        RecordPayloads.decodePayload(serializer, payloadJson)

    /** Recombines weight-family siblings sharing a timestamp. */
    fun toWeightMeasurements(records: List<LocalHealthRecord>): List<WeightMeasurement> =
        records.groupBy { it.timestampSeconds }.mapNotNull { (timestamp, siblings) ->
            val byMetric = siblings.associateBy { it.metric }
            val weightKg = byMetric[METRIC_WEIGHT]?.value ?: return@mapNotNull null
            var measurement = WeightMeasurement(
                timestamp = timestamp,
                weightKg = weightKg,
                tzIn15Min = siblings.firstNotNullOfOrNull { it.timezoneQuarterHours },
            )
            for (field in WEIGHT_FAMILY) {
                val value = byMetric[field.metric]?.value ?: continue
                measurement = field.applyTo(measurement, value)
            }
            measurement
        }.sortedBy { it.timestamp }

    fun toBloodPressureSamples(records: List<LocalHealthRecord>): List<BloodPressureSample> =
        records.groupBy { it.timestampSeconds }.mapNotNull { (timestamp, siblings) ->
            val byMetric = siblings.associateBy { it.metric }
            val systolic = byMetric[METRIC_BP_SYSTOLIC]?.value ?: return@mapNotNull null
            val diastolic = byMetric[METRIC_BP_DIASTOLIC]?.value ?: return@mapNotNull null
            BloodPressureSample(
                timestamp = timestamp,
                systolicMmhg = systolic.toInt(),
                diastolicMmhg = diastolic.toInt(),
                pulseBpm = byMetric[METRIC_BP_PULSE]?.value?.toInt(),
                tzIn15Min = siblings.firstNotNullOfOrNull { it.timezoneQuarterHours },
            )
        }.sortedBy { it.timestamp }

    fun toTemperatureSamples(records: List<LocalHealthRecord>): List<TemperatureSample> =
        records.groupBy { it.timestampSeconds }.map { (timestamp, siblings) ->
            val byMetric = siblings.associateBy { it.metric }
            TemperatureSample(
                timestamp = timestamp,
                bodyCelsius = byMetric[METRIC_BODY_TEMPERATURE]?.value,
                skinCelsius = byMetric[METRIC_SKIN_TEMPERATURE]?.value,
                tzIn15Min = siblings.firstNotNullOfOrNull { it.timezoneQuarterHours },
            )
        }.sortedBy { it.timestamp }

    // --- Destination identity ---

    /** Primary Health-side ID for a record; stored as the external ID. */
    fun externalId(record: LocalHealthRecord): String = when (record.metric) {
        METRIC_BP_SYSTOLIC, METRIC_BP_DIASTOLIC, METRIC_BP_PULSE ->
            HealthRecordIds.bloodPressure(record.timestampSeconds)
        else -> record.fingerprint
    }

    /**
     * Every Health-side ID a correction rewrite should delete first.
     * Platforms filter to the IDs they actually wrote (e.g. Android heart
     * rate lives in 5-minute window records, iOS in per-sample records;
     * sleep is one session record on Android, in-bed plus stage samples
     * on iOS). Deletion is best-effort per ID.
     */
    fun deleteCandidateIds(record: LocalHealthRecord): List<String> = when (record.metric) {
        METRIC_HEART_RATE -> listOf(
            HealthRecordIds.heartRateSample(record.timestampSeconds),
            HealthRecordIds.heartRateWindow(
                HealthRecordIds.heartRateWindowStart(record.timestampSeconds),
            ),
        )
        METRIC_SLEEP -> {
            val session = toSleepSessions(listOf(record)).singleOrNull()
            if (session == null) {
                listOf(record.fingerprint)
            } else {
                listOf(HealthRecordIds.sleepSession(session.startTime)) +
                    HealthRecordIds.sleepInBed(
                        if (session.inBedStart > 0) session.inBedStart else session.startTime,
                    ) +
                    session.stages.map { HealthRecordIds.sleepStage(it.startTime) }
            }
        }
        METRIC_BODY_TEMPERATURE, METRIC_SKIN_TEMPERATURE -> listOf(
            HealthRecordIds.bodyTemperature(record.timestampSeconds),
            HealthRecordIds.skinTemperature(record.timestampSeconds),
        )
        METRIC_BP_SYSTOLIC, METRIC_BP_DIASTOLIC, METRIC_BP_PULSE ->
            listOf(HealthRecordIds.bloodPressure(record.timestampSeconds))
        else -> listOf(externalId(record))
    }

    @Serializable
    data class WorkoutPayload(
        val summaryFingerprint: Long,
        val complete: Boolean,
        val session: WorkoutSession,
    )

    private fun point(
        fingerprint: String,
        metric: String,
        timestampSeconds: Long,
        timezoneQuarterHours: Int?,
        value: Double,
        observedAtSeconds: Long,
        ingestRunId: String?,
    ) = LocalHealthRecord(
        fingerprint = fingerprint,
        metric = metric,
        timestampSeconds = timestampSeconds,
        timezoneQuarterHours = timezoneQuarterHours,
        value = value,
        source = SyncMethod.MI_CLOUD,
        payloadJson = "",
        observedAtSeconds = observedAtSeconds,
        ingestRunId = ingestRunId,
    )

    private fun interval(
        fingerprint: String,
        metric: String,
        startSeconds: Long,
        endSeconds: Long,
        timezoneQuarterHours: Int?,
        value: Double,
        workoutAdjusted: Boolean,
        observedAtSeconds: Long,
        ingestRunId: String?,
    ) = LocalHealthRecord(
        fingerprint = fingerprint,
        metric = metric,
        timestampSeconds = startSeconds,
        endTimestampSeconds = endSeconds,
        timezoneQuarterHours = timezoneQuarterHours,
        value = value,
        source = SyncMethod.MI_CLOUD,
        payloadJson = "",
        observedAtSeconds = observedAtSeconds,
        ingestRunId = ingestRunId,
        flags = if (workoutAdjusted) FLAG_WORKOUT_ADJUSTED else 0L,
    )

    private class WeightField(
        val metric: String,
        val fingerprint: (Long) -> String,
        val valueOf: (WeightMeasurement) -> Double?,
        val applyTo: (WeightMeasurement, Double) -> WeightMeasurement,
    )

    private val WEIGHT_FAMILY = listOf(
        WeightField(
            METRIC_WEIGHT,
            HealthRecordIds::weight,
            { it.weightKg },
            { m, v -> m.copy(weightKg = v) },
        ),
        WeightField(
            "body_fat_percent",
            HealthRecordIds::bodyFat,
            { it.bodyFatPercent },
            { m, v -> m.copy(bodyFatPercent = v) },
        ),
        WeightField(
            "bmi",
            HealthRecordIds::bodyMassIndex,
            { it.bmi },
            { m, v -> m.copy(bmi = v) },
        ),
        WeightField(
            "lean_body_mass",
            HealthRecordIds::leanBodyMass,
            { it.leanBodyMassKg },
            { m, v -> m.copy(leanBodyMassKg = v) },
        ),
        WeightField(
            "body_water_mass",
            HealthRecordIds::bodyWaterMass,
            { it.bodyWaterMassKg },
            { m, v -> m.copy(bodyWaterMassKg = v) },
        ),
        WeightField(
            "body_water_percent",
            { ts -> "mifit-water-percent-$ts" },
            { it.bodyWaterPercent },
            { m, v -> m.copy(bodyWaterPercent = v) },
        ),
        WeightField(
            "muscle_mass",
            { ts -> "mifit-muscle-mass-$ts" },
            { it.muscleMassKg },
            { m, v -> m.copy(muscleMassKg = v) },
        ),
        WeightField(
            "muscle_percent",
            { ts -> "mifit-muscle-percent-$ts" },
            { it.musclePercent },
            { m, v -> m.copy(musclePercent = v) },
        ),
        WeightField(
            "bone_mass",
            HealthRecordIds::boneMass,
            { it.boneMassKg },
            { m, v -> m.copy(boneMassKg = v) },
        ),
        WeightField(
            "basal_metabolism",
            HealthRecordIds::basalMetabolicRate,
            { it.basalMetabolismKcal },
            { m, v -> m.copy(basalMetabolismKcal = v) },
        ),
        WeightField(
            "visceral_fat",
            { ts -> "mifit-visceral-fat-$ts" },
            { it.visceralFat },
            { m, v -> m.copy(visceralFat = v) },
        ),
        WeightField(
            "protein_percent",
            { ts -> "mifit-protein-percent-$ts" },
            { it.proteinPercent },
            { m, v -> m.copy(proteinPercent = v) },
        ),
        WeightField(
            "protein_mass",
            { ts -> "mifit-protein-mass-$ts" },
            { it.proteinMassKg },
            { m, v -> m.copy(proteinMassKg = v) },
        ),
        WeightField(
            "fat_mass",
            { ts -> "mifit-fat-mass-$ts" },
            { it.fatMassKg },
            { m, v -> m.copy(fatMassKg = v) },
        ),
    )

    /** Steps buckets are 15 minutes, stored end-inclusive like the parser emits. */
    private const val STEP_BUCKET_END_OFFSET_SEC = 899L
}
