package com.bettermifitness.sync.directble

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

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
        val preview = MiWearActivityPreviewBuilder(listOf(id), listOf(id)).apply { addFile(records) }.build()
        assertTrue(preview.displayLines().any { it.startsWith("Latest heart rate: 72 bpm at ") })
        assertTrue(preview.displayLines().any { it.startsWith("Latest SpO2: 97% at ") })
        assertTrue(preview.displayLines().any { it.startsWith("Latest stress: 35 at ") })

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
