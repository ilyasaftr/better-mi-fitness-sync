package com.bettermifitness.sync.health

import com.bettermifitness.sync.diagnostics.AppLog
import com.bettermifitness.sync.diagnostics.LogCategory
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.BodyTemperatureRecord
import androidx.health.connect.client.records.BodyWaterMassRecord
import androidx.health.connect.client.records.BoneMassRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.LeanBodyMassRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SkinTemperatureRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord as HcStepsRecord
import androidx.health.connect.client.records.Vo2MaxRecord
import kotlinx.coroutines.CancellationException
import androidx.health.connect.client.records.WeightRecord

/**
 * Health Connect deletion by clientRecordId, split out of
 * [HealthWriter]. Returns the refs whose deletion could not be
 * confirmed; see [HealthRecordDeleter] for the contract.
 */
internal class AndroidHealthRecordDeleter(
    private val client: HealthConnectClient,
) {
    /**
     * Delete by clientRecordId, returning refs whose deletion could
     * not be confirmed. Health Connect fails a whole delete
     * transaction when one ID does not exist, so chunk failures fall
     * back to per-ID deletes. Per the Health Connect API, deleting a
     * non-existing identifier surfaces as [android.os.RemoteException];
     * that record is already gone, which confirms deletion. Other
     * failures (permission, I/O, unavailable) stay unconfirmed.
     */
    suspend fun deleteRecords(
        refs: List<HealthRecordRef>,
    ): List<HealthRecordRef> {
        val byType = mutableMapOf<kotlin.reflect.KClass<out androidx.health.connect.client.records.Record>, MutableSet<String>>()
        for (ref in refs) {
            for ((type, id) in androidDeleteTargets(ref)) {
                byType.getOrPut(type) { mutableSetOf() } += id
            }
        }
        val failedIds = mutableSetOf<String>()
        for ((type, ids) in byType) {
            for (chunk in ids.chunked(500)) {
                try {
                    healthConnectCall {
                        client.deleteRecords(type, recordIdsList = emptyList(), clientRecordIdsList = chunk)
                    }
                } catch (e: HealthQuotaExceededException) {
                    // Never amplify a quota refusal into per-ID calls.
                    throw e
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    for (id in chunk) {
                        try {
                            healthConnectCall {
                                client.deleteRecords(
                                    type,
                                    recordIdsList = emptyList(),
                                    clientRecordIdsList = listOf(id),
                                )
                            }
                        } catch (e: HealthQuotaExceededException) {
                            throw e
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: android.os.RemoteException) {
                            // Health Connect reports a non-existing
                            // identifier as an IPC failure; the record
                            // is already gone, which confirms deletion.
                            AppLog.warn(LogCategory.HEALTH, "delete before rewrite: record already gone", e)
                        } catch (e: Exception) {
                            AppLog.warn(LogCategory.HEALTH, "could not delete record before rewrite", e)
                            failedIds += id
                        }
                    }
                }
            }
        }
        return refs.filter { ref ->
            androidDeleteTargets(ref).any { (_, id) -> id in failedIds }
        }
    }

    /** Health Connect record type + clientRecordId pairs for one ref. */
    private fun androidDeleteTargets(
        ref: HealthRecordRef,
    ): List<Pair<kotlin.reflect.KClass<out androidx.health.connect.client.records.Record>, String>> {
        // Android heart rate lives in 5-minute window records, not
        // per-sample records.
        if (ref.metric == "heart_rate") {
            val windowId = HealthRecordIds.heartRateWindow(
                HealthRecordIds.heartRateWindowStart(ref.timestampSeconds),
            )
            return listOf(HeartRateRecord::class to windowId)
        }
        return ref.candidateIds.mapNotNull { id ->
            val type = when {
                id.startsWith("mifit-rhr-") -> RestingHeartRateRecord::class
                // Sleep is one session record; in-bed/stage IDs are iOS-only.
                id.startsWith("mifit-sleep-inbed-") || id.startsWith("mifit-sleep-stage-") -> null
                id.startsWith("mifit-sleep-") -> SleepSessionRecord::class
                id.startsWith("mifit-steps-") -> HcStepsRecord::class
                id.startsWith("mifit-dist-") -> DistanceRecord::class
                id.startsWith("mifit-kcal-") -> ActiveCaloriesBurnedRecord::class
                id.startsWith("mifit-spo2-") -> OxygenSaturationRecord::class
                id.startsWith("mifit-weight-") -> WeightRecord::class
                id.startsWith("mifit-bodyfat-") -> BodyFatRecord::class
                id.startsWith("mifit-lean-mass-") -> LeanBodyMassRecord::class
                id.startsWith("mifit-water-mass-") -> BodyWaterMassRecord::class
                id.startsWith("mifit-bone-mass-") -> BoneMassRecord::class
                id.startsWith("mifit-basal-metabolic-rate-") -> BasalMetabolicRateRecord::class
                id.startsWith("mifit-workout-") -> ExerciseSessionRecord::class
                id.startsWith("mifit-bp-") -> BloodPressureRecord::class
                id.startsWith("mifit-bodytemp-") -> BodyTemperatureRecord::class
                id.startsWith("mifit-skintemp-") -> SkinTemperatureRecord::class
                id.startsWith("mifit-vo2max-") -> Vo2MaxRecord::class
                id.startsWith("mifit-hrv-") -> HeartRateVariabilityRmssdRecord::class
                // BMI and the remaining composition values have no
                // Health Connect record; nothing was written for them.
                else -> null
            }
            type?.let { it to id }
        }
    }

}
