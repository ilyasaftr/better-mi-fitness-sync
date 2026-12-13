package com.bettermifitness.sync.directble

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class MiWearActivityFilesTest {
    @Test
    fun activityFileIdRoundTripsWithSignedTimezoneAndFlags() {
        val id = MiWearActivityFileId(
            timestampSeconds = TEST_TIMESTAMP,
            timezoneQuarterHours = -28,
            version = 5,
            type = MiWearActivityFileId.TYPE_ACTIVITY,
            subtype = MiWearActivityFileId.SUBTYPE_SLEEP,
            detailType = MiWearActivityFileId.DETAIL_DETAILS,
        )

        assertEquals(id, MiWearActivityFileId.decode(id.encode()))
        assertEquals(MiWearActivityFileKind.SLEEP_DETAILS, id.kind)
    }

    @Test
    fun crc32MatchesStandardCheckValueAndFileCrcIsVerified() {
        val vector = "123456789".encodeToByteArray()
        assertEquals(0xcbf4_3926L, MiWearActivityFileCodec.crc32(vector))

        val file = encodeActivityFile(dailySummaryId(), byteArrayOf(0x80.toByte(), 0, 0, 0, 0, 0xd2.toByte(), 0x04))
        assertTrue(MiWearActivityFileCodec.hasValidCrc(file))
        file[file.lastIndex] = (file.last().toInt() xor 1).toByte()
        assertFalse(MiWearActivityFileCodec.hasValidCrc(file))
        assertNull(MiWearActivityFileCodec.verify(file))
    }

    @Test
    fun dailySummaryV5ReadsStepsFromSyntheticFixture() {
        val id = dailySummaryId()
        val data = encodeActivityFile(
            id,
            byteArrayOf(
                0x80.toByte(), 0, 0, 0,
                0xd2.toByte(), 0x04, 0, 0,
            ),
        )

        val records = assertNotNull(MiWearActivityFileCodec.verify(data, id))
        assertEquals(1, records.recordCount)
        assertEquals(MiWearTimedValue(id.timestampSeconds, 1234), records.dailySteps)
        assertEquals(listOf("steps"), records.summaryFieldKeys)
        val mismatch = assertNotNull(
            MiWearActivityFileCodec.verify(data, id.copy(timestampSeconds = TEST_TIMESTAMP + 60)),
        )
        assertEquals(id, mismatch.fileId)
        assertTrue(mismatch.warningCode.orEmpty().contains("activity_file_id_mismatch"))
    }

    @Test
    fun nonzeroFilePaddingWarnsWithoutDiscardingValidData() {
        val id = dailySummaryId()
        val data = encodeActivityFile(
            id,
            byteArrayOf(0x80.toByte(), 0, 0, 0, 0xd2.toByte(), 0x04, 0, 0),
        )
        data[7] = 1
        rewriteCrc(data)

        val records = assertNotNull(MiWearActivityFileCodec.verify(data, id))
        assertEquals(MiWearTimedValue(id.timestampSeconds, 1234), records.dailySteps)
        assertTrue(records.warningCode.orEmpty().contains("activity_file_padding_nonzero"))
    }

    @Test
    fun dailyDetailsV3ReadsStepsHeartRateSpo2AndStress() {
        val id = MiWearActivityFileId(
            timestampSeconds = TEST_TIMESTAMP,
            timezoneQuarterHours = 0,
            version = 3,
            type = MiWearActivityFileId.TYPE_ACTIVITY,
            subtype = MiWearActivityFileId.SUBTYPE_DAILY,
            detailType = MiWearActivityFileId.DETAIL_DETAILS,
        )
        val data = encodeActivityFile(
            id,
            byteArrayOf(
                0x90.toByte(), 0, 0xc0.toByte(), 0x0c, 0xc0.toByte(),
                12, 0, 72, 96, 37,
            ),
        )

        val records = assertNotNull(MiWearActivityFileCodec.verify(data, id))
        assertEquals(1, records.recordCount)
        assertEquals(12, records.minuteSamples.single().steps)
        assertEquals(72, records.heartRates.single().value)
        assertEquals(96, records.spo2Values.single().value)
        assertEquals(37, records.stressValues.single().value)
    }

    @Test
    fun dailyDetailsV4DecodesSixByteBitmapAndVariableRecordWidths() {
        val id = dailyDetailsId(timestampSeconds = TEST_TIMESTAMP, timezoneQuarterHours = -20)
        val header = byteArrayOf(0xff.toByte(), 0xff.toByte(), 0xf8.toByte(), 0xcf.toByte(), 0xff.toByte(), 0xff.toByte())
        val data = encodeActivityFile(
            id,
            header +
                dailyDetailsV4Record(steps = 12, heartRate = 72, spo2 = 97, stress = 36, extra = true) +
                dailyDetailsV4Record(steps = 0, heartRate = 0, spo2 = 0, stress = 0),
        )

        val records = assertNotNull(MiWearActivityFileCodec.verify(data, id))
        assertEquals(2, records.recordCount)
        assertEquals(mapOf(16 to 1, 17 to 1), records.recordWidthCounts)
        assertEquals(listOf(12, 0), records.minuteSamples.map { it.steps })
        assertEquals(listOf(72), records.heartRates.map { it.value })
        assertEquals(listOf(97), records.spo2Values.map { it.value })
        assertEquals(listOf(36), records.stressValues.map { it.value })
        assertEquals(3, records.minuteSamples.first().activityLevel)
        assertEquals(2, records.minuteSamples.first().activityType)
        assertEquals(TEST_TIMESTAMP, records.minuteSamples.first().timestampSeconds)
        assertEquals(TEST_TIMESTAMP + 60, records.minuteSamples.last().timestampSeconds)

        val previewBuilder = MiWearActivityPreviewBuilder(listOf(id), listOf(id))
        assertTrue(previewBuilder.addFile(records))
        val preview = previewBuilder.build()
        assertEquals(1, preview.nonzeroStepMinuteCount)
        assertEquals(12, preview.nonzeroStepMinuteSum)
        assertEquals(72, preview.minimumHeartRate)
        assertEquals(72, preview.maximumHeartRate)
        assertEquals(3, preview.activityLevelCounts.keys.single())
        assertEquals(2, preview.activityTypeCounts.keys.single())
        assertEquals(36, preview.latestStress?.value)
        assertTrue(preview.diagnosticLines().any { it.contains("nonzero-step-minutes=1 step-sum=12") })
        assertTrue(preview.diagnosticLines().any { it.contains("heart-rate min=72 max=72") })
    }

    @Test
    fun dailySummaryV5ReportsOnlyFieldsMarkedPresent() {
        val id = dailySummaryId()
        val data = encodeActivityFile(id, dailySummaryV5Body(setOf(0, 8, 9, 20), steps = 1234))

        val records = assertNotNull(MiWearActivityFileCodec.verify(data, id))
        assertEquals(MiWearTimedValue(id.timestampSeconds, 1234), records.dailySteps)
        assertEquals(
            listOf("steps", "heart-rate-average", "stress-average", "spo2-average"),
            records.summaryFieldKeys,
        )
        assertNull(records.warningCode)
    }

    @Test
    fun dailySummaryV5LeavesInvalidZeroFieldsUnavailable() {
        val id = dailySummaryId()
        val records = assertNotNull(
            MiWearActivityFileCodec.verify(
                encodeActivityFile(id, dailySummaryV5Body(setOf(8), steps = 0)),
                id,
            ),
        )

        assertNull(records.dailySteps)
        assertEquals(listOf("heart-rate-average"), records.summaryFieldKeys)
        assertEquals("daily_summary_steps_absent", records.warningCode)
    }

    @Test
    fun activityFetcherQueuesByReceivedIdAndDoesNotCountUnlistedOrDuplicateFiles() = runTest {
        val summaryId = dailySummaryId()
        val detailsId = dailyDetailsId(timestampSeconds = TEST_TIMESTAMP + 60)
        val orphanId = detailsId.copy(timestampSeconds = TEST_TIMESTAMP + 120)
        val summaryFile = encodeActivityFile(summaryId, dailySummaryV5Body(setOf(0), steps = 1234))
        val detailsFile = encodeActivityFile(
            detailsId,
            byteArrayOf(0xff.toByte(), 0xff.toByte(), 0xf8.toByte(), 0xcf.toByte(), 0xff.toByte(), 0xff.toByte()) +
                dailyDetailsV4Record(steps = 10, heartRate = 70, spo2 = 96, stress = 35),
        )
        val orphanFile = encodeActivityFile(
            orphanId,
            byteArrayOf(0xff.toByte(), 0xff.toByte(), 0xf8.toByte(), 0xcf.toByte(), 0xff.toByte(), 0xff.toByte()) +
                (0 until 4).fold(ByteArray(0)) { bytes, _ ->
                    bytes + dailyDetailsV4Record(steps = 0, heartRate = 0, spo2 = 0, stress = 0)
                },
        )
        val packets = mutableListOf(
            chunk(total = 1, number = 1, payload = orphanFile),
            chunk(total = 1, number = 1, payload = detailsFile),
            chunk(total = 1, number = 1, payload = detailsFile),
            chunk(total = 1, number = 1, payload = summaryFile),
        )
        val requestedFiles = mutableListOf<MiWearActivityFileId>()
        val logs = mutableListOf<String>()
        val fetcher = MiWearActivityFileFetcher(
            updateDiagnosticStage = {},
            onProgress = {},
            onLog = { logs.add(it) },
            requestFileList = { today -> if (today) listOf(summaryId, detailsId) else emptyList() },
            requestFile = { requestedFiles += it },
            nextChunk = { if (packets.isEmpty()) null else packets.removeAt(0) },
            previewLines = { emptyList() },
        )

        val preview = fetcher.fetch()

        assertEquals(listOf(summaryId), requestedFiles)
        assertEquals(2, preview.downloadedFileCount)
        assertEquals(1, preview.recordCounts["daily-details"])
        assertEquals(1, preview.recordCounts["heart-rate"])
        assertEquals(1, preview.recordCounts["spo2"])
        assertEquals(1, preview.recordCounts["stress"])
        assertTrue(logs.any { it.contains("pending-unrequested=1") })
        assertTrue(logs.any { it.contains("duplicate=true") })
        assertTrue(logs.any { it.contains("nonzero-step-minutes=1 step-sum=10") })
    }

    @Test
    fun sleepDetailsV2ReadsLatestStagePacket() {
        val id = MiWearActivityFileId(
            timestampSeconds = TEST_TIMESTAMP,
            timezoneQuarterHours = 0,
            version = 2,
            type = MiWearActivityFileId.TYPE_ACTIVITY,
            subtype = MiWearActivityFileId.SUBTYPE_SLEEP,
            detailType = MiWearActivityFileId.DETAIL_DETAILS,
        )
        val packet = byteArrayOf(
            0xfb.toByte(), 0xfa.toByte(), 0xfc.toByte(), 0xff.toByte(),
            17,
        ) + littleEndian64(TEST_TIMESTAMP) + byteArrayOf(
            0, 17, 0, 8,
            0x10, 60, 0x20, 90, 0x30, 30, 0x00, 15,
        )
        val header = byteArrayOf(
            0xf8.toByte(), 0,
        ) + littleEndian32(TEST_TIMESTAMP) + littleEndian32(TEST_TIMESTAMP + 195 * 60) +
            sleepSampleBlock(60, 2, TEST_TIMESTAMP, byteArrayOf(70, 71)) +
            sleepSampleBlock(60, 2, TEST_TIMESTAMP, byteArrayOf(96, 97))
        val data = encodeActivityFile(id, header + packet)

        val records = assertNotNull(MiWearActivityFileCodec.verify(data, id))
        assertEquals(1, records.recordCount)
        assertEquals(71, records.heartRates.last().value)
        assertEquals(TEST_TIMESTAMP + 60, records.heartRates.last().timestampSeconds)
        assertEquals(97, records.spo2Values.last().value)
        assertEquals(4, records.sleep?.stageRecords)
        assertEquals(180, records.sleep?.totalSleepMinutes)
        assertEquals(90, records.sleep?.deepMinutes)
        assertEquals(60, records.sleep?.lightMinutes)
        assertEquals(30, records.sleep?.remMinutes)
        assertEquals(15, records.sleep?.awakeMinutes)
        val previewBuilder = MiWearActivityPreviewBuilder(listOf(id), listOf(id))
        assertTrue(previewBuilder.addFile(records))
        assertTrue(
            previewBuilder.build().diagnosticLines()
                .any { it.contains("sleep-stage-minutes deep=90 light=60 rem=30 awake=15") },
        )
    }

    @Test
    fun manualSamplesV2ReadsHeartRateSpo2AndStressAndAllowsEmptyFiles() {
        val id = MiWearActivityFileId(
            timestampSeconds = TEST_TIMESTAMP,
            timezoneQuarterHours = 0,
            version = 2,
            type = MiWearActivityFileId.TYPE_ACTIVITY,
            subtype = MiWearActivityFileId.SUBTYPE_MANUAL,
            detailType = MiWearActivityFileId.DETAIL_DETAILS,
        )
        val records = assertNotNull(
            MiWearActivityFileCodec.verify(
                encodeActivityFile(
                    id,
                    manualRecord(TEST_TIMESTAMP, 0x11, 72) +
                        manualRecord(TEST_TIMESTAMP + 60, 0x12, 97) +
                        manualRecord(TEST_TIMESTAMP + 120, 0x13, 35),
                ),
                id,
            ),
        )
        assertEquals(3, records.recordCount)
        assertEquals(72, records.heartRates.single().value)
        assertEquals(97, records.spo2Values.single().value)
        assertEquals(35, records.stressValues.single().value)

        val empty = assertNotNull(MiWearActivityFileCodec.verify(encodeActivityFile(id, byteArrayOf()), id))
        assertEquals(0, empty.recordCount)
    }

    @Test
    fun chunkAssemblerRequiresOrderedCompleteFile() {
        val assembler = MiWearActivityChunkAssembler()
        assertTrue(assembler.append(chunk(total = 2, number = 1, payload = byteArrayOf(1, 2))) is
            MiWearActivityChunkResult.Progress)
        val complete = assembler.append(chunk(total = 2, number = 2, payload = byteArrayOf(3, 4)))
        assertTrue(complete is MiWearActivityChunkResult.Complete)
        assertTrue(complete.bytes.contentEquals(byteArrayOf(1, 2, 3, 4)))

        val outOfOrder = MiWearActivityChunkAssembler().append(
            chunk(total = 2, number = 2, payload = byteArrayOf(1)),
        )
        assertEquals(
            "activity_chunk_first_missing",
            (outOfOrder as MiWearActivityChunkResult.Failure).code,
        )
    }

    @Test
    fun activityCommandsUseHealthFileFieldsAndParseSevenByteIds() {
        val id = dailySummaryId()
        assertEquals(
            "0808100152042A020800",
            MiWearProto.activityFileListTodayRequest().hex(),
        )
        assertEquals("08081002", MiWearProto.activityFileListPastRequest().hex())
        assertEquals(
            "0808100352091207${id.encode().hex()}",
            MiWearProto.activityFileRequest(id).hex(),
        )

        val response = byteArrayOf(
            0x08, 0x08, 0x10, 0x01, 0x52, 0x09, 0x12, 0x07,
        ) + id.encode()
        val parsed = assertNotNull(MiWearProto.parseCommand(response))
        assertEquals(listOf(id), parsed.activityFileIds)
        assertFalse(parsed.activityFileIdListMalformed)
    }

    @Test
    fun activityListParserAcceptsRepeatedIdsAndRejectsMalformedFieldLengths() {
        val first = dailySummaryId()
        val second = first.copy(timestampSeconds = TEST_TIMESTAMP + 60)
        val response = byteArrayOf(
            0x08, 0x08, 0x10, 0x01, 0x52, 0x12,
            0x12, 0x07,
        ) + first.encode() + byteArrayOf(0x12, 0x07) + second.encode()

        val parsed = assertNotNull(MiWearProto.parseCommand(response))
        assertEquals(listOf(first, second), parsed.activityFileIds)

        val malformed = byteArrayOf(0x08, 0x08, 0x10, 0x01, 0x52, 0x08, 0x12, 0x06, 1, 2, 3, 4, 5, 6)
        assertTrue(assertNotNull(MiWearProto.parseCommand(malformed)).activityFileIdListMalformed)
    }

    @Test
    fun previewSelectionOnlyFetchesTodayAndLatestSupportedPastFiles() {
        val todaySummary = dailySummaryId()
        val todayDetails = todaySummary.copy(
            version = 3,
            detailType = MiWearActivityFileId.DETAIL_DETAILS,
        )
        val todayList = listOf(todayDetails, todaySummary)
        val oldSleep = MiWearActivityFileId(
            timestampSeconds = TEST_TIMESTAMP - 86_400,
            timezoneQuarterHours = 0,
            version = 2,
            type = MiWearActivityFileId.TYPE_ACTIVITY,
            subtype = MiWearActivityFileId.SUBTYPE_SLEEP,
            detailType = MiWearActivityFileId.DETAIL_DETAILS,
        )
        val newestSleep = oldSleep.copy(timestampSeconds = TEST_TIMESTAMP - 43_200)
        val workout = MiWearActivityFileId(
            timestampSeconds = TEST_TIMESTAMP,
            timezoneQuarterHours = 0,
            version = 1,
            type = MiWearActivityFileId.TYPE_SPORTS,
            subtype = 1,
            detailType = MiWearActivityFileId.DETAIL_DETAILS,
        )

        assertEquals(
            listOf(newestSleep, todaySummary, todayDetails),
            MiWearActivityFileSelection.select(todayList, listOf(oldSleep, newestSleep, workout)),
        )
    }

    private fun dailySummaryId() = MiWearActivityFileId(
        timestampSeconds = TEST_TIMESTAMP,
        timezoneQuarterHours = 0,
        version = 5,
        type = MiWearActivityFileId.TYPE_ACTIVITY,
        subtype = MiWearActivityFileId.SUBTYPE_DAILY,
        detailType = MiWearActivityFileId.DETAIL_SUMMARY,
    )

    private fun dailyDetailsId(
        timestampSeconds: Long,
        timezoneQuarterHours: Int = 0,
    ) = MiWearActivityFileId(
        timestampSeconds = timestampSeconds,
        timezoneQuarterHours = timezoneQuarterHours,
        version = 4,
        type = MiWearActivityFileId.TYPE_ACTIVITY,
        subtype = MiWearActivityFileId.SUBTYPE_DAILY,
        detailType = MiWearActivityFileId.DETAIL_DETAILS,
    )

    private fun dailyDetailsV4Record(
        steps: Int,
        heartRate: Int,
        spo2: Int,
        stress: Int,
        extra: Boolean = false,
    ): ByteArray {
        val group0 = steps or if (extra) 0x4000 else 0
        val activity = (3 shl 5) or 2
        return littleEndian16(group0) +
            byteArrayOf(8, activity.toByte()) +
            littleEndian16(0x1234) +
            byteArrayOf(heartRate.toByte(), 9) +
            littleEndian16(0x4567) +
            byteArrayOf(spo2.toByte(), stress.toByte()) +
            (if (extra) byteArrayOf(0x55) else byteArrayOf()) +
            littleEndian16(0x2345) +
            littleEndian16(0x6789)
    }

    private fun dailySummaryV5Body(
        presentFields: Set<Int>,
        steps: Int,
    ): ByteArray {
        val header = ByteArray(4)
        presentFields.forEach { field ->
            val byteIndex = field / 8
            val bit = 7 - field % 8
            header[byteIndex] = (header[byteIndex].toInt() or (1 shl bit)).toByte()
        }
        val slotSizes = intArrayOf(
            4, 2, 1, 1, 1, 4, 1, 4, 1, 1, 1, 1, 3, 2, 2, 1,
            1, 4, 1, 4, 1, 2, 2, 1, 1, 1, 1, 2, 1, 1, 2, 2,
        )
        val values = ByteArray(slotSizes.sum())
        ByteArray(4) { index -> (steps ushr (index * 8)).toByte() }
            .copyInto(values)
        return header + values
    }

    private fun littleEndian16(value: Int): ByteArray =
        byteArrayOf(value.toByte(), (value ushr 8).toByte())

    private fun encodeActivityFile(id: MiWearActivityFileId, body: ByteArray): ByteArray {
        val withoutCrc = id.encode() + byteArrayOf(0) + body
        val crc = MiWearActivityFileCodec.crc32(withoutCrc)
        return withoutCrc + byteArrayOf(
            crc.toByte(),
            (crc ushr 8).toByte(),
            (crc ushr 16).toByte(),
            (crc ushr 24).toByte(),
        )
    }

    private fun rewriteCrc(file: ByteArray) {
        val crc = MiWearActivityFileCodec.crc32(file.copyOfRange(0, file.size - 4))
        repeat(4) { index -> file[file.size - 4 + index] = (crc ushr (index * 8)).toByte() }
    }

    private fun chunk(total: Int, number: Int, payload: ByteArray): ByteArray =
        byteArrayOf(total.toByte(), 0, number.toByte(), 0) + payload

    private fun manualRecord(timestamp: Long, kind: Int, value: Int): ByteArray =
        ByteArray(4) { index -> (timestamp ushr (index * 8)).toByte() } +
            byteArrayOf(kind.toByte(), value.toByte())

    private fun sleepSampleBlock(unitSeconds: Int, count: Int, firstTimestamp: Long, values: ByteArray): ByteArray =
        byteArrayOf(unitSeconds.toByte(), 0, count.toByte(), 0) +
            littleEndian32(firstTimestamp) + values

    private fun littleEndian32(value: Long): ByteArray =
        ByteArray(4) { index -> (value ushr (index * 8)).toByte() }

    private fun littleEndian64(value: Long): ByteArray =
        ByteArray(8) { index -> (value ushr (index * 8)).toByte() }

    private fun ByteArray.hex(): String = joinToString("") { byte ->
        val value = byte.toInt() and 0xff
        "${HEX[value ushr 4]}${HEX[value and 0x0f]}"
    }

    private companion object {
        const val TEST_TIMESTAMP = 1_700_000_000L
        const val HEX = "0123456789ABCDEF"
    }
}
