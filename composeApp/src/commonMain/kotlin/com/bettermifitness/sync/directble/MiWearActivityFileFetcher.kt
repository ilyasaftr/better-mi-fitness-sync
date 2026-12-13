package com.bettermifitness.sync.directble

internal class MiWearActivityFileFetcher(
    private val updateDiagnosticStage: (DirectBleProgress) -> Unit,
    private val onProgress: (DirectBleProgress) -> Unit,
    private val onLog: (String) -> Unit,
    private val requestFileList: suspend (today: Boolean) -> List<MiWearActivityFileId>,
    private val requestFile: suspend (MiWearActivityFileId) -> Unit,
    private val nextChunk: suspend (timeoutMillis: Long) -> ByteArray?,
) {
    suspend fun fetch(): MiWearActivityPreview {
        updateDiagnosticStage(DirectBleProgress.FETCHING_ACTIVITY)
        onProgress(DirectBleProgress.FETCHING_ACTIVITY)
        onLog("activity fetch started health-write=disabled app-file-ack=not-sent")

        val todayIds = requestFileList(true)
        val pastIds = requestFileList(false)
        val allIds = (todayIds + pastIds).distinct()
        val selectedIds = MiWearActivityFileSelection.select(todayIds, pastIds)
        val typeCounts = allIds.groupingBy { it.kind.label }.eachCount().entries
            .sortedBy { it.key }
            .joinToString { "${it.key}=${it.value}" }
            .ifBlank { "none" }
        onLog(
            "activity lists today=${todayIds.size} past=${pastIds.size} unique=${allIds.size} " +
                "selected=${selectedIds.size} types=$typeCounts",
        )

        val preview = MiWearActivityPreviewBuilder(allIds, selectedIds)
        selectedIds.forEachIndexed { index, fileId ->
            downloadActivityFile(fileId, index + 1, selectedIds.size, preview)
        }
        return preview.build().also { result ->
            result.displayLines().forEach(onLog)
            onLog("activity fetch complete app-file-ack=not-sent health-write=disabled")
        }
    }

    private suspend fun downloadActivityFile(
        fileId: MiWearActivityFileId,
        index: Int,
        total: Int,
        preview: MiWearActivityPreviewBuilder,
    ) {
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
            val failureCode = receiveActivityFile(fileId, preview)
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
                    val processed = processCompletedFile(result.bytes, expectedId, preview)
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
        preview: MiWearActivityPreviewBuilder,
    ): ActivityFileProcessingResult {
        try {
            if (!MiWearActivityFileCodec.hasValidCrc(fileBytes)) {
                onLog("activity file rejected code=activity_file_crc32_failed")
                return ActivityFileProcessingResult(failureCode = "activity_file_crc32_failed")
            }
            val records = MiWearActivityFileCodec.verify(fileBytes, expectedId)
                ?: run {
                    onLog("activity file rejected code=activity_file_invalid")
                    return ActivityFileProcessingResult(failureCode = "activity_file_invalid")
                }
            val requestMatched = records.fileId == expectedId
            val added = preview.addFile(records)
            onLog(
                "activity file crc32=ok kind=${records.fileId.kind.label} records=${records.recordCount} " +
                    "requested-match=$requestMatched duplicate=${!added}" +
                    (records.warningCode?.let { " warning=$it" } ?: ""),
            )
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
    }
}
