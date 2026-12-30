package com.bettermifitness.sync.health

import com.bettermifitness.sync.data.api.HeartRateSample
import com.bettermifitness.sync.data.api.SleepSession
import com.bettermifitness.sync.data.api.SleepStage
import com.bettermifitness.sync.data.api.SpO2Sample
import com.bettermifitness.sync.data.api.StepsRecord
import com.bettermifitness.sync.data.api.WeightMeasurement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HealthDataNormalizerTest {

    @Test
    fun toEpochSeconds_convertsMillis() {
        val ms = 1_700_000_000_000L
        assertEquals(1_700_000_000L, HealthDataNormalizer.toEpochSeconds(ms))
    }

    @Test
    fun toEpochSeconds_keepsSeconds() {
        val sec = 1_700_000_000L
        assertEquals(sec, HealthDataNormalizer.toEpochSeconds(sec))
    }

    @Test
    fun normalizeHeartRate_filtersInvalidBpmAndTimestamps() {
        val input = listOf(
            HeartRateSample(timestamp = 1_700_000_000L, bpm = 72),
            HeartRateSample(timestamp = 1_700_000_010L, bpm = 0), // invalid
            HeartRateSample(timestamp = 50L, bpm = 80), // too old
            HeartRateSample(timestamp = 1_700_000_020_000L, bpm = 90), // ms
        )
        val out = HealthDataNormalizer.normalizeHeartRate(input)
        assertEquals(2, out.size)
        assertEquals(72, out[0].bpm)
        assertEquals(1_700_000_020L, out[1].timestamp)
        assertEquals(90, out[1].bpm)
    }

    @Test
    fun normalizeSpO2_filtersOutOfRange() {
        val out = HealthDataNormalizer.normalizeSpO2(
            listOf(
                SpO2Sample(1_700_000_000L, 98),
                SpO2Sample(1_700_000_001L, 10), // invalid
            ),
        )
        assertEquals(1, out.size)
        assertEquals(98, out[0].percentage)
    }

    @Test
    fun normalizeWeight_dropsImplausibleCompositionFieldsWithoutDroppingWeight() {
        val normalized = HealthDataNormalizer.normalizeWeight(
            listOf(
                WeightMeasurement(
                    timestamp = 1_700_000_000L,
                    weightKg = 70.0,
                    bodyFatPercent = 21.0,
                    bmi = 23.5,
                    leanBodyMassKg = 52.0,
                    bodyWaterMassKg = 71.0,
                    bodyWaterPercent = 54.0,
                    muscleMassKg = 32.0,
                    musclePercent = 45.0,
                    boneMassKg = 2.8,
                    basalMetabolismKcal = 1_600.0,
                    visceralFat = 61.0,
                    proteinPercent = 18.0,
                    proteinMassKg = 13.0,
                    fatMassKg = 15.0,
                ),
            ),
        )

        assertEquals(1, normalized.size)
        val sample = normalized.single()
        assertEquals(70.0, sample.weightKg)
        assertEquals(21.0, sample.bodyFatPercent)
        assertEquals(23.5, sample.bmi)
        assertEquals(52.0, sample.leanBodyMassKg)
        assertEquals(null, sample.bodyWaterMassKg)
        assertEquals(54.0, sample.bodyWaterPercent)
        assertEquals(32.0, sample.muscleMassKg)
        assertEquals(45.0, sample.musclePercent)
        assertEquals(2.8, sample.boneMassKg)
        assertEquals(1_600.0, sample.basalMetabolismKcal)
        assertEquals(null, sample.visceralFat)
        assertEquals(18.0, sample.proteinPercent)
        assertEquals(13.0, sample.proteinMassKg)
        assertEquals(15.0, sample.fatMassKg)
    }

    @Test
    fun normalizeWeight_cleansEveryCompositionFieldIndependently() {
        val normalized = HealthDataNormalizer.normalizeWeight(
            listOf(
                WeightMeasurement(
                    timestamp = 1_700_000_000L,
                    weightKg = 70.0,
                    bodyFatPercent = 80.0,
                    bmi = 5.0,
                    leanBodyMassKg = 71.0,
                    bodyWaterMassKg = 0.5,
                    bodyWaterPercent = 101.0,
                    muscleMassKg = 71.0,
                    musclePercent = 0.0,
                    boneMassKg = 0.0,
                    basalMetabolismKcal = 10_001.0,
                    visceralFat = 61.0,
                    proteinPercent = 51.0,
                    proteinMassKg = 71.0,
                    fatMassKg = 71.0,
                ),
            ),
        ).single()

        assertEquals(70.0, normalized.weightKg)
        assertEquals(null, normalized.bodyFatPercent)
        assertEquals(null, normalized.bmi)
        assertEquals(null, normalized.leanBodyMassKg)
        assertEquals(null, normalized.bodyWaterMassKg)
        assertEquals(null, normalized.bodyWaterPercent)
        assertEquals(null, normalized.muscleMassKg)
        assertEquals(null, normalized.musclePercent)
        assertEquals(null, normalized.boneMassKg)
        assertEquals(null, normalized.basalMetabolismKcal)
        assertEquals(null, normalized.visceralFat)
        assertEquals(null, normalized.proteinPercent)
        assertEquals(null, normalized.proteinMassKg)
        assertEquals(null, normalized.fatMassKg)
    }

    @Test
    fun normalizeSteps_requiresPositiveCount() {
        val out = HealthDataNormalizer.normalizeSteps(
            listOf(
                StepsRecord(date = "1700000000", steps = 120),
                StepsRecord(date = "1700003600", steps = 0),
            ),
        )
        assertEquals(1, out.size)
        assertEquals(120, out[0].steps)
    }

    @Test
    fun normalizeHeartRate_dedupesSameTimestamp_keepsLast() {
        val t = 1_700_000_000L
        val out = HealthDataNormalizer.normalizeHeartRate(
            listOf(
                HeartRateSample(t, 70),
                HeartRateSample(t, 75),
            ),
        )
        assertEquals(1, out.size)
        assertEquals(75, out[0].bpm)
    }

    @Test
    fun normalizeHeartRate_largeBatch_dedupesSinglePass() {
        val base = 1_700_000_000L
        val input = (0 until 10_000).map { i ->
            HeartRateSample(timestamp = base + (i % 1_000), bpm = 60 + (i % 40))
        }
        val out = HealthDataNormalizer.normalizeHeartRate(input)
        assertEquals(1_000, out.size)
        assertTrue(out.zipWithNext().all { (a, b) -> a.timestamp < b.timestamp })
        // Last writer for timestamp base wins: i=9000 → bpm 60+(9000%40)=60.
        assertEquals(60, out[0].bpm)
    }

    @Test
    fun normalizeSteps_sameHour_keepsHigherCount() {
        val hour = "1700000000"
        val out = HealthDataNormalizer.normalizeSteps(
            listOf(
                StepsRecord(date = hour, steps = 100),
                StepsRecord(date = hour, steps = 450),
                StepsRecord(date = hour, steps = 200),
            ),
        )
        assertEquals(1, out.size)
        assertEquals(450, out[0].steps)
    }

    @Test
    fun normalizeSleep_dropsInvertedRanges() {
        val good = SleepSession(
            startTime = 1_700_000_000L,
            endTime = 1_700_003_600L,
            stages = listOf(
                SleepStage(1_700_000_000L, 1_700_001_800L, 2),
                SleepStage(1_700_001_800L, 1_700_003_600L, 3),
            ),
            avgHrvMs = 40,
            tzIn15Min = 32,
        )
        val bad = SleepSession(startTime = 100L, endTime = 50L)
        val out = HealthDataNormalizer.normalizeSleep(listOf(good, bad))
        assertEquals(1, out.size)
        assertEquals(2, out[0].stages.size)
        assertEquals(40, out[0].avgHrvMs)
        assertEquals(32, out[0].tzIn15Min)
    }

    @Test
    fun normalizeSleep_mergesSameStartFullAndTruncated() {
        val bed = 1_700_000_000L
        val firstWake = 1_700_001_800L
        val fullWake = 1_700_003_600L
        val full = SleepSession(
            startTime = bed,
            endTime = fullWake,
            stages = listOf(
                SleepStage(bed, 1_700_000_900L, 2),
                SleepStage(1_700_000_900L, firstWake, 3),
                SleepStage(firstWake, 1_700_002_700L, 5),
                SleepStage(1_700_002_700L, fullWake, 3),
            ),
            tzIn15Min = 32,
        )
        val truncated = SleepSession(
            startTime = bed,
            endTime = firstWake,
            stages = listOf(
                SleepStage(bed, 1_700_000_900L, 2),
                SleepStage(1_700_000_900L, firstWake, 3),
            ),
            tzIn15Min = 32,
        )
        // Order-independent: truncated-last (the 1.0.3 failure) and full-last.
        for (input in listOf(listOf(full, truncated), listOf(truncated, full))) {
            val out = HealthDataNormalizer.normalizeSleep(input)
            assertEquals(1, out.size)
            assertEquals(fullWake, out[0].endTime)
            assertEquals(4, out[0].stages.size)
            assertEquals(fullWake, out[0].stages.last().endTime)
        }
    }

    @Test
    fun normalizeSleep_trimsOutOfWindowStage_keepsSession() {
        val session = SleepSession(
            startTime = 1_700_000_000L,
            endTime = 1_700_003_600L,
            stages = listOf(
                SleepStage(1_700_000_000L, 1_700_001_800L, 2),
                SleepStage(1_700_001_800L, 1_700_003_600L, 3),
                // Additional sleep past wake_up_time: trimmed, session survives.
                SleepStage(1_700_003_600L, 1_700_004_000L, 3),
            ),
            tzIn15Min = 32,
        )
        val out = HealthDataNormalizer.normalizeSleep(listOf(session))
        assertEquals(1, out.size)
        assertEquals(2, out[0].stages.size)
        assertEquals(1_700_003_600L, out[0].endTime)
    }

    @Test
    fun normalizeSleep_dropsSessionOnlyWhenNoValidStages() {
        val session = SleepSession(
            startTime = 1_700_000_000L,
            endTime = 1_700_003_600L,
            stages = listOf(
                SleepStage(1_700_002_000L, 1_700_001_000L, 2), // inverted
            ),
            tzIn15Min = 32,
        )
        val out = HealthDataNormalizer.normalizeSleep(listOf(session))
        assertTrue(out.isEmpty())
    }

    @Test
    fun sleepRecordVersion_growsWithEndTime() {
        val stages = "1700000000:2,1700000900:3"
        val truncated = HealthRecordIds.counterVersion(1_700_001_800L, stages, 32)
        val full = HealthRecordIds.counterVersion(1_700_003_600L, stages, 32)
        assertTrue(full > truncated)
        // Identical re-sync stays identical (no write churn).
        assertEquals(full, HealthRecordIds.counterVersion(1_700_003_600L, stages, 32))
    }

    @Test
    fun normalizeHrv_filtersAndDedupes() {
        val out = HealthDataNormalizer.normalizeHrv(
            listOf(
                com.bettermifitness.sync.data.api.HrvSample(1_700_003_600L, 42.0),
                com.bettermifitness.sync.data.api.HrvSample(1_700_003_600L, 48.0), // same second, last wins
                com.bettermifitness.sync.data.api.HrvSample(1_700_003_600L, 0.0), // invalid
                com.bettermifitness.sync.data.api.HrvSample(100L, 30.0), // implausible time
            ),
        )
        assertEquals(1, out.size)
        assertEquals(48.0, out[0].hrvMs)
    }

    @Test
    fun miSleepStageCodes_matchMiPayloadAggregates() {
        assertEquals(HealthDataNormalizer.MiSleepStageKind.DEEP, HealthDataNormalizer.miSleepStageKind(2))
        assertEquals(HealthDataNormalizer.MiSleepStageKind.LIGHT, HealthDataNormalizer.miSleepStageKind(3))
        assertEquals(HealthDataNormalizer.MiSleepStageKind.REM, HealthDataNormalizer.miSleepStageKind(4))
        assertEquals(HealthDataNormalizer.MiSleepStageKind.AWAKE, HealthDataNormalizer.miSleepStageKind(5))
        assertEquals(HealthDataNormalizer.MiSleepStageKind.AWAKE, HealthDataNormalizer.miSleepStageKind(1))
        assertEquals(HealthDataNormalizer.MiSleepStageKind.UNKNOWN, HealthDataNormalizer.miSleepStageKind(99))
        assertEquals("deep", HealthDataNormalizer.miSleepStageLabel(2))
        assertEquals("light", HealthDataNormalizer.miSleepStageLabel(3))
    }

    @Test
    fun normalizeRoute_filtersAndDedupes() {
        val start = 1_700_000_000L
        val end = 1_700_003_600L
        val pts = listOf(
            com.bettermifitness.sync.data.api.WorkoutRoutePoint(start + 10, -6.4, 106.75),
            // same second: sorted then distinctBy keeps first
            com.bettermifitness.sync.data.api.WorkoutRoutePoint(start + 10, -6.41, 106.76),
            com.bettermifitness.sync.data.api.WorkoutRoutePoint(start + 20, 0.0, 0.0), // null island
            com.bettermifitness.sync.data.api.WorkoutRoutePoint(start + 30, 91.0, 106.0), // invalid lat
            com.bettermifitness.sync.data.api.WorkoutRoutePoint(start + 40, -6.42, 106.77),
        )
        val out = HealthDataNormalizer.normalizeRoute(pts, start, end)
        assertEquals(2, out.size)
        assertEquals(start + 10, out[0].timeSec)
        assertEquals(start + 40, out[1].timeSec)
    }

    @Test
    fun normalizeSleep_clipsOverlappingStages() {
        // Two reports of the same night segment at different boundaries,
        // plus a synthetic awake stage overlapping the last stage.
        // Health Connect rejects overlapping stages (issue #52).
        val bed = 1_700_000_000L
        val wake = 1_700_003_600L
        val session = SleepSession(
            startTime = bed,
            endTime = wake,
            stages = listOf(
                SleepStage(bed, 1_700_002_000L, 2),
                SleepStage(1_700_001_000L, wake, 3),
                SleepStage(1_700_003_000L, wake, 5),
            ),
            tzIn15Min = 32,
        )
        val out = HealthDataNormalizer.normalizeSleep(listOf(session))
        assertEquals(1, out.size)
        assertEquals(2, out[0].stages.size)
        assertEquals(bed, out[0].stages[0].startTime)
        assertEquals(1_700_002_000L, out[0].stages[0].endTime)
        assertEquals(1_700_002_000L, out[0].stages[1].startTime)
        assertEquals(wake, out[0].stages[1].endTime)
    }

    @Test
    fun normalizeSleep_clipsStageEscapingSessionBounds() {
        val bed = 1_700_000_000L
        val wake = 1_700_003_600L
        val session = SleepSession(
            startTime = bed,
            endTime = wake,
            stages = listOf(
                SleepStage(bed - 600, 1_700_001_800L, 2),
                SleepStage(1_700_001_800L, wake + 600, 3),
            ),
            tzIn15Min = 32,
        )
        val out = HealthDataNormalizer.normalizeSleep(listOf(session))
        assertEquals(1, out.size)
        assertEquals(2, out[0].stages.size)
        assertEquals(bed, out[0].stages[0].startTime)
        assertEquals(wake, out[0].stages[1].endTime)
    }

    @Test
    fun normalizeSleep_keepsOvernightAndDaytimeNapSameDay() {
        val dayStart = 1_700_000_000L
        // Reversed input: output order must come from sorting, not input.
        val out = HealthDataNormalizer.normalizeSleep(
            listOf(daytimeNap(dayStart), overnightSleep(dayStart)),
        )

        assertEquals(2, out.size)
        assertEquals(
            listOf(dayStart + 2_100, dayStart + 46_080),
            out.map { it.startTime },
        )
        assertEquals(
            listOf(dayStart + 27_360, dayStart + 48_660),
            out.map { it.endTime },
        )
        assertEquals(4, out[0].stages.size)
        // The nap's synthesized unknown stage survives, clipped to nap bounds.
        assertEquals(
            listOf(SleepStage(dayStart + 46_080, dayStart + 48_660, 0)),
            out[1].stages,
        )
        assertEquals(32, out[1].tzIn15Min)
    }

    @Test
    fun normalizeSleep_dropsStagelessSession_keepsOvernight() {
        val dayStart = 1_700_000_000L
        // Normalization contract is unchanged by issue #140: a session with
        // truly empty stages still drops here. Synthesizing the unknown
        // stage for a stageless nap is the parser's job, not this layer's.
        val stagelessNap = daytimeNap(dayStart).copy(stages = emptyList())
        val out = HealthDataNormalizer.normalizeSleep(
            listOf(overnightSleep(dayStart), stagelessNap),
        )

        assertEquals(1, out.size)
        assertEquals(dayStart + 2_100, out.single().startTime)
    }

    // Issue #140 reporter day, offsets from local midnight:
    // overnight 00:35-07:36 with stages, daytime nap 12:48-13:31 stageless
    // on the band, so the parser synthesizes one unknown stage (code 0).
    private fun overnightSleep(dayStart: Long) = SleepSession(
        startTime = dayStart + 2_100,
        endTime = dayStart + 27_360,
        inBedStart = dayStart + 2_100,
        inBedEnd = dayStart + 27_360,
        stages = listOf(
            SleepStage(dayStart + 2_100, dayStart + 7_200, 3),
            SleepStage(dayStart + 7_200, dayStart + 14_400, 2),
            SleepStage(dayStart + 14_400, dayStart + 21_600, 4),
            SleepStage(dayStart + 21_600, dayStart + 27_360, 3),
        ),
        tzIn15Min = 32,
    )

    private fun daytimeNap(dayStart: Long) = SleepSession(
        startTime = dayStart + 46_080,
        endTime = dayStart + 48_660,
        inBedStart = dayStart + 46_080,
        inBedEnd = dayStart + 48_660,
        stages = listOf(SleepStage(dayStart + 46_080, dayStart + 48_660, 0)),
        tzIn15Min = 32,
    )
}
