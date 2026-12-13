package com.bettermifitness.sync.directble

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest

class MiWearLiveStatsTest {
    @Test
    fun realtimeStartAndStopCommandsUseDocumentedHealthSubtypes() {
        assertContentEquals(hex("0808102d"), MiWearProto.realtimeStatsRequest(start = true))
        assertContentEquals(hex("0808102e"), MiWearProto.realtimeStatsRequest(start = false))
    }

    @Test
    fun bandRealtimeStatsDecodeDailyTotalsAndCurrentHeartRate() {
        val command = assertNotNull(
            MiWearProto.parseCommand(hex("0808102f520cba020908c102100c20543003")),
        )

        assertEquals(8, command.type)
        assertEquals(47, command.subtype)
        assertEquals(
            MiWearRealtimeStats(
                stepsToday = 321,
                caloriesToday = 12,
                heartRateBpm = 84,
                standingHours = 3,
            ),
            command.realtimeStats,
        )
    }

    @Test
    fun bandWorkoutStatsDecodeHeartRateCaloriesStepsAndDistance() {
        val command = assertNotNull(
            MiWearProto.parseCommand(hex("08081032520dd2020a085410c801185a20a006")),
        )

        assertEquals(50, command.subtype)
        assertEquals(
            MiWearWorkoutLiveStats(
                heartRateBpm = 84,
                calories = 200,
                steps = 90,
                distanceMeters = 800,
            ),
            command.workoutLiveStats,
        )
    }

    @Test
    fun authenticatedLiveStreamForwardsSamplesAndStopsCleanly() = runTest {
        val sentSubtypes = mutableListOf<Int>()
        var streamActive = false
        var now = 1_000L
        var receiveCount = 0
        var receivedSample: MiWearLiveSample? = null
        val liveCommand = assertNotNull(
            MiWearProto.parseCommand(hex("0808102f520cba020908c102100c20543003")),
        )
        val stream = MiWearRealtimeStatsStream(
            setRealtimeActive = { streamActive = it },
            transport = NoopDirectBleTransport(),
            onProgress = {},
            onLog = {},
            sendEncryptedCommand = { _, bytes ->
                sentSubtypes += assertNotNull(MiWearProto.parseCommand(bytes)).subtype
                bytes.fill(0)
                sentSubtypes.size
            },
            receiveLiveCommand = {
                if (receiveCount++ == 0) {
                    now += 1
                    liveCommand
                } else {
                    null
                }
            },
            awaitTransportAck = { _, _ -> true },
            currentTimeMillis = {
                if (receiveCount > 0) 121_000L else now
            },
        )
        val keys = MiWearSessionKeys(
            decryptionKey = ByteArray(16),
            encryptionKey = ByteArray(16),
            decryptionNonce = ByteArray(4),
            encryptionNonce = ByteArray(4),
        )

        val count = stream.run(keys, 120_000L) { receivedSample = it }

        assertEquals(1, count)
        assertEquals(listOf(45, 46), sentSubtypes)
        assertEquals(321L, receivedSample?.stepsToday)
        assertEquals(12L, receivedSample?.caloriesToday)
        assertEquals(84, receivedSample?.heartRateBpm)
        assertEquals(3L, receivedSample?.standingHoursToday)
        assertFalse(streamActive)
    }

    @Test
    fun liveHealthSamplesArePlausibleAndDeduplicatedIntoMinuteBuckets() {
        val start = 1_800_000_000_000L
        val samples = listOf(
            liveSample(start, bpm = 82),
            liveSample(start + 1_000, bpm = 83),
            liveSample(start + 20_000, bpm = 84),
            liveSample(start + 59_000, bpm = 85),
            liveSample(start + 60_000, bpm = 86),
            liveSample(start + 120_000, bpm = 255),
            liveSample(start + 180_000, bpm = 87),
        )

        assertEquals(
            listOf(
                1_800_000_000L to 85,
                1_800_000_060L to 86,
                1_800_000_180L to 87,
            ),
            DirectLiveHeartRatePolicy.healthSamples(samples).map { it.timestamp to it.bpm },
        )
    }

    @Test
    fun liveSessionDurationIsBoundedAndLowBatteryRequiresConfirmation() {
        assertEquals(1_000L, DirectLiveStreamPolicy.boundedDuration(0))
        assertEquals(120_000L, DirectLiveStreamPolicy.boundedDuration(Long.MAX_VALUE))
        assertTrue(DirectLiveStreamPolicy.requiresBatteryConfirmation(15))
        assertTrue(DirectLiveStreamPolicy.requiresBatteryConfirmation(5))
        assertFalse(DirectLiveStreamPolicy.requiresBatteryConfirmation(16))
    }

    @Test
    fun cancellingLiveReceiveSendsStopAndClearsRealtimeTransportState() = runTest {
        val sentSubtypes = mutableListOf<Int>()
        var streamActive = false
        var stopAckWaitStarted = false
        val stream = MiWearRealtimeStatsStream(
            setRealtimeActive = { streamActive = it },
            transport = NoopDirectBleTransport(),
            onProgress = {},
            onLog = {},
            sendEncryptedCommand = { _, bytes ->
                val subtype = assertNotNull(MiWearProto.parseCommand(bytes)).subtype
                sentSubtypes += subtype
                bytes.fill(0)
                sentSubtypes.size
            },
            receiveLiveCommand = { throw CancellationException("user stopped stream") },
            awaitTransportAck = { _, _ ->
                stopAckWaitStarted = true
                true
            },
            currentTimeMillis = { 1_800_000_000_000L },
        )
        val keys = MiWearSessionKeys(
            decryptionKey = ByteArray(16),
            encryptionKey = ByteArray(16),
            decryptionNonce = ByteArray(4),
            encryptionNonce = ByteArray(4),
        )

        assertFailsWith<CancellationException> {
            stream.run(keys, DirectLiveStreamPolicy.MAX_DURATION_MILLIS) {}
        }

        assertEquals(listOf(45, 46), sentSubtypes)
        assertTrue(stopAckWaitStarted)
        assertFalse(streamActive)
    }

    private fun liveSample(timestampMillis: Long, bpm: Int) = MiWearLiveSample(
        receivedAtEpochMillis = timestampMillis,
        heartRateBpm = bpm,
        stepsToday = 2_000,
        caloriesToday = 45,
    )

    private fun hex(value: String): ByteArray =
        value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private class NoopDirectBleTransport : DirectBleTransport {
        override suspend fun connect(
            target: DirectBleTarget,
            onProgress: (DirectBleProgress) -> Unit,
        ) = Unit

        override suspend fun write(value: ByteArray) = Unit

        override suspend fun receiveNotification(): ByteArray = error("No notification expected")

        override suspend fun readBatteryLevel(): Int? = null

        override suspend fun disconnect() = Unit
    }
}
