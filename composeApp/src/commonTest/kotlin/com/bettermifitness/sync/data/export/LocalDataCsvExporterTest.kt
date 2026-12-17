package com.bettermifitness.sync.data.export

import com.bettermifitness.sync.data.api.SleepSession
import com.bettermifitness.sync.data.api.SleepStage
import com.bettermifitness.sync.data.api.WorkoutKmSplit
import com.bettermifitness.sync.data.api.WorkoutRoutePoint
import com.bettermifitness.sync.data.api.WorkoutSession
import com.bettermifitness.sync.data.api.WorkoutTimedSample
import com.bettermifitness.sync.data.localstore.CloudRecordMapper
import com.bettermifitness.sync.data.localstore.LocalHealthRecord
import com.bettermifitness.sync.sync.SyncMethod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LocalDataCsvExporterTest {

    // 2023-11-14T22:13:20Z
    private val base = 1_700_000_000L
    private val generatedAt = 1_700_100_000L

    @Test
    fun pointAndIntervalMetrics_getHumanReadableCsvWithIsoTimestamps() {
        val files = filesByName(
            listOf(
                record("heart_rate", base, value = 72.0, tz = 28),
                record("resting_heart_rate", base, value = 55.0),
                record("spo2", base, value = 98.0),
                record("hrv", base, value = 42.5),
                record("vo2_max", base, value = 38.2),
                record("steps", base, end = base + 899, value = 1200.0),
                record("distance", base, end = base + 899, value = 850.5),
                record(
                    "active_calories", base, end = base + 899, value = 33.0,
                    flags = CloudRecordMapper.FLAG_WORKOUT_ADJUSTED,
                ),
            ),
        )

        assertEquals(
            "timestamp_utc,timezone_offset,heart_rate_bpm,source\r\n" +
                "2023-11-14T22:13:20Z,+07:00,72,mi_cloud\r\n",
            files.getValue("heart_rate.csv"),
        )
        assertTrue(files.getValue("resting_heart_rate.csv").contains("resting_heart_rate_bpm"))
        assertTrue(files.getValue("spo2.csv").contains(",98,mi_cloud"))
        assertTrue(files.getValue("hrv.csv").contains(",42.5,mi_cloud"))
        assertTrue(files.getValue("vo2_max.csv").contains("vo2_max_ml_per_kg_min"))
        assertEquals(
            "start_time_utc,end_time_utc,timezone_offset,steps,workout_adjusted,source\r\n" +
                "2023-11-14T22:13:20Z,2023-11-14T22:28:19Z,,1200,false,mi_cloud\r\n",
            files.getValue("steps.csv"),
        )
        assertTrue(files.getValue("distance.csv").contains("850.5,false"))
        assertTrue(files.getValue("active_calories.csv").contains("33,true"))
    }

    @Test
    fun siblingMetrics_recombineIntoOneRowAndKeepIncompleteRows() {
        val files = filesByName(
            listOf(
                record("weight", base, value = 70.5, tz = 28),
                record("body_fat_percent", base, value = 18.2),
                record("muscle_mass", base, value = 30.1),
                // Composition without a weight sibling is still exported.
                record("body_fat_percent", base + 3600, value = 18.0),
                record("blood_pressure_systolic", base, value = 120.0),
                record("blood_pressure_diastolic", base, value = 80.0),
                record("blood_pressure_pulse", base, value = 60.0),
                // Incomplete blood pressure row is kept, not dropped.
                record("blood_pressure_systolic", base + 3600, value = 118.0),
                record("body_temperature", base, value = 36.6),
                record("skin_temperature", base, value = 33.1),
            ),
        )

        val weightLines = files.getValue("weight.csv").trim().lines()
        assertEquals(3, weightLines.size)
        assertTrue(weightLines[0].startsWith("timestamp_utc,timezone_offset,weight_kg,body_fat_percent"))
        assertTrue(weightLines[1].startsWith("2023-11-14T22:13:20Z,+07:00,70.5,18.2"))
        assertTrue(weightLines[1].contains(",30.1,"))
        assertTrue(weightLines[2].contains(",,18,"))

        val bpLines = files.getValue("blood_pressure.csv").trim().lines()
        assertEquals(
            "timestamp_utc,timezone_offset,systolic_mmhg,diastolic_mmhg,pulse_bpm,source",
            bpLines[0],
        )
        assertTrue(bpLines[1].endsWith(",120,80,60,mi_cloud"))
        assertTrue(bpLines[2].endsWith(",118,,,mi_cloud"))

        assertTrue(files.getValue("temperature.csv").contains(",36.6,33.1,mi_cloud"))
    }

    @Test
    fun sleepAndWorkoutPayloads_exportSummaryStagesRouteAndSamples() {
        val sleep = SleepSession(
            startTime = base,
            endTime = base + 8 * 3600,
            inBedStart = base - 600,
            inBedEnd = base + 8 * 3600 + 300,
            stages = listOf(
                SleepStage(base, base + 3600, 2),
                SleepStage(base + 3600, base + 7200, 3),
                SleepStage(base + 7200, base + 9000, 4),
                SleepStage(base + 9000, base + 9600, 5),
            ),
            avgHrvMs = 45,
            tzIn15Min = 28,
        )
        val workout = WorkoutSession(
            startTime = base,
            endTime = base + 1800,
            activityType = "running",
            distanceMeters = 5000.0,
            caloriesKcal = 320.0,
            avgHeartRateBpm = 150,
            route = listOf(WorkoutRoutePoint(base + 60, -6.2, 106.8, 12.0, 5.0)),
            heartRateSeries = listOf(WorkoutTimedSample(base + 60, 140.0)),
            kmSplits = listOf(WorkoutKmSplit(1, base + 360, 360.0)),
            tzIn15Min = 28,
        )
        val files = filesByName(
            listOf(
                CloudRecordMapper.sleep(listOf(sleep), base, null, SyncMethod.MI_CLOUD).single(),
                CloudRecordMapper.workout(
                    workout, summaryFingerprint = 1L, complete = true,
                    observedAtSeconds = base, ingestRunId = null, source = SyncMethod.MI_CLOUD,
                )!!,
            ),
        )

        val sleepRow = files.getValue("sleep.csv").trim().lines()[1]
        assertTrue(sleepRow.contains(",480,60,60,30,10,45,"))
        val stageLines = files.getValue("sleep_stages.csv").trim().lines()
        assertEquals(5, stageLines.size)
        assertTrue(stageLines[1].endsWith(",deep,2"))
        assertTrue(stageLines[4].endsWith(",awake,5"))

        val workoutRow = files.getValue("workouts.csv").trim().lines()[1]
        assertTrue(workoutRow.contains(",running,1800,5000,320,"))
        assertTrue(workoutRow.contains(",150,"))
        assertTrue(files.getValue("workout_route_points.csv").contains(",-6.2,106.8,12,5"))
        assertTrue(
            files.getValue("workout_samples.csv")
                .contains(",heart_rate,140,bpm"),
        )
        assertTrue(files.getValue("workout_km_splits.csv").contains(",1,"))
    }

    @Test
    fun unreadablePayloadsAndUnknownMetrics_areNotDropped() {
        val files = filesByName(
            listOf(
                record("sleep", base, end = base + 3600, value = 60.0, payload = "not json"),
                record("workouts", base, end = base + 600, value = 600.0, payload = "{}"),
                record("future_metric", base, value = 1.5),
            ),
        )

        assertTrue(files.getValue("sleep.csv").contains(",60,"))
        assertFalse(files.containsKey("sleep_stages.csv"))
        assertTrue(files.getValue("workouts.csv").contains(",,600,"))
        assertTrue(files.getValue("future_metric.csv").contains(",1.5,mi_cloud"))
    }

    @Test
    fun csvEscaping_quotesCommasQuotesAndNewlinesAndGuardsFormulas() {
        assertEquals("plain", escapeCsvCell("plain"))
        assertEquals(""""a,b"""", escapeCsvCell("a,b"))
        assertEquals(""""a""b"""", escapeCsvCell("""a"b"""))
        assertEquals(""""a
b"""", escapeCsvCell("a\nb"))
        assertEquals("'=SUM(A1:A2)", csvText("=SUM(A1:A2)"))
        assertEquals("running", csvText("running"))

        val workout = WorkoutSession(
            startTime = base,
            endTime = base + 60,
            activityType = "=HYPERLINK(\"x\"),y",
        )
        val files = filesByName(
            listOf(
                CloudRecordMapper.workout(
                    workout, summaryFingerprint = 1L, complete = true,
                    observedAtSeconds = base, ingestRunId = null, source = SyncMethod.MI_CLOUD,
                )!!,
            ),
        )
        assertTrue(files.getValue("workouts.csv").contains(""""'=HYPERLINK(""x""),y""""))
    }

    @Test
    fun emptyStore_exportsReadmeOnlyArchive() {
        val bundle = LocalDataCsvExporter.export(emptyList(), generatedAt)

        assertEquals(0, bundle.recordCount)
        assertEquals(listOf("README.txt"), bundle.fileNames)
        assertTrue(bundle.fileName.startsWith("better-mi-fitness-sync-export-"))
        assertTrue(bundle.fileName.endsWith(".zip"))
        assertZipSignature(bundle.zipBytes)
    }

    @Test
    fun exportArchive_isAReadableZipWithPerMetricFiles() {
        val bundle = LocalDataCsvExporter.export(
            listOf(record("heart_rate", base, value = 72.0)),
            generatedAt,
        )

        assertEquals(1, bundle.recordCount)
        assertEquals(listOf("README.txt", "heart_rate.csv"), bundle.fileNames)
        assertZipSignature(bundle.zipBytes)
        val archiveText = bundle.zipBytes.decodeToString()
        assertTrue(archiveText.contains("README.txt"))
        assertTrue(archiveText.contains("heart_rate.csv"))
        assertTrue(archiveText.contains("2023-11-14T22:13:20Z"))
        // End of central directory record closes the archive.
        val end = bundle.zipBytes.copyOfRange(bundle.zipBytes.size - 22, bundle.zipBytes.size)
        assertEquals(0x50, end[0].toInt() and 0xFF)
        assertEquals(0x4B, end[1].toInt() and 0xFF)
        assertEquals(0x05, end[2].toInt() and 0xFF)
        assertEquals(0x06, end[3].toInt() and 0xFF)
    }

    @Test
    fun timestampsAndOffsets_formatIsoUtcAndSignedOffset() {
        assertEquals("2023-11-14T22:13:20Z", isoUtc(base))
        assertEquals("", isoUtc(null))
        assertEquals("", isoUtc(0L))
        assertEquals("+07:00", timezoneOffset(28))
        assertEquals("-05:30", timezoneOffset(-22))
        assertEquals("+00:00", timezoneOffset(0))
        assertEquals("", timezoneOffset(null))
        assertEquals("72", csvNumber(72.0))
        assertEquals("72.5", csvNumber(72.5))
        assertEquals("", csvNumber(Double.NaN))
        assertEquals("", csvNumber(null as Double?))
    }

    private fun assertZipSignature(bytes: ByteArray) {
        assertEquals(0x50, bytes[0].toInt() and 0xFF) // P
        assertEquals(0x4B, bytes[1].toInt() and 0xFF) // K
        assertEquals(0x03, bytes[2].toInt() and 0xFF)
        assertEquals(0x04, bytes[3].toInt() and 0xFF)
    }

    private fun filesByName(records: List<LocalHealthRecord>): Map<String, String> =
        LocalDataCsvExporter.csvFiles(records, generatedAt).associate { it.name to it.content }

    private fun record(
        metric: String,
        timestamp: Long,
        end: Long? = null,
        value: Double? = null,
        tz: Int? = null,
        payload: String = "",
        flags: Long = 0L,
    ): LocalHealthRecord = LocalHealthRecord(
        fingerprint = "$metric-$timestamp",
        metric = metric,
        timestampSeconds = timestamp,
        endTimestampSeconds = end,
        timezoneQuarterHours = tz,
        value = value,
        source = SyncMethod.MI_CLOUD,
        payloadJson = payload,
        observedAtSeconds = timestamp,
        flags = flags,
    )
}
