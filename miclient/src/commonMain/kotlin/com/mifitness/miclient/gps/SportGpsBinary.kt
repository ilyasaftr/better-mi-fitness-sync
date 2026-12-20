package com.mifitness.miclient.gps

/**
 * One GPS track point from Mi sport GPS binary (`SportGpsParser` native layout).
 *
 * Field ids: 0 time, 1 lon, 2 lat, 3 accuracy, 4 speed, 5 gpsSource, 6 altitude, 7 hdop.
 */
data class GpsPoint(
    val timeSec: Long,
    val longitude: Double,
    val latitude: Double,
    val accuracy: Float? = null,
    val speedMps: Float? = null,
    val altitude: Float? = null,
    val hdop: Float? = null,
    val gpsSource: Int? = null,
)

/**
 * Classic GPS files start with a seven-byte sport id, one reserved byte and a validity byte.
 * The version determines the physical stride. Validity bits describe usable values only.
 * See THIRD_PARTY_NOTICES.md for the layout reference.
 */
object SportGpsBinary {
    private const val SERVER_SPORT_ID_LEN = 7

    data class Header(
        val timeSec: Long,
        val tzIn15Min: Int,
        val version: Int,
        val sportType: Int,
        val dataValid: ByteArray,
        val bodyOffset: Int,
    )

    fun parseHeader(data: ByteArray): Header? {
        if (data.size < SERVER_SPORT_ID_LEN + 1) return null
        val timeSec = u32le(data, 0)
        val tz = data[4].toInt()
        val version = data[5].toInt() and 0xFF
        val sportType = data[6].toInt() and 0xFF
        // reserved byte at offset 7
        val validLen = gpsValidLen(version)
        if (validLen < 0) return null
        val validOffset = SERVER_SPORT_ID_LEN + 1
        if (data.size < validOffset + validLen) return null
        val dataValid = data.copyOfRange(validOffset, validOffset + validLen)
        return Header(
            timeSec = timeSec,
            tzIn15Min = tz,
            version = version,
            sportType = sportType,
            dataValid = dataValid,
            bodyOffset = validOffset + validLen,
        )
    }

    fun parsePoints(data: ByteArray): List<GpsPoint> {
        val header = parseHeader(data) ?: return emptyList()
        val valid = decodeValidBits(header.dataValid, fieldCount = 8)
        return when (header.version) {
            1 -> parseClassic(data, header, valid, stride = 12)
            2 -> parseClassic(data, header, valid, stride = 18)
            3 -> parseClassic(data, header, valid, stride = 26)
            else -> parseBestEffort(data.copyOfRange(header.bodyOffset, data.size), valid)
        }
    }

    private fun parseClassic(
        data: ByteArray,
        header: Header,
        valid: BooleanArray,
        stride: Int,
    ): List<GpsPoint> {
        if (header.dataValid[0].toInt() == 0 || !valid[0] || !valid[1] || !valid[2]) return emptyList()
        // Accept an optional count only when it accounts for the complete records
        // in the body, allowing one final record to be truncated. Like the
        // official parser, ignore a trailing partial record instead of
        // discarding every complete fix before it.
        val length = data.size - header.bodyOffset
        val countedLength = length - 4
        val hasCount = countedLength >= 0 && run {
            val complete = countedLength / stride
            val count = u32le(data, header.bodyOffset)
            count == complete.toLong() ||
                (countedLength % stride != 0 && count == complete + 1L)
        }
        val start = if (hasCount) header.bodyOffset + 4 else header.bodyOffset
        val points = mutableListOf<GpsPoint>()
        for (offset in start..data.size - stride step stride) {
            val time = u32le(data, offset)
            val lon = floatLe(data, offset + 4)
            val lat = floatLe(data, offset + 8)
            if (time !in header.timeSec..header.timeSec + 86_400L) continue
            if (points.isNotEmpty() && time <= points.last().timeSec) continue
            if (lon !in -180f..180f || lat !in -90f..90f || (lon == 0f && lat == 0f)) continue
            val packed = if (header.version >= 2) u16le(data, offset + 16) else null
            fun optionalFloat(field: Int, position: Int): Float? =
                if (valid[field] && position + 4 <= stride) {
                    floatLe(data, offset + position).takeIf { it.isFinite() }
                } else {
                    null
                }
            points += GpsPoint(
                timeSec = time,
                longitude = lon.toDouble(),
                latitude = lat.toDouble(),
                accuracy = optionalFloat(3, 12)?.takeIf { it >= 0f },
                speedMps = if (packed != null && valid[4]) (packed ushr 4) / 10f else null,
                gpsSource = if (packed != null && valid[5]) packed and 0xF else null,
                altitude = optionalFloat(6, 18),
                hdop = optionalFloat(7, 22)?.takeIf { it >= 0f },
            )
        }
        return points
    }

    // Preserve the existing best-effort decoder for newer formats.
    private fun parseBestEffort(body: ByteArray, valid: BooleanArray): List<GpsPoint> {
        // Field sizes from SportGpsParser.OneDimenDataType:
        // time4, lon4f, lat4f, acc4f, speed2, source0, alt4f, hdop4f
        val sizes = intArrayOf(4, 4, 4, 4, 2, 0, 4, 4)
        val recordSize = (0 until 8).sumOf { if (valid[it]) sizes[it] else 0 }
        if (recordSize <= 0) return emptyList()

        // Optional leading count (TGC / some versions use int count first).
        // Classic parseRecordData does not always have a count; try both.
        return parseLoop(body, start = 0, valid, sizes, recordSize)
            .ifEmpty {
                if (body.size >= 4) {
                    val count = u32le(body, 0).toInt()
                    if (count in 1..200_000 && 4 + count * recordSize <= body.size) {
                        parseLoop(body, start = 4, valid, sizes, recordSize, maxRecords = count)
                    } else {
                        emptyList()
                    }
                } else {
                    emptyList()
                }
            }
    }

    private fun parseLoop(
        body: ByteArray,
        start: Int,
        valid: BooleanArray,
        sizes: IntArray,
        recordSize: Int,
        maxRecords: Int = Int.MAX_VALUE,
    ): List<GpsPoint> {
        val points = ArrayList<GpsPoint>()
        var off = start
        var n = 0
        while (off + recordSize <= body.size && n < maxRecords) {
            var p = off
            var time = 0L
            var lon = 0f
            var lat = 0f
            var acc: Float? = null
            var speed: Float? = null
            var src: Int? = null
            var alt: Float? = null
            var hdop: Float? = null
            for (field in 0 until 8) {
                if (!valid[field]) continue
                when (field) {
                    0 -> {
                        time = u32le(body, p); p += 4
                    }
                    1 -> {
                        lon = floatLe(body, p); p += 4
                    }
                    2 -> {
                        lat = floatLe(body, p); p += 4
                    }
                    3 -> {
                        acc = floatLe(body, p); p += 4
                    }
                    4 -> {
                        val raw = u16le(body, p)
                        // APK: speed from high bits of lon-related packing in some paths;
                        // field 4 is 2-byte raw. Treat as u16 / 100 when plausible.
                        speed = raw / 100f
                        p += 2
                    }
                    5 -> { /* 0 bytes when present as flag only */ }
                    6 -> {
                        alt = floatLe(body, p); p += 4
                    }
                    7 -> {
                        hdop = floatLe(body, p); p += 4
                    }
                }
            }
            if (lat in -90f..90f && lon in -180f..180f && (lat != 0f || lon != 0f)) {
                points += GpsPoint(
                    timeSec = time,
                    longitude = lon.toDouble(),
                    latitude = lat.toDouble(),
                    accuracy = acc,
                    speedMps = speed,
                    altitude = alt,
                    hdop = hdop,
                    gpsSource = src,
                )
            }
            off += recordSize
            n++
        }
        return points
    }

    /** Matches `FitnessDataValidity.getSportGpsValidityLen`. */
    fun gpsValidLen(version: Int): Int = when (version) {
        1, 2, 3, 4 -> 1
        5 -> 2
        else -> -1
    }

    /**
     * Matches OneDimenDataParser.parseDataValid bit packing:
     * field i uses bit `(7 - (i % 8))` of byte `i / 8` (MSB first within each byte).
     */
    private fun decodeValidBits(dataValid: ByteArray, fieldCount: Int): BooleanArray {
        val out = BooleanArray(fieldCount)
        for (i in 0 until fieldCount) {
            val byteIndex = i / 8
            val bitInByte = i % 8
            if (byteIndex >= dataValid.size) break
            val mask = 1 shl (7 - bitInByte)
            out[i] = (dataValid[byteIndex].toInt() and mask) != 0
        }
        // If all false (unexpected packing), assume time+lon+lat present.
        if (out.none { it }) {
            out[0] = true; out[1] = true; out[2] = true
        }
        return out
    }

    private fun u32le(b: ByteArray, o: Int): Long {
        return (b[o].toLong() and 0xFF) or
            ((b[o + 1].toLong() and 0xFF) shl 8) or
            ((b[o + 2].toLong() and 0xFF) shl 16) or
            ((b[o + 3].toLong() and 0xFF) shl 24)
    }

    private fun u16le(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

    private fun floatLe(b: ByteArray, o: Int): Float {
        val bits = (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)
        return Float.fromBits(bits)
    }
}
