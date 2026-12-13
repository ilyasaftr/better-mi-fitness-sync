package com.bettermifitness.sync.directble

import com.bettermifitness.sync.i18n.L10n
import kotlin.time.Instant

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

internal data class MiWearTimedValue<T>(
    val timestampSeconds: Long,
    val value: T,
)

internal data class MiWearSleepSummary(
    val startSeconds: Long,
    val endSeconds: Long,
    val totalSleepMinutes: Int,
    val deepMinutes: Int,
    val lightMinutes: Int,
    val remMinutes: Int,
    val awakeMinutes: Int,
    val stageRecords: Int,
)

internal data class MiWearActivityFileRecords(
    val fileId: MiWearActivityFileId,
    val recordCount: Int,
    val minuteSamples: List<MiWearMinuteSample> = emptyList(),
    val dailySteps: MiWearTimedValue<Int>? = null,
    val summaryFieldKeys: List<String> = emptyList(),
    val recordWidthCounts: Map<Int, Int> = emptyMap(),
    val heartRates: List<MiWearTimedValue<Int>> = emptyList(),
    val spo2Values: List<MiWearTimedValue<Int>> = emptyList(),
    val stressValues: List<MiWearTimedValue<Int>> = emptyList(),
    val sleep: MiWearSleepSummary? = null,
    val warningCode: String? = null,
)

internal data class MiWearMinuteSample(
    val timestampSeconds: Long,
    val steps: Int?,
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
    val latestHeartRate: MiWearTimedValue<Int>?,
    val latestSpo2: MiWearTimedValue<Int>?,
    val latestStress: MiWearTimedValue<Int>?,
    val latestSleep: MiWearSleepSummary?,
    val nonzeroStepMinuteCount: Int,
    val nonzeroStepMinuteSum: Int,
    val minimumHeartRate: Int?,
    val maximumHeartRate: Int?,
    val activityLevelCounts: Map<Int, Int>,
    val activityTypeCounts: Map<Int, Int>,
    val summaryFieldKeys: List<String>,
    val warnings: List<String>,
) {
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
            "activity aggregate heart-rate min=${minimumHeartRate ?: "none"} " +
                "max=${maximumHeartRate ?: "none"} latest-nonzero=${latestHeartRate.asDiagnosticValue()}",
        )
        add("activity aggregate spo2 latest-nonzero=${latestSpo2.asDiagnosticValue()}")
        add("activity aggregate stress latest-nonzero=${latestStress.asDiagnosticValue()}")
        val sleepStages = latestSleep?.let {
            "deep=${it.deepMinutes} light=${it.lightMinutes} rem=${it.remMinutes} awake=${it.awakeMinutes}"
        } ?: "none"
        add("activity aggregate sleep-stage-minutes $sleepStages")
        add("activity details activity-level-counts=${activityLevelCounts.asDiagnosticCounts()}")
        add("activity details activity-type-counts=${activityTypeCounts.asDiagnosticCounts()}")
        add("activity summary field-keys=${summaryFieldKeys.joinToString().ifBlank { "none" }}")
    }
}

private fun MiWearTimedValue<Int>?.asDiagnosticValue(): String =
    this?.let { "${it.value}@${formatActivityTimestamp(it.timestampSeconds)}" } ?: "none"

private fun Map<Int, Int>.asDiagnosticCounts(): String =
    entries.sortedBy { it.key }.joinToString { "${it.key}:${it.value}" }.ifBlank { "none" }

internal object MiWearActivityFileSelection {
    private val previewKinds = setOf(
        MiWearActivityFileKind.DAILY_DETAILS,
        MiWearActivityFileKind.DAILY_SUMMARY,
        MiWearActivityFileKind.SLEEP_DETAILS,
        MiWearActivityFileKind.SLEEP_STAGES,
        MiWearActivityFileKind.MANUAL_SAMPLES,
    )

    fun select(today: List<MiWearActivityFileId>, past: List<MiWearActivityFileId>): List<MiWearActivityFileId> {
        val todayIds = today.distinct()
        val selected = todayIds.filter { it.kind in previewKinds }.toMutableSet()
        val todayKinds = selected.mapTo(mutableSetOf()) { it.kind }
        past.asSequence()
            .filter { it.kind in previewKinds && it.kind !in todayKinds }
            .groupBy { it.kind }
            .values
            .mapNotNull { files -> files.maxByOrNull { it.timestampSeconds } }
            .forEach(selected::add)
        return selected.sortedWith(
            compareBy<MiWearActivityFileId> { it.timestampSeconds }
                .thenBy { it.timezoneQuarterHours }
                .thenBy { it.type }
                .thenBy { it.subtype }
                .thenBy { it.fetchRank }
                .thenBy { it.version },
        )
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
    private var latestHeartRate: MiWearTimedValue<Int>? = null
    private var latestSpo2: MiWearTimedValue<Int>? = null
    private var latestStress: MiWearTimedValue<Int>? = null
    private var latestSleep: MiWearSleepSummary? = null
    private var nonzeroStepMinuteCount = 0
    private var nonzeroStepMinuteSum = 0
    private var minimumHeartRate: Int? = null
    private var maximumHeartRate: Int? = null
    private val activityLevelCounts = mutableMapOf<Int, Int>()
    private val activityTypeCounts = mutableMapOf<Int, Int>()
    private val summaryFieldKeys = mutableSetOf<String>()
    private val downloadedIds = mutableSetOf<MiWearActivityFileId>()

    fun hasFile(fileId: MiWearActivityFileId): Boolean = fileId in downloadedIds

    fun addFile(records: MiWearActivityFileRecords): Boolean {
        if (!downloadedIds.add(records.fileId)) return false
        downloadedFileCount++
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
        summaryFieldKeys.addAll(records.summaryFieldKeys)
        records.minuteSamples.forEach { sample ->
            sample.steps?.let { steps ->
                val value = MiWearTimedValue(sample.timestampSeconds, steps)
                if (latestMinuteSteps == null ||
                    value.timestampSeconds >= (latestMinuteSteps?.timestampSeconds ?: 0L)
                ) {
                    latestMinuteSteps = value
                }
                if (steps > 0) {
                    nonzeroStepMinuteCount++
                    nonzeroStepMinuteSum += steps
                }
            }
            sample.activityLevel?.let { level -> activityLevelCounts[level] = (activityLevelCounts[level] ?: 0) + 1 }
            sample.activityType?.let { type -> activityTypeCounts[type] = (activityTypeCounts[type] ?: 0) + 1 }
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
            if (latestSleep == null || sleep.startSeconds >= (latestSleep?.startSeconds ?: 0L)) latestSleep = sleep
            recordCounts.increment("sleep-stage", sleep.stageRecords)
        }
        recordCounts.increment("heart-rate", records.heartRates.size)
        recordCounts.increment("spo2", records.spo2Values.size)
        recordCounts.increment("stress", records.stressValues.size)
        records.warningCode?.let(::addWarning)
        return true
    }

    fun addFailure(fileId: MiWearActivityFileId, code: String) {
        addWarning("${fileId.kind.label}:$code")
    }

    fun build(): MiWearActivityPreview = MiWearActivityPreview(
        listedFileCount = fileCounts.values.sum(),
        selectedFileCount = selectedIds.size,
        downloadedFileCount = downloadedFileCount,
        fileCounts = fileCounts.toMap(),
        recordCounts = recordCounts.entries.sortedBy { it.key }.associate { it.key to it.value },
        latestSteps = latestMinuteSteps ?: latestSummarySteps,
        dailyStepsTotal = latestSummarySteps,
        latestHeartRate = latestHeartRate,
        latestSpo2 = latestSpo2,
        latestStress = latestStress,
        latestSleep = latestSleep,
        nonzeroStepMinuteCount = nonzeroStepMinuteCount,
        nonzeroStepMinuteSum = nonzeroStepMinuteSum,
        minimumHeartRate = minimumHeartRate,
        maximumHeartRate = maximumHeartRate,
        activityLevelCounts = activityLevelCounts.toMap(),
        activityTypeCounts = activityTypeCounts.toMap(),
        summaryFieldKeys = summaryFieldKeys.sorted(),
        warnings = warnings.map { (code, count) -> if (count == 1) code else "$code x$count" },
    )

    private fun addWarning(code: String) {
        warnings[code] = (warnings[code] ?: 0) + 1
    }
}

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
            MiWearActivityFileKind.DAILY_SUMMARY -> parseDailySummary(bytes, dataEnd, id)
            MiWearActivityFileKind.DAILY_DETAILS -> parseDailyDetails(bytes, dataEnd, id)
            MiWearActivityFileKind.SLEEP_DETAILS -> parseSleepDetails(bytes, dataEnd, id)
            MiWearActivityFileKind.MANUAL_SAMPLES -> parseManualSamples(bytes, dataEnd, id)
            else -> MiWearActivityFileRecords(id, recordCount = 0, warningCode = "unsupported_file_type")
        }
    }

    private fun parseDailySummary(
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
        val hasSteps = isSummaryFieldPresent(bytes, headerOffset, headerSize, SUMMARY_STEPS_FIELD)
        if (hasSteps && dataEnd - valueOffset < INT32_BYTES) {
            return MiWearActivityFileRecords(id, 0, warningCode = "daily_summary_truncated")
        }
        val rawSteps = if (hasSteps) readUInt32Le(bytes, valueOffset) else null
        if (rawSteps != null && rawSteps !in 0..MAX_PLAUSIBLE_DAILY_STEPS.toLong()) {
            return MiWearActivityFileRecords(id, 0, warningCode = "daily_summary_steps_implausible")
        }
        val steps = rawSteps?.toInt()
        return MiWearActivityFileRecords(
            fileId = id,
            recordCount = if (summaryFieldKeys.isNotEmpty()) 1 else 0,
            dailySteps = steps?.let { MiWearTimedValue(id.timestampSeconds, it) },
            summaryFieldKeys = summaryFieldKeys,
            warningCode = if (steps == null) "daily_summary_steps_absent" else null,
        )
    }

    private fun parseDailyDetails(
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
                readGroup(8)
                val activityGroup = readGroup(8)
                val activityLevel = activityGroup
                    ?.takeIf { it.isFieldValid(0) }
                    ?.extract(0, 3)
                val activityType = activityGroup
                    ?.takeIf { it.isFieldValid(0) }
                    ?.extract(3, 5)
                readGroup(16)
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

    private fun parseSleepDetails(
        bytes: ByteArray,
        dataEnd: Int,
        id: MiWearActivityFileId,
    ): MiWearActivityFileRecords {
        val bitmapLength = when (id.version) {
            1, 2, 3, 4 -> SLEEP_BITMAP_V1_V4_BYTES
            5 -> SLEEP_BITMAP_V5_BYTES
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
                bitmapIndex += SLEEP_V5_EXTRA_FIELDS
            }
            if (isBitmapFieldValid(bitmap, bitmapIndex)) {
                heartRates += readSleepSampleBlock(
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
                spo2Values += readSleepSampleBlock(
                    cursor,
                    id.version,
                    bedTime,
                    MIN_SPO2,
                    MAX_SPO2,
                    "sleep_spo2",
                )
            }
            bitmapIndex++
            if (id.version >= 3) {
                if (isBitmapFieldValid(bitmap, bitmapIndex)) {
                    skipSleepSnoreBlock(cursor, id.version)
                }
                bitmapIndex++
            }
            streamStart = cursor.position
        } catch (failure: ActivityParseFailure) {
            headerWarning = failure.code
            streamStart = cursor.position
        }
        val revisions = linkedMapOf<Long, MiWearSleepSummary>()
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
            val payloadEnd = payloadStart + payloadLength
            if (payloadEnd > dataEnd) {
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
                    parseSleepStages(bytes, payloadStart, payloadLength, timestamp)?.let {
                        revisions[timestamp] = it
                    }
                }
            }
            offset = payloadEnd
        }
        val latest = revisions.maxByOrNull { it.key }?.value?.let { summary ->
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
        cursor.skip(count.toInt() * SLEEP_SNORE_SAMPLE_BYTES)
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
        return MiWearSleepSummary(
            startSeconds = timestamp,
            endSeconds = timestamp + inBed * SECONDS_PER_MINUTE,
            totalSleepMinutes = totalSleep,
            deepMinutes = deep,
            lightMinutes = light,
            remMinutes = rem,
            awakeMinutes = awake,
            stageRecords = records,
        )
    }

    private fun parseManualSamples(
        bytes: ByteArray,
        dataEnd: Int,
        id: MiWearActivityFileId,
    ): MiWearActivityFileRecords {
        if (id.version != MANUAL_SAMPLES_VERSION) {
            return MiWearActivityFileRecords(id, 0, warningCode = "unsupported_manual_samples_version")
        }
        val cursor = ActivityCursor(bytes, FILE_ID_BYTES + 1, dataEnd)
        val heartRates = mutableListOf<MiWearTimedValue<Int>>()
        val spo2Values = mutableListOf<MiWearTimedValue<Int>>()
        val stressValues = mutableListOf<MiWearTimedValue<Int>>()
        var recordCount = 0
        while (cursor.remaining >= MANUAL_RECORD_HEADER_BYTES) {
            val timestamp = cursor.readUnsigned(32) ?: break
            val kind = (cursor.readUnsigned(8) ?: break).toInt()
            val value = when (kind) {
                MANUAL_HEART_RATE, MANUAL_SPO2, MANUAL_STRESS -> cursor.readUnsigned(8)
                MANUAL_TEMPERATURE -> cursor.readSigned(32)?.div(TEMPERATURE_SCALE)
                else -> return MiWearActivityFileRecords(id, recordCount, warningCode = "unknown_manual_sample_type")
            } ?: return MiWearActivityFileRecords(id, recordCount, warningCode = "manual_sample_truncated")
            recordCount++
            if (!isPlausibleTimestamp(timestamp) || value == 0L) continue
            when (kind) {
                MANUAL_HEART_RATE -> value.toInt().takeIf { it in MIN_HEART_RATE..MAX_HEART_RATE }
                    ?.let { heartRates += MiWearTimedValue(timestamp, it) }
                MANUAL_SPO2 -> value.toInt().takeIf { it in MIN_SPO2..MAX_SPO2 }
                    ?.let { spo2Values += MiWearTimedValue(timestamp, it) }
                MANUAL_STRESS -> value.toInt().takeIf { it in MIN_STRESS..MAX_STRESS }
                    ?.let { stressValues += MiWearTimedValue(timestamp, it) }
            }
        }
        return MiWearActivityFileRecords(
            fileId = id,
            recordCount = recordCount,
            heartRates = heartRates,
            spo2Values = spo2Values,
            stressValues = stressValues,
            warningCode = if (cursor.remaining != 0) "manual_samples_trailing_bytes" else null,
        )
    }

    private fun hasSleepPacketMagic(bytes: ByteArray, offset: Int): Boolean =
        bytes[offset] == SLEEP_PACKET_MAGIC_0.toByte() &&
            bytes[offset + 1] == SLEEP_PACKET_MAGIC_1.toByte() &&
            bytes[offset + 2] == SLEEP_PACKET_MAGIC_2.toByte() &&
            bytes[offset + 3] == SLEEP_PACKET_MAGIC_3.toByte()

    private fun isPlausibleTimestamp(timestamp: Long): Boolean =
        timestamp in MIN_PLAUSIBLE_TIMESTAMP..MAX_PLAUSIBLE_TIMESTAMP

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
    private const val INT32_BYTES = 4
    private const val UINT16_BYTES = 2
    private const val CRC32_BYTES = 4
    private const val SUMMARY_STEPS_FIELD = 0
    private const val DAILY_SUMMARY_BASE_FIELDS = 21
    private const val DAILY_SUMMARY_V5_FIELDS = 32
    private const val MIN_ACTIVITY_FILE_BYTES = FILE_ID_BYTES + 1 + CRC32_BYTES
    private const val GROUP_PRESENT = 0x08
    private const val MAX_MINUTE_RECORDS = 2_000
    private const val MAX_PLAUSIBLE_STEPS_PER_MINUTE = 1_000
    private const val MAX_PLAUSIBLE_DAILY_STEPS = 100_000
    private const val SECONDS_PER_MINUTE = 60L
    private const val MIN_HEART_RATE = 20
    private const val MAX_HEART_RATE = 250
    private const val MIN_SPO2 = 50
    private const val MAX_SPO2 = 100
    private const val MIN_STRESS = 1
    private const val MAX_STRESS = 100
    private const val INVALID_STRESS_VALUE = 255
    private const val SLEEP_PACKET_HEADER_BYTES = 17
    private const val MIN_SLEEP_SUMMARY_BYTES = 11
    private const val SLEEP_BITMAP_V1_V4_BYTES = 1
    private const val SLEEP_BITMAP_V5_BYTES = 2
    private const val SLEEP_HEADER_BASE_FIELDS = 3
    private const val SLEEP_V5_EXTRA_BYTES = 17
    private const val SLEEP_V5_EXTRA_FIELDS = 5
    private const val MIN_SLEEP_SAMPLE_UNIT = 0L
    private const val MAX_SLEEP_SAMPLE_UNIT = 3_600L
    private const val MAX_SLEEP_SAMPLE_COUNT = 1_440L
    private const val SLEEP_SNORE_SAMPLE_BYTES = 4
    private const val BITS_PER_BYTE = 8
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
    private const val MAX_SLEEP_MINUTES = 24 * 60
    private const val MIN_SLEEP_VERSION = 1
    private const val MAX_SLEEP_VERSION = 5
    private const val MANUAL_SAMPLES_VERSION = 2
    private const val MANUAL_RECORD_HEADER_BYTES = 5
    private const val MANUAL_HEART_RATE = 0x11
    private const val MANUAL_SPO2 = 0x12
    private const val MANUAL_STRESS = 0x13
    private const val MANUAL_TEMPERATURE = 0x44
    private const val TEMPERATURE_SCALE = 100L
    private const val MIN_PLAUSIBLE_TIMESTAMP = 946_684_800L
    private const val MAX_PLAUSIBLE_TIMESTAMP = 4_102_444_800L
    private const val CRC32_BITS = 8
    private const val CRC32_REFLECTED_POLYNOMIAL = 0xedb8_8320L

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
