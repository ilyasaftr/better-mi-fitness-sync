package com.bettermifitness.sync.directble

import kotlin.time.Instant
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
            bluetoothAddress = "AA:BB:CC:DD:A1:B2",
            region = "CN",
        )

        assertTrue(matchesWearableIdentity("Xiaomi Smart Band 10 A1B2", target))
        assertTrue(matchesWearableIdentity("Unknown Wearable A1B2", target))
        assertFalse(matchesWearableIdentity("Unknown Wearable C3D4", target))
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
    fun sequenceCounterStartsAtZeroAndWrapsAtOneByte() {
        val counter = MiWearSequenceCounter()
        assertEquals(0, counter.next())
        assertEquals(1, counter.next())

        val wrappingCounter = MiWearSequenceCounter(0xff)
        assertEquals(0xff, wrappingCounter.next())
        assertEquals(0, wrappingCounter.next())
    }

    @Test
    fun negativeAcknowledgementsAreDecodedAndResendWindowWraps() {
        val decoded = MiWearFrameCodec.decode(
            MiWearFrameCodec.encode(MiWearFrame(MiWearFrameCodec.TYPE_NACK, 0xfe, byteArrayOf())),
        )

        assertNotNull(decoded)
        assertEquals(MiWearFrameCodec.TYPE_NACK, decoded.type)
        assertEquals(listOf(0xfe, 0xff, 0), MiWearFrameCodec.resendSequences(next = 1, expected = 0xfe))
        assertEquals(emptyList(), MiWearFrameCodec.resendSequences(next = 7, expected = 7))
    }

    @Test
    fun sessionConfigResponseRequiresTheAcceptanceOpcode() {
        assertTrue(
            MiWearFrameCodec.isSessionConfigResponse(
                MiWearFrame(MiWearFrameCodec.TYPE_SESSION_CONFIG, 0, byteArrayOf(2)),
            ),
        )
        assertFalse(
            MiWearFrameCodec.isSessionConfigResponse(
                MiWearFrame(MiWearFrameCodec.TYPE_SESSION_CONFIG, 0, byteArrayOf(1)),
            ),
        )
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
        val rejected = mutableListOf<String>()
        val recovered = MiWearFrameDecoder().append(corrupted + frame, rejected::add)
        assertEquals(listOf(9), recovered.map { it.sequence })
        assertEquals(listOf("frame_crc16_invalid"), rejected)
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
    fun firstPhoneNonceFrame_matchesIndependentV2Vector() {
        val nonceCommand = MiWearProto.phoneNonceCommand(ByteArray(16) { it.toByte() })

        assertHexEquals(
            "a5a503001d00d7f701010801101a1a15f201120a10000102030405060708090a0b0c0d0e0f",
            MiWearFrameCodec.data(
                sequence = 0,
                channel = MiWearFrameCodec.CHANNEL_PROTOBUF,
                opcode = MiWearFrameCodec.OPCODE_PLAIN,
                payload = nonceCommand,
            ),
        )
    }

    @Test
    fun authStep3Command_matchesIndependentFreebandVector() {
        assertHexEquals(
            "0801101b1a3e82023b0a20" +
                "7e6e4d786282c1af4441b2ed315da93c8ae2c820a72df584d62315d73913a9dc" +
                "1217806ca21561ee28be15582142ea0d5b694f411f82ce2739",
            MiWearProto.authStep3Command(
                encryptedNonces = hex("7e6e4d786282c1af4441b2ed315da93c8ae2c820a72df584d62315d73913a9dc"),
                encryptedDeviceInfo = hex("806ca21561ee28be15582142ea0d5b694f411f82ce2739"),
            ),
        )
    }

    @Test
    fun iosDeviceInfoEncodesIosTypeApiLevelCapabilityAndPhoneLanguage() {
        assertHexEquals(
            "0801150000d0411a066950686f6e6520ffffffff0f2a02454e",
            MiWearProto.deviceInfo(
                MiWearDeviceProfile(
                    deviceTypeCode = 1,
                    model = "iPhone",
                    phoneApiLevel = 26f,
                    capabilityCode = 0xFFFF_FFFFL,
                    regionCode = "en",
                ),
            ),
        )
    }

    @Test
    fun androidDeviceInfoUsesAndroidTypeAndProtocolCapability() {
        assertHexEquals(
            "080015000010421a05506978656c20e0012a02454e",
            MiWearProto.deviceInfo(
                MiWearDeviceProfile(
                    deviceTypeCode = 0,
                    model = "Pixel",
                    phoneApiLevel = 36f,
                    capabilityCode = 224L,
                    regionCode = "en",
                ),
            ),
        )
    }

    @Test
    fun clockInitializationCommandEncodesLocalTimeAndTimezone() {
        assertHexEquals(
            "08021003222222200a0708e80f10021803120808041005180620071a09080010001a035554432000",
            MiWearProto.clockCommand(
                instant = Instant.parse("2024-02-03T04:05:06.007Z"),
                clockInfo = MiWearClockInfo(
                    standardOffsetQuarterHours = 0,
                    daylightSavingOffsetQuarterHours = 0,
                    timeZoneId = "UTC",
                    is24Hour = true,
                ),
            ),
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

        val pairingCommand = MiWearProto.parseCommand(hex("08011010"))
        assertNotNull(pairingCommand)
        assertEquals(1, pairingCommand.type)
        assertEquals(16, pairingCommand.subtype)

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
