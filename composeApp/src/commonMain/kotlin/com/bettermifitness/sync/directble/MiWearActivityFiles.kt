package com.bettermifitness.sync.directble

import com.bettermifitness.sync.i18n.L10n
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.time.Instant

@Serializable
internal enum class MiWearActivityFileKind(val label: String) {
    DAILY_DETAILS("daily-details"),
    DAILY_SUMMARY("daily-summary"),
    SLEEP_DETAILS("sleep-details"),
    SLEEP_STAGES("sleep-stages"),
    MANUAL_SAMPLES("manual-samples"),
    WORKOUT_SUMMARY("workout-summary"),
    WORKOUT_DETAILS("workout-details"),
    WORKOUT_GPS("workout-gps"),
    UNKNOWN("unknown"),
}

@Serializable
internal data class MiWearActivityFileId(
    val timestampSeconds: Long,
    val timezoneQuarterHours: Int,
    val version: Int,
    val type: Int,
    val subtype: Int,
    val detailType: Int,
) {
    val kind: MiWearActivityFileKind
        get() = when {
            type == TYPE_ACTIVITY && subtype == SUBTYPE_DAILY && detailType == DETAIL_SUMMARY ->
                MiWearActivityFileKind.DAILY_SUMMARY
            type == TYPE_ACTIVITY && subtype == SUBTYPE_DAILY && detailType == DETAIL_DETAILS ->
                MiWearActivityFileKind.DAILY_DETAILS
            type == TYPE_ACTIVITY && subtype == SUBTYPE_SLEEP ->
                MiWearActivityFileKind.SLEEP_DETAILS
            type == TYPE_ACTIVITY && subtype == SUBTYPE_SLEEP_STAGES && detailType == DETAIL_DETAILS ->
                MiWearActivityFileKind.SLEEP_STAGES
            type == TYPE_ACTIVITY && subtype == SUBTYPE_MANUAL && detailType == DETAIL_DETAILS ->
                MiWearActivityFileKind.MANUAL_SAMPLES
            type == TYPE_SPORTS && detailType == DETAIL_SUMMARY ->
                MiWearActivityFileKind.WORKOUT_SUMMARY
            type == TYPE_SPORTS && detailType == DETAIL_DETAILS ->
                MiWearActivityFileKind.WORKOUT_DETAILS
            type == TYPE_SPORTS && detailType == DETAIL_GPS ->
                MiWearActivityFileKind.WORKOUT_GPS
            else -> MiWearActivityFileKind.UNKNOWN
        }

    val fetchRank: Int
        get() = when (detailType) {
            DETAIL_SUMMARY -> 0
            DETAIL_DETAILS -> 1
            DETAIL_GPS -> 2
            else -> 3
        }

    fun encode(): ByteArray {
        val flags = ((type and 1) shl 7) or ((subtype and 0x1f) shl 2) or (detailType and 3)
        return byteArrayOf(
            timestampSeconds.toByte(),
            (timestampSeconds ushr 8).toByte(),
            (timestampSeconds ushr 16).toByte(),
            (timestampSeconds ushr 24).toByte(),
            timezoneQuarterHours.toByte(),
            version.toByte(),
            flags.toByte(),
        )
    }

    fun isPlaceholder(): Boolean = timestampSeconds == 0L && version == 0

    companion object {
        const val TYPE_ACTIVITY = 0
        const val TYPE_SPORTS = 1
        const val SUBTYPE_DAILY = 0
        const val SUBTYPE_SLEEP_STAGES = 3
        const val SUBTYPE_MANUAL = 6
        const val SUBTYPE_SLEEP = 8
        const val DETAIL_DETAILS = 0
        const val DETAIL_SUMMARY = 1
        const val DETAIL_GPS = 2

        fun decode(bytes: ByteArray): MiWearActivityFileId? {
            if (bytes.size != FILE_ID_BYTES) return null
            val flags = bytes[6].toInt() and 0xff
            return MiWearActivityFileId(
                timestampSeconds = readUInt32Le(bytes, 0),
                timezoneQuarterHours = bytes[4].toInt(),
                version = bytes[5].toInt() and 0xff,
                type = flags ushr 7,
                subtype = (flags and 0x7f) ushr 2,
                detailType = flags and 0x03,
            )
        }
    }
}

internal sealed class MiWearActivityChunkResult {
    data class Progress(val chunkNumber: Int, val totalChunks: Int, val bytesReceived: Int) :
        MiWearActivityChunkResult()

    data class Complete(val bytes: ByteArray, val totalChunks: Int) : MiWearActivityChunkResult()

    data class Failure(val code: String) : MiWearActivityChunkResult()
}

internal class MiWearActivityChunkAssembler(
    private val maxFileBytes: Int = DEFAULT_MAX_FILE_BYTES,
) {
    private var expectedTotal: Int? = null
    private var nextChunkNumber = 1
    private var buffer = ByteArray(INITIAL_BUFFER_BYTES)
    private var size = 0

    fun reset() {
        buffer.fill(0)
        size = 0
        expectedTotal = null
        nextChunkNumber = 1
    }

    fun append(packet: ByteArray): MiWearActivityChunkResult {
        if (packet.size < CHUNK_HEADER_BYTES) return fail("activity_chunk_header_short")

        val total = readUInt16Le(packet, 0)
        val number = readUInt16Le(packet, 2)
        if (total !in 1..MAX_CHUNKS || number !in 1..total) {
            return fail("activity_chunk_number_invalid")
        }

        if (expectedTotal == null) {
            if (number != 1) return fail("activity_chunk_first_missing")
            expectedTotal = total
        }
        if (expectedTotal != total) return fail("activity_chunk_total_changed")
        if (number != nextChunkNumber) return fail("activity_chunk_out_of_order")

        val payloadLength = packet.size - CHUNK_HEADER_BYTES
        if (size + payloadLength > maxFileBytes) return fail("activity_file_too_large")
        appendPayload(packet, CHUNK_HEADER_BYTES, payloadLength)
        nextChunkNumber++

        if (number == total) {
            val complete = buffer.copyOf(size)
            reset()
            return MiWearActivityChunkResult.Complete(complete, total)
        }
        return MiWearActivityChunkResult.Progress(number, total, size)
    }

    private fun appendPayload(packet: ByteArray, offset: Int, length: Int) {
        val required = size + length
        if (required > buffer.size) {
            var capacity = buffer.size
            while (capacity < required) capacity = minOf(capacity * 2, maxFileBytes)
            val expanded = buffer.copyOf(capacity)
            buffer.fill(0)
            buffer = expanded
        }
        packet.copyInto(buffer, destinationOffset = size, startIndex = offset, endIndex = offset + length)
        size = required
    }

    private fun fail(code: String): MiWearActivityChunkResult.Failure {
        reset()
        return MiWearActivityChunkResult.Failure(code)
    }

    private companion object {
        const val CHUNK_HEADER_BYTES = 4
        const val MAX_CHUNKS = 16_384
        const val DEFAULT_MAX_FILE_BYTES = 4 * 1024 * 1024
        const val INITIAL_BUFFER_BYTES = 1024
    }
}

@Serializable
internal data class MiWearTimedValue<T>(
    val timestampSeconds: Long,
    val value: T,
)

@Serializable
internal data class MiWearSleepSummary(
    val startSeconds: Long,
    val endSeconds: Long,
    val totalSleepMinutes: Int,
    val deepMinutes: Int,
    val lightMinutes: Int,
    val remMinutes: Int,
    val awakeMinutes: Int,
    val stageRecords: Int,
    val stages: List<MiWearSleepStage> = emptyList(),
)

@Serializable
internal data class MiWearSleepStage(
    val startSeconds: Long,
    val endSeconds: Long,
    val stage: Int,
)

@Serializable
internal data class MiWearDailySummary(
    val steps: Int? = null,
    val activeCaloriesKcal: Int? = null,
    val restingHeartRateBpm: Int? = null,
    val minimumHeartRateBpm: Int? = null,
    val minimumHeartRateTimestamp: Long? = null,
    val maximumHeartRateBpm: Int? = null,
    val maximumHeartRateTimestamp: Long? = null,
    val averageHeartRateBpm: Int? = null,
    val averageStress: Int? = null,
    val maximumStress: Int? = null,
    val minimumStress: Int? = null,
    val totalCaloriesKcal: Int? = null,
    val maximumSpo2: Int? = null,
    val maximumSpo2Timestamp: Long? = null,
    val minimumSpo2: Int? = null,
    val minimumSpo2Timestamp: Long? = null,
    val averageSpo2: Int? = null,
)

@Serializable
internal data class MiWearWorkoutSummary(
    val startSeconds: Long,
    val endSeconds: Long,
    val activityType: String,
    val distanceMeters: Double? = null,
    val activeCaloriesKcal: Double? = null,
    val totalCaloriesKcal: Double? = null,
    val averageHeartRateBpm: Int? = null,
    val maximumHeartRateBpm: Int? = null,
    val minimumHeartRateBpm: Int? = null,
    val totalSteps: Int? = null,
    val averagePaceSecondsPerKm: Double? = null,
    val maximumPaceSecondsPerKm: Double? = null,
    val minimumPaceSecondsPerKm: Double? = null,
    val averageSpeedMetersPerSecond: Double? = null,
    val maximumSpeedMetersPerSecond: Double? = null,
    val averageCadenceSpm: Int? = null,
    val maximumCadenceSpm: Int? = null,
    val timezoneQuarterHours: Int,
    val averageTrainingEffect: Double? = null,
    val anaerobicTrainingEffect: Double? = null,
    val vo2Max: Double? = null,
    val recoveryHours: Int? = null,
    val trainingLoad: Double? = null,
    val zoneExtremeSeconds: Int? = null,
    val zoneAnaerobicSeconds: Int? = null,
    val zoneAerobicSeconds: Int? = null,
    val zoneFatBurnSeconds: Int? = null,
    val zoneWarmUpSeconds: Int? = null,
)

@Serializable
internal data class MiWearActivityFileRecords(
    val fileId: MiWearActivityFileId,
    val recordCount: Int,
    val minuteSamples: List<MiWearMinuteSample> = emptyList(),
    val dailySteps: MiWearTimedValue<Int>? = null,
    val dailySummary: MiWearDailySummary? = null,
    val summaryFieldKeys: List<String> = emptyList(),
    val recordWidthCounts: Map<Int, Int> = emptyMap(),
    val heartRates: List<MiWearTimedValue<Int>> = emptyList(),
    val spo2Values: List<MiWearTimedValue<Int>> = emptyList(),
    val stressValues: List<MiWearTimedValue<Int>> = emptyList(),
    val temperatureValues: List<MiWearTimedValue<Double>> = emptyList(),
    val sleep: MiWearSleepSummary? = null,
    val workout: MiWearWorkoutSummary? = null,
    val warningCode: String? = null,
)

@Serializable
internal data class MiWearMinuteSample(
    val timestampSeconds: Long,
    val steps: Int?,
    val activeCaloriesKcal: Int?,
    val distanceMeters: Int?,
    val heartRate: Int?,
    val spo2: Int?,
    val stress: Int?,
    val activityLevel: Int? = null,
    val activityType: Int? = null,
)

internal data class MiWearActivityPreview(
    val listedFileCount: Int,
    val selectedFileCount: Int,
    val downloadedFileCount: Int,
    val fileCounts: Map<String, Int>,
    val recordCounts: Map<String, Int>,
    val latestSteps: MiWearTimedValue<Int>?,
    val dailyStepsTotal: MiWearTimedValue<Int>?,
    val latestRestingHeartRate: MiWearTimedValue<Int>?,
    val dailyActiveCalories: MiWearTimedValue<Int>?,
    val dailyTotalCalories: MiWearTimedValue<Int>?,
    val latestHeartRate: MiWearTimedValue<Int>?,
    val latestSpo2: MiWearTimedValue<Int>?,
    val latestStress: MiWearTimedValue<Int>?,
    val latestSleep: MiWearSleepSummary?,
    val nonzeroStepMinuteCount: Int,
    val nonzeroStepMinuteSum: Int,
    val distanceMinuteCount: Int,
    val distanceMeters: Int,
    val activeCaloriesMinuteCount: Int,
    val activeCaloriesKcal: Int,
    val workoutCount: Int,
    val minimumHeartRate: Int?,
    val maximumHeartRate: Int?,
    val activityLevelCounts: Map<Int, Int>,
    val activityTypeCounts: Map<Int, Int>,
    val summaryFieldKeys: List<String>,
    val warnings: List<String>,
    val parsedFiles: List<MiWearActivityFileRecords>,
    val missingFileKinds: List<String>,
) {
    fun acknowledgementCandidates(nowEpochSeconds: Long = Clock.System.now().epochSeconds): List<MiWearActivityFileId> =
        MiWearActivityFileAcknowledger.eligibleFiles(parsedFiles, nowEpochSeconds)

    fun displayLines(): List<String> = buildList {
        add(
            L10n.textFmt(
                L10n.settingsDirectActivityFiles,
                listedFileCount,
                selectedFileCount,
                downloadedFileCount,
            ),
        )
        val fileTypes = fileCounts.entries.sortedBy { it.key }.joinToString { entry ->
            "${entry.key}=${entry.value}"
        }.ifBlank { L10n.text(L10n.settingsDirectNone) }
        add(L10n.textFmt(L10n.settingsDirectActivityFileTypes, fileTypes))
        val parsedRecords = recordCounts.entries.sortedBy { it.key }.joinToString { entry ->
            "${entry.key}=${entry.value}"
        }.ifBlank { L10n.text(L10n.settingsDirectNone) }
        add(L10n.textFmt(L10n.settingsDirectActivityRecordCounts, parsedRecords))
        val unavailable = L10n.text(L10n.settingsDirectUnavailable)
        add(
            latestSteps?.let {
                L10n.textFmt(
                    L10n.settingsDirectLatestSteps,
                    "${it.value} at ${formatActivityTimestamp(it.timestampSeconds)}",
                )
            } ?: L10n.textFmt(L10n.settingsDirectLatestSteps, unavailable),
        )
        add(
            dailyStepsTotal?.let {
                L10n.textFmt(
                    L10n.settingsDirectDailySteps,
                    "${it.value} at ${formatActivityTimestamp(it.timestampSeconds)}",
                )
            } ?: L10n.textFmt(L10n.settingsDirectDailySteps, unavailable),
        )
        add(
            latestHeartRate?.let {
                L10n.textFmt(
                    L10n.settingsDirectLatestHeartRate,
                    "${it.value} bpm at ${formatActivityTimestamp(it.timestampSeconds)}",
                )
            } ?: L10n.textFmt(L10n.settingsDirectLatestHeartRate, unavailable),
        )
        add(
            latestRestingHeartRate?.let {
                L10n.textFmt(
                    L10n.settingsDirectLatestRestingHeartRate,
                    "${it.value} bpm at ${formatActivityTimestamp(it.timestampSeconds)}",
                )
            } ?: L10n.textFmt(L10n.settingsDirectLatestRestingHeartRate, unavailable),
        )
        add(
            L10n.textFmt(
                L10n.settingsDirectDailyActiveCalories,
                dailyActiveCalories?.let { "${it.value} kcal" } ?: unavailable,
            ),
        )
        add(
            L10n.textFmt(
                L10n.settingsDirectActivityTotals,
                distanceMeters,
                activeCaloriesKcal,
                workoutCount,
            ),
        )
        add(
            latestSpo2?.let {
                L10n.textFmt(
                    L10n.settingsDirectLatestSpo2,
                    "${it.value}% at ${formatActivityTimestamp(it.timestampSeconds)}",
                )
            } ?: L10n.textFmt(L10n.settingsDirectLatestSpo2, unavailable),
        )
        add(
            latestStress?.let {
                L10n.textFmt(
                    L10n.settingsDirectLatestStress,
                    "${it.value} at ${formatActivityTimestamp(it.timestampSeconds)}",
                )
            } ?: L10n.textFmt(L10n.settingsDirectLatestStress, unavailable),
        )
        add(
            latestSleep?.let {
                val details = "${it.totalSleepMinutes} min, deep=${it.deepMinutes} light=${it.lightMinutes} " +
                    "rem=${it.remMinutes} awake=${it.awakeMinutes}; " +
                    "${formatActivityTimestamp(it.startSeconds)}..${formatActivityTimestamp(it.endSeconds)}"
                L10n.textFmt(L10n.settingsDirectLatestSleep, details)
            } ?: L10n.textFmt(L10n.settingsDirectLatestSleep, unavailable),
        )
        warnings.forEach { add(L10n.textFmt(L10n.settingsDirectActivityWarning, it)) }
    }

    fun diagnosticLines(): List<String> = buildList {
        add(
            "activity aggregate nonzero-step-minutes=$nonzeroStepMinuteCount " +
                "step-sum=$nonzeroStepMinuteSum",
        )
        add(
            "activity aggregate distance-minute-records=$distanceMinuteCount sum-meters=$distanceMeters " +
                "active-calorie-minute-records=$activeCaloriesMinuteCount sum-kcal=$activeCaloriesKcal",
        )
        add(
            "activity aggregate daily-active-calories=${dailyActiveCalories.asDiagnosticValue()} " +
                "daily-total-calories=${dailyTotalCalories.asDiagnosticValue()}",
        )
        add("activity aggregate workout-summaries=$workoutCount")
        add(
            "activity aggregate heart-rate min=${minimumHeartRate ?: "none"} " +
                "max=${maximumHeartRate ?: "none"} latest-nonzero=${latestHeartRate.asDiagnosticValue()}",
        )
        add("activity aggregate spo2 latest-nonzero=${latestSpo2.asDiagnosticValue()}")
        add("activity aggregate stress latest-nonzero=${latestStress.asDiagnosticValue()}")
        val resting = latestRestingHeartRate.asDiagnosticValue()
        add("activity aggregate resting-heart-rate=$resting")
        val sleepStages = latestSleep?.let {
            "deep=${it.deepMinutes} light=${it.lightMinutes} rem=${it.remMinutes} awake=${it.awakeMinutes}"
        } ?: "none"
        add("activity aggregate sleep-stage-minutes $sleepStages")
        add("activity details activity-level-counts=${activityLevelCounts.asDiagnosticCounts()}")
        add("activity details activity-type-counts=${activityTypeCounts.asDiagnosticCounts()}")
        add("activity summary field-keys=${summaryFieldKeys.joinToString().ifBlank { "none" }}")
        add(
            "activity history missing-kinds=${missingFileKinds.ifEmpty { listOf("none") }.joinToString()} " +
                "cause=not-returned-by-today-or-past-list;may-be-not-generated-or-previously-acked;app-file-ack=not-sent",
        )
        add(
            "activity history caveat=mi-fitness-subtype-5-ack-deletes-file;this-app-never-sends-subtype-5;" +
                "previously-acked-files-not-restorable-via-ble;close-mi-fitness-before-fetch",
        )
        add("activity history lookback-days=${MiWearActivityFileSelection.LOOKBACK_DAYS}")
        add("activity history ack-policy=never-by-default;opt-in-only-after-complete-health-write")
        add("activity sync mode=manual-or-opt-in-background;os-scheduling-is-opportunistic")
        add(
            "activity health mapping stress=parsed-but-no-standard-health-record-type;" +
                "workout-summary=parsed;workout-details-and-gps=not-parsed",
        )
    }
}

private fun MiWearTimedValue<Int>?.asDiagnosticValue(): String =
    this?.let { "${it.value}@${formatActivityTimestamp(it.timestampSeconds)}" } ?: "none"

private fun Int?.maxWithNull(other: Int?): Int? = when {
    this == null -> other
    other == null -> this
    else -> maxOf(this, other)
}

private fun Map<Int, Int>.asDiagnosticCounts(): String =
    entries.sortedBy { it.key }.joinToString { "${it.key}:${it.value}" }.ifBlank { "none" }

internal object MiWearActivityFileSelection {
    internal val supportedKinds = setOf(
        MiWearActivityFileKind.DAILY_DETAILS,
        MiWearActivityFileKind.DAILY_SUMMARY,
        MiWearActivityFileKind.SLEEP_DETAILS,
        MiWearActivityFileKind.SLEEP_STAGES,
        MiWearActivityFileKind.MANUAL_SAMPLES,
        MiWearActivityFileKind.WORKOUT_SUMMARY,
    )

    const val LOOKBACK_DAYS = 7

    fun select(
        today: List<MiWearActivityFileId>,
        past: List<MiWearActivityFileId>,
        nowEpochSeconds: Long = Clock.System.now().epochSeconds,
        lookbackDays: Int = LOOKBACK_DAYS,
    ): List<MiWearActivityFileId> {
        require(lookbackDays in 1..MAX_LOOKBACK_DAYS)
        val oldestIncluded = nowEpochSeconds - lookbackDays * SECONDS_PER_DAY
        return (today + past).asSequence()
            .distinct()
            .filter { it.kind in supportedKinds }
            .filter { it.timestampSeconds >= oldestIncluded }
            .sortedWith(
                compareBy<MiWearActivityFileId> { it.timestampSeconds }
                .thenBy { it.timezoneQuarterHours }
                .thenBy { it.type }
                .thenBy { it.subtype }
                .thenBy { it.fetchRank }
                .thenBy { it.version },
            )
            .toList()
            .takeLast(MAX_SELECTED_FILES)
    }

    private const val SECONDS_PER_DAY = 86_400L
    private const val MAX_LOOKBACK_DAYS = 30
    const val MAX_SELECTED_FILES = 64
}

internal object MiWearActivityFileAcknowledger {
    const val MIN_SETTLED_AGE_SECONDS = 36 * 60 * 60L

    fun eligibleFiles(
        records: List<MiWearActivityFileRecords>,
        nowEpochSeconds: Long,
    ): List<MiWearActivityFileId> {
        val oldestSettledTimestamp = nowEpochSeconds - MIN_SETTLED_AGE_SECONDS
        return records.asSequence()
            .filter { it.warningCode == null }
            .map { it.fileId }
            .filter { it.kind != MiWearActivityFileKind.UNKNOWN }
            .filter { it.timestampSeconds <= oldestSettledTimestamp }
            .distinct()
            .toList()
    }
}

internal class MiWearActivityPreviewBuilder(
    allFileIds: List<MiWearActivityFileId>,
    selectedFileIds: List<MiWearActivityFileId>,
) {
    private val fileCounts = allFileIds
        .groupingBy { it.kind.label }
        .eachCount()
        .toMutableMap()
    private val recordCounts = mutableMapOf<String, Int>()
    private val warnings = linkedMapOf<String, Int>()
    private val selectedIds = selectedFileIds.distinct()
    private var downloadedFileCount = 0
    private var latestSummarySteps: MiWearTimedValue<Int>? = null
    private var latestMinuteSteps: MiWearTimedValue<Int>? = null
    private var latestRestingHeartRate: MiWearTimedValue<Int>? = null
    private var latestDailyActiveCalories: MiWearTimedValue<Int>? = null
    private var latestDailyTotalCalories: MiWearTimedValue<Int>? = null
    private var latestHeartRate: MiWearTimedValue<Int>? = null
    private var latestSpo2: MiWearTimedValue<Int>? = null
    private var latestStress: MiWearTimedValue<Int>? = null
    private var latestSleep: MiWearSleepSummary? = null
    private var minimumHeartRate: Int? = null
    private var maximumHeartRate: Int? = null
    private val summaryFieldKeys = mutableSetOf<String>()
    private val downloadedIds = mutableSetOf<MiWearActivityFileId>()
    private val parsedFiles = mutableListOf<MiWearActivityFileRecords>()
    private val minuteSamplesByTimestamp = linkedMapOf<Long, MiWearMinuteSample>()

    fun hasFile(fileId: MiWearActivityFileId): Boolean = fileId in downloadedIds

    fun addFile(records: MiWearActivityFileRecords): Boolean {
        if (!downloadedIds.add(records.fileId)) return false
        downloadedFileCount++
        parsedFiles += records
        records.recordCount.takeIf { it > 0 }?.let { count ->
            recordCounts.increment(records.fileId.kind.label, count)
        }
        records.dailySteps?.let { steps ->
            if (latestSummarySteps == null ||
                steps.timestampSeconds >= (latestSummarySteps?.timestampSeconds ?: 0L)
            ) {
                latestSummarySteps = steps
            }
        }
        records.dailySummary?.restingHeartRateBpm?.let { value ->
            val reading = MiWearTimedValue(records.fileId.timestampSeconds, value)
            if (latestRestingHeartRate == null ||
                reading.timestampSeconds >= (latestRestingHeartRate?.timestampSeconds ?: 0L)
            ) {
                latestRestingHeartRate = reading
            }
        }
        records.dailySummary?.activeCaloriesKcal?.let { value ->
            latestDailyActiveCalories = MiWearTimedValue(records.fileId.timestampSeconds, value)
        }
        records.dailySummary?.totalCaloriesKcal?.let { value ->
            latestDailyTotalCalories = MiWearTimedValue(records.fileId.timestampSeconds, value)
        }
        records.dailySummary?.minimumHeartRateBpm?.let { value ->
            minimumHeartRate = minimumHeartRate?.let { minOf(it, value) } ?: value
        }
        records.dailySummary?.maximumHeartRateBpm?.let { value ->
            maximumHeartRate = maximumHeartRate?.let { maxOf(it, value) } ?: value
        }
        summaryFieldKeys.addAll(records.summaryFieldKeys)
        records.minuteSamples.forEach { sample ->
            val existing = minuteSamplesByTimestamp[sample.timestampSeconds]
            minuteSamplesByTimestamp[sample.timestampSeconds] =
                existing?.let { mergeMinuteSample(it, sample) } ?: sample
            sample.steps?.let { steps ->
                val value = MiWearTimedValue(sample.timestampSeconds, steps)
                if (latestMinuteSteps == null ||
                    value.timestampSeconds >= (latestMinuteSteps?.timestampSeconds ?: 0L)
                ) {
                    latestMinuteSteps = value
                }
            }
        }
        records.heartRates.forEach { record ->
            minimumHeartRate = minimumHeartRate?.let { minOf(it, record.value) } ?: record.value
            maximumHeartRate = maximumHeartRate?.let { maxOf(it, record.value) } ?: record.value
            if (latestHeartRate == null ||
                record.timestampSeconds >= (latestHeartRate?.timestampSeconds ?: 0L)
            ) {
                latestHeartRate = record
            }
        }
        records.spo2Values.forEach { record ->
            if (latestSpo2 == null || record.timestampSeconds >= (latestSpo2?.timestampSeconds ?: 0L)) {
                latestSpo2 = record
            }
        }
        records.stressValues.forEach { record ->
            if (latestStress == null || record.timestampSeconds >= (latestStress?.timestampSeconds ?: 0L)) {
                latestStress = record
            }
        }
        records.sleep?.let { sleep ->
            latestSleep = latestSleep?.let { current ->
                when {
                    sleep.startSeconds > current.startSeconds -> sleep
                    sleep.startSeconds < current.startSeconds -> current
                    else -> mergeSleepSummary(current, sleep)
                }
            } ?: sleep
            recordCounts.increment("sleep-stage", sleep.stageRecords)
        }
        recordCounts.increment("heart-rate", records.heartRates.size)
        recordCounts.increment("spo2", records.spo2Values.size)
        recordCounts.increment("stress", records.stressValues.size)
        recordCounts.increment("temperature", records.temperatureValues.size)
        records.warningCode?.let(::addWarning)
        return true
    }

    fun addFailure(fileId: MiWearActivityFileId, code: String) {
        addWarning("${fileId.kind.label}:$code")
    }

    fun build(): MiWearActivityPreview {
        val minuteSamples = minuteSamplesByTimestamp.values
        val nonzeroSteps = minuteSamples.mapNotNull { it.steps?.takeIf { steps -> steps > 0 } }
        val distanceSamples = minuteSamples.mapNotNull { it.distanceMeters?.takeIf { meters -> meters > 0 } }
        val calorieSamples = minuteSamples.mapNotNull { it.activeCaloriesKcal?.takeIf { kcal -> kcal > 0 } }
        val workoutCount = parsedFiles.count { it.workout != null }
        val counts = recordCounts.toMutableMap().apply {
            if (nonzeroSteps.isNotEmpty()) this["steps"] = nonzeroSteps.size
            if (distanceSamples.isNotEmpty()) this["distance"] = distanceSamples.size
            if (calorieSamples.isNotEmpty()) this["active-calories"] = calorieSamples.size
            if (workoutCount > 0) this["workout"] = workoutCount
        }
        val activityLevels = minuteSamples.mapNotNull { it.activityLevel }.groupingBy { it }.eachCount()
        val activityTypes = minuteSamples.mapNotNull { it.activityType }.groupingBy { it }.eachCount()
        val distanceSum = distanceSamples.sumOf { it.toLong() }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val calorieSum = calorieSamples.sumOf { it.toLong() }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return MiWearActivityPreview(
            listedFileCount = fileCounts.values.sum(),
            selectedFileCount = selectedIds.size,
            downloadedFileCount = downloadedFileCount,
            fileCounts = fileCounts.toMap(),
            recordCounts = counts.entries.sortedBy { it.key }.associate { it.key to it.value },
            latestSteps = latestMinuteSteps ?: latestSummarySteps,
            dailyStepsTotal = latestSummarySteps,
            latestRestingHeartRate = latestRestingHeartRate,
            dailyActiveCalories = latestDailyActiveCalories,
            dailyTotalCalories = latestDailyTotalCalories,
            latestHeartRate = latestHeartRate,
            latestSpo2 = latestSpo2,
            latestStress = latestStress,
            latestSleep = latestSleep,
            nonzeroStepMinuteCount = nonzeroSteps.size,
            nonzeroStepMinuteSum = nonzeroSteps.sum(),
            distanceMinuteCount = distanceSamples.size,
            distanceMeters = distanceSum,
            activeCaloriesMinuteCount = calorieSamples.size,
            activeCaloriesKcal = calorieSum,
            workoutCount = workoutCount,
            minimumHeartRate = minimumHeartRate,
            maximumHeartRate = maximumHeartRate,
            activityLevelCounts = activityLevels,
            activityTypeCounts = activityTypes,
            summaryFieldKeys = summaryFieldKeys.sorted(),
            warnings = warnings.map { (code, count) -> if (count == 1) code else "$code x$count" },
            parsedFiles = parsedFiles.toList(),
            missingFileKinds = MiWearActivityFileSelection.supportedKinds
                .map { it.label }
                .filter { it !in fileCounts },
        )
    }

    private fun mergeMinuteSample(
        current: MiWearMinuteSample,
        incoming: MiWearMinuteSample,
    ): MiWearMinuteSample = current.copy(
        steps = current.steps.maxWithNull(incoming.steps),
        activeCaloriesKcal = current.activeCaloriesKcal.maxWithNull(incoming.activeCaloriesKcal),
        distanceMeters = current.distanceMeters.maxWithNull(incoming.distanceMeters),
        heartRate = incoming.heartRate ?: current.heartRate,
        spo2 = incoming.spo2 ?: current.spo2,
        stress = incoming.stress ?: current.stress,
        activityLevel = incoming.activityLevel ?: current.activityLevel,
        activityType = incoming.activityType ?: current.activityType,
    )

    private fun mergeSleepSummary(
        current: MiWearSleepSummary,
        incoming: MiWearSleepSummary,
    ): MiWearSleepSummary {
        val preferred = if (incoming.stages.size > current.stages.size) incoming else current
        val stages = linkedMapOf<Pair<Long, Int>, MiWearSleepStage>()
        (current.stages + incoming.stages).forEach { stage ->
            val key = stage.startSeconds to stage.stage
            val existing = stages[key]
            if (existing == null || stage.endSeconds > existing.endSeconds) stages[key] = stage
        }
        return preferred.copy(
            startSeconds = minOf(current.startSeconds, incoming.startSeconds),
            endSeconds = maxOf(current.endSeconds, incoming.endSeconds),
            stageRecords = maxOf(current.stageRecords, incoming.stageRecords),
            stages = stages.values.sortedBy { it.startSeconds },
        )
    }

    private fun addWarning(code: String) {
        warnings[code] = (warnings[code] ?: 0) + 1
    }
}



private const val UINT16_BYTES = 2
private const val SECONDS_PER_MINUTE = 60L
private const val MIN_HEART_RATE = 20
private const val MAX_HEART_RATE = 250
private const val MIN_SPO2 = 50
private const val MAX_SPO2 = 100
private const val MIN_STRESS = 1
private const val MAX_STRESS = 100
private const val INVALID_STRESS_VALUE = 255
private const val BITS_PER_BYTE = 8
private const val MIN_PLAUSIBLE_TIMESTAMP = 946_684_800L
private const val MAX_PLAUSIBLE_TIMESTAMP = 4_102_444_800L

internal object MiWearActivityFileCodec {
    fun crc32(bytes: ByteArray, length: Int = bytes.size): Long {
        require(length in 0..bytes.size)
        var crc = 0xffff_ffffL
        for (index in 0 until length) {
            crc = crc xor (bytes[index].toLong() and 0xffL)
            repeat(CRC32_BITS) {
                crc = if ((crc and 1L) != 0L) {
                    (crc ushr 1) xor CRC32_REFLECTED_POLYNOMIAL
                } else {
                    crc ushr 1
                }
            }
        }
        return crc xor 0xffff_ffffL
    }

    fun hasValidCrc(bytes: ByteArray): Boolean {
        if (bytes.size < MIN_ACTIVITY_FILE_BYTES) return false
        val storedCrc = readUInt32Le(bytes, bytes.size - CRC32_BYTES)
        return crc32(bytes, bytes.size - CRC32_BYTES) == storedCrc
    }

    fun verify(bytes: ByteArray, expectedId: MiWearActivityFileId? = null): MiWearActivityFileRecords? {
        if (bytes.size < MIN_ACTIVITY_FILE_BYTES) return null
        val id = MiWearActivityFileId.decode(bytes.copyOfRange(0, FILE_ID_BYTES)) ?: return null
        if (!hasValidCrc(bytes)) return null
        if (!isPlausibleTimestamp(id.timestampSeconds)) {
            return MiWearActivityFileRecords(id, 0, warningCode = "activity_file_timestamp_invalid")
        }
        if (
            id.kind == MiWearActivityFileKind.MANUAL_SAMPLES &&
            id.version == MiWearManualActivityFileParser.VERSION_1 &&
            bytes[FILE_ID_BYTES].toInt() != 0
        ) {
            return MiWearActivityFileRecords(id, 0, warningCode = "manual_samples_v1_padding_nonzero")
        }
        var records = parseVerified(bytes, id)
        val warnings = buildList {
            records.warningCode?.let(::add)
            if (expectedId != null && id != expectedId) add("activity_file_id_mismatch")
            if (bytes[FILE_ID_BYTES].toInt() != 0) add("activity_file_padding_nonzero")
        }
        if (warnings.isNotEmpty()) records = records.copy(warningCode = warnings.joinToString(","))
        return records
    }

    private fun parseVerified(bytes: ByteArray, id: MiWearActivityFileId): MiWearActivityFileRecords {
        val dataEnd = bytes.size - CRC32_BYTES
        return when (id.kind) {
            MiWearActivityFileKind.DAILY_SUMMARY -> MiWearDailyActivityFileParser.parseSummary(bytes, dataEnd, id)
            MiWearActivityFileKind.DAILY_DETAILS -> MiWearDailyActivityFileParser.parseDetails(bytes, dataEnd, id)
            MiWearActivityFileKind.SLEEP_DETAILS -> MiWearSleepActivityFileParser.parseDetails(bytes, dataEnd, id)
            MiWearActivityFileKind.SLEEP_STAGES -> MiWearSleepActivityFileParser.parseStages(bytes, dataEnd, id)
            MiWearActivityFileKind.MANUAL_SAMPLES -> MiWearManualActivityFileParser.parse(bytes, dataEnd, id)
            MiWearActivityFileKind.WORKOUT_SUMMARY -> parseWorkoutSummary(bytes, dataEnd, id)
            else -> MiWearActivityFileRecords(id, recordCount = 0, warningCode = "unsupported_file_type")
        }
    }

    private fun parseWorkoutSummary(
        bytes: ByteArray,
        dataEnd: Int,
        id: MiWearActivityFileId,
    ): MiWearActivityFileRecords {
        return try {
            val workout = MiWearWorkoutSummaryParser.parse(bytes, dataEnd, id)
                ?: return MiWearActivityFileRecords(id, 0, warningCode = "unsupported_workout_summary_layout")
            MiWearActivityFileRecords(
                fileId = id,
                recordCount = 1,
                workout = workout,
                warningCode = if (
                    !isPlausibleTimestamp(workout.startSeconds) ||
                    !isPlausibleTimestamp(workout.endSeconds) ||
                    workout.endSeconds <= workout.startSeconds
                ) {
                    "workout_summary_time_invalid"
                } else {
                    null
                },
            )
        } catch (_: MiWearWorkoutSummaryParser.WorkoutParseFailure) {
            MiWearActivityFileRecords(id, 0, warningCode = "workout_summary_truncated")
        }
    }
    private const val CRC32_BITS = 8
    private const val CRC32_REFLECTED_POLYNOMIAL = 0xedb8_8320L
    private const val CRC32_BYTES = 4
    private const val MIN_ACTIVITY_FILE_BYTES = FILE_ID_BYTES + 1 + CRC32_BYTES
}

/**
 * Versioned daily-details and daily-summary layouts are based on Freeband's public format notes and
 * cross-checked against Gadgetbridge behavior; only synthetic files cover unobserved versions.
 */
internal object MiWearDailyActivityFileParser {
    fun parseSummary(
        bytes: ByteArray,
        dataEnd: Int,
        id: MiWearActivityFileId,
    ): MiWearActivityFileRecords {
        val headerSize = when (id.version) {
            3, 4 -> 3
            5 -> 4
            else -> return MiWearActivityFileRecords(id, 0, warningCode = "unsupported_daily_summary_version")
        }
        val headerOffset = FILE_ID_BYTES + 1
        val valueOffset = headerOffset + headerSize
        if (dataEnd < valueOffset) {
            return MiWearActivityFileRecords(id, 0, warningCode = "daily_summary_truncated")
        }
        val summaryFieldCount = if (id.version == 5) DAILY_SUMMARY_V5_FIELDS else DAILY_SUMMARY_BASE_FIELDS
        val summaryFieldKeys = (0 until summaryFieldCount)
            .filter { isSummaryFieldPresent(bytes, headerOffset, headerSize, it) }
            .map { DAILY_SUMMARY_FIELD_KEYS[it] }
        val cursor = ActivityCursor(bytes, valueOffset, dataEnd)
        val rawSlots = mutableMapOf<Int, Long>()
        var slotIndex = 0
        var warningCode: String? = null
        while (slotIndex < summaryFieldCount) {
            val slotSize = DAILY_SUMMARY_SLOT_BYTES[slotIndex]
            if (cursor.remaining < slotSize) {
                if (id.version == 5 && slotIndex >= DAILY_SUMMARY_BASE_FIELDS && cursor.remaining == 0) break
                warningCode = "daily_summary_truncated"
                break
            }
            val raw = cursor.readUnsigned(slotSize * BITS_PER_BYTE)
            if (raw == null) {
                warningCode = "daily_summary_truncated"
                break
            }
            if (isSummaryFieldPresent(bytes, headerOffset, headerSize, slotIndex)) {
                rawSlots[slotIndex] = raw
            }
            slotIndex++
        }
        val steps = rawSlots[SUMMARY_STEPS_FIELD]
            ?.takeIf { it <= MAX_PLAUSIBLE_DAILY_STEPS }
            ?.toInt()
        if (rawSlots[SUMMARY_STEPS_FIELD] != null && steps == null) {
            warningCode = "daily_summary_steps_implausible"
        }
        val value = { slot: Int -> rawSlots[slot]?.toInt() }
        val timestamp = { slot: Int ->
            rawSlots[slot]?.takeIf(::isPlausibleTimestamp)
        }
        val summary = MiWearDailySummary(
            steps = steps,
            activeCaloriesKcal = value(1),
            restingHeartRateBpm = value(3)?.takeIf { it in MIN_HEART_RATE..MAX_HEART_RATE },
            maximumHeartRateBpm = value(4)?.takeIf { it in MIN_HEART_RATE..MAX_HEART_RATE },
            maximumHeartRateTimestamp = timestamp(5),
            minimumHeartRateBpm = value(6)?.takeIf { it in MIN_HEART_RATE..MAX_HEART_RATE },
            minimumHeartRateTimestamp = timestamp(7),
            averageHeartRateBpm = value(8)?.takeIf { it in MIN_HEART_RATE..MAX_HEART_RATE },
            averageStress = value(9)?.takeIf { it in MIN_STRESS..MAX_STRESS },
            maximumStress = value(10)?.takeIf { it in MIN_STRESS..MAX_STRESS },
            minimumStress = value(11)?.takeIf { it in MIN_STRESS..MAX_STRESS },
            totalCaloriesKcal = value(13),
            maximumSpo2 = value(16)?.takeIf { it in MIN_SPO2..MAX_SPO2 },
            maximumSpo2Timestamp = timestamp(17),
            minimumSpo2 = value(18)?.takeIf { it in MIN_SPO2..MAX_SPO2 },
            minimumSpo2Timestamp = timestamp(19),
            averageSpo2 = value(20)?.takeIf { it in MIN_SPO2..MAX_SPO2 },
        )
        val summaryHeartRates = buildList {
            summary.minimumHeartRateBpm?.let { bpm ->
                summary.minimumHeartRateTimestamp?.let { add(MiWearTimedValue(it, bpm)) }
            }
            summary.maximumHeartRateBpm?.let { bpm ->
                summary.maximumHeartRateTimestamp?.let { add(MiWearTimedValue(it, bpm)) }
            }
        }
        val summarySpo2 = buildList {
            summary.minimumSpo2?.let { percentage ->
                summary.minimumSpo2Timestamp?.let { add(MiWearTimedValue(it, percentage)) }
            }
            summary.maximumSpo2?.let { percentage ->
                summary.maximumSpo2Timestamp?.let { add(MiWearTimedValue(it, percentage)) }
            }
        }
        return MiWearActivityFileRecords(
            fileId = id,
            recordCount = if (summaryFieldKeys.isNotEmpty()) 1 else 0,
            dailySteps = steps?.let { MiWearTimedValue(id.timestampSeconds, it) },
            dailySummary = summary,
            summaryFieldKeys = summaryFieldKeys,
            heartRates = summaryHeartRates,
            spo2Values = summarySpo2,
            warningCode = warningCode ?: if (steps == null) "daily_summary_steps_absent" else null,
        )
    }

    fun parseDetails(
        bytes: ByteArray,
        dataEnd: Int,
        id: MiWearActivityFileId,
    ): MiWearActivityFileRecords {
        val headerSize = when (id.version) {
            1, 2 -> 4
            3 -> 5
            4 -> 6
            else -> return MiWearActivityFileRecords(id, 0, warningCode = "unsupported_daily_details_version")
        }
        val headerOffset = FILE_ID_BYTES + 1
        val valuesOffset = headerOffset + headerSize
        if (dataEnd < valuesOffset) {
            return MiWearActivityFileRecords(id, 0, warningCode = "daily_details_header_truncated")
        }
        val groups = IntArray(headerSize * 2) { index ->
            val headerByte = bytes[headerOffset + (index / 2)].toInt() and 0xff
            if (index % 2 == 0) headerByte ushr 4 else headerByte and 0x0f
        }
        val cursor = ActivityCursor(bytes, valuesOffset, dataEnd)
        val samples = mutableListOf<MiWearMinuteSample>()
        val recordWidthCounts = mutableMapOf<Int, Int>()
        fun parsedRecords(warningCode: String? = null) = MiWearActivityFileRecords(
            fileId = id,
            recordCount = samples.size,
            minuteSamples = samples.toList(),
            recordWidthCounts = recordWidthCounts.toMap(),
            heartRates = samples.mapNotNull { sample ->
                sample.heartRate?.let { MiWearTimedValue(sample.timestampSeconds, it) }
            },
            spo2Values = samples.mapNotNull { sample ->
                sample.spo2?.let { MiWearTimedValue(sample.timestampSeconds, it) }
            },
            stressValues = samples.mapNotNull { sample ->
                sample.stress?.let { MiWearTimedValue(sample.timestampSeconds, it) }
            },
            warningCode = warningCode,
        )
        try {
            while (cursor.remaining > 0 && samples.size < MAX_MINUTE_RECORDS) {
                val start = cursor.position
                var groupIndex = 0
                var extraByte = false

                fun readGroup(width: Int): PackedGroup? {
                    val flags = groups.getOrNull(groupIndex++) ?: return null
                    if ((flags and GROUP_PRESENT) == 0) return null
                    val value = cursor.readUnsigned(width) ?: throw ActivityParseFailure(
                        "daily_details_record_truncated",
                    )
                    return PackedGroup(value.toInt(), width, flags)
                }

                val group0 = readGroup(16)
                val steps = group0?.takeIf { it.isFieldValid(2) }?.extract(2, 14)
                if (group0?.isFieldValid(1) == true) extraByte = group0.extract(1, 1) == 1
                val calorieGroup = readGroup(8)
                val activeCalories = calorieGroup
                    ?.takeIf { it.isFieldValid(1) }
                    ?.extract(2, 6)
                val activityGroup = readGroup(8)
                val activityLevel = activityGroup
                    ?.takeIf { it.isFieldValid(0) }
                    ?.extract(0, 3)
                val activityType = activityGroup
                    ?.takeIf { it.isFieldValid(1) }
                    ?.extract(3, 5)
                val distanceGroup = readGroup(16)
                val distance = distanceGroup
                    ?.takeIf { it.isFieldValid(0) }
                    ?.extract(0, 16)
                val heartRate = readGroup(8)?.takeIf { it.isFieldValid(0) }?.extract(0, 8)
                readGroup(8)
                readGroup(16)

                var spo2: Int? = null
                var stress: Int? = null
                if (id.version >= 3) {
                    spo2 = readGroup(8)?.takeIf { it.isFieldValid(0) }?.extract(0, 8)
                    stress = readGroup(8)?.takeIf { it.isFieldValid(0) }?.extract(0, 8)
                        ?.takeUnless { it == INVALID_STRESS_VALUE }
                }
                if (extraByte) cursor.readUnsigned(8) ?: throw ActivityParseFailure("daily_details_extra_truncated")
                if (id.version >= 4) {
                    readGroup(16)
                    readGroup(16)
                }

                if (cursor.position == start) throw ActivityParseFailure("daily_details_record_empty")
                if (steps != null && steps > MAX_PLAUSIBLE_STEPS_PER_MINUTE) {
                    throw ActivityParseFailure("daily_details_steps_implausible")
                }
                val timestamp = id.timestampSeconds + samples.size * SECONDS_PER_MINUTE
                if (!isPlausibleTimestamp(timestamp)) {
                    throw ActivityParseFailure("daily_details_timestamp_invalid")
                }
                samples += MiWearMinuteSample(
                    timestampSeconds = timestamp,
                    steps = steps,
                    activeCaloriesKcal = activeCalories,
                    distanceMeters = distance,
                    heartRate = heartRate?.takeIf { it in MIN_HEART_RATE..MAX_HEART_RATE },
                    spo2 = spo2?.takeIf { it in MIN_SPO2..MAX_SPO2 },
                    stress = stress?.takeIf { it in MIN_STRESS..MAX_STRESS },
                    activityLevel = activityLevel,
                    activityType = activityType,
                )
                val recordWidth = cursor.position - start
                recordWidthCounts[recordWidth] = (recordWidthCounts[recordWidth] ?: 0) + 1
            }
        } catch (failure: ActivityParseFailure) {
            return parsedRecords(failure.code)
        }
        if (cursor.remaining > 0) {
            return parsedRecords("daily_details_record_limit")
        }
        return parsedRecords()
    }
    private fun isSummaryFieldPresent(
        bytes: ByteArray,
        headerOffset: Int,
        headerSize: Int,
        fieldIndex: Int,
    ): Boolean {
        val byteIndex = fieldIndex / BITS_PER_BYTE
        if (byteIndex >= headerSize) return false
        val bit = 7 - fieldIndex % BITS_PER_BYTE
        return (bytes[headerOffset + byteIndex].toInt() and (1 shl bit)) != 0
    }
    private data class PackedGroup(
        val value: Int,
        val width: Int,
        val flags: Int,
    ) {
        fun isFieldValid(index: Int): Boolean = flags and (1 shl (2 - index)) != 0

        fun extract(index: Int, bits: Int): Int {
            val shift = width - index - bits
            if (shift < 0) return 0
            return (value ushr shift) and ((1 shl bits) - 1)
        }
    }
    private const val SUMMARY_STEPS_FIELD = 0
    private const val DAILY_SUMMARY_BASE_FIELDS = 21
    private const val DAILY_SUMMARY_V5_FIELDS = 32
    private val DAILY_SUMMARY_SLOT_BYTES = intArrayOf(
        4, 2, 1, 1, 1, 4, 1, 4, 1, 1, 1, 1, 3, 2, 2, 1,
        1, 4, 1, 4, 1, 2, 2, 1, 1, 1, 1, 2, 1, 1, 2, 2,
    )
    private const val GROUP_PRESENT = 0x08
    private const val MAX_MINUTE_RECORDS = 2_000
    private const val MAX_PLAUSIBLE_STEPS_PER_MINUTE = 1_000
    private const val MAX_PLAUSIBLE_DAILY_STEPS = 100_000
    private val DAILY_SUMMARY_FIELD_KEYS = listOf(
        "steps",
        "active-calories",
        "reserved-2",
        "heart-rate-resting",
        "heart-rate-max",
        "heart-rate-max-timestamp",
        "heart-rate-min",
        "heart-rate-min-timestamp",
        "heart-rate-average",
        "stress-average",
        "stress-max",
        "stress-min",
        "standing-hours",
        "calories",
        "recovery-hours",
        "reserved-15",
        "spo2-max",
        "spo2-max-timestamp",
        "spo2-min",
        "spo2-min-timestamp",
        "spo2-average",
        "training-load-day",
        "training-load-week",
        "training-load-level",
        "vitality-increase-light",
        "vitality-increase-moderate",
        "vitality-increase-high",
        "vitality-current",
        "reserved-28",
        "reserved-29",
        "reserved-30",
        "reserved-31",
    )
}

/**
 * Keeps sleep-details (0x08) and sleep-stage files (0x03) on separate parsers. Band 10 v6 layouts
 * are fixture-tested but have not been observed from the maintainer's current device capture.
 */
internal object MiWearSleepActivityFileParser {
    fun parseDetails(
        bytes: ByteArray,
        dataEnd: Int,
        id: MiWearActivityFileId,
    ): MiWearActivityFileRecords {
        val bitmapLength = when (id.version) {
            1, 2, 3, 4 -> SLEEP_BITMAP_V1_V4_BYTES
            5 -> SLEEP_BITMAP_V5_BYTES
            6 -> SLEEP_BITMAP_V6_BYTES
            else -> 0
        }
        if (bitmapLength == 0 || id.version !in MIN_SLEEP_VERSION..MAX_SLEEP_VERSION) {
            return MiWearActivityFileRecords(id, 0, warningCode = "unsupported_sleep_version")
        }
        val cursor = ActivityCursor(bytes, FILE_ID_BYTES + 1, dataEnd)
        val heartRates = mutableListOf<MiWearTimedValue<Int>>()
        val spo2Values = mutableListOf<MiWearTimedValue<Int>>()
        var headerWarning: String? = null
        var bedTime: Long? = null
        var wakeTime: Long? = null
        var streamStart = cursor.position
        try {
            val bitmap = cursor.readBytes(bitmapLength)
                ?: throw ActivityParseFailure("sleep_header_bitmap_truncated")
            cursor.readUnsigned(8) ?: throw ActivityParseFailure("sleep_header_awake_truncated")
            bedTime = cursor.readUnsigned(32)
                ?: throw ActivityParseFailure("sleep_header_bedtime_truncated")
            wakeTime = cursor.readUnsigned(32)
                ?: throw ActivityParseFailure("sleep_header_waketime_truncated")
            var bitmapIndex = SLEEP_HEADER_BASE_FIELDS
            if (id.version >= 4) {
                if (isBitmapFieldValid(bitmap, bitmapIndex)) {
                    cursor.readUnsigned(8) ?: throw ActivityParseFailure("sleep_header_quality_truncated")
                }
                bitmapIndex++
            }
            if (id.version >= 5) {
                cursor.skip(SLEEP_V5_EXTRA_BYTES)
                if (id.version >= 6) cursor.skip(SLEEP_V6_EXTRA_BYTES)
                bitmapIndex += SLEEP_V5_EXTRA_FIELDS
            }
            val sampleBlocksStart = cursor.position
            val parsedHeartRates = mutableListOf<MiWearTimedValue<Int>>()
            val parsedSpo2 = mutableListOf<MiWearTimedValue<Int>>()
            try {
                if (isBitmapFieldValid(bitmap, bitmapIndex)) {
                    parsedHeartRates += readSleepSampleBlock(
                        cursor,
                        id.version,
                        bedTime,
                        MIN_HEART_RATE,
                        MAX_HEART_RATE,
                        "sleep_heart_rate",
                    )
                }
                bitmapIndex++
                if (isBitmapFieldValid(bitmap, bitmapIndex)) {
                    parsedSpo2 += readSleepSampleBlock(
                        cursor,
                        id.version,
                        bedTime,
                        MIN_SPO2,
                        MAX_SPO2,
                        "sleep_spo2",
                    )
                }
                bitmapIndex++
                if (id.version >= 3 && isBitmapFieldValid(bitmap, bitmapIndex)) {
                    skipSleepSnoreBlock(cursor, id.version)
                }
                if (id.version >= 3) bitmapIndex++
                if (id.version == 6 && cursor.remaining >= 4 && !hasSleepPacketMagic(bytes, cursor.position)) {
                    streamStart = sampleBlocksStart
                    headerWarning = "sleep_v6_sample_blocks_unaligned"
                } else {
                    heartRates += parsedHeartRates
                    spo2Values += parsedSpo2
                    streamStart = cursor.position
                }
            } catch (failure: ActivityParseFailure) {
                if (id.version == 6) {
                    streamStart = sampleBlocksStart
                    headerWarning = "sleep_v6_sample_blocks_unaligned"
                } else {
                    throw failure
                }
            }
        } catch (failure: ActivityParseFailure) {
            if (headerWarning == null) headerWarning = failure.code
            if (streamStart == FILE_ID_BYTES + 1) streamStart = cursor.position
        }
        val revisions = linkedMapOf<Long, MiWearSleepSummary>()
        val stageRevisions = linkedMapOf<Long, List<MiWearSleepStage>>()
        var packetCount = 0
        var offset = streamStart
        while (offset + SLEEP_PACKET_HEADER_BYTES <= dataEnd) {
            if (!hasSleepPacketMagic(bytes, offset)) {
                offset++
                continue
            }
            val headerLength = bytes[offset + 4].toInt() and 0xff
            if (headerLength != SLEEP_PACKET_HEADER_BYTES) {
                offset++
                continue
            }
            val timestamp = readInt64Le(bytes, offset + 5)
            val packetType = bytes[offset + 14].toInt() and 0xff
            val payloadLength = readUInt16Be(bytes, offset + 15)
            val payloadStart = offset + SLEEP_PACKET_HEADER_BYTES
            val hasPayload = packetType !in SLEEP_PACKETS_WITHOUT_DATA
            val payloadEnd = if (hasPayload) payloadStart + payloadLength else payloadStart
            if (hasPayload && payloadEnd > dataEnd) {
                offset++
                continue
            }
            packetCount++
            when (packetType) {
                SLEEP_SUMMARY_PACKET_TYPE -> {
                    parseSleepSummary(bytes, payloadStart, payloadLength, timestamp)?.let {
                        revisions[timestamp] = it
                    }
                }
                SLEEP_STAGES_PACKET_TYPE -> {
                    parseSleepStages(bytes, payloadStart, payloadLength, timestamp)?.let { summary ->
                        revisions[timestamp] = summary
                        stageRevisions[timestamp] = summary.stages
                    }
                }
            }
            offset = payloadEnd
        }
        val latestKey = revisions.keys.maxOrNull()
        val latest = latestKey?.let { key ->
            val summary = revisions.getValue(key)
            val latestStageKey = stageRevisions.keys.maxOrNull()
            val stageSummary = latestStageKey?.let(revisions::get)
            if (stageSummary == null || stageSummary.stages.isEmpty()) {
                summary
            } else {
                summary.copy(
                    deepMinutes = maxOf(summary.deepMinutes, stageSummary.deepMinutes),
                    lightMinutes = maxOf(summary.lightMinutes, stageSummary.lightMinutes),
                    remMinutes = maxOf(summary.remMinutes, stageSummary.remMinutes),
                    awakeMinutes = maxOf(summary.awakeMinutes, stageSummary.awakeMinutes),
                    totalSleepMinutes = maxOf(summary.totalSleepMinutes, stageSummary.totalSleepMinutes),
                    stageRecords = stageSummary.stageRecords,
                    stages = stageSummary.stages,
                )
            }
        }?.let { summary ->
            val start = bedTime?.takeIf(::isPlausibleTimestamp)
            val end = wakeTime?.takeIf(::isPlausibleTimestamp)
            if (start != null && end != null && end >= start) {
                summary.copy(startSeconds = start, endSeconds = end)
            } else {
                summary
            }
        }
        val warnings = buildList {
            headerWarning?.let(::add)
            if (latest == null) add("sleep_stage_packets_unavailable")
        }
        return MiWearActivityFileRecords(
            fileId = id,
            recordCount = packetCount,
            heartRates = heartRates,
            spo2Values = spo2Values,
            sleep = latest,
            warningCode = warnings.takeIf { it.isNotEmpty() }?.joinToString(","),
        )
    }

    fun parseStages(
        bytes: ByteArray,
        dataEnd: Int,
        id: MiWearActivityFileId,
    ): MiWearActivityFileRecords {
        if (id.version != SLEEP_STAGES_VERSION) {
            return MiWearActivityFileRecords(id, 0, warningCode = "unsupported_sleep_stages_version")
        }
        val cursor = ActivityCursor(bytes, FILE_ID_BYTES + 1, dataEnd)
        val header = cursor.readBytes(SLEEP_STAGES_FIXED_HEADER_BYTES)
            ?: return MiWearActivityFileRecords(id, 0, warningCode = "sleep_stages_header_truncated")
        val totalMinutes = readUInt16Le(header, SLEEP_STAGES_TOTAL_OFFSET).toShort().toInt()
        val bedTime = readUInt32Le(header, SLEEP_STAGES_BEDTIME_OFFSET)
        val wakeTime = readUInt32Le(header, SLEEP_STAGES_WAKETIME_OFFSET)
        val deep = cursor.readSigned(16)?.toInt()
            ?: return MiWearActivityFileRecords(id, 0, warningCode = "sleep_stages_summary_truncated")
        val light = cursor.readSigned(16)?.toInt()
            ?: return MiWearActivityFileRecords(id, 0, warningCode = "sleep_stages_summary_truncated")
        val rem = cursor.readSigned(16)?.toInt()
            ?: return MiWearActivityFileRecords(id, 0, warningCode = "sleep_stages_summary_truncated")
        val awake = cursor.readSigned(16)?.toInt()
            ?: return MiWearActivityFileRecords(id, 0, warningCode = "sleep_stages_summary_truncated")
        cursor.readUnsigned(8) ?: return MiWearActivityFileRecords(
            id,
            0,
            warningCode = "sleep_stages_summary_truncated",
        )
        val phases = mutableListOf<Pair<Long, Int>>()
        while (cursor.remaining >= SLEEP_STAGES_PHASE_BYTES) {
            val timestamp = cursor.readUnsigned(32) ?: break
            val stage = cursor.readUnsigned(8)?.toInt() ?: break
            if (isPlausibleTimestamp(timestamp) && stage in STORED_SLEEP_STAGE_DEEP..STORED_SLEEP_STAGE_AWAKE) {
                phases += timestamp to stage
            }
        }
        val sleepStages = phases.mapIndexedNotNull { index, (start, stage) ->
            val next = phases.getOrNull(index + 1)?.first ?: wakeTime
            val end = minOf(next, wakeTime)
            if (end > start) MiWearSleepStage(start, end, stage) else null
        }
        val asleep = listOf(deep, light, rem).filter { it > 0 }.sum()
        val hasData = isPlausibleTimestamp(bedTime) && isPlausibleTimestamp(wakeTime) &&
            wakeTime > bedTime && totalMinutes > 0
        val sleep = if (hasData) {
            MiWearSleepSummary(
                startSeconds = bedTime,
                endSeconds = wakeTime,
                totalSleepMinutes = asleep,
                deepMinutes = deep.coerceAtLeast(0),
                lightMinutes = light.coerceAtLeast(0),
                remMinutes = rem.coerceAtLeast(0),
                awakeMinutes = awake.coerceAtLeast(0),
                stageRecords = sleepStages.size,
                stages = sleepStages,
            )
        } else {
            null
        }
        return MiWearActivityFileRecords(
            fileId = id,
            recordCount = sleepStages.size,
            sleep = sleep,
            warningCode = when {
                !hasData -> "sleep_stages_no_data"
                cursor.remaining > 0 -> "sleep_stages_trailing_bytes"
                else -> null
            },
        )
    }
    private fun readSleepSampleBlock(
        cursor: ActivityCursor,
        version: Int,
        bedTime: Long,
        minValue: Int,
        maxValue: Int,
        errorPrefix: String,
    ): List<MiWearTimedValue<Int>> {
        val unit = cursor.readSigned(16)
            ?: throw ActivityParseFailure("${errorPrefix}_unit_truncated")
        val count = cursor.readSigned(16)
            ?: throw ActivityParseFailure("${errorPrefix}_count_truncated")
        if (unit !in MIN_SLEEP_SAMPLE_UNIT..MAX_SLEEP_SAMPLE_UNIT ||
            count !in 0..MAX_SLEEP_SAMPLE_COUNT
        ) {
            throw ActivityParseFailure("${errorPrefix}_header_invalid")
        }
        if (count == 0L) return emptyList()
        val firstTimestamp = if (version >= 2) {
            cursor.readUnsigned(32) ?: throw ActivityParseFailure("${errorPrefix}_timestamp_truncated")
        } else {
            bedTime
        }
        if (!isPlausibleTimestamp(firstTimestamp)) {
            throw ActivityParseFailure("${errorPrefix}_timestamp_invalid")
        }
        val samples = mutableListOf<MiWearTimedValue<Int>>()
        repeat(count.toInt()) { index ->
            val value = cursor.readUnsigned(8)?.toInt()
                ?: throw ActivityParseFailure("${errorPrefix}_sample_truncated")
            val timestamp = firstTimestamp + unit * index
            if (!isPlausibleTimestamp(timestamp)) {
                throw ActivityParseFailure("${errorPrefix}_sample_timestamp_invalid")
            }
            if (value in minValue..maxValue) samples += MiWearTimedValue(timestamp, value)
        }
        return samples
    }

    private fun skipSleepSnoreBlock(cursor: ActivityCursor, version: Int) {
        val unit = cursor.readSigned(16) ?: throw ActivityParseFailure("sleep_snore_unit_truncated")
        if (unit !in MIN_SLEEP_SAMPLE_UNIT..MAX_SLEEP_SAMPLE_UNIT) {
            throw ActivityParseFailure("sleep_snore_unit_invalid")
        }
        val count = cursor.readSigned(16) ?: throw ActivityParseFailure("sleep_snore_count_truncated")
        if (count !in 0..MAX_SLEEP_SAMPLE_COUNT) throw ActivityParseFailure("sleep_snore_count_invalid")
        if (count == 0L) return
        if (version >= 2) cursor.readUnsigned(32) ?: throw ActivityParseFailure("sleep_snore_time_truncated")
        val sampleBytes = if (version >= 6) SLEEP_SNORE_SAMPLE_BYTES_V6 else SLEEP_SNORE_SAMPLE_BYTES_V1_V5
        cursor.skip(count.toInt() * sampleBytes)
    }

    private fun isBitmapFieldValid(bitmap: ByteArray, index: Int): Boolean {
        val byteIndex = index / BITS_PER_BYTE
        val bit = 7 - (index % BITS_PER_BYTE)
        return bitmap.getOrNull(byteIndex)?.toInt()?.and(1 shl bit) != 0
    }

    private fun parseSleepSummary(
        bytes: ByteArray,
        payloadStart: Int,
        payloadLength: Int,
        timestamp: Long,
    ): MiWearSleepSummary? {
        if (payloadLength < MIN_SLEEP_SUMMARY_BYTES || !isPlausibleTimestamp(timestamp)) return null
        val awake = readUInt16Be(bytes, payloadStart + 3)
        val light = readUInt16Be(bytes, payloadStart + 5)
        val rem = readUInt16Be(bytes, payloadStart + 7)
        val deep = readUInt16Be(bytes, payloadStart + 9)
        val asleep = light + rem + deep
        val inBed = asleep + awake
        if (inBed > MAX_SLEEP_MINUTES) return null
        return MiWearSleepSummary(
            startSeconds = timestamp,
            endSeconds = timestamp + inBed * SECONDS_PER_MINUTE,
            totalSleepMinutes = asleep,
            deepMinutes = deep,
            lightMinutes = light,
            remMinutes = rem,
            awakeMinutes = awake,
            stageRecords = 0,
        )
    }

    private fun parseSleepStages(
        bytes: ByteArray,
        payloadStart: Int,
        payloadLength: Int,
        timestamp: Long,
    ): MiWearSleepSummary? {
        if (payloadLength < UINT16_BYTES || payloadLength % UINT16_BYTES != 0 || !isPlausibleTimestamp(timestamp)) {
            return null
        }
        var totalSleep = 0
        var deep = 0
        var light = 0
        var rem = 0
        var awake = 0
        val records = payloadLength / UINT16_BYTES
        repeat(records) { index ->
            val word = readUInt16Be(bytes, payloadStart + index * UINT16_BYTES)
            val stage = word ushr 12
            val minutes = word and 0x0fff
            when (stage) {
                SLEEP_STAGE_AWAKE -> awake += minutes
                SLEEP_STAGE_LIGHT -> {
                    light += minutes
                    totalSleep += minutes
                }
                SLEEP_STAGE_DEEP -> {
                    deep += minutes
                    totalSleep += minutes
                }
                SLEEP_STAGE_REM -> {
                    rem += minutes
                    totalSleep += minutes
                }
            }
        }
        val inBed = totalSleep + awake
        if (inBed <= 0 || inBed > MAX_SLEEP_MINUTES) return null
        val stages = mutableListOf<MiWearSleepStage>()
        var stageTimestamp = timestamp
        repeat(records) { index ->
            val word = readUInt16Be(bytes, payloadStart + index * UINT16_BYTES)
            val rawStage = word ushr 12
            val minutes = word and 0x0fff
            val stage = when (rawStage) {
                SLEEP_STAGE_AWAKE -> STORED_SLEEP_STAGE_AWAKE
                SLEEP_STAGE_LIGHT -> STORED_SLEEP_STAGE_LIGHT
                SLEEP_STAGE_DEEP -> STORED_SLEEP_STAGE_DEEP
                SLEEP_STAGE_REM -> STORED_SLEEP_STAGE_REM
                else -> null
            }
            val end = stageTimestamp + minutes * SECONDS_PER_MINUTE
            if (stage != null && minutes > 0) stages += MiWearSleepStage(stageTimestamp, end, stage)
            stageTimestamp = end
        }
        return MiWearSleepSummary(
            startSeconds = timestamp,
            endSeconds = timestamp + inBed * SECONDS_PER_MINUTE,
            totalSleepMinutes = totalSleep,
            deepMinutes = deep,
            lightMinutes = light,
            remMinutes = rem,
            awakeMinutes = awake,
            stageRecords = records,
            stages = stages,
        )
    }
    private fun hasSleepPacketMagic(bytes: ByteArray, offset: Int): Boolean =
        bytes[offset] == SLEEP_PACKET_MAGIC_0.toByte() &&
            bytes[offset + 1] == SLEEP_PACKET_MAGIC_1.toByte() &&
            bytes[offset + 2] == SLEEP_PACKET_MAGIC_2.toByte() &&
            bytes[offset + 3] == SLEEP_PACKET_MAGIC_3.toByte()
    private const val SLEEP_PACKET_HEADER_BYTES = 17
    private const val MIN_SLEEP_SUMMARY_BYTES = 11
    private const val SLEEP_BITMAP_V1_V4_BYTES = 1
    private const val SLEEP_BITMAP_V5_BYTES = 2
    private const val SLEEP_BITMAP_V6_BYTES = 3
    private const val SLEEP_HEADER_BASE_FIELDS = 3
    private const val SLEEP_V5_EXTRA_BYTES = 17
    private const val SLEEP_V6_EXTRA_BYTES = 24
    private const val SLEEP_V5_EXTRA_FIELDS = 5
    private const val MIN_SLEEP_SAMPLE_UNIT = 0L
    private const val MAX_SLEEP_SAMPLE_UNIT = 3_600L
    private const val MAX_SLEEP_SAMPLE_COUNT = 1_440L
    private const val SLEEP_SNORE_SAMPLE_BYTES_V1_V5 = 4
    private const val SLEEP_SNORE_SAMPLE_BYTES_V6 = 2
    private const val SLEEP_PACKET_MAGIC_0 = 0xfb
    private const val SLEEP_PACKET_MAGIC_1 = 0xfa
    private const val SLEEP_PACKET_MAGIC_2 = 0xfc
    private const val SLEEP_PACKET_MAGIC_3 = 0xff
    private const val SLEEP_SUMMARY_PACKET_TYPE = 16
    private const val SLEEP_STAGES_PACKET_TYPE = 17
    private const val SLEEP_STAGE_AWAKE = 0
    private const val SLEEP_STAGE_LIGHT = 1
    private const val SLEEP_STAGE_DEEP = 2
    private const val SLEEP_STAGE_REM = 3
    private const val STORED_SLEEP_STAGE_DEEP = 2
    private const val STORED_SLEEP_STAGE_LIGHT = 3
    private const val STORED_SLEEP_STAGE_REM = 4
    private const val STORED_SLEEP_STAGE_AWAKE = 5
    private const val SLEEP_STAGES_VERSION = 2
    private const val SLEEP_STAGES_FIXED_HEADER_BYTES = 20
    private const val SLEEP_STAGES_TOTAL_OFFSET = 7
    private const val SLEEP_STAGES_BEDTIME_OFFSET = 9
    private const val SLEEP_STAGES_WAKETIME_OFFSET = 13
    private const val SLEEP_STAGES_PHASE_BYTES = 5
    private const val MAX_SLEEP_MINUTES = 24 * 60
    private const val MIN_SLEEP_VERSION = 1
    private const val MAX_SLEEP_VERSION = 6
    private val SLEEP_PACKETS_WITHOUT_DATA = setOf(2, 3, 9, 12, 13, 14, 15, 18, 19)
}

/** Manual measurement records are versioned independently from the daily-detail stream. */
internal object MiWearManualActivityFileParser {
    fun parse(
        bytes: ByteArray,
        dataEnd: Int,
        id: MiWearActivityFileId,
    ): MiWearActivityFileRecords {
        if (id.version !in MANUAL_SAMPLES_V1..MANUAL_SAMPLES_V2) {
            return MiWearActivityFileRecords(id, 0, warningCode = "unsupported_manual_samples_version")
        }
        val cursor = ActivityCursor(bytes, FILE_ID_BYTES + 1, dataEnd)
        val heartRates = mutableListOf<MiWearTimedValue<Int>>()
        val spo2Values = mutableListOf<MiWearTimedValue<Int>>()
        val stressValues = mutableListOf<MiWearTimedValue<Int>>()
        val temperatureValues = mutableListOf<MiWearTimedValue<Double>>()
        var recordCount = 0
        var warningCode: String? = null
        if (id.version == MANUAL_SAMPLES_V1) {
            if (cursor.readUnsigned(8)?.toInt() != MANUAL_V1_HEADER) {
                return MiWearActivityFileRecords(id, 0, warningCode = "manual_samples_v1_header_invalid")
            }
            if (cursor.remaining <= 0 || cursor.remaining % MANUAL_V1_RECORD_BYTES != 0) {
                return MiWearActivityFileRecords(id, 0, warningCode = "manual_samples_v1_size_invalid")
            }
            while (cursor.remaining >= MANUAL_V1_RECORD_BYTES) {
                val timestamp = cursor.readUnsigned(32) ?: break
                val kind = cursor.readUnsigned(8)?.toInt() ?: break
                val value = cursor.readUnsigned(8)?.toInt() ?: break
                recordCount++
                if (!isPlausibleTimestamp(timestamp) || value !in 1..100) {
                    return MiWearActivityFileRecords(id, 0, warningCode = "manual_samples_v1_record_invalid")
                }
                when (kind) {
                    MANUAL_V1_SPO2 -> spo2Values += MiWearTimedValue(timestamp, value)
                    MANUAL_V1_STRESS -> stressValues += MiWearTimedValue(timestamp, value)
                    else -> return MiWearActivityFileRecords(id, 0, warningCode = "manual_samples_v1_type_unknown")
                }
            }
        } else {
            while (cursor.remaining >= MANUAL_RECORD_HEADER_BYTES) {
                val timestamp = cursor.readUnsigned(32) ?: break
                val type = cursor.readUnsigned(8)?.toInt() ?: break
                val valueLength = type ushr 4
                val sampleType = type and 0x0f
                if (type !in MANUAL_V2_SUPPORTED_TYPES) {
                    return MiWearActivityFileRecords(id, 0, warningCode = "manual_samples_v2_type_unknown")
                }
                if (valueLength <= 0 || cursor.remaining < valueLength) {
                    warningCode = "manual_samples_v2_value_truncated"
                    break
                }
                val knownLength = when (sampleType) {
                    MANUAL_SAMPLE_HEART_RATE, MANUAL_SAMPLE_SPO2, MANUAL_SAMPLE_STRESS -> 1
                    MANUAL_SAMPLE_TEMPERATURE -> 4
                    else -> null
                }
                if (knownLength == null || knownLength != valueLength) {
                    return MiWearActivityFileRecords(id, 0, warningCode = "manual_samples_v2_size_invalid")
                }
                val value = cursor.readUnsigned(valueLength * BITS_PER_BYTE)
                if (value == null) {
                    warningCode = "manual_samples_v2_value_truncated"
                    break
                }
                recordCount++
                if (!isPlausibleTimestamp(timestamp) || value == 0L) continue
                when (sampleType) {
                    MANUAL_SAMPLE_HEART_RATE -> value.toInt()
                        .takeIf { it in MIN_HEART_RATE..MAX_HEART_RATE }
                        ?.let { heartRates += MiWearTimedValue(timestamp, it) }
                    MANUAL_SAMPLE_SPO2 -> value.toInt()
                        .takeIf { it in MIN_SPO2..MAX_SPO2 }
                        ?.let { spo2Values += MiWearTimedValue(timestamp, it) }
                    MANUAL_SAMPLE_STRESS -> value.toInt()
                        .takeIf { it in MIN_STRESS..MAX_STRESS }
                        ?.let { stressValues += MiWearTimedValue(timestamp, it) }
                    MANUAL_SAMPLE_TEMPERATURE -> temperatureValues += MiWearTimedValue(
                        timestamp,
                        (value and 0xffffL).toDouble() / TEMPERATURE_SCALE.toDouble(),
                    )
                }
            }
            if (cursor.remaining != 0 && warningCode == null) {
                warningCode = "manual_samples_v2_trailing_bytes"
            }
        }
        return MiWearActivityFileRecords(
            fileId = id,
            recordCount = recordCount,
            heartRates = heartRates,
            spo2Values = spo2Values,
            stressValues = stressValues,
            temperatureValues = temperatureValues,
            warningCode = warningCode,
        )
    }
    internal const val VERSION_1 = 1
    internal const val VERSION_2 = 2
    private const val MANUAL_SAMPLES_V1 = VERSION_1
    private const val MANUAL_SAMPLES_V2 = VERSION_2
    private const val MANUAL_RECORD_HEADER_BYTES = 5
    private const val MANUAL_V1_HEADER = 0xff
    private const val MANUAL_V1_SPO2 = 0x02
    private const val MANUAL_V1_STRESS = 0x03
    private const val MANUAL_V1_RECORD_BYTES = 6
    private const val MANUAL_SAMPLE_HEART_RATE = 1
    private const val MANUAL_SAMPLE_SPO2 = 2
    private const val MANUAL_SAMPLE_STRESS = 3
    private const val MANUAL_SAMPLE_TEMPERATURE = 4
    private const val TEMPERATURE_SCALE = 100L
    private val MANUAL_V2_SUPPORTED_TYPES = setOf(0x11, 0x12, 0x13, 0x44)
}

private fun isPlausibleTimestamp(timestamp: Long): Boolean =
    timestamp in MIN_PLAUSIBLE_TIMESTAMP..MAX_PLAUSIBLE_TIMESTAMP
private class ActivityCursor(
    private val bytes: ByteArray,
    start: Int,
    private val end: Int,
) {
    var position: Int = start
        private set
    val remaining: Int get() = end - position

    fun readUnsigned(bits: Int): Long? {
        val count = bits / 8
        if (bits % 8 != 0 || remaining < count) return null
        var value = 0L
        repeat(count) { index ->
            value = value or ((bytes[position++].toLong() and 0xffL) shl (index * 8))
        }
        return value
    }

    fun readSigned(bits: Int): Long? {
        val value = readUnsigned(bits) ?: return null
        return when (bits) {
            16 -> value.toShort().toLong()
            32 -> value.toInt().toLong()
            else -> value
        }
    }

    fun readBytes(count: Int): ByteArray? {
        if (count < 0 || remaining < count) return null
        val result = bytes.copyOfRange(position, position + count)
        position += count
        return result
    }

    fun skip(count: Int) {
        if (count < 0 || remaining < count) throw ActivityParseFailure("activity_file_truncated")
        position += count
    }
}
private class ActivityParseFailure(val code: String) : Exception()


private const val FILE_ID_BYTES = 7
private fun formatActivityTimestamp(seconds: Long): String = Instant.fromEpochSeconds(seconds).toString()

private fun readUInt16Le(bytes: ByteArray, offset: Int): Int =
    (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

private fun readUInt16Be(bytes: ByteArray, offset: Int): Int =
    ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)

private fun readUInt32Le(bytes: ByteArray, offset: Int): Long =
    (bytes[offset].toLong() and 0xffL) or
        ((bytes[offset + 1].toLong() and 0xffL) shl 8) or
        ((bytes[offset + 2].toLong() and 0xffL) shl 16) or
        ((bytes[offset + 3].toLong() and 0xffL) shl 24)

private fun readInt32Le(bytes: ByteArray, offset: Int): Int =
    readUInt32Le(bytes, offset).toInt()

private fun readInt64Le(bytes: ByteArray, offset: Int): Long {
    var value = 0L
    repeat(8) { index ->
        value = value or ((bytes[offset + index].toLong() and 0xffL) shl (index * 8))
    }
    return value
}

private fun MutableMap<String, Int>.increment(key: String, amount: Int) {
    if (amount > 0) this[key] = (this[key] ?: 0) + amount
}
