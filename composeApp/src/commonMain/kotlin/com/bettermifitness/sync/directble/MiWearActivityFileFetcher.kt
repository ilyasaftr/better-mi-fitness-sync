package com.bettermifitness.sync.directble

import kotlin.time.Clock

internal class MiWearActivityFileFetcher(
    private val updateDiagnosticStage: (DirectBleProgress) -> Unit,
    private val onProgress: (DirectBleProgress) -> Unit,
    private val onLog: (String) -> Unit,
    private val requestFileList: suspend (today: Boolean) -> List<MiWearActivityFileId>,
    private val requestFile: suspend (MiWearActivityFileId) -> Unit,
    private val nextChunk: suspend (timeoutMillis: Long) -> ByteArray?,
    private val previewLines: (MiWearActivityPreview) -> List<String> = { it.displayLines() },
    private val nowEpochSeconds: () -> Long = { Clock.System.now().epochSeconds },
    private val lookbackDays: Int = MiWearActivityFileSelection.LOOKBACK_DAYS,
) {
    private val queuedFiles = linkedMapOf<MiWearActivityFileId, MiWearActivityFileRecords>()

    suspend fun fetch(): MiWearActivityPreview {
        queuedFiles.clear()
        updateDiagnosticStage(DirectBleProgress.FETCHING_ACTIVITY)
        onProgress(DirectBleProgress.FETCHING_ACTIVITY)
        onLog("activity fetch started app-file-ack=deferred-until-health-write")

        val todayIds = requestFileList(true)
        val pastIds = requestFileList(false)
        val allIds = (todayIds + pastIds).distinct()
        val selectedIds = MiWearActivityFileSelection.select(
            today = todayIds,
            past = pastIds,
            nowEpochSeconds = nowEpochSeconds(),
            lookbackDays = lookbackDays,
        )
        val typeCounts = allIds.groupingBy { it.kind.label }.eachCount().entries
            .sortedBy { it.key }
            .joinToString { "${it.key}=${it.value}" }
            .ifBlank { "none" }
        onLog(
            "activity lists today=${todayIds.size} past=${pastIds.size} unique=${allIds.size} " +
                "selected=${selectedIds.size} lookback-days=$lookbackDays " +
                "selection-limit=${MiWearActivityFileSelection.MAX_SELECTED_FILES} types=$typeCounts",
        )

        val preview = MiWearActivityPreviewBuilder(allIds, selectedIds)
        val selectedIdSet = selectedIds.toSet()
        selectedIds.forEachIndexed { index, fileId ->
            downloadActivityFile(fileId, index + 1, selectedIds.size, selectedIdSet, preview)
        }
        if (queuedFiles.isNotEmpty()) {
            val pendingTypes = queuedFiles.values.groupingBy { it.fileId.kind.label }.eachCount().entries
                .sortedBy { it.key }
                .joinToString { "${it.key}=${it.value}" }
            onLog("activity file queue pending-unrequested=${queuedFiles.size} types=$pendingTypes")
        }
        queuedFiles.clear()
        return preview.build().also { result ->
            previewLines(result).forEach(onLog)
            result.diagnosticLines().forEach(onLog)
            onLog("activity fetch complete app-file-ack=deferred-until-health-write")
        }
    }

    private suspend fun downloadActivityFile(
        fileId: MiWearActivityFileId,
        index: Int,
        total: Int,
        selectedFileIds: Set<MiWearActivityFileId>,
        preview: MiWearActivityPreviewBuilder,
    ) {
        queuedFiles.remove(fileId)?.let { records ->
            val added = preview.addFile(records)
            onLog(
                "activity file consumed queued=true kind=${fileId.kind.label} " +
                    "records=${records.recordCount} duplicate=${!added}",
            )
            return
        }
        if (preview.hasFile(fileId)) {
            onLog("activity file already received kind=${fileId.kind.label}")
            return
        }
        for (attempt in 1..MAX_ACTIVITY_FILE_ATTEMPTS) {
            onLog(
                "tx activity-file request=$index/$total kind=${fileId.kind.label} " +
                "version=${fileId.version} attempt=$attempt",
            )
            requestFile(fileId)
            val failureCode = receiveActivityFile(fileId, selectedFileIds, preview)
            if (failureCode == null) return
            if (attempt < MAX_ACTIVITY_FILE_ATTEMPTS) {
                onLog("activity file retry kind=${fileId.kind.label} code=$failureCode")
            } else {
                preview.addFailure(fileId, failureCode)
                onLog("activity file skipped kind=${fileId.kind.label} code=$failureCode")
            }
        }
    }

    private suspend fun receiveActivityFile(
        expectedId: MiWearActivityFileId,
        selectedFileIds: Set<MiWearActivityFileId>,
        preview: MiWearActivityPreviewBuilder,
    ): String? {
        val assembler = MiWearActivityChunkAssembler()
        var unexpectedFiles = 0
        while (unexpectedFiles < MAX_UNEXPECTED_ACTIVITY_FILES) {
            val packet = nextChunk(ACTIVITY_CHUNK_TIMEOUT_MS)
            if (packet == null) {
                onLog("timeout stage=activity-file kind=${expectedId.kind.label} code=activity_file_timeout")
                return "activity_file_timeout"
            }
            val result = assembler.append(packet)
            packet.fill(0)
            when (result) {
                is MiWearActivityChunkResult.Progress -> onLog(
                    "activity chunk=${result.chunkNumber}/${result.totalChunks} bytes=${result.bytesReceived}",
                )
                is MiWearActivityChunkResult.Failure -> {
                    onLog("activity chunk rejected code=${result.code}")
                    return result.code
                }
                is MiWearActivityChunkResult.Complete -> {
                    val processed = processCompletedFile(result.bytes, expectedId, selectedFileIds, preview)
                    if (processed.failureCode != null) return processed.failureCode
                    if (processed.requestMatched) return null
                    unexpectedFiles++
                }
            }
        }
        return "activity_file_mismatch_limit"
    }

    private fun processCompletedFile(
        fileBytes: ByteArray,
        expectedId: MiWearActivityFileId,
        selectedFileIds: Set<MiWearActivityFileId>,
        preview: MiWearActivityPreviewBuilder,
    ): ActivityFileProcessingResult {
        try {
            if (!MiWearActivityFileCodec.hasValidCrc(fileBytes)) {
                onLog("activity file rejected code=activity_file_crc32_failed")
                return ActivityFileProcessingResult(failureCode = "activity_file_crc32_failed")
            }
            val records = MiWearActivityFileCodec.verify(fileBytes)
                ?: run {
                    onLog("activity file rejected code=activity_file_invalid")
                    return ActivityFileProcessingResult(failureCode = "activity_file_invalid")
                }
            val requestMatched = records.fileId == expectedId
            val duplicate = preview.hasFile(records.fileId) || records.fileId in queuedFiles
            val queued = !requestMatched && !duplicate && queuedFiles.size < MAX_QUEUED_ACTIVITY_FILES
            if (queued) queuedFiles[records.fileId] = records
            val added = if (requestMatched) preview.addFile(records) else false
            val recordWidths = records.recordWidthCounts.entries.sortedBy { it.key }
                .joinToString { "${it.key}:${it.value}" }
                .ifBlank { "none" }
            onLog(
                "activity file crc32=ok kind=${records.fileId.kind.label} subtype=${records.fileId.subtype} " +
                    "version=${records.fileId.version} records=${records.recordCount} " +
                    "requested-match=$requestMatched duplicate=$duplicate queued=$queued " +
                    "requested-later=${records.fileId in selectedFileIds} record-widths=$recordWidths" +
                    (records.warningCode?.let { " warning=$it" } ?: ""),
            )
            if (records.fileId.kind == MiWearActivityFileKind.DAILY_SUMMARY) {
                onLog(
                    "activity summary field-keys=" +
                        records.summaryFieldKeys.joinToString().ifBlank { "none" },
                )
            }
            if (!requestMatched) {
                onLog(
                    "activity file id mismatch requested=${expectedId.kind.label} " +
                        "received=${records.fileId.kind.label}",
                )
            }
            return ActivityFileProcessingResult(requestMatched = requestMatched)
        } finally {
            fileBytes.fill(0)
        }
    }

    private data class ActivityFileProcessingResult(
        val requestMatched: Boolean = false,
        val failureCode: String? = null,
    )

    private companion object {
        const val ACTIVITY_CHUNK_TIMEOUT_MS = 5_000L
        const val MAX_ACTIVITY_FILE_ATTEMPTS = 2
        const val MAX_UNEXPECTED_ACTIVITY_FILES = 4
        const val MAX_QUEUED_ACTIVITY_FILES = 32
    }
}
