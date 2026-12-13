package com.bettermifitness.sync.directble

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MiWearProtocolTest {
    @Test
    fun crc16Arc_matchesPublishedCheckValue() {
        assertEquals(0xbb3d, MiWearFrameCodec.crc16Arc("123456789".encodeToByteArray()))
    }

    @Test
    fun wearableNameMatchingIgnoresBrandPrefixesButRejectsOtherModels() {
        assertTrue(matchesWearableName("Xiaomi Smart Band 10", "Smart Band 10"))
        assertTrue(matchesWearableName("Mi Smart Band 10 A1B2", "Xiaomi Smart Band 10"))
        assertFalse(matchesWearableName("Xiaomi Smart Band 9", "Smart Band 10"))
        assertFalse(matchesWearableName("Xiaomi Band", "Band"))
    }

    @Test
    fun wearableIdentityMatchesDynamicNameAndMacSuffix() {
        val target = DirectBleTarget(
            deviceId = "account-device",
            name = "Xiaomi Smart Band 10",
            model = "miwear.watch.o66gl",
            bluetoothAddress = "AA:BB:CC:DD:D3:51",
            region = "CN",
        )

        assertTrue(matchesWearableIdentity("Xiaomi Smart Band 10 D351", target))
        assertTrue(matchesWearableIdentity("Unknown Wearable D351", target))
        assertFalse(matchesWearableIdentity("Unknown Wearable 8C9F", target))
        assertTrue(matchesWearableAdvertisement("Unknown Wearable", target, advertisesMiWearService = true))
        assertFalse(matchesWearableAdvertisement("Unknown Wearable", target, advertisesMiWearService = false))
    }

    @Test
    fun preferredWearableCandidateChoosesNameMatchAndFallsBackToFirstDevice() {
        val candidates = listOf("Xiaomi Smart Band 9", "Xiaomi Smart Band 10")
        val expectedName = "Smart Band 10"

        assertEquals(
            "Xiaomi Smart Band 10",
            preferredWearableCandidate(candidates) { matchesWearableName(it, expectedName) },
        )
        assertEquals(
            "Xiaomi Smart Band 9",
            preferredWearableCandidate(candidates) { matchesWearableName(it, "Smart Band 8") },
        )
        assertNull(preferredWearableCandidate(emptyList<String>()) { true })
    }

    @Test
    fun sessionConfiguration_matchesDocumentedFrame() {
        assertHexEquals(
            "a5a5020016001d4d0101030001000002020000fc03020020000402001027",
            MiWearFrameCodec.sessionConfig(),
        )
        val decoded = MiWearFrameCodec.decode(MiWearFrameCodec.sessionConfig())
        assertNotNull(decoded)
        assertEquals(MiWearFrameCodec.TYPE_SESSION_CONFIG, decoded.type)
    }

    @Test
    fun frameDecoderReassemblesFragmentedInputAndSkipsBadCrc() {
        val frame = MiWearFrameCodec.encode(
            MiWearFrame(
                type = MiWearFrameCodec.TYPE_DATA,
                sequence = 9,
                body = byteArrayOf(1, 1, 8, 1),
            ),
        )
        val decoder = MiWearFrameDecoder()

        assertEquals(emptyList(), decoder.append(frame.copyOfRange(0, 5)))
        val decoded = decoder.append(frame.copyOfRange(5, frame.size)).single()
        assertEquals(9, decoded.sequence)
        assertContentEquals(byteArrayOf(1, 1, 8, 1), decoded.body)

        val corrupted = frame.copyOf().also { it[6] = (it[6].toInt() xor 1).toByte() }
        val recovered = MiWearFrameDecoder().append(corrupted + frame)
        assertEquals(listOf(9), recovered.map { it.sequence })
    }

    @Test
    fun phoneNonceCommand_hasExpectedProtobufWireShape() {
        val nonce = ByteArray(16) { it.toByte() }

        assertHexEquals(
            "0801101a1a15f201120a10000102030405060708090a0b0c0d0e0f",
            MiWearProto.phoneNonceCommand(nonce),
        )
    }

    @Test
    fun deviceInfoEncodesPlatformModelCapabilityAndRegion() {
        assertHexEquals(
            "080115000010421a066950686f6e6520e6ad800c2a027367",
            MiWearProto.deviceInfo(MiWearDeviceProfile(deviceTypeCode = 1, model = "iPhone"), "sg"),
        )
    }

    @Test
    fun parserReadsWatchNonceAndBatteryPercent() {
        val watchNonce = ByteArray(16)
        val proof = ByteArray(32)
        val authResponse = buildList<Byte> {
            addAll(hex("0801101a1a37fa0134").toList())
            addAll(hex("0a10").toList())
            addAll(watchNonce.toList())
            addAll(hex("1220").toList())
            addAll(proof.toList())
        }.toByteArray()
        val authCommand = MiWearProto.parseCommand(authResponse)

        assertNotNull(authCommand)
        assertEquals(1, authCommand.type)
        assertEquals(26, authCommand.subtype)
        assertContentEquals(watchNonce, authCommand.watchNonce?.nonce)
        assertContentEquals(proof, authCommand.watchNonce?.hmac)

        val batteryCommand = MiWearProto.parseCommand(hex("080210012202082e"))
        assertNotNull(batteryCommand)
        assertEquals(46, batteryCommand.batteryPercent)
    }

    @Test
    fun malformedProtobufIsRejected() {
        assertNull(MiWearProto.parseCommand(byteArrayOf(0x08, 0x80.toByte())))
    }

    private fun assertHexEquals(expected: String, actual: ByteArray) {
        assertContentEquals(hex(expected), actual)
    }

    private fun hex(value: String): ByteArray =
        value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
