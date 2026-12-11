package com.mifitness.miclient.gps

/**
 * Best-effort parser for Mi sport **RECORD** FDS blobs (`fileType = 0`).
 *
 * Layout (from [SportRecordBaseParser.parseFourDimenData]):
 * - 7-byte server data id + 1 reserved + dataValid
 * - Segments: pauseInit (opt) + count(u32) + startTime(u32) + IT summary + loop of packed samples
 *
 * Field type ids ([SportRecordBaseParser.DataItemType]):
 * hr=5, steps=4, distance=9, pace=12, cadence=49, speed=51, heightValue=87, integerKM=6
 *
 * Per-second heart rate and calorie ticks are parsed exactly per sport layout (see
 * [SportRecordFormats] and [parseSecondSamples]); pace/cadence/speed/elevation still come from
 * the heuristic outdoor extraction, with a 1-byte HR scan as the last fallback.
 */
object SportRecordBinary {

    /** Outdoor protos whose pace/cadence/speed series come from the heuristic extraction. */
    private val OUTDOOR_PROTOS = setOf(1, 2, 4, 5, 6, 15, 21, 22, 23)

    data class TimedValue(val timeSec: Long, val value: Double)

    data class KmSplit(val kilometer: Int, val timeSec: Long, val paceSecPerKm: Double? = null)

    data class Series(
        val heartRate: List<TimedValue> = emptyList(),
        val paceSecPerKm: List<TimedValue> = emptyList(),
        val cadenceSpm: List<TimedValue> = emptyList(),
        val speedMps: List<TimedValue> = emptyList(),
        val elevationM: List<TimedValue> = emptyList(),
        val kmSplits: List<KmSplit> = emptyList(),
        val calorieTicks: List<TimedValue> = emptyList(),
    )

    fun parseSeries(data: ByteArray, sessionStartHint: Long = 0L): Series {
        if (data.size < 16) return Series()
        // Exact layout parse first: per-second heart rate for any workout type. Outdoor types also
        // keep the heuristic pace/cadence/speed/elevation extraction below.
        val exact = parseSecondSamples(data, sessionStartHint)
        exact?.takeIf { it.heartRate.isNotEmpty() }?.let { exact ->
            val proto = data[6].toInt() and 0xFF
            if (proto !in OUTDOOR_PROTOS) {
                return Series(heartRate = exact.heartRate, calorieTicks = exact.calorieTicks)
            }
            val version = data[5].toInt() and 0xFF
            val bodyOff = 7 + 1 + guessValidLen(version, data)
            val structured = if (bodyOff < data.size) {
                parseOutdoorStyleSegments(data.copyOfRange(bodyOff, data.size), sessionStartHint)
            } else {
                Series()
            }
            val heuristicAccepted = structured.heartRate.size >= 10 || structured.paceSecPerKm.isNotEmpty()
            return Series(
                heartRate = exact.heartRate,
                paceSecPerKm = if (heuristicAccepted) structured.paceSecPerKm else emptyList(),
                cadenceSpm = if (heuristicAccepted) structured.cadenceSpm else emptyList(),
                speedMps = if (heuristicAccepted) structured.speedMps else emptyList(),
                elevationM = if (heuristicAccepted) structured.elevationM else emptyList(),
                kmSplits = if (heuristicAccepted) structured.kmSplits else emptyList(),
                calorieTicks = exact.calorieTicks,
            )
        }
        val version = data[5].toInt() and 0xFF
        val validLen = guessValidLen(version, data)
        val bodyOff = 7 + 1 + validLen
        if (bodyOff >= data.size) return Series()
        val body = data.copyOfRange(bodyOff, data.size)

        // Prefer structured outdoor-step style segment parse
        val structured = parseOutdoorStyleSegments(body, sessionStartHint)
        val calorieTicks = exact?.calorieTicks ?: emptyList()
        if (structured.heartRate.size >= 10 || structured.paceSecPerKm.isNotEmpty()) {
            return structured.copy(calorieTicks = calorieTicks)
        }
        // Fallback: 1 Hz HR bytes after a start time
        return Series(heartRate = scanHrBytes(body, sessionStartHint), calorieTicks = calorieTicks)
    }

    /**
     * Outdoor step record validity often 2–7 bytes; GPS used 1–2.
     * Try common lengths that leave a sensible body.
     */
    private fun guessValidLen(version: Int, data: ByteArray): Int {
        // Prefer sport-step table: v1→2 … v9→7
        val preferred = when (version) {
            1 -> 2
            2, 3, 4 -> 3
            5 -> 5
            6, 7 -> 6
            8, 9 -> 7
            else -> 2
        }
        if (7 + 1 + preferred < data.size) return preferred
        for (len in listOf(2, 3, 5, 6, 7, 1, 4)) {
            if (7 + 1 + len < data.size) return len
        }
        return 2
    }

    private fun parseOutdoorStyleSegments(body: ByteArray, sessionStartHint: Long): Series {
        val hr = ArrayList<TimedValue>()
        val pace = ArrayList<TimedValue>()
        val cadence = ArrayList<TimedValue>()
        val speed = ArrayList<TimedValue>()
        val elev = ArrayList<TimedValue>()
        val splits = ArrayList<KmSplit>()
        var off = 0
        // Limit segments to avoid runaway on garbage
        var segments = 0
        while (off + 12 <= body.size && segments < 8) {
            // Optional pause init: 4-byte time (diff or absolute)
            // count + startTime
            // Try both with and without leading 4-byte init
            val tryOffsets = listOf(off, off + 4).filter { it + 8 <= body.size }
            var advanced = false
            for (base in tryOffsets) {
                val count = u32(body, base).toInt()
                val start = u32(body, base + 4)
                if (count !in 1..50_000) continue
                // Heuristic: start near session or absolute unix
                val startOk = start in 1_000_000_000L..2_200_000_000L ||
                    (sessionStartHint > 0 && kotlin.math.abs(start - sessionStartHint) < 7 * 86400)
                if (!startOk && start > 100_000) continue

                // After header: skip small IT summary (0–32 bytes) by probing sample stride
                val afterHeader = base + 8
                val sampleStart = findSampleStart(body, afterHeader, count)
                if (sampleStart < 0) continue

                val stride = (body.size - sampleStart) / count
                if (stride !in 1..32) continue

                val absStart = if (start > 1_000_000_000L) start else sessionStartHint + start
                extractWithStride(
                    body = body,
                    layout = SampleLayout(sampleStart, count, stride, absStart),
                    out = SeriesOut(hr, pace, cadence, speed, elev, splits),
                )
                off = sampleStart + count * stride
                advanced = true
                segments++
                break
            }
            if (!advanced) break
        }
        return Series(hr, pace, cadence, speed, elev, splits)
    }

    private fun findSampleStart(body: ByteArray, from: Int, count: Int): Int {
        // Probe offsets 0..40 for dense plausible HR stream
        for (skip in 0..40) {
            val start = from + skip
            if (start >= body.size) return -1
            val rem = body.size - start
            if (count <= 0 || rem < count) continue
            if (rem % count != 0 && rem / count < 1) continue
            val stride = rem / count
            if (stride !in 1..24) continue
            var good = 0
            val n = minOf(count, 40)
            for (i in 0 until n) {
                val b = body[start + i * stride].toInt() and 0xFF
                // HR often first byte of sample or alone
                if (b in 50..210) good++
                if (stride >= 2) {
                    val b2 = body[start + i * stride + 1].toInt() and 0xFF
                    if (b2 in 50..210) good++
                }
            }
            if (good >= n / 2) return start
        }
        return -1
    }

    private data class SampleLayout(
        val start: Int,
        val count: Int,
        val stride: Int,
        val absStart: Long,
    )

    private data class SeriesOut(
        val hr: MutableList<TimedValue>,
        val pace: MutableList<TimedValue>,
        val cadence: MutableList<TimedValue>,
        val speed: MutableList<TimedValue>,
        val elev: MutableList<TimedValue>,
        val splits: MutableList<KmSplit>,
    )

    private fun extractWithStride(
        body: ByteArray,
        layout: SampleLayout,
        out: SeriesOut,
    ) {
        val start = layout.start
        val count = layout.count
        val stride = layout.stride
        val absStart = layout.absStart
        var km = 0
        for (i in 0 until count) {
            val o = start + i * stride
            if (o + stride > body.size) break
            val t = absStart + i
            // Common layouts: [hr] or [flags][hr] or multi-field LE
            val b0 = body[o].toInt() and 0xFF
            if (b0 in 45..220) {
                out.hr += TimedValue(t, b0.toDouble())
            } else if (stride >= 2) {
                val b1 = body[o + 1].toInt() and 0xFF
                if (b1 in 45..220) out.hr += TimedValue(t, b1.toDouble())
            }
            if (stride >= 4) {
                // try u16 pace at +2
                val p = u16(body, o + (if (stride >= 6) 2 else 0))
                if (p in 120..3600) out.pace += TimedValue(t, p.toDouble())
            }
            if (stride >= 3) {
                val cad = body[o + stride - 1].toInt() and 0xFF
                if (cad in 60..250) out.cadence += TimedValue(t, cad.toDouble())
            }
            // integer km markers sometimes sparse
            if (stride >= 8) {
                val dist = u32(body, o)
                if (dist > 0 && dist % 1000 == 0L && dist / 1000 <= 100) {
                    val k = (dist / 1000).toInt()
                    if (k > km) {
                        km = k
                        out.splits += KmSplit(k, t, null)
                    }
                }
            }
        }
        // elevation from floats if stride large
        if (stride >= 8) {
            for (i in 0 until minOf(count, 5000)) {
                val o = start + i * stride
                if (o + 8 > body.size) break
                val f = floatLe(body, o + 4)
                if (f in -100f..9000f && kotlin.math.abs(f) > 0.5f) {
                    out.elev += TimedValue(absStart + i, f.toDouble())
                }
            }
        }
        // speed m/s as u16/100
        if (stride >= 4 && out.speed.isEmpty()) {
            for (i in 0 until minOf(count, 5000)) {
                val o = start + i * stride + 2
                if (o + 2 > body.size) break
                val s = u16(body, o) / 100.0
                if (s in 0.5..15.0) out.speed += TimedValue(absStart + i, s)
            }
        }
    }

    private fun scanHrBytes(body: ByteArray, sessionStartHint: Long): List<TimedValue> {
        if (body.size < 20) return emptyList()
        // Find longest run of bytes in HR range
        var bestStart = 0
        var bestLen = 0
        var curStart = 0
        var curLen = 0
        for (i in body.indices) {
            val b = body[i].toInt() and 0xFF
            if (b in 50..210) {
                if (curLen == 0) curStart = i
                curLen++
                if (curLen > bestLen) {
                    bestLen = curLen
                    bestStart = curStart
                }
            } else {
                curLen = 0
            }
        }
        if (bestLen < 30) return emptyList()
        val base = if (sessionStartHint > 1_000_000_000L) sessionStartHint else 0L
        return (0 until bestLen).map { i ->
            TimedValue(base + i, (body[bestStart + i].toInt() and 0xFF).toDouble())
        }
    }

    /** Recover-rate file: sequence of HR after workout. */
    fun parseRecoverHr(data: ByteArray, recoverStartSec: Long): List<TimedValue> {
        if (data.size < 12) return emptyList()
        val version = data[5].toInt() and 0xFF
        val validLen = when (version) {
            in 1..5 -> 1
            else -> 2
        }
        val bodyOff = 7 + 1 + validLen
        if (bodyOff >= data.size) return scanHrBytes(data.copyOfRange(minOf(bodyOff, data.size - 1), data.size), recoverStartSec)
        val body = data.copyOfRange(bodyOff, data.size)
        return scanHrBytes(body, recoverStartSec)
    }

    /** Per-second heart rate and calorie ticks from a record file that matched its layout exactly. */
    data class SecondSamples(
        val heartRate: List<TimedValue>,
        val calorieTicks: List<TimedValue>,
    )

    /**
     * Per-second heart rate (and calorie ticks, where stored) from a sport record file of any workout
     * type, following the layouts in [SportRecordFormats]. Segments are looped until the file is
     * exhausted; a pause ends a segment and the next segment start time carries the gap, so sample
     * times after a pause stay correct. Triathlon files hold one sub-record per leg, each with its own
     * proto and version.
     *
     * Taken only when the proto and version are known, heart rate is stored, and every segment fits
     * the file exactly, so no other layout lands here; anything else returns null and the caller falls
     * back to the generic parsing. The indoor layout was checked on 17 real workouts: average, max and
     * min heart rate and the calorie ticks equal the cloud summary.
     */
    fun parseSecondSamples(data: ByteArray, sessionStartHint: Long = 0L): SecondSamples? {
        if (data.size < 8) return null
        val version = data[5].toInt() and 0xFF
        val proto = data[6].toInt() and 0xFF
        val headerStart = u32(data, 0)
        val collector = SampleCollector(
            fileStart = if (headerStart > 1_000_000_000L) headerStart else sessionStartHint,
        )
        val consumed = if (proto == 17) {
            parseTriathlon(data, version, collector)
        } else {
            val format = SportRecordFormats.formatFor(proto, version) ?: return null
            val validityLen = format.validityLens.getValue(version)
            parseSegments(data, 8 + validityLen, format, version, validityOff = 8, maxSegments = Int.MAX_VALUE, collector)
        }
        if (consumed != data.size || collector.totalCount == 0L || !collector.sawHeartRate) return null
        return SecondSamples(collector.heartRate, collector.calorieTicks)
    }

    /** Indoor name kept for the original strength-training entry point. */
    fun parseIndoorSecondSamples(data: ByteArray): List<TimedValue>? = parseSecondSamples(data)?.heartRate

    private class SampleCollector(val fileStart: Long) {
        val heartRate = ArrayList<TimedValue>()
        val calorieTicks = ArrayList<TimedValue>()
        var totalCount = 0L
        var previousEnd = 0L
        var seenSegment = false
        var sawHeartRate = false
    }

    private class RecordSampleLayout(
        val stride: Int,
        val heartRateOffset: Int,
        val calorieOffset: Int,
        val calorieShift: Int,
        val calorieMask: Int,
        val collectCalorieTicks: Boolean,
    )

    /**
     * Triathlon body: sub-records of sub-type byte, version byte, validity bitmap, then a single
     * segment in that leg's layout. Transition legs have no defined layout, so a file containing one
     * falls back instead of guessing its length.
     */
    private fun parseTriathlon(data: ByteArray, version: Int, collector: SampleCollector): Int? {
        if (version !in 1..2) return null
        var offset = 8
        while (offset < data.size) {
            if (offset + 2 > data.size) return null
            val subType = data[offset].toInt() and 0xFF
            val subVersion = data[offset + 1].toInt() and 0xFF
            val subProto = when (subType) {
                0 -> 10
                1 -> if (version >= 2) 23 else 6
                2 -> if (version >= 2) 22 else 1
                else -> return null
            }
            val format = SportRecordFormats.formatFor(subProto, subVersion) ?: return null
            val validityLen = format.validityLens.getValue(subVersion)
            val bodyOff = offset + 2 + validityLen
            if (bodyOff > data.size) return null
            offset = parseSegments(data, bodyOff, format, subVersion, offset + 2, maxSegments = 1, collector)
                ?: return null
        }
        return offset
    }

    /** Parses segments from [offset]; returns the offset after the last segment, or null if malformed. */
    private fun parseSegments(
        data: ByteArray,
        offset: Int,
        format: SportRecordFormats.Format,
        version: Int,
        validityOff: Int,
        maxSegments: Int,
        collector: SampleCollector,
    ): Int? {
        val layout = sampleLayout(data, format, version, validityOff) ?: return null
        val pauseInitialLen = format.pauseInitial.filter { it.sinceVersion <= version }.sumOf { it.byteCount }
        val itSummaryLen = format.itSummary.filter { it.sinceVersion <= version }.sumOf { it.byteCount }
        val segmentHeader = pauseInitialLen + 8 + itSummaryLen

        var off = offset
        var segments = 0
        while (off < data.size && segments < maxSegments) {
            if (off + segmentHeader > data.size) return null
            val count = u32(data, off + pauseInitialLen)
            val segmentStart = u32(data, off + pauseInitialLen + 4)
            val start = when {
                segmentStart > 1_000_000_000L -> segmentStart
                !collector.seenSegment && collector.fileStart > 1_000_000_000L -> collector.fileStart
                else -> return null
            }
            if (start < collector.previousEnd) return null
            val samplesOff = off + segmentHeader
            val samplesLen = count * layout.stride
            if (samplesLen > data.size - samplesOff) return null
            if (layout.heartRateOffset >= 0 && count > 0) collector.sawHeartRate = true
            collectSamples(data, samplesOff, count.toInt(), start, layout, collector)
            collector.previousEnd = start + count
            collector.totalCount += count
            collector.seenSegment = true
            off = samplesOff + samplesLen.toInt()
            segments++
        }
        return off.takeIf { segments > 0 }
    }

    private fun collectSamples(
        data: ByteArray,
        samplesOff: Int,
        count: Int,
        start: Long,
        layout: RecordSampleLayout,
        collector: SampleCollector,
    ) {
        for (i in 0 until count) {
            val sampleOff = samplesOff + i * layout.stride
            if (layout.heartRateOffset >= 0) {
                val bpm = data[sampleOff + layout.heartRateOffset].toInt() and 0xFF
                if (bpm in 30..230) collector.heartRate += TimedValue(start + i, bpm.toDouble())
            }
            if (layout.calorieOffset >= 0 && layout.collectCalorieTicks) {
                val tick = (data[sampleOff + layout.calorieOffset].toInt() shr layout.calorieShift) and layout.calorieMask
                collector.calorieTicks += TimedValue(start + i, tick.toDouble())
            }
        }
    }

    /** Sample stride and field positions from the validity bitmap, or null when it cannot be read. */
    private fun sampleLayout(
        data: ByteArray,
        format: SportRecordFormats.Format,
        version: Int,
        validityOff: Int,
    ): RecordSampleLayout? {
        val validityLen = format.validityLens.getValue(version)
        if (validityOff + validityLen > data.size) return null
        var stride = 0
        var heartRateOffset = -1
        var calorieOffset = -1
        var calorieShift = 0
        var calorieMask = 0xFF
        var validityIndex = 0
        for (dimension in format.dimensions) {
            if (version !in dimension.sinceVersion..dimension.untilVersion) continue
            val stored: Boolean
            val valueStored: Boolean
            when (format.kind) {
                SportRecordFormats.Kind.FOUR_DIMENSION -> {
                    val byte = validityByte(data, validityOff, validityLen, validityIndex / 2) ?: return null
                    val nibble = if (validityIndex % 2 == 0) byte shr 4 else byte and 0xF
                    validityIndex++
                    stored = nibble and 0x8 != 0
                    valueStored = nibble and 0x4 != 0
                }
                SportRecordFormats.Kind.ONE_DIMENSION -> {
                    // Every supported field is stored; the bitmap bit only marks the value as valid.
                    stored = true
                    valueStored = if (dimension.type >= 0) {
                        val byte = validityByte(data, validityOff, validityLen, validityIndex / 8) ?: return null
                        val bit = byte and (1 shl (7 - validityIndex % 8)) != 0
                        validityIndex++
                        bit
                    } else {
                        false
                    }
                }
            }
            if (!stored) continue
            if (valueStored && dimension.type == 5) heartRateOffset = stride
            if (valueStored && dimension.type == 2) {
                calorieOffset = stride
                calorieShift = dimension.valueShift
                calorieMask = dimension.valueMask
            }
            stride += dimension.byteSize
        }
        if (stride == 0) return null
        return RecordSampleLayout(stride, heartRateOffset, calorieOffset, calorieShift, calorieMask, format.perSecondSamples)
    }

    private fun validityByte(data: ByteArray, validityOff: Int, validityLen: Int, index: Int): Int? =
        if (index < validityLen) data[validityOff + index].toInt() and 0xFF else null

    private fun u32(b: ByteArray, o: Int): Long {
        if (o + 4 > b.size) return 0
        return (b[o].toLong() and 0xFF) or
            ((b[o + 1].toLong() and 0xFF) shl 8) or
            ((b[o + 2].toLong() and 0xFF) shl 16) or
            ((b[o + 3].toLong() and 0xFF) shl 24)
    }

    private fun u16(b: ByteArray, o: Int): Int {
        if (o + 2 > b.size) return 0
        return (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    }

    private fun floatLe(b: ByteArray, o: Int): Float {
        val bits = (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)
        return Float.fromBits(bits)
    }
}
