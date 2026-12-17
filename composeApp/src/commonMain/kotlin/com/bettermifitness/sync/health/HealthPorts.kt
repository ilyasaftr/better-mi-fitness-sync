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

/**
 * ISP: write-only surface for metric samples (used by [com.bettermifitness.sync.data.repository.HealthRepository]).
 */
interface HealthSampleWriter {
    /**
     * Store metric names this platform cannot represent (no Health
     * Connect / HealthKit record type), e.g. muscle mass. The
     * destination writer marks those records UNSUPPORTED instead of
     * WRITTEN, so sync counts never claim a write that did not happen.
     */
    val unsupportedMetrics: Set<String> get() = emptySet()

    /**
     * Store metric -> sibling metric whose presence at the same
     * timestamp makes the platform writer drop this metric (iOS skin
     * temperature when a body temperature sibling exists: HealthKit
     * has one body-temperature type and the writer prefers body).
     * Shadowed records are marked UNSUPPORTED like [unsupportedMetrics];
     * without the sibling they write normally.
     */
    val metricsShadowedBySibling: Map<String, String> get() = emptyMap()

    suspend fun writeHeartRate(samples: List<HeartRateSample>)
    suspend fun writeRestingHeartRate(samples: List<HeartRateSample>)
    suspend fun writeSleep(sessions: List<SleepSession>)
    suspend fun writeSteps(records: List<StepsRecord>)
    suspend fun writeDistance(samples: List<DistanceSample>)
    suspend fun writeActiveCalories(samples: List<ActiveCaloriesSample>)
    suspend fun writeSpO2(samples: List<SpO2Sample>)
    suspend fun writeWeight(measurements: List<WeightMeasurement>)
    /**
     * Writes workouts; returns true only when every session landed
     * completely. False means part of a workout (e.g. its route)
     * failed in a way a later sync could succeed at, so the caller
     * must not record the workout as fully synced. Total failures
     * throw instead.
     */
    suspend fun writeWorkouts(sessions: List<WorkoutSession>): Boolean
    suspend fun writeBloodPressure(samples: List<BloodPressureSample>)
    suspend fun writeTemperature(samples: List<TemperatureSample>)
    suspend fun writeVo2Max(samples: List<Vo2MaxSample>)
    /** Overnight HRV (ms). Empty list is a no-op — non-capable devices send no samples. */
    suspend fun writeHrv(samples: List<HrvSample>)
}

/**
 * Best-effort readiness of the platform health store for writing our metrics.
 */
data class HealthReadiness(
    val available: Boolean,
    val permissionsGranted: Boolean,
    val serviceName: String,
    val hint: String?,
    /**
     * Write access is fine but the read access used to pick up body
     * composition (body fat, lean body mass, ...) is missing, so those
     * values silently stay behind on a weight sync. Surfaced as a
     * non-blocking hint: weight sync still works without it.
     */
    val weightReadPermissionsMissing: Boolean = false,
) {
    val isReady: Boolean get() = available && permissionsGranted

    val statusTitle: String
        get() = when {
            !available -> L10n.text(L10n.healthNotAvailable)
            !permissionsGranted -> L10n.text(L10n.healthPermissionsIncomplete)
            weightReadPermissionsMissing -> L10n.text(L10n.healthAllowAccess)
            else -> L10n.text(L10n.healthReady)
        }

    val statusDetail: String
        get() = when {
            !available ->
                hint ?: L10n.text(L10n.outcomeHealthDetail)
            !permissionsGranted ->
                L10n.textFmt(L10n.homeAllowAccessDetail, serviceName)
            weightReadPermissionsMissing ->
                L10n.textFmt(L10n.healthWeightReadMissing, serviceName)
            else -> L10n.text(L10n.healthReady)
        }
}

/**
 * ISP: availability / branding / deep-link into the platform health store.
 */
interface HealthAvailability {
    suspend fun isAvailable(): Boolean
    suspend fun availabilityHint(): String?
    fun healthServiceName(): String
    fun openHealthService()

    /**
     * Best-effort check that write permissions for our metrics are granted.
     * On iOS this is limited by HealthKit privacy (may be false until first grant).
     */
    suspend fun hasWritePermissions(): Boolean

    /**
     * Whether the read access for weight body composition is granted.
     * Platforms that cannot report read access (HealthKit privacy)
     * return true so no hint is shown.
     */
    suspend fun hasWeightReadPermissions(): Boolean

    suspend fun readiness(): HealthReadiness {
        val available = isAvailable()
        val granted = if (available) hasWritePermissions() else false
        return HealthReadiness(
            available = available,
            permissionsGranted = granted,
            serviceName = healthServiceName(),
            hint = availabilityHint(),
            weightReadPermissionsMissing = available && granted && !hasWeightReadPermissions(),
        )
    }
}

/**
 * ISP: permission prompts (may show UI on foreground only).
 */
interface HealthPermissionRequester {
    suspend fun requestPermissions()
}

/**
 * ISP: read-only surface for weight latest value (bidirectional sync).
 * Returns the latest sample regardless of sync window (sparse monthly weigh-ins).
 */
interface HealthWeightReader {
    /** Latest external weight, joined to nearby supported composition values (including self-written companions). */
    suspend fun readLatestWeight(): WeightMeasurement?

    /** Composition fields this platform can read and write for a weight sample. */
    fun supportedWeightCompositionFields(): Set<WeightCompositionField>
}

/**
 * One Health-side record to delete before a correction rewrite.
 * [candidateIds] holds every ID the record may have been written under;
 * platforms delete the ones they actually wrote (Android heart rate is
 * a 5-minute window record, iOS a per-sample record; sleep differs too).
 */
data class HealthRecordRef(
    val metric: String,
    val timestampSeconds: Long,
    val externalId: String,
    val candidateIds: List<String>,
)

/**
 * ISP: delete own Health records by external ID.
 *
 * Returns the refs whose deletion could not be confirmed, so callers
 * that finalize state on deletion (range-replacement retirement) can
 * keep those retryable instead of orphaning the Health copy. A record
 * that is already gone counts as confirmed: a missing record (user
 * deleted it in Health) must not block the replacement insert, which
 * upserts by the same ID anyway.
 */
interface HealthRecordDeleter {
    suspend fun deleteRecords(refs: List<HealthRecordRef>): List<HealthRecordRef>
}

/** Full platform health façade (writes + availability + permissions + weight reads). */
interface HealthStore :
    HealthSampleWriter,
    HealthRecordDeleter,
    HealthWeightReader,
    HealthAvailability,
    HealthPermissionRequester
