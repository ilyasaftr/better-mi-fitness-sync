package com.bettermifitness.sync.data.export

import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

/**
 * Minimal ZIP writer (STORE method, no compression) so the export
 * needs no new dependency and behaves identically on Android and
 * iOS, where there is no public ZIP creation API. CSV files are
 * stored as-is; the archive is a standard ZIP any tool can open.
 */
internal object ZipStoreWriter {

    private const val LOCAL_HEADER_SIGNATURE = 0x04034b50
    private const val CENTRAL_HEADER_SIGNATURE = 0x02014b50
    private const val END_SIGNATURE = 0x06054b50
    private const val VERSION = 20
    private const val UTF8_FLAG = 0x0800
    private const val STORE_METHOD = 0

    fun zip(entries: List<Pair<String, ByteArray>>, modifiedAtSeconds: Long): ByteArray {
        val (dosTime, dosDate) = dosDateTime(modifiedAtSeconds)
        val out = ByteSink()
        val central = ByteSink()
        for ((name, data) in entries) {
            require(data.size.toLong() < 0xFFFF_FFFFL) { "Export file too large: $name" }
            val nameBytes = name.encodeToByteArray()
            val crc = Crc32.of(data)
            val localOffset = out.size
            out.int32(LOCAL_HEADER_SIGNATURE)
            out.int16(VERSION)
            out.int16(UTF8_FLAG)
            out.int16(STORE_METHOD)
            out.int16(dosTime)
            out.int16(dosDate)
            out.int32(crc)
            out.int32(data.size)
            out.int32(data.size)
            out.int16(nameBytes.size)
            out.int16(0) // extra field length
            out.bytes(nameBytes)
            out.bytes(data)

            central.int32(CENTRAL_HEADER_SIGNATURE)
            central.int16(VERSION) // version made by
            central.int16(VERSION) // version needed
            central.int16(UTF8_FLAG)
            central.int16(STORE_METHOD)
            central.int16(dosTime)
            central.int16(dosDate)
            central.int32(crc)
            central.int32(data.size)
            central.int32(data.size)
            central.int16(nameBytes.size)
            central.int16(0) // extra
            central.int16(0) // comment
            central.int16(0) // disk number
            central.int16(0) // internal attributes
            central.int32(0) // external attributes
            central.int32(localOffset)
            central.bytes(nameBytes)
        }
        val centralOffset = out.size
        out.bytes(central.toByteArray())
        out.int32(END_SIGNATURE)
        out.int16(0) // disk
        out.int16(0) // central directory disk
        out.int16(entries.size)
        out.int16(entries.size)
        out.int32(central.size)
        out.int32(centralOffset)
        out.int16(0) // comment length
        return out.toByteArray()
    }

    /** ZIP DOS date/time in UTC, clamped to the representable range. */
    private fun dosDateTime(epochSeconds: Long): Pair<Int, Int> {
        val dateTime = Instant.fromEpochSeconds(epochSeconds.coerceAtLeast(0L))
            .toLocalDateTime(TimeZone.UTC)
        val year = dateTime.year.coerceIn(1980, 2107)
        val dosDate = ((year - 1980) shl 9) or (dateTime.month.ordinal + 1 shl 5) or dateTime.day
        val dosTime = (dateTime.hour shl 11) or (dateTime.minute shl 5) or (dateTime.second / 2)
        return dosTime to dosDate
    }

    private class ByteSink {
        private var buffer = ByteArray(8192)
        var size: Int = 0
            private set

        private fun ensure(extra: Int) {
            if (size + extra > buffer.size) {
                var capacity = buffer.size
                while (capacity < size + extra) capacity *= 2
                buffer = buffer.copyOf(capacity)
            }
        }

        fun int16(value: Int) {
            ensure(2)
            buffer[size++] = (value and 0xFF).toByte()
            buffer[size++] = ((value shr 8) and 0xFF).toByte()
        }

        fun int32(value: Int) {
            ensure(4)
            buffer[size++] = (value and 0xFF).toByte()
            buffer[size++] = ((value shr 8) and 0xFF).toByte()
            buffer[size++] = ((value shr 16) and 0xFF).toByte()
            buffer[size++] = ((value shr 24) and 0xFF).toByte()
        }

        fun bytes(data: ByteArray) {
            ensure(data.size)
            data.copyInto(buffer, size)
            size += data.size
        }

        fun toByteArray(): ByteArray = buffer.copyOf(size)
    }
}

internal object Crc32 {
    private val table = IntArray(256) { index ->
        var crc = index
        repeat(8) {
            crc = if (crc and 1 != 0) (crc ushr 1) xor 0xEDB88320.toInt() else crc ushr 1
        }
        crc
    }

    fun of(data: ByteArray): Int {
        var crc = -1
        for (byte in data) {
            crc = table[(crc xor byte.toInt()) and 0xFF] xor (crc ushr 8)
        }
        return crc xor -1
    }
}
