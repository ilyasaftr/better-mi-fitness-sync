package com.bettermifitness.sync.data.localstore

import com.bettermifitness.sync.health.HealthSampleWriter

/**
 * Maps one metric family batch from store records to the platform
 * health writer call (SRP: family dispatch only, split out of
 * [HealthDestinationWriter]).
 */
internal class HealthFamilyWriter(
    private val healthWriter: HealthSampleWriter,
) {
    suspend fun write(family: String, records: List<LocalHealthRecord>) {
        when (family) {
            CloudRecordMapper.METRIC_HEART_RATE ->
                healthWriter.writeHeartRate(CloudRecordMapper.toHeartRateSamples(records))
            CloudRecordMapper.METRIC_RESTING_HEART_RATE ->
                healthWriter.writeRestingHeartRate(CloudRecordMapper.toHeartRateSamples(records))
            CloudRecordMapper.METRIC_SLEEP ->
                healthWriter.writeSleep(CloudRecordMapper.toSleepSessions(records))
            CloudRecordMapper.METRIC_HRV ->
                healthWriter.writeHrv(CloudRecordMapper.toHrvSamples(records))
            CloudRecordMapper.METRIC_STEPS ->
                healthWriter.writeSteps(CloudRecordMapper.toStepsRecords(records))
            CloudRecordMapper.METRIC_DISTANCE ->
                healthWriter.writeDistance(CloudRecordMapper.toDistanceSamples(records))
            CloudRecordMapper.METRIC_ACTIVE_CALORIES ->
                healthWriter.writeActiveCalories(
                    CloudRecordMapper.toActiveCaloriesSamples(records),
                )
            CloudRecordMapper.METRIC_SPO2 ->
                healthWriter.writeSpO2(CloudRecordMapper.toSpO2Samples(records))
            CloudRecordMapper.METRIC_WEIGHT ->
                healthWriter.writeWeight(CloudRecordMapper.toWeightMeasurements(records))
            CloudRecordMapper.METRIC_BLOOD_PRESSURE ->
                healthWriter.writeBloodPressure(
                    CloudRecordMapper.toBloodPressureSamples(records),
                )
            CloudRecordMapper.METRIC_TEMPERATURE ->
                healthWriter.writeTemperature(CloudRecordMapper.toTemperatureSamples(records))
            CloudRecordMapper.METRIC_VO2_MAX ->
                healthWriter.writeVo2Max(CloudRecordMapper.toVo2MaxSamples(records))
            else -> throw IllegalArgumentException("Unknown metric family: $family")
        }
    }
}
