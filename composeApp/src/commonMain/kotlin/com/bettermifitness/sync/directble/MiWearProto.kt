package com.bettermifitness.sync.directble

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Clock
import kotlin.time.Instant

internal data class MiWearWatchNonce(
    val nonce: ByteArray,
    val hmac: ByteArray,
)

internal data class MiWearCommand(
    val type: Int,
    val subtype: Int,
    val watchNonce: MiWearWatchNonce? = null,
    val batteryPercent: Int? = null,
    val activityFileIds: List<MiWearActivityFileId>? = null,
    val activityFileIdListMalformed: Boolean = false,
    val realtimeStats: MiWearRealtimeStats? = null,
    val workoutLiveStats: MiWearWorkoutLiveStats? = null,
)

internal data class MiWearRealtimeStats(
    val stepsToday: Long?,
    val caloriesToday: Long?,
    val heartRateBpm: Int?,
    val standingHours: Long?,
) {
    val hasValues: Boolean
        get() = heartRateBpm != null || stepsToday != null || caloriesToday != null || standingHours != null
}

internal data class MiWearWorkoutLiveStats(
    val heartRateBpm: Int?,
    val calories: Long?,
    val steps: Long?,
    val distanceMeters: Long?,
) {
    val hasValues: Boolean
        get() = heartRateBpm != null || calories != null || steps != null || distanceMeters != null
}

internal data class MiWearLiveSample(
    val receivedAtEpochMillis: Long,
    val heartRateBpm: Int?,
    val stepsToday: Long?,
    val caloriesToday: Long?,
    val standingHoursToday: Long? = null,
    val workoutStats: MiWearWorkoutLiveStats? = null,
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

    fun realtimeStatsRequest(start: Boolean): ByteArray = command(
        HEALTH_COMMAND_TYPE,
        if (start) REALTIME_STATS_START_SUBTYPE else REALTIME_STATS_STOP_SUBTYPE,
        null,
    )

    fun activityFileListTodayRequest(): ByteArray {
        val todayRequest = ProtoWriter().varintField(ACTIVITY_TODAY_REQUEST_FIELD, 0).toByteArray()
        val health = ProtoWriter().bytesField(ACTIVITY_SYNC_REQUEST_TODAY_FIELD, todayRequest).toByteArray()
        todayRequest.fill(0)
        return try {
            healthCommand(ACTIVITY_LIST_TODAY_SUBTYPE, health)
        } finally {
            health.fill(0)
        }
    }

    fun activityFileListPastRequest(): ByteArray = healthCommand(ACTIVITY_LIST_PAST_SUBTYPE, null)

    fun activityFileRequest(fileId: MiWearActivityFileId): ByteArray {
        val encodedId = fileId.encode()
        val health = ProtoWriter().bytesField(ACTIVITY_REQUEST_FILE_IDS_FIELD, encodedId).toByteArray()
        encodedId.fill(0)
        return try {
            healthCommand(ACTIVITY_FILE_REQUEST_SUBTYPE, health)
        } finally {
            health.fill(0)
        }
    }

    fun activityFileAckRequest(fileId: MiWearActivityFileId): ByteArray {
        val encodedId = fileId.encode()
        val health = ProtoWriter().bytesField(ACTIVITY_ACK_FILE_IDS_FIELD, encodedId).toByteArray()
        encodedId.fill(0)
        return try {
            healthCommand(ACTIVITY_FILE_ACK_SUBTYPE, health)
        } finally {
            health.fill(0)
        }
    }

    fun systemGet(subtype: Int): ByteArray = ProtoWriter()
        .varintField(1, SYSTEM_COMMAND_TYPE.toLong())
        .varintField(2, subtype.toLong())
        .toByteArray()

    fun clockCommand(
        instant: Instant = Clock.System.now(),
        clockInfo: MiWearClockInfo = platformMiWearClockInfo(instant),
    ): ByteArray {
        val localTime = instant.toLocalDateTime(TimeZone.of(clockInfo.timeZoneId))
        val date = ProtoWriter()
            .varintField(1, localTime.year.toLong())
            .varintField(2, (localTime.month.ordinal + 1).toLong())
            .varintField(3, localTime.day.toLong())
            .toByteArray()
        val time = ProtoWriter()
            .varintField(1, localTime.hour.toLong())
            .varintField(2, localTime.minute.toLong())
            .varintField(3, localTime.second.toLong())
            .varintField(4, (localTime.nanosecond / NANOS_PER_MILLISECOND).toLong())
            .toByteArray()
        val zone = ProtoWriter()
            .sint32Field(1, clockInfo.standardOffsetQuarterHours)
            .sint32Field(2, clockInfo.daylightSavingOffsetQuarterHours)
            .stringField(3, clockInfo.timeZoneId)
            .toByteArray()
        val clock = ProtoWriter()
            .bytesField(1, date)
            .bytesField(2, time)
            .bytesField(3, zone)
            .varintField(4, if (clockInfo.is24Hour) 0 else 1)
            .toByteArray()
        val system = ProtoWriter().bytesField(CLOCK_FIELD, clock).toByteArray()
        return ProtoWriter()
            .varintField(1, SYSTEM_COMMAND_TYPE.toLong())
            .varintField(2, CLOCK_SUBTYPE.toLong())
            .bytesField(SYSTEM_FIELD, system)
            .toByteArray()
    }

    fun deviceInfo(profile: MiWearDeviceProfile): ByteArray =
        ProtoWriter()
            .varintField(1, profile.deviceTypeCode.toLong())
            .fixed32Field(2, profile.phoneApiLevel.toBits())
            .stringField(3, profile.model)
            .varintField(4, profile.capabilityCode)
            .stringField(5, profile.regionCode.uppercase())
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
        val healthBytes = fields.firstBytes(HEALTH_FIELD)
        val health = healthBytes?.let { ProtoReader(it).fields() }
        val realtimeStatsBytes = if (type == HEALTH_COMMAND_TYPE && subtype == REALTIME_STATS_EVENT_SUBTYPE) {
            health?.firstBytes(REALTIME_STATS_FIELD)
        } else {
            null
        }
        val realtimeStatsFields = realtimeStatsBytes?.let { ProtoReader(it).fields() }
        val realtimeStats = realtimeStatsFields?.let { stats ->
            MiWearRealtimeStats(
                stepsToday = stats.firstVarint(REALTIME_STEPS_FIELD),
                caloriesToday = stats.firstVarint(REALTIME_CALORIES_FIELD),
                heartRateBpm = stats.firstVarint(REALTIME_HEART_RATE_FIELD)
                    ?.toInt()
                    ?.takeIf { it in MIN_REALTIME_HEART_RATE..MAX_REALTIME_HEART_RATE },
                standingHours = stats.firstVarint(REALTIME_STANDING_HOURS_FIELD),
            )
        }
        val workoutLiveStatsBytes =
            if (type == HEALTH_COMMAND_TYPE && subtype == WORKOUT_LIVE_STATS_EVENT_SUBTYPE) {
                health?.firstBytes(WORKOUT_LIVE_STATS_FIELD)
            } else {
                null
            }
        val workoutLiveStatsFields = workoutLiveStatsBytes?.let { ProtoReader(it).fields() }
        val workoutLiveStats = workoutLiveStatsFields?.let { stats ->
            MiWearWorkoutLiveStats(
                heartRateBpm = stats.firstVarint(WORKOUT_HEART_RATE_FIELD)
                    ?.toInt()
                    ?.takeIf { it in MIN_REALTIME_HEART_RATE..MAX_REALTIME_HEART_RATE },
                calories = stats.firstVarint(WORKOUT_CALORIES_FIELD),
                steps = stats.firstVarint(WORKOUT_STEPS_FIELD),
                distanceMeters = stats.firstVarint(WORKOUT_DISTANCE_FIELD),
            )
        }
        val encodedFileIdFields = if (type == HEALTH_COMMAND_TYPE &&
            subtype in ACTIVITY_LIST_SUBTYPES
        ) {
            health?.allBytes(ACTIVITY_REQUEST_FILE_IDS_FIELD)
        } else {
            null
        }
        val malformedFileIds = (healthBytes != null && health == null) ||
            encodedFileIdFields?.any { it.size % ACTIVITY_FILE_ID_BYTES != 0 } == true
        val fileIds = if (encodedFileIdFields == null || malformedFileIds) {
            null
        } else {
            buildList<MiWearActivityFileId> {
                encodedFileIdFields.forEach { encodedIds ->
                    var offset = 0
                    while (offset < encodedIds.size) {
                        val id = MiWearActivityFileId.decode(
                            encodedIds.copyOfRange(offset, offset + ACTIVITY_FILE_ID_BYTES),
                        )
                        if (id != null && !id.isPlaceholder()) add(id)
                        offset += ACTIVITY_FILE_ID_BYTES
                    }
                }
            }
        }
        encodedFileIdFields?.forEach { it.fill(0) }
        realtimeStatsBytes?.fill(0)
        workoutLiveStatsBytes?.fill(0)
        healthBytes?.fill(0)
        return MiWearCommand(
            type = type,
            subtype = subtype,
            watchNonce = watchNonce,
            batteryPercent = battery,
            activityFileIds = fileIds,
            activityFileIdListMalformed = malformedFileIds,
            realtimeStats = realtimeStats,
            workoutLiveStats = workoutLiveStats,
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

    private fun healthCommand(subtype: Int, health: ByteArray?): ByteArray {
        val writer = ProtoWriter()
            .varintField(1, HEALTH_COMMAND_TYPE.toLong())
            .varintField(2, subtype.toLong())
        health?.let { writer.bytesField(HEALTH_FIELD, it) }
        return writer.toByteArray()
    }

    private const val AUTH_COMMAND_TYPE = 1
    private const val AUTH_NONCE_SUBTYPE = 26
    private const val AUTH_STEP3_SUBTYPE = 27
    private const val SYSTEM_COMMAND_TYPE = 2
    private const val BATTERY_SUBTYPE = 1
    private const val AUTH_FIELD = 3
    private const val SYSTEM_FIELD = 4
    private const val HEALTH_FIELD = 10
    private const val AUTH_PHONE_NONCE_FIELD = 30
    private const val AUTH_WATCH_NONCE_FIELD = 31
    private const val AUTH_STEP3_FIELD = 32
    private const val BATTERY_LEVEL_FIELD = 1
    private const val HEALTH_COMMAND_TYPE = 8
    private const val REALTIME_STATS_START_SUBTYPE = 45
    private const val REALTIME_STATS_STOP_SUBTYPE = 46
    private const val REALTIME_STATS_EVENT_SUBTYPE = 47
    private const val REALTIME_STATS_FIELD = 39
    private const val REALTIME_STEPS_FIELD = 1
    private const val REALTIME_CALORIES_FIELD = 2
    private const val REALTIME_HEART_RATE_FIELD = 4
    private const val REALTIME_STANDING_HOURS_FIELD = 6
    private const val WORKOUT_LIVE_STATS_EVENT_SUBTYPE = 50
    private const val WORKOUT_LIVE_STATS_FIELD = 42
    private const val WORKOUT_HEART_RATE_FIELD = 1
    private const val WORKOUT_CALORIES_FIELD = 2
    private const val WORKOUT_STEPS_FIELD = 3
    private const val WORKOUT_DISTANCE_FIELD = 4
    private const val MIN_REALTIME_HEART_RATE = 11
    private const val MAX_REALTIME_HEART_RATE = 250
    private const val ACTIVITY_LIST_TODAY_SUBTYPE = 1
    private const val ACTIVITY_LIST_PAST_SUBTYPE = 2
    private const val ACTIVITY_FILE_REQUEST_SUBTYPE = 3
    private const val ACTIVITY_FILE_ACK_SUBTYPE = 5
    private const val ACTIVITY_REQUEST_FILE_IDS_FIELD = 2
    private const val ACTIVITY_ACK_FILE_IDS_FIELD = 3
    private const val ACTIVITY_SYNC_REQUEST_TODAY_FIELD = 5
    private const val ACTIVITY_TODAY_REQUEST_FIELD = 1
    private const val ACTIVITY_FILE_ID_BYTES = 7
    private val ACTIVITY_LIST_SUBTYPES = setOf(ACTIVITY_LIST_TODAY_SUBTYPE, ACTIVITY_LIST_PAST_SUBTYPE)
    private const val CLOCK_SUBTYPE = 3
    private const val CLOCK_FIELD = 4
    private const val AUTH_NONCE_BYTES = 16
    private const val HMAC_BYTES = 32
    private const val NANOS_PER_MILLISECOND = 1_000_000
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

    fun sint32Field(number: Int, value: Int): ProtoWriter {
        val zigzag = ((value shl 1) xor (value shr 31)).toLong() and UINT32_MASK
        return varintField(number, zigzag)
    }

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
        const val UINT32_MASK = 0xffff_ffffL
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

private fun List<ProtoField>.allBytes(number: Int): List<ByteArray> =
    filter { it.number == number && it.wireType == 2 }.mapNotNull { it.bytes }
