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
            dailySummaryV5Body(setOf(0), steps = 1234, availableSlotBytes = 53),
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
        val data = encodeActivityFile(id, dailySummaryV5Body(setOf(0), steps = 1234))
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
    fun dailyDetailsV4ReadsDistanceAndActiveCaloriesWithFieldValidity() {
        val id = dailyDetailsId(timestampSeconds = TEST_TIMESTAMP)
        val header = byteArrayOf(0x9a.toByte(), 0xec.toByte(), 0xc0.toByte(), 0x0c, 0xc0.toByte(), 0)
        val record = littleEndian16(12) +
            byteArrayOf(3, ((4 shl 5) or 7).toByte()) +
            littleEndian16(123) +
            byteArrayOf(80, 97, 42)
        val parsed = assertNotNull(MiWearActivityFileCodec.verify(encodeActivityFile(id, header + record), id))

        assertEquals(12, parsed.minuteSamples.single().steps)
        assertEquals(3, parsed.minuteSamples.single().activeCaloriesKcal)
        assertEquals(123, parsed.minuteSamples.single().distanceMeters)
        assertEquals(80, parsed.minuteSamples.single().heartRate)
        assertEquals(97, parsed.minuteSamples.single().spo2)
        assertEquals(42, parsed.minuteSamples.single().stress)
    }

    @Test
    fun dailySummaryV5ReadsRestingHeartRateAndDailyHealthAggregates() {
        val id = dailySummaryId()
        val slots = mapOf(
            0 to 7452L,
            1 to 940L,
            3 to 62L,
            4 to 120L,
            5 to TEST_TIMESTAMP + 1_200,
            6 to 50L,
            7 to TEST_TIMESTAMP + 600,
            13 to 1052L,
            16 to 99L,
            17 to TEST_TIMESTAMP + 900,
            18 to 92L,
            19 to TEST_TIMESTAMP + 300,
            20 to 96L,
        )
        val present = slots.keys
        val body = dailySummaryV5Body(present, steps = 7452, valuesBySlot = slots, availableSlotBytes = 53)
        val parsed = assertNotNull(MiWearActivityFileCodec.verify(encodeActivityFile(id, body), id))

        assertEquals(7452, parsed.dailySteps?.value)
        assertEquals(62, parsed.dailySummary?.restingHeartRateBpm)
        assertEquals(940, parsed.dailySummary?.activeCaloriesKcal)
        assertEquals(1052, parsed.dailySummary?.totalCaloriesKcal)
        assertEquals(listOf(50, 120), parsed.heartRates.map { it.value })
        assertEquals(listOf(92, 99), parsed.spo2Values.map { it.value })
        assertEquals(57, body.size)
        assertNull(parsed.warningCode)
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
            nowEpochSeconds = { TEST_TIMESTAMP },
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
    fun sleepDetailsV6ReadsSamplesAndCumulativeStagePacket() {
        val id = MiWearActivityFileId(
            timestampSeconds = TEST_TIMESTAMP,
            timezoneQuarterHours = 0,
            version = 6,
            type = MiWearActivityFileId.TYPE_ACTIVITY,
            subtype = MiWearActivityFileId.SUBTYPE_SLEEP,
            detailType = MiWearActivityFileId.DETAIL_SUMMARY,
        )
        val bed = TEST_TIMESTAMP + 10_000
        val wake = bed + 8 * 3_600
        val fixedHeader = byteArrayOf(0xdf.toByte(), 0xff.toByte(), 0xfc.toByte(), 0) +
            littleEndian32(bed) +
            littleEndian32(wake) +
            byteArrayOf(1) +
            ByteArray(17 + 24)
        val heartRateBlock = sleepSampleBlock(60, 2, bed, byteArrayOf(0, 80))
        val spo2Block = sleepSampleBlock(60, 2, bed, byteArrayOf(0, 97))
        val snoreBlock = sleepSampleBlock(600, 1, bed, littleEndian16(0))
        val stagePayload = byteArrayOf(0x20, 0x03, 0x10, 0x05)
        val emptyType18 = sleepPacket(bed, 18, byteArrayOf(), declaredLength = 1, includePayload = false)
        val stagePacket = sleepPacket(bed, 17, stagePayload)
        val file = encodeActivityFile(
            id,
            fixedHeader + heartRateBlock + spo2Block + snoreBlock + emptyType18 + stagePacket,
        )

        val records = assertNotNull(MiWearActivityFileCodec.verify(file, id))

        assertEquals(listOf(80), records.heartRates.map { it.value })
        assertEquals(listOf(97), records.spo2Values.map { it.value })
        assertEquals(
            listOf(3L, 5L),
            records.sleep?.stages?.map { (it.endSeconds - it.startSeconds) / 60 },
        )
        assertEquals(listOf(2, 3), records.sleep?.stages?.map { it.stage })
        assertEquals(8, records.sleep?.deepMinutes?.plus(records.sleep.lightMinutes))
        assertNull(records.warningCode)
    }

    @Test
    fun sleepStagesV2BuildsStageIntervalsToWakeTime() {
        val id = MiWearActivityFileId(
            timestampSeconds = TEST_TIMESTAMP,
            timezoneQuarterHours = 0,
            version = 2,
            type = MiWearActivityFileId.TYPE_ACTIVITY,
            subtype = MiWearActivityFileId.SUBTYPE_SLEEP_STAGES,
            detailType = MiWearActivityFileId.DETAIL_DETAILS,
        )
        val bed = TEST_TIMESTAMP + 20_000
        val wake = bed + 20 * 60
        val body = ByteArray(29) { 0xff.toByte() }
        littleEndian16(20).copyInto(body, 7)
        littleEndian32(bed).copyInto(body, 9)
        littleEndian32(wake).copyInto(body, 13)
        littleEndian16(4).copyInto(body, 20)
        littleEndian16(8).copyInto(body, 22)
        littleEndian16(3).copyInto(body, 24)
        littleEndian16(5).copyInto(body, 26)
        val stages = listOf(0L to 2, 4 * 60L to 3, 12 * 60L to 4, 15 * 60L to 5)
        val stageBytes = stages.fold(ByteArray(0)) { bytes, (offset, stage) ->
            bytes + littleEndian32(bed + offset) + byteArrayOf(stage.toByte())
        }
        val records = assertNotNull(
            MiWearActivityFileCodec.verify(encodeActivityFile(id, body + stageBytes), id),
        )

        assertEquals(4, records.sleep?.stageRecords)
        assertEquals(listOf(2, 3, 4, 5), records.sleep?.stages?.map { it.stage })
        assertEquals(
            listOf(4L, 8L, 3L, 5L),
            records.sleep?.stages?.map { (it.endSeconds - it.startSeconds) / 60 },
        )
        assertEquals(wake, records.sleep?.endSeconds)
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
                        manualRecord(TEST_TIMESTAMP + 120, 0x13, 35) +
                        manualRecord32(TEST_TIMESTAMP + 180, 0x44, 3674),
                ),
                id,
            ),
        )
        assertEquals(4, records.recordCount)
        assertEquals(72, records.heartRates.single().value)
        assertEquals(97, records.spo2Values.single().value)
        assertEquals(35, records.stressValues.single().value)
        assertEquals(36.74, records.temperatureValues.single().value, 0.0001)

        val empty = assertNotNull(MiWearActivityFileCodec.verify(encodeActivityFile(id, byteArrayOf()), id))
        assertEquals(0, empty.recordCount)
    }

    @Test
    fun manualSamplesV1ValidatesZeroPaddingAndRejectsUnknownTypes() {
        val id = MiWearActivityFileId(
            timestampSeconds = TEST_TIMESTAMP,
            timezoneQuarterHours = 0,
            version = 1,
            type = MiWearActivityFileId.TYPE_ACTIVITY,
            subtype = MiWearActivityFileId.SUBTYPE_MANUAL,
            detailType = MiWearActivityFileId.DETAIL_DETAILS,
        )
        val body = byteArrayOf(0xff.toByte()) +
            manualRecord(TEST_TIMESTAMP, 0x02, 97) +
            manualRecord(TEST_TIMESTAMP + 60, 0x03, 35)
        val file = encodeActivityFile(id, body)
        val parsed = assertNotNull(MiWearActivityFileCodec.verify(file, id))
        assertEquals(97, parsed.spo2Values.single().value)
        assertEquals(35, parsed.stressValues.single().value)

        val nonzeroPad = file.copyOf().also {
            it[id.encode().size] = 1
            rewriteCrc(it)
        }
        assertEquals(
            "manual_samples_v1_padding_nonzero",
            MiWearActivityFileCodec.verify(nonzeroPad, id)?.warningCode,
        )

        val unknownType = encodeActivityFile(id.copy(version = 2), manualRecord(TEST_TIMESTAMP, 0x21, 4))
        assertEquals(
            "manual_samples_v2_type_unknown",
            MiWearActivityFileCodec.verify(unknownType)?.warningCode,
        )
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
        assertEquals(
            "0808100552091A07${id.encode().hex()}",
            MiWearProto.activityFileAckRequest(id).hex(),
        )

        val response = byteArrayOf(
            0x08, 0x08, 0x10, 0x01, 0x52, 0x09, 0x12, 0x07,
        ) + id.encode()
        val parsed = assertNotNull(MiWearProto.parseCommand(response))
        assertEquals(listOf(id), parsed.activityFileIds)
        assertFalse(parsed.activityFileIdListMalformed)
    }

    @Test
    fun acknowledgementCandidatesRequireSettledParsedFiles() {
        val now = TEST_TIMESTAMP + MiWearActivityFileAcknowledger.MIN_SETTLED_AGE_SECONDS
        val settled = MiWearActivityFileRecords(
            fileId = dailySummaryId(),
            recordCount = 1,
        )
        val young = settled.copy(fileId = settled.fileId.copy(timestampSeconds = now - 60))
        val malformed = settled.copy(warningCode = "fixture-malformed")
        val unknown = settled.copy(
            fileId = settled.fileId.copy(type = 0, subtype = 1, detailType = 3),
        )

        assertEquals(
            listOf(settled.fileId),
            MiWearActivityFileAcknowledger.eligibleFiles(
                listOf(settled, young, malformed, unknown),
                now,
            ),
        )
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
    fun previewSelectionFetchesSupportedFilesWithinSevenDays() {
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
        val tooOldSleep = oldSleep.copy(timestampSeconds = TEST_TIMESTAMP - 8 * 86_400)
        val workout = MiWearActivityFileId(
            timestampSeconds = TEST_TIMESTAMP,
            timezoneQuarterHours = 0,
            version = 1,
            type = MiWearActivityFileId.TYPE_SPORTS,
            subtype = 1,
            detailType = MiWearActivityFileId.DETAIL_DETAILS,
        )
        val workoutSummary = workout.copy(
            timestampSeconds = TEST_TIMESTAMP - 3_600,
            subtype = 0x16,
            version = 5,
            detailType = MiWearActivityFileId.DETAIL_SUMMARY,
        )

        assertEquals(
            listOf(oldSleep, newestSleep, workoutSummary, todaySummary, todayDetails),
            MiWearActivityFileSelection.select(
                todayList,
                listOf(oldSleep, newestSleep, tooOldSleep, workout, workoutSummary),
                TEST_TIMESTAMP,
            ),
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
        valuesBySlot: Map<Int, Long> = mapOf(0 to steps.toLong()),
        availableSlotBytes: Int = 57,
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
        valuesBySlot.forEach { (slot, value) ->
            val offset = slotSizes.take(slot).sum()
            repeat(slotSizes[slot]) { index ->
                values[offset + index] = (value ushr (index * 8)).toByte()
            }
        }
        return header + values.copyOf(availableSlotBytes)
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

    private fun manualRecord32(timestamp: Long, kind: Int, value: Int): ByteArray =
        ByteArray(4) { index -> (timestamp ushr (index * 8)).toByte() } +
            byteArrayOf(kind.toByte()) +
            littleEndian32(value.toLong())

    private fun sleepSampleBlock(unitSeconds: Int, count: Int, firstTimestamp: Long, values: ByteArray): ByteArray =
        byteArrayOf(unitSeconds.toByte(), 0, count.toByte(), 0) +
            littleEndian32(firstTimestamp) + values

    private fun sleepPacket(
        timestamp: Long,
        type: Int,
        payload: ByteArray,
        declaredLength: Int = payload.size,
        includePayload: Boolean = true,
    ): ByteArray =
        byteArrayOf(0xfb.toByte(), 0xfa.toByte(), 0xfc.toByte(), 0xff.toByte(), 17) +
            littleEndian64(timestamp) +
            byteArrayOf(0, type.toByte(), (declaredLength ushr 8).toByte(), declaredLength.toByte()) +
            (if (includePayload) payload else byteArrayOf())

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
