package com.bettermifitness.sync.data.export

import com.bettermifitness.sync.data.api.WorkoutSession
import com.bettermifitness.sync.data.api.WorkoutTimedSample
import com.bettermifitness.sync.data.localstore.CloudRecordMapper
import com.bettermifitness.sync.data.localstore.LocalHealthRecord

/**
 * Workout CSV files: one summary row per workout, plus route points,
 * in-workout samples, and kilometer splits when the stored payload
 * carries them. Internal download keys and device ids are not
 * exported.
 */
internal object WorkoutCsvExport {

    fun files(records: List<LocalHealthRecord>): List<ExportFile> {
        if (records.isEmpty()) return emptyList()
        val sessions = records.map { record ->
            record to CloudRecordMapper.toWorkoutPayload(record)?.session
        }
        return listOfNotNull(
            summaryFile(sessions),
            routeFile(sessions),
            samplesFile(sessions),
            splitsFile(sessions),
        )
    }

    private fun summaryFile(
        sessions: List<Pair<LocalHealthRecord, WorkoutSession?>>,
    ): ExportFile {
        val csv = CsvBuilder(
            "workouts.csv",
            listOf(
                "start_time_utc", "end_time_utc", "timezone_offset", "activity_type",
                "duration_seconds", "distance_meters", "calories_kcal", "total_steps",
                "avg_heart_rate_bpm", "max_heart_rate_bpm", "min_heart_rate_bpm",
                "avg_pace_sec_per_km", "max_pace_sec_per_km", "min_pace_sec_per_km",
                "avg_cadence_spm", "max_cadence_spm", "max_speed_mps", "avg_stride_cm",
                "avg_power_watts", "max_power_watts", "avg_ground_contact_ms",
                "avg_vertical_oscillation_cm", "elevation_gain_meters",
                "elevation_loss_meters", "max_elevation_meters", "min_elevation_meters",
                "avg_elevation_meters", "hr_zone_warmup_seconds",
                "hr_zone_fat_burn_seconds", "hr_zone_aerobic_seconds",
                "hr_zone_anaerobic_seconds", "hr_zone_extreme_seconds", "train_effect",
                "train_load", "recover_minutes", "vo2_max_ml_per_kg_min", "source",
            ),
        )
        for ((record, session) in sessions) {
            csv.row(
                isoUtc(record.timestampSeconds),
                isoUtc(record.endTimestampSeconds),
                timezoneOffset(record.timezoneQuarterHours),
                csvText(session?.activityType),
                csvNumber(durationSeconds(record, session)),
                csvNumber(session?.distanceMeters),
                csvNumber(session?.caloriesKcal),
                csvNumber(session?.totalSteps),
                csvNumber(session?.avgHeartRateBpm),
                csvNumber(session?.maxHeartRateBpm),
                csvNumber(session?.minHeartRateBpm),
                csvNumber(session?.avgPaceSecPerKm),
                csvNumber(session?.maxPaceSecPerKm),
                csvNumber(session?.minPaceSecPerKm),
                csvNumber(session?.avgCadenceSpm),
                csvNumber(session?.maxCadenceSpm),
                csvNumber(session?.maxSpeedMps),
                csvNumber(session?.avgStrideCm),
                csvNumber(session?.avgPowerWatts),
                csvNumber(session?.maxPowerWatts),
                csvNumber(session?.avgGroundContactMs),
                csvNumber(session?.avgVerticalOscillationCm),
                csvNumber(session?.elevationGainM),
                csvNumber(session?.elevationLossM),
                csvNumber(session?.maxElevationM),
                csvNumber(session?.minElevationM),
                csvNumber(session?.avgElevationM),
                csvNumber(session?.hrZoneWarmupSec),
                csvNumber(session?.hrZoneFatBurnSec),
                csvNumber(session?.hrZoneAerobicSec),
                csvNumber(session?.hrZoneAnaerobicSec),
                csvNumber(session?.hrZoneExtremeSec),
                csvNumber(session?.trainEffect),
                csvNumber(session?.trainLoad),
                csvNumber(session?.recoverMinutes),
                csvNumber(session?.vo2Max),
                record.csvSource(),
            )
        }
        return csv.build()
    }

    private fun durationSeconds(record: LocalHealthRecord, session: WorkoutSession?): Long? {
        val end = session?.endTime ?: record.endTimestampSeconds ?: return null
        val start = session?.startTime ?: record.timestampSeconds
        return (end - start).takeIf { it >= 0L }
    }

    private fun routeFile(
        sessions: List<Pair<LocalHealthRecord, WorkoutSession?>>,
    ): ExportFile? {
        if (sessions.none { (_, session) -> session?.route?.isNotEmpty() == true }) return null
        val csv = CsvBuilder(
            "workout_route_points.csv",
            listOf(
                "workout_start_time_utc", "timestamp_utc", "latitude", "longitude",
                "altitude_meters", "horizontal_accuracy_meters",
            ),
        )
        for ((record, session) in sessions) {
            for (point in session?.route.orEmpty()) {
                csv.row(
                    isoUtc(record.timestampSeconds),
                    isoUtc(point.timeSec),
                    csvNumber(point.latitude),
                    csvNumber(point.longitude),
                    csvNumber(point.altitudeMeters),
                    csvNumber(point.horizontalAccuracyMeters),
                )
            }
        }
        return csv.build()
    }

    private fun samplesFile(
        sessions: List<Pair<LocalHealthRecord, WorkoutSession?>>,
    ): ExportFile? {
        val series: List<Triple<String, String, (WorkoutSession) -> List<WorkoutTimedSample>>> =
            listOf(
                Triple("heart_rate", "bpm") { it.heartRateSeries },
                Triple("pace", "sec_per_km") { it.paceSeries },
                Triple("cadence", "spm") { it.cadenceSeries },
                Triple("speed", "mps") { it.speedSeries },
                Triple("elevation", "meters") { it.elevationSeries },
                Triple("stride_length", "meters") { it.strideMetersSeries },
                Triple("power", "watts") { it.powerWattsSeries },
                Triple("ground_contact_time", "ms") { it.groundContactMsSeries },
                Triple("vertical_oscillation", "cm") { it.verticalOscillationCmSeries },
                Triple("recovery_heart_rate", "bpm") { it.recoverHeartRateSeries },
            )
        if (sessions.none { (_, session) ->
                session != null && series.any { (_, _, samples) -> samples(session).isNotEmpty() }
            }
        ) {
            return null
        }
        val csv = CsvBuilder(
            "workout_samples.csv",
            listOf("workout_start_time_utc", "timestamp_utc", "series", "value", "unit"),
        )
        for ((record, session) in sessions) {
            if (session == null) continue
            for ((name, unit, samples) in series) {
                for (sample in samples(session)) {
                    csv.row(
                        isoUtc(record.timestampSeconds),
                        isoUtc(sample.timeSec),
                        name,
                        csvNumber(sample.value),
                        unit,
                    )
                }
            }
        }
        return csv.build()
    }

    private fun splitsFile(
        sessions: List<Pair<LocalHealthRecord, WorkoutSession?>>,
    ): ExportFile? {
        if (sessions.none { (_, session) -> session?.kmSplits?.isNotEmpty() == true }) return null
        val csv = CsvBuilder(
            "workout_km_splits.csv",
            listOf("workout_start_time_utc", "kilometer", "timestamp_utc", "pace_sec_per_km"),
        )
        for ((record, session) in sessions) {
            for (split in session?.kmSplits.orEmpty()) {
                csv.row(
                    isoUtc(record.timestampSeconds),
                    csvNumber(split.kilometer),
                    isoUtc(split.timeSec),
                    csvNumber(split.paceSecPerKm),
                )
            }
        }
        return csv.build()
    }
}
