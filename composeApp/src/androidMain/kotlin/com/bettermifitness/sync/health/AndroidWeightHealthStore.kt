package com.bettermifitness.sync.health

import android.content.Context
import com.bettermifitness.sync.diagnostics.AppLog
import com.bettermifitness.sync.diagnostics.LogCategory
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.BodyWaterMassRecord
import androidx.health.connect.client.records.BoneMassRecord
import androidx.health.connect.client.records.LeanBodyMassRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Percentage
import androidx.health.connect.client.units.Power
import com.bettermifitness.sync.data.api.WeightMeasurement
import com.bettermifitness.sync.data.time.MiTimezone
import kotlinx.coroutines.CancellationException
import java.time.Instant

internal class AndroidWeightHealthStore(
    private val client: HealthConnectClient,
    private val context: Context,
) {
    suspend fun writeWeight(measurements: List<WeightMeasurement>) {
        val clean = HealthDataNormalizer.normalizeWeight(measurements)
        if (clean.isEmpty()) return

        insertChunked(
            clean.map { measurement ->
                val time = Instant.ofEpochSecond(measurement.timestamp)
                WeightRecord(
                    time = time,
                    zoneOffset = ZoneOffsetResolver.fromMiOrSystem(measurement.tzIn15Min, time),
                    weight = Mass.kilograms(measurement.weightKg),
                    metadata = Metadata.manualEntry(
                        clientRecordId = HealthRecordIds.weight(measurement.timestamp),
                        clientRecordVersion = HealthRecordIds.version(
                            measurement.timestamp,
                            measurement.weightKg,
                            measurement.tzIn15Min,
                        ),
                    ),
                )
            },
        )
        insertChunked(
            clean.mapNotNull { measurement ->
                val fat = measurement.bodyFatPercent ?: return@mapNotNull null
                val time = Instant.ofEpochSecond(measurement.timestamp)
                BodyFatRecord(
                    time = time,
                    zoneOffset = ZoneOffsetResolver.fromMiOrSystem(measurement.tzIn15Min, time),
                    percentage = Percentage(fat),
                    metadata = Metadata.manualEntry(
                        clientRecordId = HealthRecordIds.bodyFat(measurement.timestamp),
                        clientRecordVersion = HealthRecordIds.version(
                            measurement.timestamp,
                            fat,
                            measurement.tzIn15Min,
                        ),
                    ),
                )
            },
        )
        insertChunked(
            clean.mapNotNull { measurement ->
                val mass = measurement.leanBodyMassKg ?: return@mapNotNull null
                val time = Instant.ofEpochSecond(measurement.timestamp)
                LeanBodyMassRecord(
                    time = time,
                    zoneOffset = ZoneOffsetResolver.fromMiOrSystem(measurement.tzIn15Min, time),
                    mass = Mass.kilograms(mass),
                    metadata = Metadata.manualEntry(
                        clientRecordId = HealthRecordIds.leanBodyMass(measurement.timestamp),
                        clientRecordVersion = HealthRecordIds.version(
                            measurement.timestamp,
                            mass,
                            measurement.tzIn15Min,
                        ),
                    ),
                )
            },
        )
        insertChunked(
            clean.mapNotNull { measurement ->
                val mass = measurement.bodyWaterMassKg ?: return@mapNotNull null
                val time = Instant.ofEpochSecond(measurement.timestamp)
                BodyWaterMassRecord(
                    time = time,
                    zoneOffset = ZoneOffsetResolver.fromMiOrSystem(measurement.tzIn15Min, time),
                    mass = Mass.kilograms(mass),
                    metadata = Metadata.manualEntry(
                        clientRecordId = HealthRecordIds.bodyWaterMass(measurement.timestamp),
                        clientRecordVersion = HealthRecordIds.version(
                            measurement.timestamp,
                            mass,
                            measurement.tzIn15Min,
                        ),
                    ),
                )
            },
        )
        insertChunked(
            clean.mapNotNull { measurement ->
                val mass = measurement.boneMassKg ?: return@mapNotNull null
                val time = Instant.ofEpochSecond(measurement.timestamp)
                BoneMassRecord(
                    time = time,
                    zoneOffset = ZoneOffsetResolver.fromMiOrSystem(measurement.tzIn15Min, time),
                    mass = Mass.kilograms(mass),
                    metadata = Metadata.manualEntry(
                        clientRecordId = HealthRecordIds.boneMass(measurement.timestamp),
                        clientRecordVersion = HealthRecordIds.version(
                            measurement.timestamp,
                            mass,
                            measurement.tzIn15Min,
                        ),
                    ),
                )
            },
        )
        insertChunked(
            clean.mapNotNull { measurement ->
                val rate = measurement.basalMetabolismKcal ?: return@mapNotNull null
                val time = Instant.ofEpochSecond(measurement.timestamp)
                BasalMetabolicRateRecord(
                    time = time,
                    zoneOffset = ZoneOffsetResolver.fromMiOrSystem(measurement.tzIn15Min, time),
                    basalMetabolicRate = Power.kilocaloriesPerDay(rate),
                    metadata = Metadata.manualEntry(
                        clientRecordId = HealthRecordIds.basalMetabolicRate(measurement.timestamp),
                        clientRecordVersion = HealthRecordIds.version(
                            measurement.timestamp,
                            rate,
                            measurement.tzIn15Min,
                        ),
                    ),
                )
            },
        )
    }

    suspend fun readLatestWeight(): WeightMeasurement? {
        return try {
            var latest: WeightRecord? = null
            var pageToken: String? = null
            do {
                val response = healthConnectCall {
                    client.readRecords(
                        ReadRecordsRequest(
                            WeightRecord::class,
                            timeRangeFilter = TimeRangeFilter.between(Instant.EPOCH, Instant.now()),
                            pageToken = pageToken,
                        ),
                    )
                }
                for (record in response.records) {
                    if (isSelfWritten(record.metadata.clientRecordId, record.metadata.dataOrigin.packageName)) {
                        continue
                    }
                    if (latest == null || record.time.isAfter(latest.time)) latest = record
                }
                pageToken = response.pageToken
            } while (pageToken != null)

            val weight = latest ?: return null
            val timestamp = weight.time.epochSecond
            val weightKg = weight.weight.inKilograms
            if (weightKg !in 1.0..500.0) return null
            val bodyFat = WeightCompositionMatcher.nearest(
                timestamp,
                readWeightCompanions<BodyFatRecord>(weight.time).map { record ->
                    TimedHealthValue(
                        record.time.epochSecond,
                        record.percentage.value,
                        isSelfWritten(record.metadata.clientRecordId, record.metadata.dataOrigin.packageName),
                    )
                },
                includeSelfWritten = true,
            )
            val leanMass = WeightCompositionMatcher.nearest(
                timestamp,
                readWeightCompanions<LeanBodyMassRecord>(weight.time).map { record ->
                    TimedHealthValue(
                        record.time.epochSecond,
                        record.mass.inKilograms,
                        isSelfWritten(record.metadata.clientRecordId, record.metadata.dataOrigin.packageName),
                    )
                },
                includeSelfWritten = true,
            )
            val waterMass = WeightCompositionMatcher.nearest(
                timestamp,
                readWeightCompanions<BodyWaterMassRecord>(weight.time).map { record ->
                    TimedHealthValue(
                        record.time.epochSecond,
                        record.mass.inKilograms,
                        isSelfWritten(record.metadata.clientRecordId, record.metadata.dataOrigin.packageName),
                    )
                },
                includeSelfWritten = true,
            )
            val boneMass = WeightCompositionMatcher.nearest(
                timestamp,
                readWeightCompanions<BoneMassRecord>(weight.time).map { record ->
                    TimedHealthValue(
                        record.time.epochSecond,
                        record.mass.inKilograms,
                        isSelfWritten(record.metadata.clientRecordId, record.metadata.dataOrigin.packageName),
                    )
                },
                includeSelfWritten = true,
            )
            val basalMetabolism = WeightCompositionMatcher.nearest(
                timestamp,
                readWeightCompanions<BasalMetabolicRateRecord>(weight.time).map { record ->
                    TimedHealthValue(
                        record.time.epochSecond,
                        record.basalMetabolicRate.inKilocaloriesPerDay,
                        isSelfWritten(record.metadata.clientRecordId, record.metadata.dataOrigin.packageName),
                    )
                },
                includeSelfWritten = true,
            )

            HealthDataNormalizer.normalizeWeight(
                listOf(
                    WeightMeasurement(
                        timestamp = timestamp,
                        weightKg = weightKg,
                        bodyFatPercent = bodyFat,
                        leanBodyMassKg = leanMass,
                        bodyWaterMassKg = waterMass,
                        bodyWaterPercent = waterMass?.let { it / weightKg * 100.0 },
                        boneMassKg = boneMass,
                        basalMetabolismKcal = basalMetabolism,
                        tzIn15Min = zoneOffsetToMiUnits(weight.zoneOffset),
                    ),
                ),
            ).firstOrNull()
        } catch (e: HealthQuotaExceededException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend inline fun <reified T : Record> readWeightCompanions(time: Instant): List<T> {
        val records = mutableListOf<T>()
        var pageToken: String? = null
        try {
            do {
                val response = healthConnectCall {
                    client.readRecords(
                        ReadRecordsRequest(
                            T::class,
                            timeRangeFilter = TimeRangeFilter.between(
                                time.minusSeconds(WeightCompositionMatcher.WINDOW_SECONDS),
                                time.plusSeconds(WeightCompositionMatcher.WINDOW_SECONDS),
                            ),
                            pageToken = pageToken,
                        ),
                    )
                }
                records += response.records
                pageToken = response.pageToken
            } while (pageToken != null)
        } catch (e: HealthQuotaExceededException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A missing companion permission must not hide the weight
            // sample, but it must not be silent either: without this
            // log, "no body composition" and "no read permission" look
            // identical when diagnosing a weight-only sync.
            AppLog.warn(LogCategory.HEALTH, "could not read weight companions for ${T::class.simpleName}", e)
        }
        return records
    }

    private fun isSelfWritten(clientRecordId: String?, packageName: String?): Boolean =
        clientRecordId?.startsWith("mifit-") == true || packageName == context.packageName

    private fun zoneOffsetToMiUnits(zoneOffset: java.time.ZoneOffset?): Int? {
        if (zoneOffset == null) return null
        val seconds = zoneOffset.totalSeconds
        if (seconds !in MiTimezone.MIN_OFFSET_SECONDS..MiTimezone.MAX_OFFSET_SECONDS) return null
        return seconds / (15 * 60)
    }

    private suspend fun insertChunked(records: List<Record>) {
        if (records.isEmpty()) return
        records.chunked(HEALTH_WRITE_CHUNK_SIZE).forEach { chunk ->
            healthConnectCall { client.insertRecords(chunk) }
        }
    }

    private companion object {
        const val HEALTH_WRITE_CHUNK_SIZE = 300
    }
}
