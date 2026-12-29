package com.bettermifitness.sync.health

import com.bettermifitness.sync.i18n.L10n
import android.content.Context
import com.bettermifitness.sync.diagnostics.AppLog
import com.bettermifitness.sync.diagnostics.LogCategory
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.BodyTemperatureRecord
import androidx.health.connect.client.records.BodyWaterMassRecord
import androidx.health.connect.client.records.BoneMassRecord
import androidx.health.connect.client.records.CyclingPedalingCadenceRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ElevationGainedRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.LeanBodyMassRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.PowerRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SkinTemperatureRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.SpeedRecord
import androidx.health.connect.client.records.StepsCadenceRecord
import androidx.health.connect.client.records.StepsRecord as HcStepsRecord
import androidx.health.connect.client.records.Vo2MaxRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Percentage
import androidx.health.connect.client.units.Pressure
import androidx.health.connect.client.units.Temperature
import androidx.health.connect.client.units.TemperatureDelta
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
import java.time.Instant
import kotlin.math.roundToLong

/**
 * One Health Connect API call under the quota gate: waits out any
 * active backoff, records success, and converts a quota refusal
 * into [HealthQuotaExceededException] so callers stop the pass and
 * resume later instead of marking records failed and retrying
 * against an exhausted quota. Every insert/delete/read in this
 * package goes through here; quota cost is per call, so callers
 * batch records into as few calls as possible.
 */
internal suspend fun <T> healthConnectCall(block: suspend () -> T): T {
    HealthQuotaGate.shared.awaitOpen()
    return try {
        val result = block()
        HealthQuotaGate.shared.recordSuccess()
        result
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        if (e.isHealthConnectQuotaExceeded()) {
            throw HealthQuotaExceededException(
                retryAfterMs = HealthQuotaGate.shared.recordQuotaHit(),
                cause = e,
            )
        }
        throw e
    }
}

actual class HealthWriter(private val context: Context) : HealthStore {
    private val client by lazy { HealthConnectClient.getOrCreate(context) }
    private val weightHealthStore by lazy { AndroidWeightHealthStore(client, context) }

    /**
     * Write permissions for types this HC install supports.
     * Older phones (e.g. Galaxy S8 + old Health Connect) may not expose skin temperature.
     */
    private fun availableWritePermissions(): Set<String> {
        val perms = linkedSetOf(
            HealthPermission.getWritePermission(HeartRateRecord::class),
            HealthPermission.getWritePermission(RestingHeartRateRecord::class),
            HealthPermission.getWritePermission(SleepSessionRecord::class),
            HealthPermission.getWritePermission(HcStepsRecord::class),
            HealthPermission.getWritePermission(DistanceRecord::class),
            HealthPermission.getWritePermission(ActiveCaloriesBurnedRecord::class),
            HealthPermission.getWritePermission(OxygenSaturationRecord::class),
            HealthPermission.getWritePermission(WeightRecord::class),
            HealthPermission.getWritePermission(BodyFatRecord::class),
            HealthPermission.getWritePermission(LeanBodyMassRecord::class),
            HealthPermission.getWritePermission(BodyWaterMassRecord::class),
            HealthPermission.getWritePermission(BoneMassRecord::class),
            HealthPermission.getWritePermission(BasalMetabolicRateRecord::class),
            HealthPermission.getWritePermission(ExerciseSessionRecord::class),
            HealthPermission.PERMISSION_WRITE_EXERCISE_ROUTE,
            HealthPermission.getWritePermission(ElevationGainedRecord::class),
            HealthPermission.getWritePermission(SpeedRecord::class),
            HealthPermission.getWritePermission(StepsCadenceRecord::class),
            HealthPermission.getWritePermission(CyclingPedalingCadenceRecord::class),
            HealthPermission.getWritePermission(PowerRecord::class),
            HealthPermission.getWritePermission(BloodPressureRecord::class),
            HealthPermission.getWritePermission(BodyTemperatureRecord::class),
            HealthPermission.getWritePermission(Vo2MaxRecord::class),
            HealthPermission.getWritePermission(HeartRateVariabilityRmssdRecord::class),
        )
        val skinOk = try {
            client.features.getFeatureStatus(HealthConnectFeatures.FEATURE_SKIN_TEMPERATURE) ==
                HealthConnectFeatures.FEATURE_STATUS_AVAILABLE
        } catch (_: Exception) {
            false
        }
        if (skinOk) {
            perms += HealthPermission.getWritePermission(SkinTemperatureRecord::class)
        }
        return perms
    }

    private fun availableReadPermissions(): Set<String> = setOf(
        HealthPermission.getReadPermission(WeightRecord::class),
        HealthPermission.getReadPermission(BodyFatRecord::class),
        HealthPermission.getReadPermission(LeanBodyMassRecord::class),
        HealthPermission.getReadPermission(BodyWaterMassRecord::class),
        HealthPermission.getReadPermission(BoneMassRecord::class),
        HealthPermission.getReadPermission(BasalMetabolicRateRecord::class),
    )

    private fun availablePermissions(): Set<String> =
        availableWritePermissions() + availableReadPermissions()

    actual override suspend fun writeHeartRate(samples: List<HeartRateSample>) {
        val sortedSamples = HealthDataNormalizer.normalizeHeartRate(samples)
        if (sortedSamples.isEmpty()) return

        // Group into fixed windows so clientRecordId stays stable across re-syncs.
        val groups = sortedSamples.groupBy { HealthRecordIds.heartRateWindowStart(it.timestamp) }

        val records = groups.mapNotNull { (windowStart, group) ->
            val ordered = group.sortedBy { it.timestamp }
            val start = Instant.ofEpochSecond(ordered.first().timestamp)
            val end = Instant.ofEpochSecond(ordered.last().timestamp).plusSeconds(1)
            if (!end.isAfter(start)) return@mapNotNull null
            val zo = ZoneOffsetResolver.fromMiOrSystem(
                ordered.firstNotNullOfOrNull { it.tzIn15Min },
                start,
            )

            HeartRateRecord(
                startTime = start,
                endTime = end,
                startZoneOffset = zo,
                endZoneOffset = ZoneOffsetResolver.fromMiOrSystem(ordered.last().tzIn15Min, end),
                samples = ordered.map { sample ->
                    HeartRateRecord.Sample(
                        time = Instant.ofEpochSecond(sample.timestamp),
                        beatsPerMinute = sample.bpm.toLong(),
                    )
                },
                metadata = Metadata.manualEntry(
                    clientRecordId = HealthRecordIds.heartRateWindow(windowStart),
                    clientRecordVersion = HealthRecordIds.version(
                        ordered.joinToString("|") { "${it.timestamp}:${it.bpm}:${it.tzIn15Min}" },
                    ),
                ),
            )
        }

        insertChunked(records)
    }

    actual override suspend fun writeRestingHeartRate(samples: List<HeartRateSample>) {
        val clean = HealthDataNormalizer.normalizeHeartRate(samples)
        if (clean.isEmpty()) return
        val records = clean.map { sample ->
            val time = Instant.ofEpochSecond(sample.timestamp)
            RestingHeartRateRecord(
                time = time,
                zoneOffset = ZoneOffsetResolver.fromMiOrSystem(sample.tzIn15Min, time),
                beatsPerMinute = sample.bpm.toLong(),
                metadata = Metadata.manualEntry(
                    clientRecordId = HealthRecordIds.restingHeartRate(sample.timestamp),
                    clientRecordVersion = HealthRecordIds.version(
                        sample.timestamp,
                        sample.bpm,
                        sample.tzIn15Min,
                    ),
                ),
            )
        }
        insertChunked(records)
    }

    actual override suspend fun writeSleep(sessions: List<SleepSession>) {
        val clean = HealthDataNormalizer.normalizeSleep(sessions)
        if (clean.isEmpty()) return
        val records = clean.mapNotNull { session ->
            val start = Instant.ofEpochSecond(session.startTime)
            val end = Instant.ofEpochSecond(session.endTime)
            if (!end.isAfter(start)) return@mapNotNull null
            val zo = ZoneOffsetResolver.fromMiOrSystem(session.tzIn15Min, start)

            SleepSessionRecord(
                startTime = start,
                endTime = end,
                startZoneOffset = zo,
                endZoneOffset = ZoneOffsetResolver.fromMiOrSystem(session.tzIn15Min, end),
                stages = session.stages.mapNotNull { stage ->
                    val s = Instant.ofEpochSecond(stage.startTime)
                    val e = Instant.ofEpochSecond(stage.endTime)
                    if (!e.isAfter(s)) return@mapNotNull null
                    SleepSessionRecord.Stage(
                        startTime = s,
                        endTime = e,
                        stage = mapSleepStage(stage.stage),
                    )
                },
                metadata = Metadata.manualEntry(
                    clientRecordId = HealthRecordIds.sleepSession(session.startTime),
                    // Monotonic in end time so fuller/later syncs overwrite stale
                    // truncated sessions (HC upsert needs a higher version).
                    // +1_000_000: end offset now resolves at session end; the bump
                    // guarantees existing sessions upsert once with the corrected
                    // offset (counterVersion mix varies by less than 1_000_000).
                    clientRecordVersion = HealthRecordIds.counterVersion(
                        session.endTime,
                        session.stages.joinToString { "${it.startTime}:${it.stage}" },
                        session.tzIn15Min,
                    ) + 1_000_000L,
                ),
            )
        }
        insertIsolated(records)
    }

    actual override suspend fun writeSteps(records: List<StepsRecord>) {
        val clean = HealthDataNormalizer.normalizeSteps(records)
        if (clean.isEmpty()) return
        val hcRecords = clean.mapNotNull { record ->
            val ts = record.date.toLong()
            val start = Instant.ofEpochSecond(ts)
            // Clamp open hour end so HC never sees endTime in the future (issue #10 class).
            val end = minOf(Instant.ofEpochSecond(record.endTime ?: ts + 3599), Instant.now())
            if (!end.isAfter(start)) return@mapNotNull null
            val zo = ZoneOffsetResolver.fromMiOrSystem(record.tzIn15Min, start)

            HcStepsRecord(
                startTime = start,
                endTime = end,
                startZoneOffset = zo,
                endZoneOffset = ZoneOffsetResolver.fromMiOrSystem(record.tzIn15Min, end),
                count = record.steps.toLong(),
                metadata = Metadata.manualEntry(
                    clientRecordId = if (record.workoutAdjusted) {
                        HealthRecordIds.stepsPiece(ts, record.endTime ?: ts + 899)
                    } else {
                        HealthRecordIds.stepsBucket(ts)
                    },
                    // Higher step counts during the day should replace earlier partial buckets.
                    // Pieces split around workouts carry the geometry epoch so a
                    // corrected lower value still wins (issue #106).
                    clientRecordVersion = HealthRecordIds.counterVersion(record.steps.toLong(), ts) +
                        HealthRecordIds.GEOMETRY_VERSION_EPOCH_BUMP,
                ),
            )
        }
        insertChunked(hcRecords)
        deleteLegacyActivity(HcStepsRecord::class, hcRecords.map { it.startTime.epochSecond }, HealthRecordIds::steps)
    }

    actual override suspend fun writeDistance(samples: List<DistanceSample>) {
        val clean = HealthDataNormalizer.normalizeDistance(samples)
        if (clean.isEmpty()) return
        val records = clean.map { s ->
            val start = Instant.ofEpochSecond(s.startTime)
            val zo = ZoneOffsetResolver.fromMiOrSystem(s.tzIn15Min, start)
            DistanceRecord(
                startTime = start,
                endTime = Instant.ofEpochSecond(s.endTime),
                startZoneOffset = zo,
                endZoneOffset = ZoneOffsetResolver.fromMiOrSystem(s.tzIn15Min, Instant.ofEpochSecond(s.endTime)),
                distance = Length.meters(s.meters),
                metadata = Metadata.manualEntry(
                    clientRecordId = if (s.workoutAdjusted) {
                        HealthRecordIds.distancePiece(s.startTime, s.endTime)
                    } else {
                        HealthRecordIds.distanceBucket(s.startTime)
                    },
                    // Counter-based so mid-day growth still wins; pieces carry the geometry
                    // epoch so corrections win (issue #106).
                    clientRecordVersion = HealthRecordIds.counterVersion(
                        (s.meters * 1000).roundToLong(),
                        s.startTime,
                    ) + HealthRecordIds.GEOMETRY_VERSION_EPOCH_BUMP,
                ),
            )
        }
        insertChunked(records)
        deleteLegacyActivity(DistanceRecord::class, clean.map { it.startTime }, HealthRecordIds::distance)
    }

    private suspend fun <T : androidx.health.connect.client.records.Record> deleteLegacyActivity(
        type: kotlin.reflect.KClass<T>,
        starts: List<Long>,
        idOf: (Long) -> String,
    ) {
        for (ids in HealthRecordIds.legacyActivityIds(starts, idOf).chunked(500)) {
            // Best-effort cleanup: legacy hourly records may not exist
            // (new install, or already deleted by an earlier sync), and
            // Health Connect fails the whole delete transaction for a
            // non-existing ID ("Request contains invalid UID"). The new
            // records are already inserted, so a cleanup failure must
            // not mark the metric as failed.
            try {
                healthConnectCall {
                    client.deleteRecords(type, recordIdsList = emptyList(), clientRecordIdsList = ids)
                }
            } catch (e: HealthQuotaExceededException) {
                throw e
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.warn(LogCategory.HEALTH, "could not delete legacy activity records", e)
            }
        }
    }

    actual override suspend fun writeActiveCalories(samples: List<ActiveCaloriesSample>) {
        val clean = HealthDataNormalizer.normalizeActiveCalories(samples)
        if (clean.isEmpty()) return
        val records = clean.map { s ->
            val start = Instant.ofEpochSecond(s.startTime)
            val zo = ZoneOffsetResolver.fromMiOrSystem(s.tzIn15Min, start)
            ActiveCaloriesBurnedRecord(
                startTime = start,
                endTime = Instant.ofEpochSecond(s.endTime),
                startZoneOffset = zo,
                endZoneOffset = ZoneOffsetResolver.fromMiOrSystem(s.tzIn15Min, Instant.ofEpochSecond(s.endTime)),
                energy = Energy.kilocalories(s.kilocalories),
                metadata = Metadata.manualEntry(
                    clientRecordId = if (s.workoutAdjusted) {
                        HealthRecordIds.activeCaloriesPiece(s.startTime, s.endTime)
                    } else {
                        HealthRecordIds.activeCaloriesBucket(s.startTime)
                    },
                    // Counter-based so mid-day growth still wins; pieces carry the geometry
                    // epoch so corrections win (issue #106).
                    clientRecordVersion = HealthRecordIds.counterVersion(
                        (s.kilocalories * 1000).roundToLong(),
                        s.startTime,
                    ) + HealthRecordIds.GEOMETRY_VERSION_EPOCH_BUMP,
                ),
            )
        }
        insertChunked(records)
        deleteLegacyActivity(ActiveCaloriesBurnedRecord::class, clean.map { it.startTime }, HealthRecordIds::activeCalories)
    }

    actual override suspend fun writeWeight(measurements: List<WeightMeasurement>) {
        weightHealthStore.writeWeight(measurements)
    }

    actual override suspend fun writeWorkouts(sessions: List<WorkoutSession>): Boolean {
        val clean = HealthDataNormalizer.normalizeWorkouts(sessions)
        // Normalization-rejected sessions (e.g. over 24 hours)
        // were not written; report incomplete instead of letting
        // the caller mark them synced.
        var complete = clean.size >= sessions
            .map { HealthDataNormalizer.toEpochSeconds(it.startTime) }
            .distinct().size
        if (clean.isEmpty()) return complete
        val factory = AndroidWorkoutRecordFactory()
        val built = clean.map { session -> session to factory.buildRecords(session) }
        // Pre-delete previous copies, batched across all sessions in
        // this call and grouped by record type: quota cost is per
        // call, so per-workout deletes (up to 10 each) burned the
        // 1,000-call/15-min write quota on backlogs. Stale series
        // IDs are only enumerated for series types the session
        // actually has, not all five unconditionally.
        val deleteIds = mutableMapOf<
            kotlin.reflect.KClass<out androidx.health.connect.client.records.Record>,
            MutableSet<String>,
            >()
        for ((session, records) in built) {
            val presentTypes = records.map { it::class }.toSet()
            for (record in records) {
                record.metadata.clientRecordId?.let { id ->
                    deleteIds.getOrPut(record::class) { mutableSetOf() } += id
                }
            }
            for ((type, ids) in factory.staleRecordIds(session)) {
                if (type in presentTypes) {
                    deleteIds.getOrPut(type) { mutableSetOf() } += ids
                }
            }
        }
        for ((type, ids) in deleteIds) {
            for (chunk in ids.chunked(100)) {
                try {
                    healthConnectCall { client.deleteRecords(type, emptyList(), chunk) }
                } catch (e: HealthQuotaExceededException) {
                    throw e
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.warn(
                        LogCategory.HEALTH,
                        "could not delete previous workout records before re-insert",
                        e,
                    )
                    // The insert below can be ignored when its
                    // content version is lower than the record that
                    // failed to delete, so the replacement is
                    // unconfirmed: report incomplete and let the
                    // next sync retry instead of marking it synced.
                    complete = false
                }
            }
        }
        for ((_, records) in built) {
            // Binder-safe inserts: the session record carries the
            // (capped) route and goes alone; series window records
            // hold at most 300 samples each, so 20 per call stays
            // far under the ~1 MB binder buffer.
            healthConnectCall { client.insertRecords(listOf(records.first())) }
            records.drop(1).chunked(20).forEach { chunk ->
                healthConnectCall { client.insertRecords(chunk) }
            }
        }
        // Insert failures throw. A failed pre-delete still lets
        // the insert attempt land, but reports incomplete above.
        return complete
    }

    actual override suspend fun writeSpO2(samples: List<SpO2Sample>) {
        val clean = HealthDataNormalizer.normalizeSpO2(samples)
        if (clean.isEmpty()) return
        val records = clean.map { sample ->
            val time = Instant.ofEpochSecond(sample.timestamp)
            OxygenSaturationRecord(
                time = time,
                zoneOffset = ZoneOffsetResolver.fromMiOrSystem(sample.tzIn15Min, time),
                percentage = Percentage(sample.percentage.toDouble()),
                metadata = Metadata.manualEntry(
                    clientRecordId = HealthRecordIds.spo2(sample.timestamp),
                    clientRecordVersion = HealthRecordIds.version(
                        sample.timestamp,
                        sample.percentage,
                        sample.tzIn15Min,
                    ),
                ),
            )
        }
        insertChunked(records)
    }

    actual override suspend fun writeBloodPressure(samples: List<BloodPressureSample>) {
        val clean = HealthDataNormalizer.normalizeBloodPressure(samples)
        if (clean.isEmpty()) return
        val records = clean.map { s ->
            val time = Instant.ofEpochSecond(s.timestamp)
            BloodPressureRecord(
                time = time,
                zoneOffset = ZoneOffsetResolver.fromMiOrSystem(s.tzIn15Min, time),
                systolic = Pressure.millimetersOfMercury(s.systolicMmhg.toDouble()),
                diastolic = Pressure.millimetersOfMercury(s.diastolicMmhg.toDouble()),
                metadata = Metadata.manualEntry(
                    clientRecordId = HealthRecordIds.bloodPressure(s.timestamp),
                    clientRecordVersion = HealthRecordIds.version(
                        s.timestamp,
                        s.systolicMmhg,
                        s.diastolicMmhg,
                        s.pulseBpm,
                        s.tzIn15Min,
                    ),
                ),
            )
        }
        insertChunked(records)
    }

    actual override suspend fun writeTemperature(samples: List<TemperatureSample>) {
        val clean = HealthDataNormalizer.normalizeTemperature(samples)
        if (clean.isEmpty()) return
        val bodyRecords = clean.mapNotNull { s ->
            val body = s.bodyCelsius ?: return@mapNotNull null
            val time = Instant.ofEpochSecond(s.timestamp)
            BodyTemperatureRecord(
                time = time,
                zoneOffset = ZoneOffsetResolver.fromMiOrSystem(s.tzIn15Min, time),
                temperature = Temperature.celsius(body),
                metadata = Metadata.manualEntry(
                    clientRecordId = HealthRecordIds.bodyTemperature(s.timestamp),
                    clientRecordVersion = HealthRecordIds.version(s.timestamp, body, s.tzIn15Min),
                ),
            )
        }
        insertChunked(bodyRecords)

        // SkinTemperatureRecord needs a baseline + deltas; write as single-point baseline.
        val skinRecords = clean.mapNotNull { s ->
            val skin = s.skinCelsius ?: return@mapNotNull null
            val start = Instant.ofEpochSecond(s.timestamp)
            val end = start.plusSeconds(1)
            val zo = ZoneOffsetResolver.fromMiOrSystem(s.tzIn15Min, start)
            SkinTemperatureRecord(
                startTime = start,
                endTime = end,
                startZoneOffset = zo,
                endZoneOffset = ZoneOffsetResolver.fromMiOrSystem(s.tzIn15Min, end),
                deltas = listOf(
                    SkinTemperatureRecord.Delta(
                        time = start,
                        delta = TemperatureDelta.celsius(0.0),
                    ),
                ),
                baseline = Temperature.celsius(skin),
                metadata = Metadata.manualEntry(
                    clientRecordId = HealthRecordIds.skinTemperature(s.timestamp),
                    clientRecordVersion = HealthRecordIds.version(s.timestamp, skin, s.tzIn15Min),
                ),
            )
        }
        insertChunked(skinRecords)
    }

    actual override suspend fun writeVo2Max(samples: List<Vo2MaxSample>) {
        val clean = HealthDataNormalizer.normalizeVo2Max(samples)
        if (clean.isEmpty()) return
        val records = clean.map { s ->
            val time = Instant.ofEpochSecond(s.timestamp)
            Vo2MaxRecord(
                time = time,
                zoneOffset = ZoneOffsetResolver.fromMiOrSystem(s.tzIn15Min, time),
                vo2MillilitersPerMinuteKilogram = s.mlPerKgMin,
                measurementMethod = Vo2MaxRecord.MEASUREMENT_METHOD_OTHER,
                metadata = Metadata.manualEntry(
                    clientRecordId = HealthRecordIds.vo2Max(s.timestamp),
                    clientRecordVersion = HealthRecordIds.version(
                        s.timestamp,
                        s.mlPerKgMin,
                        s.tzIn15Min,
                    ),
                ),
            )
        }
        insertChunked(records)
    }

    actual override suspend fun writeHrv(samples: List<HrvSample>) {
        val clean = HealthDataNormalizer.normalizeHrv(samples)
        if (clean.isEmpty()) return
        // Mi overnight HRV is in ms; Health Connect stores RMSSD milliseconds.
        val records = clean.map { s ->
            val time = Instant.ofEpochSecond(s.timestamp)
            HeartRateVariabilityRmssdRecord(
                time = time,
                zoneOffset = ZoneOffsetResolver.fromMiOrSystem(s.tzIn15Min, time),
                heartRateVariabilityMillis = s.hrvMs,
                metadata = Metadata.manualEntry(
                    clientRecordId = HealthRecordIds.hrv(s.timestamp),
                    clientRecordVersion = HealthRecordIds.version(
                        s.timestamp,
                        s.hrvMs,
                        s.tzIn15Min,
                    ),
                ),
            )
        }
        insertChunked(records)
    }

    // No Health Connect record type for these store metrics; the
    // destination writer marks them UNSUPPORTED instead of WRITTEN.
    actual override val unsupportedMetrics: Set<String> = setOf(
        "bmi",
        "body_water_percent",
        "muscle_mass",
        "muscle_percent",
        "visceral_fat",
        "protein_percent",
        "protein_mass",
        "fat_mass",
        "blood_pressure_pulse",
    )

    // Body and skin temperature have distinct Health Connect types.
    actual override val metricsShadowedBySibling: Map<String, String> = emptyMap()

    actual override suspend fun deleteRecords(
        refs: List<HealthRecordRef>,
    ): List<HealthRecordRef> = AndroidHealthRecordDeleter(client).deleteRecords(refs)

    actual override suspend fun readLatestWeight(): WeightMeasurement? {
        if (!isAvailable()) return null
        return weightHealthStore.readLatestWeight()
    }

    actual override fun supportedWeightCompositionFields(): Set<WeightCompositionField> = setOf(
        WeightCompositionField.BODY_FAT_PERCENT,
        WeightCompositionField.LEAN_BODY_MASS,
        WeightCompositionField.BODY_WATER_MASS,
        WeightCompositionField.BONE_MASS,
        WeightCompositionField.BASAL_METABOLISM,
    )

    actual override suspend fun isAvailable(): Boolean {
        return HealthConnectClient.getSdkStatus(context) == HealthConnectClient.SDK_AVAILABLE
    }

    actual override suspend fun hasWritePermissions(): Boolean {
        if (!isAvailable()) return false
        return try {
            // Write access only: missing read permissions (weight body
            // composition) are surfaced separately and must not block
            // syncing or show the "grant write access" hint.
            val needed = availableWritePermissions()
            if (needed.isEmpty()) return false
            val granted = client.permissionController.getGrantedPermissions()
            needed.all { it in granted }
        } catch (_: Exception) {
            false
        }
    }

    actual override suspend fun hasWeightReadPermissions(): Boolean {
        if (!isAvailable()) return false
        return try {
            val granted = client.permissionController.getGrantedPermissions()
            availableReadPermissions().all { it in granted }
        } catch (_: Exception) {
            false
        }
    }

    actual override suspend fun requestPermissions() {
        val launcher = HealthConnectPermissionBridge.requestPermissions
            ?: throw IllegalStateException(L10n.text(L10n.healthPermissionsIncomplete))
        val needed = availablePermissions()
        if (needed.isEmpty()) {
            throw Exception(L10n.text(L10n.healthNotAvailable))
        }
        val granted = launcher(needed)
        // Reads are requested for bidirectional weight sync, but only
        // missing write access blocks syncing. Missing reads are
        // surfaced through readiness instead of failing the request.
        val missing = availableWritePermissions() - granted
        if (missing.isNotEmpty()) {
            throw Exception(L10n.text(L10n.healthPermissionsIncomplete))
        }
    }

    actual override fun healthServiceName(): String = "Health Connect"

    actual override suspend fun availabilityHint(): String? {
        return when (HealthConnectClient.getSdkStatus(context)) {
            HealthConnectClient.SDK_AVAILABLE -> when {
                !hasWritePermissions() ->
                    L10n.textFmt(L10n.homeAllowAccessDetail, healthServiceName())
                !hasWeightReadPermissions() ->
                    L10n.textFmt(L10n.healthWeightReadMissing, healthServiceName())
                else -> null
            }
            HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED ->
                L10n.text(L10n.healthNotAvailable)
            else ->
                L10n.text(L10n.healthNotAvailable)
        }
    }

    actual override fun openHealthService() {
        HealthConnectPermissionBridge.openHealthConnect?.invoke()
    }

    /** Uses the shared raw Mi state mapping so Android and iOS stay consistent. */
    private fun mapSleepStage(stage: Int): Int =
        when (HealthDataNormalizer.miSleepStageKind(stage)) {
            HealthDataNormalizer.MiSleepStageKind.AWAKE -> SleepSessionRecord.STAGE_TYPE_AWAKE
            HealthDataNormalizer.MiSleepStageKind.DEEP -> SleepSessionRecord.STAGE_TYPE_DEEP
            HealthDataNormalizer.MiSleepStageKind.LIGHT -> SleepSessionRecord.STAGE_TYPE_LIGHT
            HealthDataNormalizer.MiSleepStageKind.REM -> SleepSessionRecord.STAGE_TYPE_REM
            HealthDataNormalizer.MiSleepStageKind.UNKNOWN -> SleepSessionRecord.STAGE_TYPE_UNKNOWN
        }

    /**
     * Chunked insert to avoid binder/transaction limits on large batches.
     * Record IDs and versions are unchanged — chunking only splits transport.
     */
    private suspend fun insertChunked(
        records: List<androidx.health.connect.client.records.Record>,
        chunkSize: Int = HEALTH_WRITE_CHUNK_SIZE,
    ) {
        if (records.isEmpty()) return
        records.chunked(chunkSize).forEach { chunk ->
            healthConnectCall { client.insertRecords(chunk) }
        }
    }

    /**
     * Batch insert with per-record fallback (issue #52): Health Connect
     * rejects a whole batch over one invalid record, so on failure retry
     * records individually and only surface an error when every record
     * failed. Used for sleep, where one malformed night previously
     * failed the entire metric.
     */
    private suspend fun insertIsolated(
        records: List<androidx.health.connect.client.records.Record>,
    ) {
        if (records.isEmpty()) return
        try {
            insertChunked(records)
            return
        } catch (e: HealthQuotaExceededException) {
            // Never amplify a quota refusal into per-record calls.
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            // Fall through to per-record inserts.
        }
        var lastFailure: Exception? = null
        var inserted = 0
        for (record in records) {
            try {
                healthConnectCall { client.insertRecords(listOf(record)) }
                inserted++
            } catch (e: HealthQuotaExceededException) {
                throw e
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                lastFailure = e
            }
        }
        if (inserted < records.size) {
            // Report partial writes instead of silently succeeding; the
            // inserted records stay, callers surface the failure.
            throw IllegalStateException(
                "Sleep write partial: $inserted/${records.size} inserted" +
                    (lastFailure?.message?.let { " ($it)" } ?: ""),
            )
        }
    }

    companion object {

        /** Transport batch size for Health Connect inserts (workouts use 50 for route-heavy batches). */
        const val HEALTH_WRITE_CHUNK_SIZE = 300
    }
}
