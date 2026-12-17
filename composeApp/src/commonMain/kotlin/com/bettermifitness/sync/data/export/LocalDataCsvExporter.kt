package com.bettermifitness.sync.data.export

import com.bettermifitness.sync.data.localstore.CloudRecordMapper
import com.bettermifitness.sync.data.localstore.LocalHealthRecord
import com.bettermifitness.sync.sync.MetricKeys

/**
 * Exports every record in the local store as one CSV file per
 * metric, packed into a single ZIP archive for the share sheet.
 *
 * Records are the signed-in account's only (the store query is
 * account-bound); nothing here touches the network. Timestamps are
 * ISO 8601 in UTC with the record's own timezone offset alongside.
 * Sibling records that were split for storage (weight composition,
 * blood pressure, temperature) are recombined into one row, and a
 * row is kept even when a sibling value is missing, so no synced
 * value is dropped. Metrics without a dedicated layout fall back
 * to a generic file instead of being skipped.
 */
object LocalDataCsvExporter {

    fun export(records: List<LocalHealthRecord>, generatedAtSeconds: Long): LocalExportBundle {
        val files = csvFiles(records, generatedAtSeconds)
        val zipBytes = ZipStoreWriter.zip(
            entries = files.map { it.name to it.content.encodeToByteArray() },
            modifiedAtSeconds = generatedAtSeconds,
        )
        return LocalExportBundle(
            fileName = "better-mi-fitness-sync-export-${compactUtc(generatedAtSeconds)}.zip",
            zipBytes = zipBytes,
            recordCount = records.size,
            fileNames = files.map { it.name },
        )
    }

    internal fun csvFiles(
        records: List<LocalHealthRecord>,
        generatedAtSeconds: Long,
    ): List<ExportFile> {
        val sorted = records.sortedWith(
            compareBy<LocalHealthRecord> { it.timestampSeconds }.thenBy { it.metric },
        )
        val byMetric = sorted.groupBy { it.metric }
        val files = mutableListOf<ExportFile?>()

        files += pointFile(byMetric, MetricKeys.HEART_RATE, "heart_rate.csv", "heart_rate_bpm")
        files += pointFile(
            byMetric, MetricKeys.RESTING_HEART_RATE,
            "resting_heart_rate.csv", "resting_heart_rate_bpm",
        )
        files += pointFile(byMetric, MetricKeys.SPO2, "spo2.csv", "spo2_percent")
        files += pointFile(byMetric, MetricKeys.HRV, "hrv.csv", "hrv_ms")
        files += pointFile(byMetric, MetricKeys.VO2_MAX, "vo2_max.csv", "vo2_max_ml_per_kg_min")
        files += intervalFile(byMetric, MetricKeys.STEPS, "steps.csv", "steps")
        files += intervalFile(byMetric, MetricKeys.DISTANCE, "distance.csv", "distance_meters")
        files += intervalFile(
            byMetric, MetricKeys.ACTIVE_CALORIES,
            "active_calories.csv", "active_calories_kcal",
        )
        files += sleepFiles(byMetric[MetricKeys.SLEEP].orEmpty())
        files += weightFile(sorted.filter { it.metric in WEIGHT_COLUMNS.keys })
        files += bloodPressureFile(sorted.filter { it.metric in BLOOD_PRESSURE_METRICS })
        files += temperatureFile(sorted.filter { it.metric in TEMPERATURE_METRICS })
        files += WorkoutCsvExport.files(byMetric[MetricKeys.WORKOUTS].orEmpty())
        files += genericFiles(byMetric)

        val present = files.filterNotNull()
        return listOf(readmeFile(present, records.size, generatedAtSeconds)) + present
    }

    private fun compactUtc(epochSeconds: Long): String =
        isoUtc(epochSeconds).replace("-", "").replace(":", "").ifEmpty { "export" }

    private fun readmeFile(
        files: List<ExportFile>,
        recordCount: Int,
        generatedAtSeconds: Long,
    ): ExportFile {
        val content = buildString {
            appendLine("Better Mi Fitness Sync local data export")
            appendLine("Generated: ${isoUtc(generatedAtSeconds)}")
            appendLine("Records: $recordCount")
            appendLine()
            appendLine("One CSV file per metric, with every record stored on this")
            appendLine("device for the signed-in account. Nothing was uploaded.")
            appendLine("Timestamps are ISO 8601 in UTC (the _utc columns);")
            appendLine("timezone_offset is the offset the record was recorded in.")
            appendLine("The source column is mi_cloud or direct_ble.")
            appendLine()
            appendLine("Files:")
            if (files.isEmpty()) {
                appendLine("- (no records)")
            } else {
                for (file in files) {
                    appendLine("- ${file.name} (${file.rowCount} rows)")
                }
            }
        }
        return ExportFile(name = "README.txt", content = content, rowCount = 0)
    }

    private fun pointFile(
        byMetric: Map<String, List<LocalHealthRecord>>,
        metric: String,
        fileName: String,
        valueColumn: String,
    ): ExportFile? {
        val records = byMetric[metric].orEmpty()
        if (records.isEmpty()) return null
        val csv = CsvBuilder(
            fileName,
            listOf("timestamp_utc", "timezone_offset", valueColumn, "source"),
        )
        for (record in records) {
            csv.row(
                isoUtc(record.timestampSeconds),
                timezoneOffset(record.timezoneQuarterHours),
                csvNumber(record.value),
                record.csvSource(),
            )
        }
        return csv.build()
    }

    private fun intervalFile(
        byMetric: Map<String, List<LocalHealthRecord>>,
        metric: String,
        fileName: String,
        valueColumn: String,
    ): ExportFile? {
        val records = byMetric[metric].orEmpty()
        if (records.isEmpty()) return null
        val csv = CsvBuilder(
            fileName,
            listOf(
                "start_time_utc", "end_time_utc", "timezone_offset", valueColumn,
                "workout_adjusted", "source",
            ),
        )
        for (record in records) {
            csv.row(
                isoUtc(record.timestampSeconds),
                isoUtc(record.endTimestampSeconds),
                timezoneOffset(record.timezoneQuarterHours),
                csvNumber(record.value),
                csvBoolean(record.flags and CloudRecordMapper.FLAG_WORKOUT_ADJUSTED != 0L),
                record.csvSource(),
            )
        }
        return csv.build()
    }

    private fun sleepFiles(records: List<LocalHealthRecord>): List<ExportFile> {
        if (records.isEmpty()) return emptyList()
        val sessions = records.map { record ->
            record to CloudRecordMapper.toSleepSessions(listOf(record)).singleOrNull()
        }
        val csv = CsvBuilder(
            "sleep.csv",
            listOf(
                "start_time_utc", "end_time_utc", "in_bed_start_time_utc",
                "in_bed_end_time_utc", "timezone_offset", "duration_minutes",
                "deep_minutes", "light_minutes", "rem_minutes", "awake_minutes",
                "avg_hrv_ms", "min_hrv_ms", "max_hrv_ms", "source",
            ),
        )
        for ((record, session) in sessions) {
            fun stageMinutes(code: Int): String {
                val stages = session?.stages?.filter { it.stage == code }.orEmpty()
                if (stages.isEmpty()) return ""
                val seconds = stages.sumOf { (it.endTime - it.startTime).coerceAtLeast(0L) }
                return csvNumber(seconds / 60.0)
            }
            val durationMinutes = session?.let { (it.endTime - it.startTime) / 60.0 }
                ?: record.value
            csv.row(
                isoUtc(record.timestampSeconds),
                isoUtc(record.endTimestampSeconds),
                isoUtc(session?.inBedStart),
                isoUtc(session?.inBedEnd),
                timezoneOffset(record.timezoneQuarterHours),
                csvNumber(durationMinutes),
                stageMinutes(STAGE_DEEP),
                stageMinutes(STAGE_LIGHT),
                stageMinutes(STAGE_REM),
                stageMinutes(STAGE_AWAKE),
                csvNumber(session?.avgHrvMs),
                csvNumber(session?.minHrvMs),
                csvNumber(session?.maxHrvMs),
                record.csvSource(),
            )
        }
        val files = mutableListOf(csv.build())
        if (sessions.any { (_, session) -> session?.stages?.isNotEmpty() == true }) {
            val stages = CsvBuilder(
                "sleep_stages.csv",
                listOf(
                    "sleep_start_time_utc", "start_time_utc", "end_time_utc",
                    "stage", "stage_code",
                ),
            )
            for ((record, session) in sessions) {
                for (stage in session?.stages.orEmpty()) {
                    stages.row(
                        isoUtc(record.timestampSeconds),
                        isoUtc(stage.startTime),
                        isoUtc(stage.endTime),
                        stageName(stage.stage),
                        csvNumber(stage.stage),
                    )
                }
            }
            files += stages.build()
        }
        return files
    }

    private fun stageName(code: Int): String = when (code) {
        STAGE_DEEP -> "deep"
        STAGE_LIGHT -> "light"
        STAGE_REM -> "rem"
        STAGE_AWAKE -> "awake"
        else -> "unknown"
    }

    private fun weightFile(records: List<LocalHealthRecord>): ExportFile? {
        if (records.isEmpty()) return null
        val columns = WEIGHT_COLUMNS.values.toList()
        val csv = CsvBuilder(
            "weight.csv",
            listOf("timestamp_utc", "timezone_offset") + columns + listOf("source"),
        )
        for ((timestamp, siblings) in records.groupBy { it.timestampSeconds }.entries.sortedBy { it.key }) {
            val byMetric = siblings.associateBy { it.metric }
            val cells = mutableListOf(
                isoUtc(timestamp),
                timezoneOffset(siblings.firstNotNullOfOrNull { it.timezoneQuarterHours }),
            )
            for (metric in WEIGHT_COLUMNS.keys) {
                cells += csvNumber(byMetric[metric]?.value)
            }
            cells += siblings.first().csvSource()
            csv.row(*cells.toTypedArray())
        }
        return csv.build()
    }

    private fun bloodPressureFile(records: List<LocalHealthRecord>): ExportFile? {
        if (records.isEmpty()) return null
        val csv = CsvBuilder(
            "blood_pressure.csv",
            listOf(
                "timestamp_utc", "timezone_offset", "systolic_mmhg",
                "diastolic_mmhg", "pulse_bpm", "source",
            ),
        )
        for ((timestamp, siblings) in records.groupBy { it.timestampSeconds }.entries.sortedBy { it.key }) {
            val byMetric = siblings.associateBy { it.metric }
            csv.row(
                isoUtc(timestamp),
                timezoneOffset(siblings.firstNotNullOfOrNull { it.timezoneQuarterHours }),
                csvNumber(byMetric[MetricKeys.BLOOD_PRESSURE_SYSTOLIC]?.value),
                csvNumber(byMetric[MetricKeys.BLOOD_PRESSURE_DIASTOLIC]?.value),
                csvNumber(byMetric[MetricKeys.BLOOD_PRESSURE_PULSE]?.value),
                siblings.first().csvSource(),
            )
        }
        return csv.build()
    }

    private fun temperatureFile(records: List<LocalHealthRecord>): ExportFile? {
        if (records.isEmpty()) return null
        val csv = CsvBuilder(
            "temperature.csv",
            listOf(
                "timestamp_utc", "timezone_offset", "body_temperature_celsius",
                "skin_temperature_celsius", "source",
            ),
        )
        for ((timestamp, siblings) in records.groupBy { it.timestampSeconds }.entries.sortedBy { it.key }) {
            val byMetric = siblings.associateBy { it.metric }
            csv.row(
                isoUtc(timestamp),
                timezoneOffset(siblings.firstNotNullOfOrNull { it.timezoneQuarterHours }),
                csvNumber(byMetric[MetricKeys.BODY_TEMPERATURE]?.value),
                csvNumber(byMetric[MetricKeys.SKIN_TEMPERATURE]?.value),
                siblings.first().csvSource(),
            )
        }
        return csv.build()
    }

    /** Metrics with no dedicated layout still export, never skipped. */
    private fun genericFiles(
        byMetric: Map<String, List<LocalHealthRecord>>,
    ): List<ExportFile> =
        byMetric.keys.filter { it !in HANDLED_METRICS }.sorted().map { metric ->
            val csv = CsvBuilder(
                "${metric.replace(Regex("[^A-Za-z0-9_]+"), "_")}.csv",
                listOf(
                    "timestamp_utc", "end_time_utc", "timezone_offset", "value", "source",
                ),
            )
            for (record in byMetric.getValue(metric)) {
                csv.row(
                    isoUtc(record.timestampSeconds),
                    isoUtc(record.endTimestampSeconds),
                    timezoneOffset(record.timezoneQuarterHours),
                    csvNumber(record.value),
                    record.csvSource(),
                )
            }
            csv.build()
        }

    // Mi sleep stage codes (see SleepStage).
    private const val STAGE_DEEP = 2
    private const val STAGE_LIGHT = 3
    private const val STAGE_REM = 4
    private const val STAGE_AWAKE = 5

    /** Weight-family store metric to its weight.csv column, in order. */
    private val WEIGHT_COLUMNS: Map<String, String> = linkedMapOf(
        MetricKeys.WEIGHT to "weight_kg",
        "body_fat_percent" to "body_fat_percent",
        "bmi" to "bmi",
        "lean_body_mass" to "lean_body_mass_kg",
        "body_water_mass" to "body_water_mass_kg",
        "body_water_percent" to "body_water_percent",
        "muscle_mass" to "muscle_mass_kg",
        "muscle_percent" to "muscle_percent",
        "bone_mass" to "bone_mass_kg",
        "basal_metabolism" to "basal_metabolism_kcal",
        "visceral_fat" to "visceral_fat",
        "protein_percent" to "protein_percent",
        "protein_mass" to "protein_mass_kg",
        "fat_mass" to "fat_mass_kg",
    )

    private val BLOOD_PRESSURE_METRICS = setOf(
        MetricKeys.BLOOD_PRESSURE_SYSTOLIC,
        MetricKeys.BLOOD_PRESSURE_DIASTOLIC,
        MetricKeys.BLOOD_PRESSURE_PULSE,
    )

    private val TEMPERATURE_METRICS = setOf(
        MetricKeys.BODY_TEMPERATURE,
        MetricKeys.SKIN_TEMPERATURE,
    )

    private val HANDLED_METRICS: Set<String> = setOf(
        MetricKeys.HEART_RATE,
        MetricKeys.RESTING_HEART_RATE,
        MetricKeys.SPO2,
        MetricKeys.HRV,
        MetricKeys.VO2_MAX,
        MetricKeys.STEPS,
        MetricKeys.DISTANCE,
        MetricKeys.ACTIVE_CALORIES,
        MetricKeys.SLEEP,
        MetricKeys.WORKOUTS,
    ) + WEIGHT_COLUMNS.keys + BLOOD_PRESSURE_METRICS + TEMPERATURE_METRICS
}
