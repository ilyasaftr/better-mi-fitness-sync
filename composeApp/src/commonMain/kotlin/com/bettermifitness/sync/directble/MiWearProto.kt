package com.bettermifitness.sync.directble

internal data class MiWearWatchNonce(
    val nonce: ByteArray,
    val hmac: ByteArray,
)

internal data class MiWearCommand(
    val type: Int,
    val subtype: Int,
    val status: Int? = null,
    val watchNonce: MiWearWatchNonce? = null,
    val batteryPercent: Int? = null,
)

internal object MiWearProto {
    fun phoneNonceCommand(phoneNonce: ByteArray): ByteArray {
        val phoneNonceMessage = ProtoWriter().bytesField(1, phoneNonce).toByteArray()
        val auth = ProtoWriter().bytesField(AUTH_PHONE_NONCE_FIELD, phoneNonceMessage).toByteArray()
        return try {
            command(AUTH_COMMAND_TYPE, AUTH_NONCE_SUBTYPE, auth)
        } finally {
            phoneNonceMessage.fill(0)
            auth.fill(0)
        }
    }

    fun authStep3Command(encryptedNonces: ByteArray, encryptedDeviceInfo: ByteArray): ByteArray {
        val authStep3 = ProtoWriter()
            .bytesField(1, encryptedNonces)
            .bytesField(2, encryptedDeviceInfo)
            .toByteArray()
        val auth = ProtoWriter().bytesField(AUTH_STEP3_FIELD, authStep3).toByteArray()
        return try {
            command(AUTH_COMMAND_TYPE, AUTH_STEP3_SUBTYPE, auth)
        } finally {
            authStep3.fill(0)
            auth.fill(0)
        }
    }

    fun batteryRequest(): ByteArray = command(SYSTEM_COMMAND_TYPE, BATTERY_SUBTYPE, null)

    fun deviceInfo(profile: MiWearDeviceProfile, region: String): ByteArray =
        ProtoWriter()
            .varintField(1, profile.deviceTypeCode.toLong())
            .fixed32Field(2, FLOAT_SCREEN_SIZE_36.toBits())
            .stringField(3, profile.model)
            .varintField(4, DEVICE_CAPABILITY)
            .stringField(5, region)
            .toByteArray()

    fun parseCommand(bytes: ByteArray): MiWearCommand? {
        val fields = ProtoReader(bytes).fields() ?: return null
        val type = fields.firstVarint(1)?.toInt() ?: return null
        val subtype = fields.firstVarint(2)?.toInt() ?: return null
        val authMessage = fields.firstBytes(AUTH_FIELD)?.let(::ProtoReader)?.fields()
        val watchNonce = authMessage
            ?.firstBytes(AUTH_WATCH_NONCE_FIELD)
            ?.let(::parseWatchNonce)
        val system = fields.firstBytes(SYSTEM_FIELD)
            ?.let(::ProtoReader)
            ?.fields()
        val battery = system
            ?.firstVarint(BATTERY_LEVEL_FIELD)
            ?.toInt()
            ?.takeIf { it in 0..100 }
        return MiWearCommand(
            type = type,
            subtype = subtype,
            status = fields.firstVarint(STATUS_FIELD)?.toInt(),
            watchNonce = watchNonce,
            batteryPercent = battery,
        )
    }

    private fun parseWatchNonce(bytes: ByteArray): MiWearWatchNonce? {
        val fields = ProtoReader(bytes).fields() ?: return null
        val nonce = fields.firstBytes(1) ?: return null
        val hmac = fields.firstBytes(2) ?: return null
        if (nonce.size != AUTH_NONCE_BYTES || hmac.size != HMAC_BYTES) return null
        return MiWearWatchNonce(nonce, hmac)
    }

    private fun command(type: Int, subtype: Int, auth: ByteArray?): ByteArray {
        val writer = ProtoWriter()
            .varintField(1, type.toLong())
            .varintField(2, subtype.toLong())
        auth?.let { writer.bytesField(AUTH_FIELD, it) }
        return writer.toByteArray().also { auth?.fill(0) }
    }

    private const val AUTH_COMMAND_TYPE = 1
    private const val AUTH_NONCE_SUBTYPE = 26
    private const val AUTH_STEP3_SUBTYPE = 27
    private const val SYSTEM_COMMAND_TYPE = 2
    private const val BATTERY_SUBTYPE = 1
    private const val AUTH_FIELD = 3
    private const val SYSTEM_FIELD = 4
    private const val AUTH_PHONE_NONCE_FIELD = 30
    private const val AUTH_WATCH_NONCE_FIELD = 31
    private const val AUTH_STEP3_FIELD = 32
    private const val BATTERY_LEVEL_FIELD = 1
    private const val STATUS_FIELD = 100
    private const val AUTH_NONCE_BYTES = 16
    private const val HMAC_BYTES = 32
    private const val DEVICE_CAPABILITY = 25_171_686L
    private const val FLOAT_SCREEN_SIZE_36 = 36f
}

private data class ProtoField(
    val number: Int,
    val wireType: Int,
    val integer: Long? = null,
    val bytes: ByteArray? = null,
)

private class ProtoWriter {
    private val output = mutableListOf<Byte>()

    fun varintField(number: Int, value: Long): ProtoWriter {
        writeVarint((number.toLong() shl 3) or WIRE_VARINT.toLong())
        writeVarint(value)
        return this
    }

    fun bytesField(number: Int, value: ByteArray): ProtoWriter {
        writeVarint((number.toLong() shl 3) or WIRE_LENGTH_DELIMITED.toLong())
        writeVarint(value.size.toLong())
        output.addAll(value.asList())
        return this
    }

    fun stringField(number: Int, value: String): ProtoWriter =
        bytesField(number, value.encodeToByteArray())

    fun fixed32Field(number: Int, value: Int): ProtoWriter {
        writeVarint((number.toLong() shl 3) or WIRE_FIXED32.toLong())
        repeat(FIXED32_BYTES) { index ->
            output += (value ushr (index * 8)).toByte()
        }
        return this
    }

    fun toByteArray(): ByteArray = output.toByteArray()

    private fun writeVarint(value: Long) {
        var remaining = value
        while (remaining and VARINT_CONTINUATION_MASK != 0L) {
            output += ((remaining and VARINT_VALUE_MASK) or VARINT_CONTINUATION_BIT).toByte()
            remaining = remaining ushr 7
        }
        output += remaining.toByte()
    }

    private companion object {
        const val WIRE_VARINT = 0
        const val WIRE_FIXED32 = 5
        const val WIRE_LENGTH_DELIMITED = 2
        const val FIXED32_BYTES = 4
        const val VARINT_CONTINUATION_MASK = -128L
        const val VARINT_VALUE_MASK = 0x7fL
        const val VARINT_CONTINUATION_BIT = 0x80L
    }
}

private class ProtoReader(private val bytes: ByteArray) {
    @Suppress("ReturnCount")
    fun fields(): List<ProtoField>? {
        val fields = mutableListOf<ProtoField>()
        var offset = 0
        while (offset < bytes.size) {
            val key = readVarint(offset) ?: return null
            offset = key.second
            val fieldNumber = (key.first ushr 3).toInt()
            val wireType = (key.first and WIRE_TYPE_MASK).toInt()
            if (fieldNumber <= 0) return null
            when (wireType) {
                WIRE_VARINT -> {
                    val value = readVarint(offset) ?: return null
                    fields += ProtoField(fieldNumber, wireType, integer = value.first)
                    offset = value.second
                }
                WIRE_FIXED64 -> {
                    if (bytes.size - offset < FIXED64_BYTES) return null
                    offset += FIXED64_BYTES
                }
                WIRE_LENGTH_DELIMITED -> {
                    val length = readVarint(offset) ?: return null
                    offset = length.second
                    if (length.first < 0 || length.first > (bytes.size - offset).toLong()) return null
                    val end = offset + length.first.toInt()
                    fields += ProtoField(
                        number = fieldNumber,
                        wireType = wireType,
                        bytes = bytes.copyOfRange(offset, end),
                    )
                    offset = end
                }
                WIRE_FIXED32 -> {
                    if (bytes.size - offset < FIXED32_BYTES) return null
                    val value =
                        (bytes[offset].toInt() and 0xff) or
                            ((bytes[offset + 1].toInt() and 0xff) shl 8) or
                            ((bytes[offset + 2].toInt() and 0xff) shl 16) or
                            ((bytes[offset + 3].toInt() and 0xff) shl 24)
                    fields += ProtoField(fieldNumber, wireType, integer = value.toLong())
                    offset += FIXED32_BYTES
                }
                else -> return null
            }
        }
        return fields
    }

    private fun readVarint(start: Int): Pair<Long, Int>? {
        var result = 0L
        var shift = 0
        var offset = start
        while (offset < bytes.size && shift < MAX_VARINT_BITS) {
            val value = bytes[offset].toInt() and 0xff
            result = result or ((value and VARINT_VALUE_MASK).toLong() shl shift)
            offset++
            if (value and VARINT_CONTINUATION_BIT == 0) return result to offset
            shift += VARINT_SHIFT_BITS
        }
        return null
    }

    private companion object {
        const val WIRE_TYPE_MASK = 0x07L
        const val WIRE_VARINT = 0
        const val WIRE_FIXED64 = 1
        const val WIRE_LENGTH_DELIMITED = 2
        const val WIRE_FIXED32 = 5
        const val FIXED32_BYTES = 4
        const val FIXED64_BYTES = 8
        const val VARINT_VALUE_MASK = 0x7f
        const val VARINT_CONTINUATION_BIT = 0x80
        const val VARINT_SHIFT_BITS = 7
        const val MAX_VARINT_BITS = 70
    }
}

private fun List<ProtoField>.firstVarint(number: Int): Long? =
    firstOrNull { it.number == number && it.wireType == 0 }?.integer

private fun List<ProtoField>.firstBytes(number: Int): ByteArray? =
    firstOrNull { it.number == number && it.wireType == 2 }?.bytes
