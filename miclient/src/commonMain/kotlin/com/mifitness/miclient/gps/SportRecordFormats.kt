package com.mifitness.miclient.gps

/**
 * Record-file layouts per sport proto type, following the official record format.
 *
 * A record file is a 7-byte data id (start time u32, timezone, version, proto), 1 reserved byte, a
 * data-validity bitmap whose length depends on proto and version, then segments. Each segment is
 * pause-initial fields, sample count u32, segment start time u32, an IT summary, then one sample per
 * active second. A pause ends a segment, so the next segment start time carries the gap.
 *
 * Sample dimensions are listed in stored order. In four-dimension files the bitmap holds one nibble
 * per dimension supported at that version (bit 3: stored, bit 2: the high field is the stored value);
 * a dimension that is not stored takes no space. In one-dimension files the bitmap holds one bit per
 * field and every field supported at that version is stored. Field type 5 is heart rate and type 2 is
 * the calorie tick; the tick is sometimes the high nibble of a byte shared with another field.
 */
internal object SportRecordFormats {

    internal enum class Kind { FOUR_DIMENSION, ONE_DIMENSION }

    internal data class Dimension(
        val type: Int,
        val byteSize: Int,
        val sinceVersion: Int = 1,
        val untilVersion: Int = Int.MAX_VALUE,
        val valueShift: Int = 0,
        val valueMask: Int = 0xFF,
    )

    /** A pause-initial or IT-summary field; only its length matters here. */
    internal data class SummaryField(val byteCount: Int, val sinceVersion: Int = 1)

    internal data class Format(
        val kind: Kind,
        val validityLens: Map<Int, Int>,
        val dimensions: List<Dimension>,
        val pauseInitial: List<SummaryField> = emptyList(),
        val itSummary: List<SummaryField> = emptyList(),
        /** False when samples are not one per second (swimming lengths, golf holes). */
        val perSecondSamples: Boolean = true,
    )

    private fun dim(
        type: Int,
        byteSize: Int = 1,
        since: Int = 1,
        until: Int = Int.MAX_VALUE,
    ) = Dimension(type, byteSize, since, until)

    /** Calorie tick packed in the high nibble, sharing the byte with a second field. */
    private fun calorieNibble(since: Int = 1) = Dimension(2, 1, since, valueShift = 4, valueMask = 0xF)

    private fun field(byteCount: Int, since: Int = 1) = SummaryField(byteCount, since)

    private val heartRateAndCalories = listOf(dim(5), dim(2))

    /** Format for [proto] at [version], or null when that combination is not a known record layout. */
    fun formatFor(proto: Int, version: Int): Format? {
        val format = when (proto) {
            // Outdoor sport (run/walk/hike family): calorie nibble, heart rate, flags, distance tick.
            1, 2, 4, 5, 15 -> Format(
                Kind.FOUR_DIMENSION,
                mapOf(1 to 2, 2 to 2),
                listOf(calorieNibble(), dim(5), dim(6), dim(9)),
                pauseInitial = listOf(field(4)),
                itSummary = listOf(field(1, since = 2)),
            )
            // Indoor run.
            3 -> Format(
                Kind.FOUR_DIMENSION,
                mapOf(1 to 2, 2 to 2, 3 to 2, 4 to 2, 5 to 3, 6 to 4, 7 to 5, 8 to 5, 9 to 6),
                listOf(
                    calorieNibble(), dim(5), dim(9), dim(40, since = 3), dim(44, 4, since = 5),
                    dim(48, since = 6), dim(49, since = 6), dim(12, 2, since = 6), dim(57, 2, since = 7),
                    dim(79, 2, since = 9), dim(80, 2, since = 9),
                ),
                itSummary = listOf(field(1, since = 2), field(4, since = 4), field(2, since = 7), field(4, since = 8)),
            )
            // Outdoor biking.
            6 -> Format(
                Kind.FOUR_DIMENSION,
                mapOf(1 to 2, 2 to 2),
                listOf(dim(2), dim(5), dim(6)),
                pauseInitial = listOf(field(4)),
                itSummary = listOf(field(1, since = 2)),
            )
            // Indoor biking: one-dimension at version 1, four-dimension from version 2.
            7 -> if (version == 1) {
                Format(Kind.ONE_DIMENSION, mapOf(1 to 1), heartRateAndCalories)
            } else {
                Format(
                    Kind.FOUR_DIMENSION,
                    mapOf(2 to 2, 3 to 2, 4 to 2, 5 to 3, 6 to 4),
                    listOf(
                        calorieNibble(since = 2), dim(5, since = 2), dim(9, since = 2), dim(23, since = 2),
                        dim(47, 2, since = 5), dim(51, 2, since = 6), dim(50, since = 6),
                    ),
                    itSummary = listOf(field(1, since = 3), field(4, since = 4)),
                )
            }
            // Free training (strength), yoga and HI training share the validity lengths. Free training
            // is one-dimension before version 3 and four-dimension from version 3; yoga and HI training
            // stay one-dimension heart rate + calorie tick.
            8, 12, 16 -> when {
                proto == 8 && version >= 3 -> Format(
                    Kind.FOUR_DIMENSION,
                    mapOf(3 to 2, 4 to 2, 5 to 2, 6 to 2),
                    listOf(dim(5, since = 3), dim(2, since = 3), dim(38, since = 3), dim(39, since = 3)),
                    itSummary = listOf(
                        field(1, since = 2), field(4, since = 4),
                        field(2, since = 5), field(2, since = 5), field(2, since = 5),
                    ),
                )
                proto == 16 -> Format(
                    Kind.ONE_DIMENSION,
                    mapOf(1 to 1, 2 to 1, 3 to 2, 4 to 2, 5 to 2, 6 to 2),
                    heartRateAndCalories,
                    itSummary = listOf(field(1, since = 2)),
                )
                proto == 8 -> Format(
                    Kind.ONE_DIMENSION,
                    mapOf(1 to 1, 2 to 1),
                    heartRateAndCalories,
                    itSummary = listOf(field(1, since = 2)),
                )
                else -> Format(
                    Kind.ONE_DIMENSION,
                    mapOf(1 to 1, 2 to 1, 3 to 2, 4 to 2, 5 to 2, 6 to 2),
                    heartRateAndCalories,
                )
            }
            // Swimming: no heart-rate dimension (samples are per length), so no per-second series.
            9, 10 -> Format(
                Kind.ONE_DIMENSION,
                mapOf(1 to 2, 2 to 2, 3 to 3),
                listOf(
                    dim(-1), dim(1, 4), dim(11), dim(12, 2), dim(13, 2), dim(9, 2), dim(2, 2),
                    dim(16, 2), dim(10, 2), dim(17), dim(18), dim(19), dim(20), dim(21), dim(22),
                    dim(3, 2, since = 2), dim(81, since = 3), dim(82, since = 3), dim(83, since = 3),
                    dim(84, 2, since = 3), dim(85, 4, since = 3), dim(86, since = 3),
                ),
                perSecondSamples = false,
            )
            // Elliptical: calorie nibble first, then heart rate, cadence from version 3.
            11 -> Format(
                Kind.FOUR_DIMENSION,
                mapOf(1 to 1, 2 to 1, 3 to 2),
                listOf(calorieNibble(), dim(5), dim(49, since = 3)),
                itSummary = listOf(field(1, since = 2)),
            )
            // Rowing machine: third dimension changes at version 4.
            13 -> Format(
                Kind.FOUR_DIMENSION,
                mapOf(1 to 2, 2 to 2, 3 to 2, 4 to 2),
                listOf(dim(5), dim(2), dim(24, until = 3), dim(52, since = 4)),
                itSummary = listOf(field(1, since = 2), field(4, since = 3)),
            )
            // Rope skipping: one-dimension before version 5, four-dimension from version 5.
            14 -> if (version < 5) {
                Format(
                    Kind.ONE_DIMENSION,
                    mapOf(1 to 1, 2 to 1, 3 to 1, 4 to 1),
                    listOf(dim(5), dim(2), dim(35), dim(36), dim(37, since = 2)),
                    itSummary = listOf(field(1, since = 3), field(4, since = 4)),
                )
            } else {
                Format(
                    Kind.FOUR_DIMENSION,
                    mapOf(5 to 3, 6 to 3),
                    listOf(
                        dim(5, since = 5), dim(2, since = 5), dim(53, 2, since = 5),
                        dim(36, since = 5), dim(37, since = 5),
                    ),
                    itSummary = listOf(field(1, since = 3), field(4, since = 4)),
                )
            }
            // Ordinary ball sports.
            18 -> Format(
                Kind.FOUR_DIMENSION,
                mapOf(1 to 2),
                listOf(dim(5), dim(2), dim(29), dim(9)),
            )
            // Basketball.
            19 -> Format(
                Kind.FOUR_DIMENSION,
                mapOf(1 to 2),
                listOf(dim(5), dim(2), dim(27), dim(9)),
            )
            // Golf: no heart-rate dimension.
            20 -> Format(
                Kind.ONE_DIMENSION,
                mapOf(1 to 1),
                listOf(dim(1, 4), dim(2, 2), dim(3, 2), dim(31, 2), dim(32, 2), dim(33, 2), dim(34, 2)),
                perSecondSamples = false,
            )
            // Ski.
            21 -> Format(
                Kind.FOUR_DIMENSION,
                mapOf(1 to 2, 2 to 3, 3 to 3, 4 to 3),
                listOf(
                    dim(2), dim(5), dim(87, 4, since = 4), dim(88, 2, since = 4),
                    dim(7, until = 3), dim(9, until = 3), dim(51, 2, since = 2),
                ),
                pauseInitial = listOf(field(1), field(4)),
                itSummary = listOf(
                    field(4, since = 3), field(4, since = 3), field(2, since = 3),
                    field(2, since = 3), field(1, since = 3),
                ),
            )
            // Outdoor step sports (run/walk with cadence and pace dimensions).
            22 -> Format(
                Kind.FOUR_DIMENSION,
                mapOf(1 to 2, 2 to 3, 3 to 3, 4 to 3, 5 to 5, 6 to 6, 7 to 6, 8 to 7, 9 to 7),
                listOf(
                    calorieNibble(), dim(5), dim(87, 4, since = 9), dim(6, 2, since = 9),
                    dim(6, until = 8), dim(9, until = 8), dim(40, since = 2), dim(44, 4, since = 4),
                    dim(48, since = 5), dim(49, since = 5), dim(12, 2, since = 5),
                    dim(56, 2, since = 6), dim(57, 2, since = 6),
                    dim(79, 2, since = 8), dim(80, 2, since = 8),
                ),
                pauseInitial = listOf(field(4)),
                itSummary = listOf(
                    field(1), field(4, since = 3), field(4, since = 6),
                    field(2, since = 6), field(4, since = 7),
                ),
            )
            // Outdoor no-step sports.
            23 -> Format(
                Kind.FOUR_DIMENSION,
                mapOf(1 to 2, 2 to 2, 3 to 3, 4 to 3, 5 to 3, 6 to 3, 7 to 4),
                listOf(
                    calorieNibble(), dim(5), dim(87, 4, since = 6), dim(6, 2, since = 6),
                    dim(6, until = 5), dim(9, until = 5), dim(51, 2, since = 3), dim(50, since = 3),
                ),
                pauseInitial = listOf(field(4)),
                itSummary = listOf(
                    field(1), field(4, since = 2), field(2, since = 4), field(4, since = 5),
                ),
            )
            // Rock climbing.
            24 -> Format(
                Kind.FOUR_DIMENSION,
                mapOf(1 to 2, 2 to 2),
                listOf(dim(5), dim(2), dim(7, until = 1), dim(87, 4, since = 2)),
                pauseInitial = listOf(field(4)),
            )
            // Diving: no heart-rate dimension.
            25 -> Format(
                Kind.FOUR_DIMENSION,
                mapOf(1 to 2, 2 to 2),
                listOf(dim(70), dim(71, 2), dim(72, 2), dim(73, 2)),
                itSummary = listOf(
                    field(1), field(4), field(4), field(2), field(2), field(2),
                    field(2, since = 2), field(2, since = 2), field(2, since = 2),
                ),
            )
            // Game mode.
            26 -> Format(
                Kind.ONE_DIMENSION,
                mapOf(1 to 1),
                listOf(dim(5), dim(2), dim(39)),
            )
            else -> null
        }
        return format?.takeIf { version in it.validityLens }
    }
}
