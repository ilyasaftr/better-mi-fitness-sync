package com.bettermifitness.sync.health

import com.bettermifitness.sync.i18n.L10n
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
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSDate
import platform.Foundation.NSSortDescriptor
import platform.Foundation.NSURL
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.distantPast
import platform.Foundation.distantFuture
import platform.HealthKit.HKQuery
import platform.HealthKit.predicateForObjectsWithMetadataKey
import platform.HealthKit.HKSampleQuery
import platform.HealthKit.HKCategoryTypeIdentifierSleepAnalysis
import platform.HealthKit.HKCorrelation
import platform.HealthKit.HKCorrelationType
import platform.HealthKit.HKCorrelationTypeIdentifierBloodPressure
import platform.HealthKit.HKHealthStore
import platform.HealthKit.HKQuantity
import platform.HealthKit.HKQuantitySample
import platform.HealthKit.HKQuantityType
import platform.HealthKit.HKQuantityTypeIdentifierActiveEnergyBurned
import platform.HealthKit.HKQuantityTypeIdentifierBloodPressureDiastolic
import platform.HealthKit.HKQuantityTypeIdentifierBloodPressureSystolic
import platform.HealthKit.HKQuantityTypeIdentifierBodyFatPercentage
import platform.HealthKit.HKQuantityTypeIdentifierBodyMass
import platform.HealthKit.HKQuantityTypeIdentifierBodyMassIndex
import platform.HealthKit.HKQuantityTypeIdentifierBodyTemperature
import platform.HealthKit.HKQuantityTypeIdentifierDistanceWalkingRunning
import platform.HealthKit.HKQuantityTypeIdentifierHeartRate
import platform.HealthKit.HKQuantityTypeIdentifierHeartRateVariabilitySDNN
import platform.HealthKit.HKQuantityTypeIdentifierLeanBodyMass
import platform.HealthKit.HKQuantityTypeIdentifierOxygenSaturation
import platform.HealthKit.HKQuantityTypeIdentifierRestingHeartRate
import platform.HealthKit.HKQuantityTypeIdentifierStepCount
import platform.HealthKit.HKQuantityTypeIdentifierVO2Max
import platform.HealthKit.HKQueryOptionNone
import platform.HealthKit.HKMetadataKeySyncIdentifier
import platform.HealthKit.HKMetadataKeySyncVersion
import platform.HealthKit.HKObjectType
import platform.HealthKit.HKSampleType
import com.bettermifitness.sync.diagnostics.AppLog
import com.bettermifitness.sync.diagnostics.LogCategory
import platform.HealthKit.HKUnit
import platform.HealthKit.predicateForSamplesWithStartDate
import platform.HealthKit.HKCategorySample
import platform.HealthKit.HKCategoryType
import platform.HealthKit.HKCategoryValueSleepAnalysisAsleepDeep
import platform.HealthKit.HKCategoryValueSleepAnalysisAsleepREM
import platform.HealthKit.HKCategoryValueSleepAnalysisAsleepCore
import platform.HealthKit.HKCategoryValueSleepAnalysisAsleepUnspecified
import platform.HealthKit.HKCategoryValueSleepAnalysisAwake
import platform.HealthKit.HKCategoryValueSleepAnalysisInBed
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationOpenSettingsURLString
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.math.roundToLong

@OptIn(ExperimentalForeignApi::class)
// Keep the HealthKit metric adapters behind the same HealthStore implementation.
@Suppress("LargeClass")
actual class HealthWriter : HealthStore {
    private val healthStore = HKHealthStore()
    private val workoutImporter = IosWorkoutImporter(
        healthStore = healthStore,
        saveObjects = { saveSamples(it) },
    )

    actual override suspend fun writeHeartRate(samples: List<HeartRateSample>) {
        val clean = HealthDataNormalizer.normalizeHeartRate(samples)
        if (clean.isEmpty()) return
        val hrType = HKQuantityType.quantityTypeForIdentifier(HKQuantityTypeIdentifierHeartRate) ?: return
        val unit = HKUnit.unitFromString("count/min")

        val hkSamples = clean.map { sample ->
            val date = NSDate.dateWithTimeIntervalSince1970(sample.timestamp.toDouble())
            HKQuantitySample.quantitySampleWithType(
                quantityType = hrType,
                quantity = HKQuantity.quantityWithUnit(unit, sample.bpm.toDouble()),
                startDate = date,
                endDate = date,
                metadata = mapOf<Any?, Any?>(
                    HKMetadataKeySyncIdentifier to HealthRecordIds.heartRateSample(sample.timestamp),
                    HKMetadataKeySyncVersion to HealthRecordIds.version(sample.timestamp, sample.bpm),
                ),
            )
        }

        saveSamples(hkSamples)
    }

    actual override suspend fun writeRestingHeartRate(samples: List<HeartRateSample>) {
        val clean = HealthDataNormalizer.normalizeHeartRate(samples)
        if (clean.isEmpty()) return
        val rhrType = HKQuantityType.quantityTypeForIdentifier(HKQuantityTypeIdentifierRestingHeartRate) ?: return
        val unit = HKUnit.unitFromString("count/min")

        val hkSamples = clean.map { sample ->
            val date = NSDate.dateWithTimeIntervalSince1970(sample.timestamp.toDouble())
            HKQuantitySample.quantitySampleWithType(
                quantityType = rhrType,
                quantity = HKQuantity.quantityWithUnit(unit, sample.bpm.toDouble()),
                startDate = date,
                endDate = date,
                metadata = mapOf<Any?, Any?>(
                    HKMetadataKeySyncIdentifier to HealthRecordIds.restingHeartRate(sample.timestamp),
                    HKMetadataKeySyncVersion to HealthRecordIds.version(sample.timestamp, sample.bpm),
                ),
            )
        }

        saveSamples(hkSamples)
    }

    actual override suspend fun writeSleep(sessions: List<SleepSession>) {
        val clean = HealthDataNormalizer.normalizeSleep(sessions)
        if (clean.isEmpty()) return
        val sleepType = HKCategoryType.categoryTypeForIdentifier(HKCategoryTypeIdentifierSleepAnalysis) ?: return

        val hkSamples = clean.flatMap { session ->
            val bedStartSec = if (session.inBedStart > 0) session.inBedStart else session.startTime
            val bedEndSec = if (session.inBedEnd > 0) session.inBedEnd else session.endTime
            val bedStart = NSDate.dateWithTimeIntervalSince1970(bedStartSec.toDouble())
            val bedEnd = NSDate.dateWithTimeIntervalSince1970(bedEndSec.toDouble())

            // "In Bed" sample spans the full bed period — Apple Health "Time in Bed".
            // Version grows with end time so fuller syncs replace truncated ones.
            val inBed = HKCategorySample.categorySampleWithType(
                type = sleepType,
                value = HKCategoryValueSleepAnalysisInBed,
                startDate = bedStart,
                endDate = bedEnd,
                metadata = mapOf<Any?, Any?>(
                    HKMetadataKeySyncIdentifier to HealthRecordIds.sleepInBed(bedStartSec),
                    HKMetadataKeySyncVersion to HealthRecordIds.counterVersion(
                        bedEndSec,
                        session.startTime,
                    ),
                ),
            )

            val stageSamples = session.stages.map { stage ->
                val start = NSDate.dateWithTimeIntervalSince1970(stage.startTime.toDouble())
                val end = NSDate.dateWithTimeIntervalSince1970(stage.endTime.toDouble())
                val value = when (HealthDataNormalizer.miSleepStageKind(stage.stage)) {
                    HealthDataNormalizer.MiSleepStageKind.AWAKE -> HKCategoryValueSleepAnalysisAwake
                    HealthDataNormalizer.MiSleepStageKind.DEEP -> HKCategoryValueSleepAnalysisAsleepDeep
                    HealthDataNormalizer.MiSleepStageKind.LIGHT -> HKCategoryValueSleepAnalysisAsleepCore
                    HealthDataNormalizer.MiSleepStageKind.REM -> HKCategoryValueSleepAnalysisAsleepREM
                    HealthDataNormalizer.MiSleepStageKind.UNKNOWN -> HKCategoryValueSleepAnalysisAsleepUnspecified
                }
                HKCategorySample.categorySampleWithType(
                    type = sleepType,
                    value = value,
                    startDate = start,
                    endDate = end,
                    metadata = mapOf<Any?, Any?>(
                        HKMetadataKeySyncIdentifier to HealthRecordIds.sleepStage(stage.startTime),
                        HKMetadataKeySyncVersion to HealthRecordIds.counterVersion(
                            stage.endTime,
                            stage.stage,
                        ),
                    ),
                )
            }

            listOf(inBed) + stageSamples
        }

        saveSamples(hkSamples)
    }

    actual override suspend fun writeSteps(records: List<StepsRecord>) {
        val clean = HealthDataNormalizer.normalizeSteps(records)
        if (clean.isEmpty()) return
        val stepsType = HKQuantityType.quantityTypeForIdentifier(HKQuantityTypeIdentifierStepCount) ?: return
        val unit = HKUnit.unitFromString("count")

        val hkSamples = clean.map { record ->
            val timestamp = record.date.toLong()
            val start = NSDate.dateWithTimeIntervalSince1970(timestamp.toDouble())
            val end = NSDate.dateWithTimeIntervalSince1970((record.endTime ?: timestamp + 3599).toDouble())
            // Same syncIdentifier + version on re-sync → HealthKit replaces, no double-count.
            // Pieces split around workouts carry the geometry epoch so a
            // corrected lower value still wins (issue #106).
            val metadata = mapOf<Any?, Any?>(
                HKMetadataKeySyncIdentifier to (if (record.workoutAdjusted) {
                        HealthRecordIds.stepsPiece(timestamp, record.endTime ?: timestamp + 899)
                    } else {
                        HealthRecordIds.stepsBucket(timestamp)
                    }),
                HKMetadataKeySyncVersion to HealthRecordIds.counterVersion(
                    record.steps.toLong(),
                    timestamp,
                ) + HealthRecordIds.GEOMETRY_VERSION_EPOCH_BUMP,
            )
            HKQuantitySample.quantitySampleWithType(
                quantityType = stepsType,
                quantity = HKQuantity.quantityWithUnit(unit, record.steps.toDouble()),
                startDate = start,
                endDate = end,
                metadata = metadata,
            )
        }

        saveSamples(hkSamples)
        deleteLegacyActivity(stepsType, clean.map { it.date.toLong() }, HealthRecordIds::steps)
    }

    actual override suspend fun writeSpO2(samples: List<SpO2Sample>) {
        val clean = HealthDataNormalizer.normalizeSpO2(samples)
        if (clean.isEmpty()) return
        val spo2Type = HKQuantityType.quantityTypeForIdentifier(HKQuantityTypeIdentifierOxygenSaturation) ?: return
        val unit = HKUnit.unitFromString("%")

        val hkSamples = clean.map { sample ->
            val date = NSDate.dateWithTimeIntervalSince1970(sample.timestamp.toDouble())
            HKQuantitySample.quantitySampleWithType(
                quantityType = spo2Type,
                quantity = HKQuantity.quantityWithUnit(unit, sample.percentage.toDouble() / 100.0),
                startDate = date,
                endDate = date,
                metadata = mapOf<Any?, Any?>(
                    HKMetadataKeySyncIdentifier to HealthRecordIds.spo2(sample.timestamp),
                    HKMetadataKeySyncVersion to HealthRecordIds.version(
                        sample.timestamp,
                        sample.percentage,
                    ),
                ),
            )
        }

        saveSamples(hkSamples)
    }

    actual override suspend fun writeDistance(samples: List<DistanceSample>) {
        val clean = HealthDataNormalizer.normalizeDistance(samples)
        if (clean.isEmpty()) return
        val type = HKQuantityType.quantityTypeForIdentifier(
            HKQuantityTypeIdentifierDistanceWalkingRunning,
        ) ?: return
        val unit = HKUnit.unitFromString("m")
        val hkSamples = clean.map { s ->
            HKQuantitySample.quantitySampleWithType(
                quantityType = type,
                quantity = HKQuantity.quantityWithUnit(unit, s.meters),
                startDate = NSDate.dateWithTimeIntervalSince1970(s.startTime.toDouble()),
                endDate = NSDate.dateWithTimeIntervalSince1970(s.endTime.toDouble()),
                metadata = mapOf<Any?, Any?>(
                    HKMetadataKeySyncIdentifier to (if (s.workoutAdjusted) {
                        HealthRecordIds.distancePiece(s.startTime, s.endTime)
                    } else {
                        HealthRecordIds.distanceBucket(s.startTime)
                    }),
                    // Counter-based so mid-day growth still wins; pieces carry the geometry
                    // epoch so corrections win (issue #106).
                    HKMetadataKeySyncVersion to HealthRecordIds.counterVersion(
                        (s.meters * 1000).roundToLong(),
                        s.startTime,
                    ) + HealthRecordIds.GEOMETRY_VERSION_EPOCH_BUMP,
                ),
            )
        }
        saveSamples(hkSamples)
        deleteLegacyActivity(type, clean.map { it.startTime }, HealthRecordIds::distance)
    }

    actual override suspend fun writeActiveCalories(samples: List<ActiveCaloriesSample>) {
        val clean = HealthDataNormalizer.normalizeActiveCalories(samples)
        if (clean.isEmpty()) return
        val type = HKQuantityType.quantityTypeForIdentifier(
            HKQuantityTypeIdentifierActiveEnergyBurned,
        ) ?: return
        val unit = HKUnit.unitFromString("kcal")
        val hkSamples = clean.map { s ->
            HKQuantitySample.quantitySampleWithType(
                quantityType = type,
                quantity = HKQuantity.quantityWithUnit(unit, s.kilocalories),
                startDate = NSDate.dateWithTimeIntervalSince1970(s.startTime.toDouble()),
                endDate = NSDate.dateWithTimeIntervalSince1970(s.endTime.toDouble()),
                metadata = mapOf<Any?, Any?>(
                    HKMetadataKeySyncIdentifier to (if (s.workoutAdjusted) {
                        HealthRecordIds.activeCaloriesPiece(s.startTime, s.endTime)
                    } else {
                        HealthRecordIds.activeCaloriesBucket(s.startTime)
                    }),
                    // Counter-based so mid-day growth still wins; pieces carry the geometry
                    // epoch so corrections win (issue #106).
                    HKMetadataKeySyncVersion to HealthRecordIds.counterVersion(
                        (s.kilocalories * 1000).roundToLong(),
                        s.startTime,
                    ) + HealthRecordIds.GEOMETRY_VERSION_EPOCH_BUMP,
                ),
            )
        }
        saveSamples(hkSamples)
        deleteLegacyActivity(type, clean.map { it.startTime }, HealthRecordIds::activeCalories)
    }

    actual override suspend fun writeWeight(measurements: List<WeightMeasurement>) {
        val clean = HealthDataNormalizer.normalizeWeight(measurements)
        if (clean.isEmpty()) return
        val kg = HKUnit.unitFromString("kg")
        val massType = HKQuantityType.quantityTypeForIdentifier(HKQuantityTypeIdentifierBodyMass)
        if (massType != null) {
            val massSamples = clean.map { m ->
                val date = NSDate.dateWithTimeIntervalSince1970(m.timestamp.toDouble())
                HKQuantitySample.quantitySampleWithType(
                    quantityType = massType,
                    quantity = HKQuantity.quantityWithUnit(kg, m.weightKg),
                    startDate = date,
                    endDate = date,
                    metadata = mapOf<Any?, Any?>(
                        HKMetadataKeySyncIdentifier to HealthRecordIds.weight(m.timestamp),
                        HKMetadataKeySyncVersion to HealthRecordIds.version(m.timestamp, m.weightKg),
                    ),
                )
            }
            saveSamples(massSamples)
        }

        val fatType = HKQuantityType.quantityTypeForIdentifier(
            HKQuantityTypeIdentifierBodyFatPercentage,
        )
        if (fatType != null) {
            val percent = HKUnit.unitFromString("%")
            val fatSamples = clean.mapNotNull { m ->
                val fat = m.bodyFatPercent ?: return@mapNotNull null
                val date = NSDate.dateWithTimeIntervalSince1970(m.timestamp.toDouble())
                // bodyFatPercentage uses percent unit as 0–1 fraction.
                HKQuantitySample.quantitySampleWithType(
                    quantityType = fatType,
                    quantity = HKQuantity.quantityWithUnit(percent, fat / 100.0),
                    startDate = date,
                    endDate = date,
                    metadata = mapOf<Any?, Any?>(
                        HKMetadataKeySyncIdentifier to HealthRecordIds.bodyFat(m.timestamp),
                        HKMetadataKeySyncVersion to HealthRecordIds.version(m.timestamp, fat),
                    ),
                )
            }
            if (fatSamples.isNotEmpty()) saveSamples(fatSamples)
        }

        val leanMassType = HKQuantityType.quantityTypeForIdentifier(
            HKQuantityTypeIdentifierLeanBodyMass,
        )
        if (leanMassType != null) {
            val leanMassSamples = clean.mapNotNull { m ->
                val leanMass = m.leanBodyMassKg ?: return@mapNotNull null
                val date = NSDate.dateWithTimeIntervalSince1970(m.timestamp.toDouble())
                HKQuantitySample.quantitySampleWithType(
                    quantityType = leanMassType,
                    quantity = HKQuantity.quantityWithUnit(kg, leanMass),
                    startDate = date,
                    endDate = date,
                    metadata = mapOf<Any?, Any?>(
                        HKMetadataKeySyncIdentifier to HealthRecordIds.leanBodyMass(m.timestamp),
                        HKMetadataKeySyncVersion to HealthRecordIds.version(m.timestamp, leanMass),
                    ),
                )
            }
            if (leanMassSamples.isNotEmpty()) saveSamples(leanMassSamples)
        }

        val bmiType = HKQuantityType.quantityTypeForIdentifier(
            HKQuantityTypeIdentifierBodyMassIndex,
        )
        if (bmiType != null) {
            val count = HKUnit.unitFromString("count")
            val bmiSamples = clean.mapNotNull { m ->
                val bmi = m.bmi ?: return@mapNotNull null
                val date = NSDate.dateWithTimeIntervalSince1970(m.timestamp.toDouble())
                HKQuantitySample.quantitySampleWithType(
                    quantityType = bmiType,
                    quantity = HKQuantity.quantityWithUnit(count, bmi),
                    startDate = date,
                    endDate = date,
                    metadata = mapOf<Any?, Any?>(
                        HKMetadataKeySyncIdentifier to HealthRecordIds.bodyMassIndex(m.timestamp),
                        HKMetadataKeySyncVersion to HealthRecordIds.version(m.timestamp, bmi),
                    ),
                )
            }
            if (bmiSamples.isNotEmpty()) saveSamples(bmiSamples)
        }
    }

    actual override suspend fun writeWorkouts(sessions: List<WorkoutSession>): Boolean {
        if (sessions.isEmpty()) return true
        return workoutImporter.importAll(sessions)
    }

    actual override suspend fun writeBloodPressure(samples: List<BloodPressureSample>) {
        val clean = HealthDataNormalizer.normalizeBloodPressure(samples)
        if (clean.isEmpty()) return
        val corrType = HKCorrelationType.correlationTypeForIdentifier(
            HKCorrelationTypeIdentifierBloodPressure,
        ) ?: return
        val sysType = HKQuantityType.quantityTypeForIdentifier(
            HKQuantityTypeIdentifierBloodPressureSystolic,
        ) ?: return
        val diaType = HKQuantityType.quantityTypeForIdentifier(
            HKQuantityTypeIdentifierBloodPressureDiastolic,
        ) ?: return
        val mmHg = HKUnit.unitFromString("mmHg")
        val objects = clean.map { s ->
            val date = NSDate.dateWithTimeIntervalSince1970(s.timestamp.toDouble())
            val meta = mapOf<Any?, Any?>(
                HKMetadataKeySyncIdentifier to HealthRecordIds.bloodPressure(s.timestamp),
                HKMetadataKeySyncVersion to HealthRecordIds.version(
                    s.timestamp,
                    s.systolicMmhg,
                    s.diastolicMmhg,
                ),
            )
            val sys = HKQuantitySample.quantitySampleWithType(
                quantityType = sysType,
                quantity = HKQuantity.quantityWithUnit(mmHg, s.systolicMmhg.toDouble()),
                startDate = date,
                endDate = date,
                metadata = meta,
            )
            val dia = HKQuantitySample.quantitySampleWithType(
                quantityType = diaType,
                quantity = HKQuantity.quantityWithUnit(mmHg, s.diastolicMmhg.toDouble()),
                startDate = date,
                endDate = date,
                metadata = meta,
            )
            HKCorrelation.correlationWithType(
                correlationType = corrType,
                startDate = date,
                endDate = date,
                objects = setOf(sys, dia),
                metadata = meta,
            )
        }
        saveSamples(objects)
    }

    actual override suspend fun writeTemperature(samples: List<TemperatureSample>) {
        val clean = HealthDataNormalizer.normalizeTemperature(samples)
        if (clean.isEmpty()) return
        val type = HKQuantityType.quantityTypeForIdentifier(
            HKQuantityTypeIdentifierBodyTemperature,
        ) ?: return
        val celsius = HKUnit.unitFromString("degC")
        // Prefer body °C; fall back to skin (still better than dropping data).
        val hkSamples = clean.mapNotNull { s ->
            val value = s.bodyCelsius ?: s.skinCelsius ?: return@mapNotNull null
            val date = NSDate.dateWithTimeIntervalSince1970(s.timestamp.toDouble())
            val id = if (s.bodyCelsius != null) {
                HealthRecordIds.bodyTemperature(s.timestamp)
            } else {
                HealthRecordIds.skinTemperature(s.timestamp)
            }
            HKQuantitySample.quantitySampleWithType(
                quantityType = type,
                quantity = HKQuantity.quantityWithUnit(celsius, value),
                startDate = date,
                endDate = date,
                metadata = mapOf<Any?, Any?>(
                    HKMetadataKeySyncIdentifier to id,
                    HKMetadataKeySyncVersion to HealthRecordIds.version(s.timestamp, value),
                ),
            )
        }
        saveSamples(hkSamples)
    }

    actual override suspend fun writeVo2Max(samples: List<Vo2MaxSample>) {
        val clean = HealthDataNormalizer.normalizeVo2Max(samples)
        if (clean.isEmpty()) return
        val type = HKQuantityType.quantityTypeForIdentifier(HKQuantityTypeIdentifierVO2Max) ?: return
        val unit = HKUnit.unitFromString("ml/kg*min")
        val hkSamples = clean.map { s ->
            val date = NSDate.dateWithTimeIntervalSince1970(s.timestamp.toDouble())
            HKQuantitySample.quantitySampleWithType(
                quantityType = type,
                quantity = HKQuantity.quantityWithUnit(unit, s.mlPerKgMin),
                startDate = date,
                endDate = date,
                metadata = mapOf<Any?, Any?>(
                    HKMetadataKeySyncIdentifier to HealthRecordIds.vo2Max(s.timestamp),
                    HKMetadataKeySyncVersion to HealthRecordIds.version(s.timestamp, s.mlPerKgMin),
                ),
            )
        }
        saveSamples(hkSamples)
    }

    /**
     * Writes Mi overnight HRV (ms) into HealthKit HRV SDNN type.
     * Apple only exposes SDNN publicly; Mi's wrist overnight value is closest available mapping.
     */
    actual override suspend fun writeHrv(samples: List<HrvSample>) {
        val clean = HealthDataNormalizer.normalizeHrv(samples)
        if (clean.isEmpty()) return
        val type = HKQuantityType.quantityTypeForIdentifier(
            HKQuantityTypeIdentifierHeartRateVariabilitySDNN,
        ) ?: return
        val unit = HKUnit.unitFromString("ms")
        val hkSamples = clean.map { s ->
            val date = NSDate.dateWithTimeIntervalSince1970(s.timestamp.toDouble())
            HKQuantitySample.quantitySampleWithType(
                quantityType = type,
                quantity = HKQuantity.quantityWithUnit(unit, s.hrvMs),
                startDate = date,
                endDate = date,
                metadata = mapOf<Any?, Any?>(
                    HKMetadataKeySyncIdentifier to HealthRecordIds.hrv(s.timestamp),
                    HKMetadataKeySyncVersion to HealthRecordIds.version(s.timestamp, s.hrvMs),
                ),
            )
        }
        saveSamples(hkSamples)
    }

    // No HealthKit type for these store metrics; the destination
    // writer marks them UNSUPPORTED instead of WRITTEN.
    actual override val unsupportedMetrics: Set<String> = setOf(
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
        "blood_pressure_pulse",
    )

    // HealthKit has one body-temperature type; writeTemperature
    // prefers the body value and drops skin when both are present.
    // Skin-only samples still write as the fallback.
    actual override val metricsShadowedBySibling: Map<String, String> = mapOf(
        "skin_temperature" to "body_temperature",
    )

    /**
     * Delete by sync identifier, returning refs whose deletion could
     * not be confirmed. A type/ID pair with no matching sample is not
     * an error here: the predicate delete succeeds with nothing to
     * remove, which confirms the record is gone.
     */
    actual override suspend fun deleteRecords(
        refs: List<HealthRecordRef>,
    ): List<HealthRecordRef> {
        val byType = mutableMapOf<HKSampleType, MutableSet<String>>()
        fun add(type: HKSampleType?, ids: List<String>) {
            if (type != null && ids.isNotEmpty()) {
                byType.getOrPut(type) { mutableSetOf() } += ids
            }
        }
        fun quantity(identifier: String?): HKSampleType? =
            identifier?.let { HKQuantityType.quantityTypeForIdentifier(it) }
        for (ref in refs) {
            when (ref.metric) {
                // iOS heart rate is per-sample; the window ID is Android-only.
                "heart_rate" -> add(
                    quantity(HKQuantityTypeIdentifierHeartRate),
                    listOf(HealthRecordIds.heartRateSample(ref.timestampSeconds)),
                )
                "resting_heart_rate" -> add(
                    quantity(HKQuantityTypeIdentifierRestingHeartRate),
                    ref.candidateIds,
                )
                // Sleep is in-bed plus stage samples; the session ID is
                // Android-only.
                "sleep" -> add(
                    HKCategoryType.categoryTypeForIdentifier(
                        HKCategoryTypeIdentifierSleepAnalysis,
                    ),
                    ref.candidateIds.filter {
                        it.startsWith("mifit-sleep-inbed-") ||
                            it.startsWith("mifit-sleep-stage-")
                    },
                )
                "steps" -> add(quantity(HKQuantityTypeIdentifierStepCount), ref.candidateIds)
                "distance" -> add(
                    quantity(HKQuantityTypeIdentifierDistanceWalkingRunning),
                    ref.candidateIds,
                )
                "active_calories" -> add(
                    quantity(HKQuantityTypeIdentifierActiveEnergyBurned),
                    ref.candidateIds,
                )
                "spo2" -> add(quantity(HKQuantityTypeIdentifierOxygenSaturation), ref.candidateIds)
                "hrv" -> add(
                    quantity(HKQuantityTypeIdentifierHeartRateVariabilitySDNN),
                    ref.candidateIds,
                )
                "vo2_max" -> add(quantity(HKQuantityTypeIdentifierVO2Max), ref.candidateIds)
                "weight" -> add(quantity(HKQuantityTypeIdentifierBodyMass), ref.candidateIds)
                "body_fat_percent" -> add(
                    quantity(HKQuantityTypeIdentifierBodyFatPercentage),
                    ref.candidateIds,
                )
                "lean_body_mass" -> add(
                    quantity(HKQuantityTypeIdentifierLeanBodyMass),
                    ref.candidateIds,
                )
                "bmi" -> add(quantity(HKQuantityTypeIdentifierBodyMassIndex), ref.candidateIds)
                "blood_pressure_systolic", "blood_pressure_diastolic", "blood_pressure_pulse" -> {
                    add(
                        HKCorrelationType.correlationTypeForIdentifier(
                            HKCorrelationTypeIdentifierBloodPressure,
                        ),
                        ref.candidateIds,
                    )
                    add(quantity(HKQuantityTypeIdentifierBloodPressureSystolic), ref.candidateIds)
                    add(quantity(HKQuantityTypeIdentifierBloodPressureDiastolic), ref.candidateIds)
                }
                "body_temperature", "skin_temperature" -> add(
                    quantity(HKQuantityTypeIdentifierBodyTemperature),
                    ref.candidateIds,
                )
                "workouts" -> add(HKObjectType.workoutType(), ref.candidateIds)
                // Remaining composition values are not written to
                // HealthKit; nothing to delete for them.
                else -> Unit
            }
        }
        val failedIds = mutableSetOf<String>()
        for ((type, ids) in byType) {
            for (chunk in ids.chunked(IOS_SAVE_CHUNK_SIZE)) {
                val predicate = HKQuery.predicateForObjectsWithMetadataKey(
                    HKMetadataKeySyncIdentifier,
                    chunk,
                )
                try {
                    suspendCancellableCoroutine { continuation ->
                        healthStore.deleteObjectsOfType(type, predicate) { success, _, error ->
                            if (success) {
                                continuation.resume(Unit)
                            } else {
                                continuation.resumeWithException(
                                    Exception(
                                        error?.localizedDescription
                                            ?: "Failed to delete before rewrite",
                                    ),
                                )
                            }
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.warn(LogCategory.HEALTH, "delete before rewrite failed", e)
                    failedIds += chunk
                }
            }
        }
        // A ref with no HealthKit targets was never written here, so
        // its deletion is trivially confirmed.
        return refs.filter { ref -> ref.candidateIds.any { it in failedIds } }
    }

    actual override suspend fun readLatestWeight(): WeightMeasurement? {
        if (!HKHealthStore.isHealthDataAvailable()) return null
        val now = HealthTimePolicy.nowEpochSeconds()
        val latestWeight = readQuantityValues(HKQuantityTypeIdentifierBodyMass, "kg")
            .asSequence()
            .filterNot { it.selfWritten }
            .filter { it.value in 1.0..500.0 }
            .filter { HealthTimePolicy.isNotFuture(it.timestampSec, now) }
            .maxByOrNull { it.timestampSec }
            ?: return null
        val timestamp = latestWeight.timestampSec
        val bodyFat = WeightCompositionMatcher.nearest(
            timestamp,
            readQuantityValues(
                HKQuantityTypeIdentifierBodyFatPercentage,
                "%",
                aroundTimestampSec = timestamp,
            )
                .map { it.copy(value = it.value * 100.0) },
            includeSelfWritten = true,
        )
        val leanMass = WeightCompositionMatcher.nearest(
            timestamp,
            readQuantityValues(
                HKQuantityTypeIdentifierLeanBodyMass,
                "kg",
                aroundTimestampSec = timestamp,
            ),
            includeSelfWritten = true,
        )
        val bmi = WeightCompositionMatcher.nearest(
            timestamp,
            readQuantityValues(
                HKQuantityTypeIdentifierBodyMassIndex,
                "count",
                aroundTimestampSec = timestamp,
            ),
            includeSelfWritten = true,
        )
        return HealthDataNormalizer.normalizeWeight(
            listOf(
                WeightMeasurement(
                    timestamp = timestamp,
                    weightKg = latestWeight.value,
                    bodyFatPercent = bodyFat,
                    leanBodyMassKg = leanMass,
                    bmi = bmi,
                ),
            ),
        ).firstOrNull()
    }

    actual override fun supportedWeightCompositionFields(): Set<WeightCompositionField> = setOf(
        WeightCompositionField.BODY_FAT_PERCENT,
        WeightCompositionField.LEAN_BODY_MASS,
        WeightCompositionField.BMI,
    )

    @OptIn(ExperimentalForeignApi::class)
    private suspend fun readQuantityValues(
        identifier: String?,
        unit: String,
        aroundTimestampSec: Long? = null,
    ): List<TimedHealthValue<Double>> {
        if (!HKHealthStore.isHealthDataAvailable()) return emptyList()
        val resolvedIdentifier = identifier ?: return emptyList()
        val type = HKQuantityType.quantityTypeForIdentifier(resolvedIdentifier) ?: return emptyList()
        val predicate = aroundTimestampSec?.let { timestamp ->
            val window = WeightCompositionMatcher.WINDOW_SECONDS
            HKQuery.predicateForSamplesWithStartDate(
                NSDate.dateWithTimeIntervalSince1970((timestamp - window).toDouble()),
                NSDate.dateWithTimeIntervalSince1970((timestamp + window).toDouble()),
                HKQueryOptionNone,
            )
        }
        return suspendCoroutine { continuation ->
            val sort = NSSortDescriptor.sortDescriptorWithKey("startDate", ascending = false)
            val query = HKSampleQuery(
                sampleType = type,
                predicate = predicate,
                limit = if (aroundTimestampSec == null) 50UL else 0UL,
                sortDescriptors = listOf(sort),
            ) { _, results, error ->
                if (error != null) {
                    continuation.resume(emptyList())
                    return@HKSampleQuery
                }
                val samples = results as? List<HKQuantitySample> ?: run {
                    continuation.resume(emptyList())
                    return@HKSampleQuery
                }
                val values = samples.mapNotNull { sample ->
                    val value = try {
                        sample.quantity.doubleValueForUnit(HKUnit.unitFromString(unit))
                    } catch (_: Exception) {
                        return@mapNotNull null
                    }
                    val timestamp = (
                        sample.startDate.timeIntervalSinceReferenceDate + 978307200.0
                        ).toLong()
                    val syncId = sample.metadata?.get(HKMetadataKeySyncIdentifier) as? String
                    TimedHealthValue(
                        timestampSec = timestamp,
                        value = value,
                        selfWritten = syncId?.startsWith("mifit-") == true,
                    )
                }
                continuation.resume(values)
            }
            healthStore.executeQuery(query)
        }
    }

    actual override suspend fun isAvailable(): Boolean {
        return HKHealthStore.isHealthDataAvailable()
    }

    actual override suspend fun hasWritePermissions(): Boolean {
        if (!isAvailable()) return false
        val core = IosHealthKitShareTypes.core()
        if (core.isEmpty()) return false
        return core.all { type ->
            healthStore.authorizationStatusForType(type) ==
                platform.HealthKit.HKAuthorizationStatusSharingAuthorized
        }
    }

    actual override suspend fun hasWeightReadPermissions(): Boolean {
        // HealthKit does not report read authorization, so this cannot
        // be detected; returning true avoids a permanent false hint.
        return true
    }

    actual override suspend fun requestPermissions() {
        // Share set must be sample types only. Including HKCorrelationType (e.g. blood pressure)
        // makes HealthKit throw NSException via _throwIfAuthorizationDisallowedForSharing.
        val types = IosHealthKitShareTypes.allShareable()
        if (types.isEmpty()) {
            throw Exception("No HealthKit types available to request")
        }
        val readTypes = IosHealthKitShareTypes.weightReadTypes()
        suspendCoroutine { continuation ->
            healthStore.requestAuthorizationToShareTypes(
                typesToShare = types,
                readTypes = readTypes,
            ) { _, error ->
                // Apple’s success flag means the sheet finished — not that types were granted.
                if (error != null) {
                    continuation.resumeWithException(
                        Exception(error.localizedDescription.ifBlank { L10n.text(L10n.healthPermissionsIncomplete) }),
                    )
                } else {
                    continuation.resume(Unit)
                }
            }
        }
    }

    actual override fun healthServiceName(): String = "Apple Health"

    actual override suspend fun availabilityHint(): String? {
        return when {
            !HKHealthStore.isHealthDataAvailable() ->
                L10n.text(L10n.healthNotAvailable)
            !hasWritePermissions() ->
                L10n.textFmt(L10n.homeAllowAccessDetail, healthServiceName())
            else -> null
        }
    }

    /**
     * After the system sheet (or when it will not show again), open this app’s Settings
     * so the user can enable Health access under Privacy → Health.
     */
    actual override fun openHealthService() {
        openAppSettings()
    }

    private fun openAppSettings() {
        val url = NSURL.URLWithString(UIApplicationOpenSettingsURLString) ?: return
        val open = {
            val app = UIApplication.sharedApplication
            if (app.canOpenURL(url)) {
                app.openURL(url, options = emptyMap<Any?, Any>(), completionHandler = null)
            }
        }
        // UIKit must be called on the main queue.
        dispatch_async(dispatch_get_main_queue(), open)
    }


    private suspend fun deleteLegacyActivity(
        type: HKQuantityType,
        starts: List<Long>,
        idOf: (Long) -> String,
    ) {
        for (ids in HealthRecordIds.legacyActivityIds(starts, idOf).chunked(IOS_SAVE_CHUNK_SIZE)) {
            val predicate = HKQuery.predicateForObjectsWithMetadataKey(HKMetadataKeySyncIdentifier, ids)
            suspendCancellableCoroutine { continuation ->
                healthStore.deleteObjectsOfType(type, predicate) { success, _, error ->
                    if (success) continuation.resume(Unit)
                    else continuation.resumeWithException(Exception(error?.localizedDescription ?: "Failed to replace hourly activity"))
                }
            }
        }
    }

    private suspend fun saveSamples(
        samples: List<Any>,
        chunkSize: Int = IOS_SAVE_CHUNK_SIZE,
    ) {
        if (samples.isEmpty()) return
        samples.chunked(chunkSize).forEach { chunk ->
            suspendCancellableCoroutine { continuation ->
                @Suppress("UNCHECKED_CAST")
                healthStore.saveObjects(chunk as List<platform.HealthKit.HKObject>) { success, error ->
                    if (success) {
                        continuation.resume(Unit)
                    } else {
                        continuation.resumeWithException(
                            Exception(error?.localizedDescription ?: "Failed to save health data"),
                        )
                    }
                }
            }
        }
    }

    companion object {
        /** Transport batch size for HealthKit saves (record IDs unchanged). */
        const val IOS_SAVE_CHUNK_SIZE = 500
    }
}
