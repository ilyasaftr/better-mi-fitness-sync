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
import com.bettermifitness.sync.sync.MetricKeys
import com.bettermifitness.sync.sync.SyncMethod
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable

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
 *
 * Every encode function takes the dispatching run's [SyncMethod] as
 * `source` and stamps it as record provenance; nothing here assumes
 * Mi Cloud, so the stored value is whatever the configured source is
 * (MI_CLOUD for cloud runs, unchanged from before).
 */
object CloudRecordMapper {

    /** Background piece split around a workout window (issue #106). */
    const val FLAG_WORKOUT_ADJUSTED = 1L

    /**
     * Background heart-rate sample retired only because a workout
     * heart-rate series covers its timestamp. The flag separates it
     * from a source-deleted tombstone: if the workout series later
     * shrinks or goes away, the sample is restored instead of staying
     * retired next to nothing.
     */
    const val FLAG_SUPPRESSED_BY_WORKOUT_HR = 2L

    const val METRIC_HEART_RATE = MetricKeys.HEART_RATE
    const val METRIC_RESTING_HEART_RATE = MetricKeys.RESTING_HEART_RATE
    const val METRIC_SLEEP = MetricKeys.SLEEP
    const val METRIC_HRV = MetricKeys.HRV
    const val METRIC_STEPS = MetricKeys.STEPS
    const val METRIC_DISTANCE = MetricKeys.DISTANCE
    const val METRIC_ACTIVE_CALORIES = MetricKeys.ACTIVE_CALORIES
    const val METRIC_SPO2 = MetricKeys.SPO2
    const val METRIC_WEIGHT = MetricKeys.WEIGHT
    const val METRIC_WORKOUTS = MetricKeys.WORKOUTS
    const val METRIC_BLOOD_PRESSURE = MetricKeys.BLOOD_PRESSURE
    const val METRIC_TEMPERATURE = MetricKeys.TEMPERATURE
    const val METRIC_VO2_MAX = MetricKeys.VO2_MAX

    private const val METRIC_BP_SYSTOLIC = MetricKeys.BLOOD_PRESSURE_SYSTOLIC
    private const val METRIC_BP_DIASTOLIC = MetricKeys.BLOOD_PRESSURE_DIASTOLIC
    private const val METRIC_BP_PULSE = MetricKeys.BLOOD_PRESSURE_PULSE
    private const val METRIC_BODY_TEMPERATURE = MetricKeys.BODY_TEMPERATURE
    private const val METRIC_SKIN_TEMPERATURE = MetricKeys.SKIN_TEMPERATURE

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
        source: SyncMethod,
    ): List<LocalHealthRecord> = HealthDataNormalizer.normalizeHeartRate(samples).map { sample ->
        point(
            fingerprint = HealthRecordIds.heartRateSample(sample.timestamp),
            metric = METRIC_HEART_RATE,
            timestampSeconds = sample.timestamp,
            timezoneQuarterHours = sample.tzIn15Min,
            value = sample.bpm.toDouble(),
            observedAtSeconds = observedAtSeconds,
            ingestRunId = ingestRunId,
            source = source,
        )
    }

    fun restingHeartRate(
        samples: List<HeartRateSample>,
        observedAtSeconds: Long,
        ingestRunId: String?,
        source: SyncMethod,
    ): List<LocalHealthRecord> = HealthDataNormalizer.normalizeHeartRate(samples).map { sample ->
        point(
            fingerprint = HealthRecordIds.restingHeartRate(sample.timestamp),
            metric = METRIC_RESTING_HEART_RATE,
            timestampSeconds = sample.timestamp,
            timezoneQuarterHours = sample.tzIn15Min,
            value = sample.bpm.toDouble(),
            observedAtSeconds = observedAtSeconds,
            ingestRunId = ingestRunId,
            source = source,
        )
    }

    fun spo2(
        samples: List<SpO2Sample>,
        observedAtSeconds: Long,
        ingestRunId: String?,
        source: SyncMethod,
    ): List<LocalHealthRecord> = HealthDataNormalizer.normalizeSpO2(samples).map { sample ->
        point(
            fingerprint = HealthRecordIds.spo2(sample.timestamp),
            metric = METRIC_SPO2,
            timestampSeconds = sample.timestamp,
            timezoneQuarterHours = sample.tzIn15Min,
            value = sample.percentage.toDouble(),
            observedAtSeconds = observedAtSeconds,
            ingestRunId = ingestRunId,
            source = source,
        )
    }

    fun hrv(
        samples: List<HrvSample>,
        observedAtSeconds: Long,
        ingestRunId: String?,
        source: SyncMethod,
    ): List<LocalHealthRecord> = HealthDataNormalizer.normalizeHrv(samples).map { sample ->
        point(
            fingerprint = HealthRecordIds.hrv(sample.timestamp),
            metric = METRIC_HRV,
            timestampSeconds = sample.timestamp,
            timezoneQuarterHours = sample.tzIn15Min,
            value = sample.hrvMs,
            observedAtSeconds = observedAtSeconds,
            ingestRunId = ingestRunId,
            source = source,
        )
    }

    fun vo2Max(
        samples: List<Vo2MaxSample>,
        observedAtSeconds: Long,
        ingestRunId: String?,
        source: SyncMethod,
    ): List<LocalHealthRecord> = HealthDataNormalizer.normalizeVo2Max(samples).map { sample ->
        point(
            fingerprint = HealthRecordIds.vo2Max(sample.timestamp),
            metric = METRIC_VO2_MAX,
            timestampSeconds = sample.timestamp,
            timezoneQuarterHours = sample.tzIn15Min,
            value = sample.mlPerKgMin,
            observedAtSeconds = observedAtSeconds,
            ingestRunId = ingestRunId,
            source = source,
        )
    }

    fun steps(
        records: List<StepsRecord>,
        observedAtSeconds: Long,
        ingestRunId: String?,
        source: SyncMethod,
    ): List<LocalHealthRecord> = HealthDataNormalizer.normalizeSteps(records).map { record ->
        val start = record.date.toLong()
        val end = record.endTime ?: start + STEP_BUCKET_END_OFFSET_SEC
        interval(
            fingerprint = if (record.workoutAdjusted) {
                HealthRecordIds.stepsPiece(start, end)
            } else {
                HealthRecordIds.stepsBucket(start)
            },
            metric = METRIC_STEPS,
            startSeconds = start,
            endSeconds = end,
            timezoneQuarterHours = record.tzIn15Min,
            value = record.steps.toDouble(),
            workoutAdjusted = record.workoutAdjusted,
            observedAtSeconds = observedAtSeconds,
            ingestRunId = ingestRunId,
            source = source,
        )
    }

    fun distance(
        samples: List<DistanceSample>,
        observedAtSeconds: Long,
        ingestRunId: String?,
        source: SyncMethod,
    ): List<LocalHealthRecord> = HealthDataNormalizer.normalizeDistance(samples).map { sample ->
        interval(
            fingerprint = if (sample.workoutAdjusted) {
                HealthRecordIds.distancePiece(sample.startTime, sample.endTime)
            } else {
                HealthRecordIds.distanceBucket(sample.startTime)
            },
            metric = METRIC_DISTANCE,
            startSeconds = sample.startTime,
            endSeconds = sample.endTime,
            timezoneQuarterHours = sample.tzIn15Min,
            value = sample.meters,
            workoutAdjusted = sample.workoutAdjusted,
            observedAtSeconds = observedAtSeconds,
            ingestRunId = ingestRunId,
            source = source,
        )
    }

    fun activeCalories(
        samples: List<ActiveCaloriesSample>,
        observedAtSeconds: Long,
        ingestRunId: String?,
        source: SyncMethod,
    ): List<LocalHealthRecord> = HealthDataNormalizer.normalizeActiveCalories(samples).map { sample ->
        interval(
            fingerprint = if (sample.workoutAdjusted) {
                HealthRecordIds.activeCaloriesPiece(sample.startTime, sample.endTime)
            } else {
                HealthRecordIds.activeCaloriesBucket(sample.startTime)
            },
            metric = METRIC_ACTIVE_CALORIES,
            startSeconds = sample.startTime,
            endSeconds = sample.endTime,
            timezoneQuarterHours = sample.tzIn15Min,
            value = sample.kilocalories,
            workoutAdjusted = sample.workoutAdjusted,
            observedAtSeconds = observedAtSeconds,
            ingestRunId = ingestRunId,
            source = source,
        )
    }

    fun sleep(
        sessions: List<SleepSession>,
        observedAtSeconds: Long,
        ingestRunId: String?,
        source: SyncMethod,
    ): List<LocalHealthRecord> = HealthDataNormalizer.normalizeSleep(sessions).map { session ->
        LocalHealthRecord(
            fingerprint = HealthRecordIds.sleepSession(session.startTime),
            metric = METRIC_SLEEP,
            timestampSeconds = session.startTime,
            endTimestampSeconds = session.endTime,
            timezoneQuarterHours = session.tzIn15Min,
            value = (session.endTime - session.startTime) / 60.0,
            source = source,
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
        source: SyncMethod,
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
            source = source,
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
        source: SyncMethod,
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
                    source = source,
                )
            }
        }

    fun bloodPressure(
        samples: List<BloodPressureSample>,
        observedAtSeconds: Long,
        ingestRunId: String?,
        source: SyncMethod,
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
                    source = source,
                ),
                point(
                    fingerprint = "$base:dia",
                    metric = METRIC_BP_DIASTOLIC,
                    timestampSeconds = sample.timestamp,
                    timezoneQuarterHours = sample.tzIn15Min,
                    value = sample.diastolicMmhg.toDouble(),
                    observedAtSeconds = observedAtSeconds,
                    ingestRunId = ingestRunId,
                    source = source,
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
                        source = source,
                    )
                },
            )
        }

    fun temperature(
        samples: List<TemperatureSample>,
        observedAtSeconds: Long,
        ingestRunId: String?,
        source: SyncMethod,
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
                        source = source,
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
                        source = source,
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
     * Tombstone for a legacy 15-minute bucket in a workout-affected
     * range (issue #106 migration): created retire-pending when no
     * local row exists, so the pre-local-store Health record is
     * deleted by its :15m ID after the pieces are written. Value is
     * null; it is never written as a sample.
     */
    fun legacyActivityTombstone(
        metric: String,
        bucketStartSeconds: Long,
        observedAtSeconds: Long,
        ingestRunId: String?,
        source: SyncMethod,
    ): LocalHealthRecord = LocalHealthRecord(
        fingerprint = when (metric) {
            METRIC_STEPS -> HealthRecordIds.stepsBucket(bucketStartSeconds)
            METRIC_DISTANCE -> HealthRecordIds.distanceBucket(bucketStartSeconds)
            METRIC_ACTIVE_CALORIES ->
                HealthRecordIds.activeCaloriesBucket(bucketStartSeconds)
            else -> throw IllegalArgumentException(
                "No legacy activity bucket for metric: $metric",
            )
        },
        metric = metric,
        timestampSeconds = bucketStartSeconds,
        endTimestampSeconds = bucketStartSeconds + STEP_BUCKET_END_OFFSET_SEC,
        value = null,
        source = source,
        payloadJson = "",
        observedAtSeconds = observedAtSeconds,
        ingestRunId = ingestRunId,
    )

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
        // Activity: own piece/bucket ID plus the pre-15-minute hourly
        // ID, which is never an active identity any more. The :15m
        // bucket ID is deliberately not added for pieces: it may be
        // the active replacement bucket, and legacy buckets retire
        // through their own tombstone instead.
        METRIC_STEPS -> listOf(
            externalId(record),
            HealthRecordIds.steps(
                record.timestampSeconds - record.timestampSeconds.mod(3600L),
            ),
        )
        METRIC_DISTANCE -> listOf(
            externalId(record),
            HealthRecordIds.distance(
                record.timestampSeconds - record.timestampSeconds.mod(3600L),
            ),
        )
        METRIC_ACTIVE_CALORIES -> listOf(
            externalId(record),
            HealthRecordIds.activeCalories(
                record.timestampSeconds - record.timestampSeconds.mod(3600L),
            ),
        )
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
        source: SyncMethod,
    ) = LocalHealthRecord(
        fingerprint = fingerprint,
        metric = metric,
        timestampSeconds = timestampSeconds,
        timezoneQuarterHours = timezoneQuarterHours,
        value = value,
        source = source,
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
        source: SyncMethod,
    ) = LocalHealthRecord(
        fingerprint = fingerprint,
        metric = metric,
        timestampSeconds = startSeconds,
        endTimestampSeconds = endSeconds,
        timezoneQuarterHours = timezoneQuarterHours,
        value = value,
        source = source,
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
