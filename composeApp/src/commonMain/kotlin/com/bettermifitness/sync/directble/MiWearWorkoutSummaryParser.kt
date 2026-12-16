package com.bettermifitness.sync.directble

/**
 * Field-width tables are transcribed from Freeband's public ACTIVITY.md sections 6.6 and 9.
 * Gadgetbridge was used to verify behavior and version coverage; no Gadgetbridge code is copied.
 */
internal object MiWearWorkoutSummaryParser {
    private data class Field(
        val name: String?,
        val size: Int,
        val float32: Boolean = false,
        val route: Boolean = false,
    )

    private data class Layout(val headerBytes: Int, val fields: List<Field>)

    fun parse(
        bytes: ByteArray,
        dataEnd: Int,
        fileId: MiWearActivityFileId,
    ): MiWearWorkoutSummary? {
        val layout = layout(fileId.subtype, fileId.version) ?: return null
        val cursor = Cursor(bytes, FILE_ID_BYTES + 1, dataEnd)
        cursor.skip(layout.headerBytes)
        val values = mutableMapOf<String, Double>()
        layout.fields.forEach { field ->
            if (field.route) {
                if (cursor.readUnsigned(1) in ROUTE_MARKERS) cursor.skip(8)
            } else if (field.name == null) {
                cursor.skip(field.size)
            } else {
                val raw = cursor.readUnsigned(field.size)
                values[field.name] = if (field.float32) {
                    Float.fromBits(raw.toInt()).toDouble()
                } else {
                    raw.toDouble()
                }
            }
        }
        val start = values["start"]?.toLong() ?: 0L
        val end = values["end"]?.toLong() ?: 0L
        val workoutCode = values["workout_type"]?.toInt()
        val activityType = workoutCode?.let(WORKOUT_TYPES::get)
            ?: SPORT_TYPES[fileId.subtype]
            ?: "workout"
        val calibratedDistance = values["distance_calibrated_m"]?.takeIf { it > 0.0 }
        return MiWearWorkoutSummary(
            startSeconds = start,
            endSeconds = end,
            activityType = activityType,
            distanceMeters = (calibratedDistance ?: values["distance_m"])?.positiveOrNull(),
            activeCaloriesKcal = values["calories"]?.positiveOrNull(),
            totalCaloriesKcal = values["total_calories"]?.positiveOrNull(),
            averageHeartRateBpm = values["hr_avg"]?.positiveIntOrNull(),
            maximumHeartRateBpm = values["hr_max"]?.positiveIntOrNull(),
            minimumHeartRateBpm = values["hr_min"]?.positiveIntOrNull(),
            totalSteps = values["steps"]?.positiveIntOrNull(),
            averagePaceSecondsPerKm = values["pace_avg"]?.positiveOrNull(),
            maximumPaceSecondsPerKm = values["pace_max"]?.positiveOrNull(),
            minimumPaceSecondsPerKm = values["pace_min"]?.positiveOrNull(),
            averageSpeedMetersPerSecond = values["speed_avg"]?.positiveOrNull()?.div(3.6),
            maximumSpeedMetersPerSecond = values["speed_max"]?.positiveOrNull()?.div(3.6),
            averageCadenceSpm = values["cadence_avg"]?.positiveIntOrNull(),
            maximumCadenceSpm = values["cadence_max"]?.positiveIntOrNull(),
            timezoneQuarterHours = fileId.timezoneQuarterHours,
            averageTrainingEffect = values["training_effect"]?.positiveOrNull(),
            anaerobicTrainingEffect = values["anaerobic_effect"]?.positiveOrNull(),
            vo2Max = values["vo2_max"]?.positiveOrNull(),
            recoveryHours = values["recovery_hours"]?.positiveIntOrNull(),
            trainingLoad = values["training_load"]?.positiveOrNull(),
            zoneExtremeSeconds = values["zone_extreme_seconds"]?.positiveIntOrNull(),
            zoneAnaerobicSeconds = values["zone_anaerobic_seconds"]?.positiveIntOrNull(),
            zoneAerobicSeconds = values["zone_aerobic_seconds"]?.positiveIntOrNull(),
            zoneFatBurnSeconds = values["zone_fat_burn_seconds"]?.positiveIntOrNull(),
            zoneWarmUpSeconds = values["zone_warm_up_seconds"]?.positiveIntOrNull(),
        )
    }

    private fun layout(subtype: Int, version: Int): Layout? {
        val headerBytes = when (subtype) {
            0x01, 0x02 -> if (version == 4) 4 else null
            0x03 -> mapOf(5 to 4, 9 to 6, 10 to 8, 11 to 9)[version]
            0x07 -> mapOf(8 to 7, 9 to 8)[version]
            0x08 -> mapOf(5 to 3, 7 to 5, 8 to 6, 9 to 6, 10 to 6)[version]
            0x0b -> mapOf(3 to 4, 4 to 4, 5 to 4, 6 to 4)[version]
            0x0d -> mapOf(4 to 4, 6 to 5, 7 to 5, 8 to 6)[version]
            0x16 -> mapOf(1 to 5, 2 to 6, 4 to 7, 5 to 9, 6 to 9, 9 to 13)[version]
            0x17 -> mapOf(4 to 6, 5 to 6, 6 to 7, 8 to 8)[version]
            else -> null
        } ?: return null

        val fields = when (subtype) {
            0x01, 0x02 -> legacyOutdoorFields()
            0x03 -> treadmillFields(version)
            0x07 -> indoorCyclingFields()
            0x08 -> freestyleFields(version)
            0x0b -> ellipticalFields(version)
            0x0d -> rowingFields(version)
            0x16 -> outdoorRunFields(version)
            0x17 -> outdoorCyclingFields(version)
            else -> return null
        }
        return Layout(headerBytes, fields)
    }

    private fun legacyOutdoorFields(): List<Field> = buildList {
        addAll(times())
        add(u("distance_m", 4))
        add(u("calories", 4))
        add(skip(12))
        add(u("steps", 4))
        add(skip(2))
        addAll(heartRateFields())
    }

    private fun outdoorRunFields(version: Int): List<Field> = buildList {
        add(u("workout_type", 2))
        addAll(times())
        add(skip(4))
        add(u("distance_m", 4))
        add(u("total_calories", 2))
        add(u("calories", 2))
        if (version >= 5) add(u("pace_avg", 4))
        add(u("pace_max", 4))
        add(u("pace_min", 4))
        if (version >= 5) add(f32("speed_avg"))
        add(f32("speed_max"))
        add(u("steps", 4))
        if (version >= 5) {
            add(skip(2))
            add(u("cadence_avg", 2))
        }
        add(u("cadence_max", 2))
        addAll(heartRateFields())
        add(skip(20))
        add(f32("training_effect"))
        if (version == 1) {
            add(skip(9))
        } else {
            add(skip(1))
            add(f32("anaerobic_effect"))
            add(skip(if (version >= 9) 6 else 1))
            add(u("vo2_max", 1))
            add(skip(2))
            add(u("recovery_hours", 2))
            add(skip(1))
        }
        addAll(heartRateZones())
        when (version) {
            6 -> {
                add(skip(21))
                add(u("training_load", 2))
                add(skip(15))
                add(u("vitality", 1))
                add(skip(29))
            }
            9 -> {
                add(skip(46))
                add(u("training_load", 2))
                add(skip(15))
                add(u("vitality", 1))
            }
        }
    }

    private fun treadmillFields(version: Int): List<Field> = buildList {
        addAll(times())
        add(u("distance_m", 4))
        add(u("calories", 2))
        if (version >= 10) add(u("pace_avg", 4))
        add(u("pace_max", 4))
        add(u("pace_min", 4))
        add(u("steps", 4))
        if (version >= 10) {
            add(skip(2))
            add(u("cadence_avg", 2))
        }
        add(u("cadence_max", 2))
        addAll(heartRateFields())
        add(f32("training_effect"))
        when (version) {
            9 -> add(skip(4))
            5 -> {
                add(u("vo2_max", 1))
                add(skip(1))
            }
            else -> {
                add(skip(1))
                add(u("vo2_max", 1))
                add(skip(2))
            }
        }
        add(u("recovery_hours", 2))
        addAll(heartRateZones())
        when (version) {
            9 -> {
                add(skip(39))
                add(u("training_load", 2))
                add(skip(7))
                add(u("vitality", 1))
            }
            11 -> {
                add(u("total_calories", 2))
                add(skip(4))
                add(f32("anaerobic_effect"))
                add(skip(25))
                add(u("distance_calibrated_m", 4))
                add(u("training_load", 2))
                add(skip(15))
                add(u("vitality", 1))
            }
        }
    }

    private fun indoorCyclingFields(): List<Field> = buildList {
        addAll(times())
        add(skip(4))
        add(u("calories", 2))
        add(skip(4))
        addAll(heartRateFields())
        add(f32("training_effect"))
        add(skip(2))
        add(u("recovery_hours", 2))
        addAll(heartRateZones())
        add(skip(6))
        add(f32("anaerobic_effect"))
        add(skip(39))
        add(u("training_load", 2))
    }

    private fun freestyleFields(version: Int): List<Field> = buildList {
        addAll(times())
        add(u("calories", 2))
        addAll(heartRateFields())
        if (version > 5) add(skip(6))
        add(f32("training_effect"))
        add(skip(if (version > 6) 2 else 1))
        add(u("recovery_hours", 2))
        addAll(heartRateZones())
        if (version == 5) {
            add(skip(10))
            add(u("workout_type", 2))
        } else {
            add(u("total_calories", 2))
            add(skip(4))
            add(f32("anaerobic_effect"))
            add(skip(1))
            add(u("workout_type", 2))
            add(skip(8))
            add(u("training_load", 2))
            add(skip(1))
            if (version > 7) add(u("vitality", 1))
        }
    }

    private fun ellipticalFields(version: Int): List<Field> = buildList {
        addAll(times())
        add(u("calories", 2))
        add(u("steps", 4))
        if (version >= 6) add(u("cadence_avg", 2))
        add(u("cadence_max", 2))
        addAll(heartRateFields())
        add(f32("training_effect"))
        add(skip(if (version >= 4) 2 else 1))
        add(skip(1))
        add(u("recovery_hours", 2))
        addAll(heartRateZones())
        if (version >= 6) {
            add(u("total_calories", 2))
            add(skip(4))
            add(f32("anaerobic_effect"))
            add(skip(1))
            add(route())
            add(skip(9))
            add(u("training_load", 2))
            add(skip(1))
            add(u("vitality", 1))
        }
    }

    private fun rowingFields(version: Int): List<Field> = buildList {
        addAll(times())
        add(u("calories", 2))
        addAll(heartRateFields())
        if (version >= 7) {
            add(f32("training_effect"))
            add(skip(2))
            add(u("recovery_hours", 2))
        } else {
            add(skip(if (version > 4) 8 else 7))
        }
        addAll(heartRateZones())
        if (version >= 8) add(skip(5))
        if (version >= 7) add(u("total_calories", 2)) else add(skip(2))
        add(u("strokes", 4))
        add(u("stroke_rate_avg", 4))
        if (version >= 7) {
            add(u("stroke_rate_max", 4))
            add(skip(17))
            add(f32("anaerobic_effect"))
            add(skip(1))
            add(skip(if (version >= 8) 6 else 1))
            add(skip(10))
            add(u("training_load", 2))
            add(skip(1))
            add(u("vitality", 1))
        }
    }

    private fun outdoorCyclingFields(version: Int): List<Field> = buildList {
        add(u("workout_type", 2))
        addAll(times())
        add(skip(4))
        add(u("distance_m", 4))
        add(u("total_calories", 2))
        add(u("calories", 2))
        add(u("pace_max", 4))
        add(u("pace_min", 4))
        if (version >= 5) add(f32("speed_avg"))
        add(f32("speed_max"))
        addAll(heartRateFields())
        add(skip(20))
        add(f32("training_effect"))
        add(skip(1))
        add(f32("anaerobic_effect"))
        add(skip(if (version >= 7) 6 else 1))
        add(u("vo2_max", 1))
        add(skip(2))
        add(u("recovery_hours", 2))
        add(skip(1))
        addAll(heartRateZones())
        if (version >= 6) {
            add(skip(if (version >= 7) 19 else 14))
            add(route())
            add(u("training_load", 2))
            add(skip(15))
            add(u("vitality", 1))
        }
    }

    private fun times(): List<Field> = listOf(
        u("start", 4),
        u("end", 4),
        u("active_seconds", 4),
    )

    private fun heartRateFields(): List<Field> = listOf(
        u("hr_avg", 1),
        u("hr_max", 1),
        u("hr_min", 1),
    )

    private fun heartRateZones(): List<Field> = listOf(
        u("zone_extreme_seconds", 4),
        u("zone_anaerobic_seconds", 4),
        u("zone_aerobic_seconds", 4),
        u("zone_fat_burn_seconds", 4),
        u("zone_warm_up_seconds", 4),
    )

    private fun u(name: String, size: Int) = Field(name, size)
    private fun f32(name: String) = Field(name, 4, float32 = true)
    private fun skip(size: Int) = Field(name = null, size = size)
    private fun route() = Field(name = null, size = 1, route = true)

    private fun Double.positiveOrNull(): Double? = takeIf { it.isFinite() && it > 0.0 }
    private fun Double.positiveIntOrNull(): Int? = positiveOrNull()?.toInt()

    private class Cursor(
        private val bytes: ByteArray,
        start: Int,
        private val end: Int,
    ) {
        private var position = start

        fun skip(count: Int) {
            if (count < 0 || position + count > end) throw WorkoutParseFailure()
            position += count
        }

        fun readUnsigned(size: Int): Long {
            if (size !in 1..4 || position + size > end) throw WorkoutParseFailure()
            var value = 0L
            repeat(size) { index ->
                value = value or ((bytes[position++].toLong() and 0xffL) shl (8 * index))
            }
            return value
        }
    }

    internal class WorkoutParseFailure : Exception()

    private val ROUTE_MARKERS = setOf(0xfcL, 0xfdL, 0xffL)
    private val SPORT_TYPES = mapOf(
        0x01 to "outdoor_running",
        0x02 to "outdoor_walking",
        0x03 to "treadmill_running",
        0x07 to "indoor_cycling",
        0x08 to "freestyle",
        0x0b to "elliptical_trainer",
        0x0d to "rowing",
        0x16 to "workout",
        0x17 to "outdoor_cycling",
    )
    private val WORKOUT_TYPES = mapOf(
        1 to "outdoor_running",
        2 to "walking",
        3 to "hiking",
        4 to "trekking",
        5 to "trail_running",
        6 to "outdoor_cycling",
        7 to "indoor_cycling",
        8 to "freestyle",
        15 to "outdoor_walking",
        16 to "high_interval_training",
        333 to "indoor_walking",
        399 to "indoor_fitness",
    )

    private const val FILE_ID_BYTES = 7
}
