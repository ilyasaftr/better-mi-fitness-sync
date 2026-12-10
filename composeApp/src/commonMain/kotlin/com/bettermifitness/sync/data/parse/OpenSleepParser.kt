package com.bettermifitness.sync.data.parse

import com.bettermifitness.sync.data.api.SleepSession
import com.bettermifitness.sync.data.api.SleepStage
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * HealthKit-open sleep rows (`com.xiaomi.sleep.health`, issue #52),
 * split from [MiFitnessParsers] to keep both classes focused.
 */
internal object OpenSleepParser {

    /**
     * Append inferred awake time ending at [wakeUp], keeping only the
     * parts of the interval that no reported stage covers, so inferred
     * awake never displaces reported stages in overlap clipping.
     */
    fun appendInferredAwake(
        stages: MutableList<SleepStage>,
        wakeUp: Long,
        awakeDurationMinutes: Long,
    ) {
        var cursor = wakeUp - (awakeDurationMinutes * 60)
        for (stage in stages.sortedBy { it.startTime }) {
            if (stage.endTime <= cursor) continue
            if (stage.startTime >= wakeUp) break
            if (stage.startTime > cursor) {
                stages.add(SleepStage(cursor, minOf(stage.startTime, wakeUp), stage = 5))
            }
            cursor = maxOf(cursor, stage.endTime)
            if (cursor >= wakeUp) break
        }
        if (cursor < wakeUp) {
            stages.add(SleepStage(cursor, wakeUp, stage = 5))
        }
    }

    /** Kept session with HRV metadata filled from a discarded duplicate. */
    fun mergeHrv(
        kept: MiFitnessParsers.ParsedSleep,
        duplicate: MiFitnessParsers.ParsedSleep,
    ): MiFitnessParsers.ParsedSleep =
        if (kept.session.avgHrvMs == null && duplicate.session.avgHrvMs != null) {
            MiFitnessParsers.ParsedSleep(
                session = kept.session.copy(
                    avgHrvMs = duplicate.session.avgHrvMs,
                    // Preserve the duplicate's HRV timestamp identity: without
                    // an explicit analysis time, fall back to the duplicate's
                    // end time (not the kept session's), so the sample keeps
                    // the ID it would have had from the legacy report alone.
                    hrvAnalysisTimeSec = duplicate.session.hrvAnalysisTimeSec
                        ?.takeIf { it > 0 }
                        ?: duplicate.session.endTime.takeIf { it > 0 },
                ),
                phone = kept.phone,
                rich = kept.rich,
            )
        } else {
            kept
        }


    /**
     * HealthKit-open sleep row (`com.xiaomi.sleep.health`, issue #52).
     * Mirrors `DailyDataItemExtKt.toSleepItem` in the official app: summary
     * fields arrive as `value[]`/`dataPointValues[]` entries keyed by
     * `fieldName` (`bedtime`/`wakeup_time`/`bed_timestamp`/
     * `out_bed_timestamp` in milliseconds, durations in minutes), and
     * stages nest in `subData.*.dataPoints[]` as `sleep_state` points with
     * millisecond start/end. A flat summary object with the same field
     * names is also accepted.
     */
    fun parse(
        root: JsonObject,
        entry: RawFitnessEntry,
    ): MiFitnessParsers.ParsedSleep? {
        return try {
            val fields = openFieldValues(root)
            fun epoch(name: String): Long? =
                fields[name]?.let { if (it > MiFitnessParsers.MAX_EPOCH_SECONDS) it / 1000 else it }
            val bedtime = epoch("bedtime")
                ?: with(MiFitnessParsers) { root.epochField("bedtime") } ?: return null
            val wakeUp = epoch("wakeup_time") ?: epoch("wake_up_time")
                ?: with(MiFitnessParsers) { root.epochField("wakeup_time", "wake_up_time") }
                ?: return null
            if (bedtime <= 0 || wakeUp <= bedtime) return null

            // Clip stages to the session before ranking/dedupe: stages wholly
            // outside the bounds must not make this session outrank a valid
            // duplicate, only to be dropped later in normalization.
            val rawStages = openSleepStages(root)
                .mapNotNull { stage ->
                    val start = maxOf(stage.startTime, bedtime)
                    val end = minOf(stage.endTime, wakeUp)
                    if (end > start) SleepStage(start, end, stage.stage) else null
                }
                .sortedBy { it.startTime }
            val stages = MiFitnessParsers.fillAwakeGaps(rawStages).ifEmpty {
                // No stage detail: one unknown stage spanning the session
                // keeps the night instead of dropping it in normalization.
                mutableListOf(SleepStage(bedtime, wakeUp, stage = 0))
            }
            val stageDuration = listOf(
                "sleep_deep_duration",
                "sleep_light_duration",
                "sleep_rem_duration",
            ).sumOf { fields[it] ?: with(MiFitnessParsers) { root.longField(it) } ?: 0L }
            MiFitnessParsers.ParsedSleep(
                session = SleepSession(
                    startTime = bedtime,
                    endTime = wakeUp,
                    inBedStart = epoch("bed_timestamp") ?: with(MiFitnessParsers) { root.epochField("bed_timestamp") } ?: bedtime,
                    inBedEnd = epoch("out_bed_timestamp") ?: with(MiFitnessParsers) { root.epochField("out_bed_timestamp") } ?: wakeUp,
                    stages = stages,
                    tzIn15Min = with(MiFitnessParsers) { root.miTimezoneOrNull() },
                ),
                phone = with(MiFitnessParsers) { entry.isPhoneStream() },
                rich = stageDuration > 0 || rawStages.any { it.stage in 2..4 },
            )
        } catch (_: Exception) {
            null
        }
    }

    /** `fieldName` → numeric value from an open-platform `value[]` list. */
    private fun openFieldValues(root: JsonObject): Map<String, Long> {
        val values = (root["value"] ?: root["dataPointValues"])
            ?.let { try { it.jsonArray } catch (_: Exception) { null } }
            ?: return emptyMap()
        return values.mapNotNull { item ->
            val obj = try { item.jsonObject } catch (_: Exception) { null }
                ?: return@mapNotNull null
            val name = obj["fieldName"]?.jsonPrimitive?.content
                ?: return@mapNotNull null
            val value = with(MiFitnessParsers) {
                obj.longField("longValue")
                    ?: obj.longField("integerValue")
                    ?: obj.doubleField("floatValue")?.toLong()
            }
                ?: return@mapNotNull null
            name to value
        }.toMap()
    }

    /** Stage points from open-platform `subData.*.dataPoints[]`. */
    private fun openSleepStages(root: JsonObject): List<SleepStage> {
        val subData = root["subData"]
            ?.let { try { it.jsonObject } catch (_: Exception) { null } }
            ?: return emptyList()
        val stages = mutableListOf<SleepStage>()
        for (dataSet in subData.values) {
            val points = try {
                dataSet.jsonObject["dataPoints"]?.jsonArray
            } catch (_: Exception) {
                null
            } ?: continue
            for (point in points) {
                val obj = try { point.jsonObject } catch (_: Exception) { null }
                    ?: continue
                val start = with(MiFitnessParsers) {
                    obj.epochField("startTime", "start_time")
                } ?: continue
                val end = with(MiFitnessParsers) {
                    obj.epochField("endTime", "end_time")
                } ?: continue
                val state = openFieldValues(obj)["sleep_state"]?.toInt()
                    ?: with(MiFitnessParsers) {
                        obj.intField("sleep_state") ?: obj.intField("state")
                    }
                    ?: continue
                if (end > start) stages.add(SleepStage(start, end, state))
            }
        }
        return stages
    }
}
