package com.bettermifitness.sync.data.parse

import com.bettermifitness.sync.data.api.SleepStage
import com.bettermifitness.sync.data.api.SportRecordEntry
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private fun assertNear(expected: Double, actual: Double, tol: Double = 0.01) {
    assertTrue(abs(expected - actual) <= tol, "expected $expected but was $actual")
}

class MiFitnessParsersTest {

    @Test
    fun parseBloodPressure_fromApkFieldNames() {
        val raw = listOf(
            RawFitnessEntry(
                key = "blood_pressure",
                time = 1_700_000_000L,
                value = """{"time":1700000000,"systolic_pressure":120,"diastolic_pressure":80,"pulse":70}""",
            ),
        )
        val samples = MiFitnessParsers.parseBloodPressureSamples(raw)
        assertEquals(1, samples.size)
        assertEquals(120, samples[0].systolicMmhg)
        assertEquals(80, samples[0].diastolicMmhg)
        assertEquals(70, samples[0].pulseBpm)
    }

    @Test
    fun parseTemperature_bodyAndSkin() {
        val raw = listOf(
            RawFitnessEntry(
                time = 1_700_000_000L,
                value = """{"time":1700000000,"body_temperature":36.5,"skin_temperature":33.2}""",
            ),
        )
        val samples = MiFitnessParsers.parseTemperatureSamples(raw)
        assertEquals(1, samples.size)
        assertEquals(36.5, samples[0].bodyCelsius)
        assertEquals(33.2, samples[0].skinCelsius)
    }

    @Test
    fun parseVo2Max_fromApkField() {
        val raw = listOf(
            RawFitnessEntry(
                time = 1_700_000_000L,
                value = """{"time":1700000000,"vo2_max":48,"vo2_max_level":3}""",
            ),
        )
        val samples = MiFitnessParsers.parseVo2MaxSamples(raw)
        assertEquals(1, samples.size)
        assertEquals(48.0, samples[0].mlPerKgMin)
    }

    @Test
    fun parseHeartRateSamples_readsTimeAndBpm() {
        val entries = listOf(
            RawFitnessEntry(
                time = 1_700_000_000L,
                value = """{"time":1700000010,"bpm":72}""",
            ),
            RawFitnessEntry(
                time = 1_700_000_020L,
                value = """{"bpm":"bad"}""", // invalid
            ),
        )
        val samples = MiFitnessParsers.parseHeartRateSamples(entries)
        assertEquals(1, samples.size)
        assertEquals(1_700_000_010L, samples[0].timestamp)
        assertEquals(72, samples[0].bpm)
    }

    @Test
    fun parseRestingHeartRateSamples_usesDateTimeField() {
        val entries = listOf(
            RawFitnessEntry(
                time = 1L,
                value = """{"date_time":1700000000,"bpm":55}""",
            ),
        )
        val samples = MiFitnessParsers.parseRestingHeartRateSamples(entries)
        assertEquals(1, samples.size)
        assertEquals(1_700_000_000L, samples[0].timestamp)
        assertEquals(55, samples[0].bpm)
    }

    @Test
    fun parseSpO2Samples_readsPercentage() {
        val entries = listOf(
            RawFitnessEntry(value = """{"time":1700000000,"spo2":98}"""),
            RawFitnessEntry(value = """{"time":1700000001}"""),
        )
        val samples = MiFitnessParsers.parseSpO2Samples(entries)
        assertEquals(1, samples.size)
        assertEquals(98, samples[0].percentage)
    }

    @Test
    fun parseSpO2Samples_readsLegacySingleSpo2Payload() {
        val entries = listOf(
            RawFitnessEntry(
                key = "single_spo2",
                time = 1_700_000_100L,
                value = """{"spo2":98,"time":1700000000}""",
            ),
        )
        val samples = MiFitnessParsers.parseSpO2Samples(entries)
        assertEquals(1, samples.size)
        assertEquals(98, samples[0].percentage)
        assertEquals(1_700_000_000L, samples[0].timestamp)
    }

    @Test
    fun parseSpO2Samples_prefersTimeForReportPayload() {
        val entries = listOf(
            RawFitnessEntry(
                key = "single_spo2",
                time = 1_700_000_100L,
                value = """{"date_time":1700000000,"time":1700000010,"spo2":97,"timezone":28}""",
            ),
        )
        val samples = MiFitnessParsers.parseSpO2Samples(entries)
        assertEquals(1, samples.size)
        assertEquals(1_700_000_010L, samples[0].timestamp)
        assertEquals(97, samples[0].percentage)
        assertEquals(28, samples[0].tzIn15Min)
    }

    @Test
    fun parseSpO2Samples_fallsBackToDateTimeWhenTimeMissing() {
        val entries = listOf(
            RawFitnessEntry(
                key = "single_spo2",
                time = 1_700_000_100L,
                value = """{"date_time":1700000000,"spo2":96,"timezone":28}""",
            ),
        )
        val samples = MiFitnessParsers.parseSpO2Samples(entries)
        assertEquals(1, samples.size)
        assertEquals(1_700_000_000L, samples[0].timestamp)
        assertEquals(96, samples[0].percentage)
        assertEquals(28, samples[0].tzIn15Min)
    }

    @Test
    fun parseWeightMeasurements_readsCompositionAndSeparatesMusclePercentFromMass() {
        val timestamp = 1_700_000_000L
        val samples = MiFitnessParsers.parseWeightMeasurements(
            listOf(
                RawFitnessEntry(
                    key = "weight",
                    time = timestamp,
                    value = """
                        {
                          "weight": 70.2,
                          "body_fat_rate": 21.5,
                          "bmi": 23.1,
                          "fat_free_body": 55.1,
                          "body_moisture_mass": 38.4,
                          "moisture_rate": 54.7,
                          "muscle_mass": 32.8,
                          "muscle_rate": 46.7,
                          "bone_mass": 2.9,
                          "basal_metabolism": 1580,
                          "visceral_fat": 7,
                          "protein_rate": 18.2,
                          "protein_mass": 12.8,
                          "fat_mass": 15.1
                        }
                    """.trimIndent(),
                ),
            ),
        )

        assertEquals(1, samples.size)
        val sample = samples.single()
        assertEquals(21.5, sample.bodyFatPercent)
        assertEquals(23.1, sample.bmi)
        assertEquals(55.1, sample.leanBodyMassKg)
        assertEquals(38.4, sample.bodyWaterMassKg)
        assertEquals(54.7, sample.bodyWaterPercent)
        assertEquals(32.8, sample.muscleMassKg)
        assertEquals(46.7, sample.musclePercent)
        assertEquals(2.9, sample.boneMassKg)
        assertEquals(1580.0, sample.basalMetabolismKcal)
        assertEquals(7.0, sample.visceralFat)
        assertEquals(18.2, sample.proteinPercent)
        assertEquals(12.8, sample.proteinMassKg)
        assertEquals(15.1, sample.fatMassKg)
    }

    @Test
    fun parseWeightMeasurements_ignoresMalformedCompanionFields() {
        val samples = MiFitnessParsers.parseWeightMeasurements(
            listOf(
                RawFitnessEntry(
                    time = 1_700_000_000L,
                    value = """{"weight":68.4,"body_fat_rate":"invalid","muscle_mass":{}}""",
                ),
            ),
        )

        assertEquals(1, samples.size)
        assertEquals(68.4, samples.single().weightKg)
        assertEquals(null, samples.single().bodyFatPercent)
        assertEquals(null, samples.single().muscleMassKg)
    }

    @Test
    fun parseHourlySteps_bucketsByQuarterHour() {
        // Floor to 15-minute interval start.
        val t1 = 1_700_000_100L
        val t2 = 1_700_000_200L
        val t3 = 1_700_003_700L
        val hour1 = (t1 / 900L) * 900L
        val hour2 = (t3 / 900L) * 900L
        val entries = listOf(
            RawFitnessEntry(value = """{"time":$t1,"steps":10}"""),
            RawFitnessEntry(value = """{"time":$t2,"steps":5}"""),
            RawFitnessEntry(value = """{"time":$t3,"steps":20}"""),
        )
        val records = MiFitnessParsers.parseHourlySteps(entries)
        assertEquals(2, records.size)
        val byHour = records.associate { it.date to it.steps }
        assertEquals(15, byHour[hour1.toString()])
        assertEquals(20, byHour[hour2.toString()])
    }

    @Test
    fun fillAwakeGaps_insertsStage5ForGapsAtLeast60s() {
        val raw = listOf(
            SleepStage(1_000L, 1_100L, 2),
            SleepStage(1_200L, 1_300L, 3), // 100s gap → awake
        )
        val stages = MiFitnessParsers.fillAwakeGaps(raw)
        assertEquals(3, stages.size)
        assertEquals(5, stages[1].stage)
        assertEquals(1_100L, stages[1].startTime)
        assertEquals(1_200L, stages[1].endTime)
    }

    @Test
    fun parseHourlyDistanceFromSteps_sumsMeters() {
        val entries = listOf(
            RawFitnessEntry(value = """{"time":1700000100,"steps":10,"distance":5.5}"""),
            RawFitnessEntry(value = """{"time":1700000200,"steps":5,"distance":2.5}"""),
        )
        val samples = MiFitnessParsers.parseHourlyDistanceFromSteps(entries)
        assertEquals(1, samples.size)
        assertNear(8.0, samples[0].meters)
    }

    @Test
    fun parseHourlyActiveCalories_bucketsKcal() {
        val t = 1_700_000_100L
        val hour = (t / 900L) * 900L
        val samples = MiFitnessParsers.parseHourlyActiveCalories(
            listOf(RawFitnessEntry(value = """{"time":$t,"calories":12.5}""")),
        )
        assertEquals(1, samples.size)
        assertEquals(hour, samples[0].startTime)
        assertNear(12.5, samples[0].kilocalories)
    }

    // Issue #62: CN HyperOS mirrors wearable minutes under a phone sid
    // (`hlth.gen_*`); summing every sid inflated steps/distance ~2x.
    @Test
    fun parseHourlySteps_phoneMirrorSidDoesNotDoubleCount() {
        val t1 = 1_700_000_100L
        val t2 = 1_700_000_160L
        val t3 = 1_700_000_220L
        val entries = listOf(
            // Wearable minutes.
            RawFitnessEntry(sid = "913980351", value = """{"time":$t1,"steps":10,"distance":7.0}"""),
            RawFitnessEntry(sid = "913980351", value = """{"time":$t2,"steps":5,"distance":3.5}"""),
            // Phone mirror of the same minutes (slightly different values).
            RawFitnessEntry(sid = "hlth.gen_abc", value = """{"time":$t1,"steps":11,"distance":7.7}"""),
            RawFitnessEntry(sid = "hlth.gen_abc", value = """{"time":$t2,"steps":6,"distance":4.2}"""),
            // Phone-only minute fills the gap the wearable missed.
            RawFitnessEntry(sid = "hlth.gen_abc", value = """{"time":$t3,"steps":4,"distance":2.8}"""),
        )
        val records = MiFitnessParsers.parseHourlySteps(entries)
        assertEquals(1, records.size)
        assertEquals(19, records[0].steps) // 10 + 5 wearable, + 4 phone-only; not 36

        val distance = MiFitnessParsers.parseHourlyDistanceFromSteps(entries)
        assertEquals(1, distance.size)
        assertNear(13.3, distance[0].meters) // 7.0 + 3.5 + 2.8
    }

    @Test
    fun parseHourlySteps_phoneOnlyStreamIsKept() {
        val t = 1_700_000_100L
        val records = MiFitnessParsers.parseHourlySteps(
            listOf(
                RawFitnessEntry(sid = "hlth.gen_abc", value = """{"time":$t,"steps":42}"""),
            ),
        )
        assertEquals(1, records.size)
        assertEquals(42, records[0].steps)
    }

    @Test
    fun parseHourlySteps_twoWearablesSameMinuteTakeMaxNotSum() {
        val t = 1_700_000_100L
        val records = MiFitnessParsers.parseHourlySteps(
            listOf(
                RawFitnessEntry(sid = "913980351", value = """{"time":$t,"steps":10}"""),
                RawFitnessEntry(sid = "913980352", value = """{"time":$t,"steps":12}"""),
            ),
        )
        assertEquals(1, records.size)
        assertEquals(12, records[0].steps)
    }

    @Test
    fun parseHourlyActiveCalories_phoneMirrorSidDoesNotDoubleCount() {
        val t = 1_700_000_100L
        val samples = MiFitnessParsers.parseHourlyActiveCalories(
            listOf(
                RawFitnessEntry(sid = "913980351", value = """{"time":$t,"calories":12.5}"""),
                RawFitnessEntry(sid = "hlth.gen_abc", value = """{"time":$t,"calories":13.0}"""),
            ),
        )
        assertEquals(1, samples.size)
        assertNear(12.5, samples[0].kilocalories)
    }

    @Test
    fun parseWeightMeasurements_readsBodyFat() {
        val m = MiFitnessParsers.parseWeightMeasurements(
            listOf(
                RawFitnessEntry(
                    time = 1_700_000_000L,
                    value = """{"weight":70.5,"body_fat_rate":18.2,"bone_mass":3.1}""",
                ),
            ),
        )
        assertEquals(1, m.size)
        assertNear(70.5, m[0].weightKg)
        assertNear(18.2, m[0].bodyFatPercent!!)
    }

    @Test
    fun parseWorkout_fromSportPayload() {
        val w = MiFitnessParsers.parseWorkout(
            SportRecordEntry(
                key = "outdoor_running",
                category = "running",
                time = 1_700_000_000L,
                value = """{"start_time":1700000000,"end_time":1700003600,"duration":3600,"distance":5000,"calories":320,"avg_hrm":145}""",
            ),
        )
        assertNotNull(w)
        assertEquals("running", w.activityType)
        assertNear(5000.0, w.distanceMeters!!, tol = 0.1)
        assertEquals(145, w.avgHeartRateBpm)
        // no version/did → no FDS GPS keys
        assertEquals(null, w.gpsDeviceSid)
    }

    @Test
    fun parseWorkout_extractsFdsGpsKeysWhenVersionPositive() {
        val w = MiFitnessParsers.parseWorkout(
            SportRecordEntry(
                key = "outdoor_running",
                category = "running",
                time = 1_784_453_950L,
                value = """
                    {
                      "start_time":1784453950,"end_time":1784457222,"duration":3272,
                      "distance":5210,"calories":1000,"avg_hrm":150,"max_hrm":178,"min_hrm":125,
                      "avg_pace":673,"max_pace":483,"min_pace":2238,"avg_cadence":133,"max_cadence":168,
                      "max_speed":7.45,"avg_stride":65,"steps":8261,
                      "hrm_warm_up_duration":0,"hrm_fat_burning_duration":80,
                      "hrm_aerobic_duration":2274,"hrm_anaerobic_duration":1206,"hrm_extreme_duration":5,
                      "version":9,"proto_type":22,"timezone":28,"did":"xiaomiwear_app","time":1784453950
                    }
                """.trimIndent(),
            ),
        )
        assertNotNull(w)
        assertEquals("xiaomiwear_app", w.gpsDeviceSid)
        assertEquals(1_784_453_950L, w.gpsTimestampSec)
        assertEquals(28, w.gpsTzIn15Min)
        assertEquals(22, w.gpsProtoType)
        assertEquals(150, w.avgHeartRateBpm)
        assertEquals(178, w.maxHeartRateBpm)
        assertEquals(125, w.minHeartRateBpm)
        assertEquals(673.0, w.avgPaceSecPerKm)
        assertEquals(133.0, w.avgCadenceSpm)
        assertEquals(8261, w.totalSteps)
        assertEquals(2274, w.hrZoneAerobicSec)
        assertEquals(28 * 15 * 60, w.zoneOffsetSeconds())
    }

    @Test
    fun parseWorkout_indoorUsesRecordSidAsDeviceId() {
        val w = MiFitnessParsers.parseWorkout(
            SportRecordEntry(
                key = "strength_training",
                time = 1_794_838_080L,
                value = """
                    {"start_time":1794838080,"end_time":1794840000,"duration":1920,"calories":150,
                     "avg_hrm":110,"version":3,"proto_type":8,"timezone":28,"time":1794838080}
                """.trimIndent(),
                sid = "2100177391",
            ),
        )
        assertNotNull(w)
        assertEquals("2100177391", w.gpsDeviceSid)
    }

    @Test
    fun parseWorkout_phoneMirrorSidIsNotADeviceId() {
        val w = MiFitnessParsers.parseWorkout(
            SportRecordEntry(
                key = "strength_training",
                time = 1_794_838_080L,
                value = """
                    {"start_time":1794838080,"end_time":1794840000,"duration":1920,"calories":150,
                     "avg_hrm":110,"version":3,"proto_type":8,"timezone":28,"time":1794838080}
                """.trimIndent(),
                sid = "hlth.gen_127924928775997",
            ),
        )
        assertNotNull(w)
        assertEquals(null, w.gpsDeviceSid)
    }

    @Test
    fun parseSleepSession_buildsSessionWithStages() {
        val entry = RawFitnessEntry(
            key = "sleep",
            time = 1_700_003_600L,
            value = """
                {
                  "total_duration": 600,
                  "sleep_score": 76,
                  "segment_details": [
                    {
                      "bedtime": 1700000000,
                      "wake_up_time": 1700036000,
                      "bed_timestamp": 1699999900,
                      "out_bed_timestamp": 1700036100,
                      "sleep_awake_duration": 0,
                      "timezone": 32,
                      "items": [
                        {"start_time": 1700000000, "end_time": 1700018000, "state": 2},
                        {"start_time": 1700018000, "end_time": 1700036000, "state": 3}
                      ]
                    }
                  ]
                }
            """.trimIndent(),
        )
        val session = MiFitnessParsers.parseSleepSession(entry)
        assertNotNull(session)
        assertEquals(1_700_000_000L, session.startTime)
        assertEquals(1_700_036_000L, session.endTime)
        assertEquals(2, session.stages.size)
        assertTrue(session.stages.all { it.stage in 2..3 })
        assertEquals(null, session.avgHrvMs)
        assertEquals(32, session.tzIn15Min)
    }

    @Test
    fun parseSleepSession_inferredAwakeDoesNotDisplaceReportedStages() {
        // Contiguous reported stages ending at wake-up plus a positive
        // sleep_awake_duration: inferred awake must not overwrite REM.
        val entry = RawFitnessEntry(
            key = "sleep",
            time = 1_700_036_000L,
            value = """
                {
                  "segment_details": [
                    {
                      "bedtime": 1700000000,
                      "wake_up_time": 1700036000,
                      "sleep_awake_duration": 30,
                      "items": [
                        {"start_time": 1700032400, "end_time": 1700034800, "state": 3},
                        {"start_time": 1700034800, "end_time": 1700036000, "state": 4}
                      ]
                    }
                  ]
                }
            """.trimIndent(),
        )
        val session = MiFitnessParsers.parseSleepSession(entry)
        assertNotNull(session)
        assertTrue(session.stages.none { it.stage == 5 })
        assertTrue(session.stages.any { it.stage == 4 && it.endTime == 1_700_036_000L })
    }

    @Test
    fun parseSleepSession_withHrv_populatesOvernightFields() {
        val entry = RawFitnessEntry(
            key = "sleep",
            time = 1_700_003_600L,
            value = """
                {
                  "total_duration": 600,
                  "segment_details": [
                    {
                      "bedtime": 1700000000,
                      "wake_up_time": 1700036000,
                      "avg_hrv": 42,
                      "min_hrv": 28,
                      "max_hrv": 65,
                      "hrv_analysis_timestamp": 1700035000,
                      "items": [
                        {"start_time": 1700000000, "end_time": 1700036000, "state": 2}
                      ]
                    }
                  ]
                }
            """.trimIndent(),
        )
        val session = MiFitnessParsers.parseSleepSession(entry)
        assertNotNull(session)
        assertEquals(42, session.avgHrvMs)
        assertEquals(28, session.minHrvMs)
        assertEquals(65, session.maxHrvMs)
        assertEquals(1_700_035_000L, session.hrvAnalysisTimeSec)

        val hrv = MiFitnessParsers.hrvSamplesFromSessions(listOf(session))
        assertEquals(1, hrv.size)
        assertEquals(1_700_035_000L, hrv[0].timestamp)
        assertEquals(42.0, hrv[0].hrvMs)
    }

    @Test
    fun parseHrvSamples_withoutAvgHrv_isEmpty() {
        val entry = RawFitnessEntry(
            key = "sleep",
            time = 1_700_003_600L,
            value = """
                {
                  "total_duration": 600,
                  "segment_details": [
                    {
                      "bedtime": 1700000000,
                      "wake_up_time": 1700036000,
                      "items": []
                    }
                  ]
                }
            """.trimIndent(),
        )
        val samples = MiFitnessParsers.parseHrvSamples(listOf(entry))
        assertTrue(samples.isEmpty())
    }

    @Test
    fun parseHrvSamples_fallsBackToWakeTimeWhenAnalysisMissing() {
        val entry = RawFitnessEntry(
            key = "sleep",
            time = 1_700_003_600L,
            value = """
                {
                  "total_duration": 600,
                  "segment_details": [
                    {
                      "bedtime": 1700000000,
                      "wake_up_time": 1700036000,
                      "avg_hrv": 55,
                      "items": []
                    }
                  ]
                }
            """.trimIndent(),
        )
        val samples = MiFitnessParsers.parseHrvSamples(listOf(entry))
        assertEquals(1, samples.size)
        assertEquals(1_700_036_000L, samples[0].timestamp)
        assertEquals(55.0, samples[0].hrvMs)
    }

    @Test
    fun parseHrvSamples_rejectsImplausibleValues() {
        val entry = RawFitnessEntry(
            key = "sleep",
            time = 1_700_003_600L,
            value = """
                {
                  "total_duration": 600,
                  "segment_details": [
                    {
                      "bedtime": 1700000000,
                      "wake_up_time": 1700036000,
                      "avg_hrv": 999,
                      "items": []
                    }
                  ]
                }
            """.trimIndent(),
        )
        assertTrue(MiFitnessParsers.parseHrvSamples(listOf(entry)).isEmpty())
    }

    @Test
    fun parseSleepSession_missingTimezone_isNull() {
        val entry = RawFitnessEntry(
            key = "sleep",
            time = 1_700_003_600L,
            value = """
                {
                  "total_duration": 600,
                  "segment_details": [
                    {
                      "bedtime": 1700000000,
                      "wake_up_time": 1700036000,
                      "items": [
                        {"start_time": 1700000000, "end_time": 1700036000, "state": 2}
                      ]
                    }
                  ]
                }
            """.trimIndent(),
        )
        val session = MiFitnessParsers.parseSleepSession(entry)
        assertNotNull(session)
        assertEquals(null, session.tzIn15Min)
    }

    @Test
    fun parseSleepSessions_acceptsLegacyWatchNightSleepKey() {
        val entry = RawFitnessEntry(
            key = "watch_night_sleep",
            time = 1_700_003_600L,
            value = """
                {
                  "total_duration": 600,
                  "segment_details": [
                    {
                      "bedtime": 1700000000,
                      "wake_up_time": 1700036000,
                      "duration": 21600,
                      "sleep_deep_duration": 3600,
                      "sleep_light_duration": 14400,
                      "sleep_rem_duration": 3600,
                      "timezone": 32,
                      "items": [
                        {"start_time": 1700000000, "end_time": 1700018000, "state": 2},
                        {"start_time": 1700018000, "end_time": 1700036000, "state": 3}
                      ]
                    }
                  ]
                }
            """.trimIndent(),
        )
        val sessions = MiFitnessParsers.parseSleepSessions(listOf(entry))
        assertEquals(1, sessions.size)
        assertEquals(1_700_000_000L, sessions[0].startTime)
        assertEquals(1_700_036_000L, sessions[0].endTime)
        assertEquals(2, sessions[0].stages.size)
    }

    @Test
    fun parseSleepSessions_acceptsLegacyWatchDaytimeSleepKey() {
        val entry = RawFitnessEntry(
            key = "watch_daytime_sleep",
            time = 1_700_003_600L,
            value = """
                {
                  "total_duration": 60,
                  "segment_details": [
                    {
                      "bedtime": 1700000000,
                      "wake_up_time": 1700003600,
                      "duration": 3600,
                      "timezone": 32,
                      "items": [
                        {"start_time": 1700000000, "end_time": 1700003600, "state": 3}
                      ]
                    }
                  ]
                }
            """.trimIndent(),
        )
        val sessions = MiFitnessParsers.parseSleepSessions(listOf(entry))
        assertEquals(1, sessions.size)
        assertEquals(1_700_000_000L, sessions[0].startTime)
    }

    @Test
    fun parseSleepSessions_rejectsInvalidLegacySleepPayload() {
        val entry = RawFitnessEntry(
            key = "watch_night_sleep",
            time = 1_700_003_600L,
            value = """
                {
                  "bedtime": 0,
                  "wake_up_time": 0,
                  "duration": 0,
                  "timezone": 32,
                  "items": []
                }
            """.trimIndent(),
        )
        assertTrue(MiFitnessParsers.parseSleepSessions(listOf(entry)).isEmpty())
    }

    @Test
    fun parseSleepSessions_flatRowWithoutSegments_parsesTopLevelSession() {
        // Regression for issue #56: legacy rows carry bedtime/wake_up_time/items at
        // the top level with no segment_details envelope. 1.0.5 parsed them; the
        // envelope rewrite must fall back to them instead of yielding zero sessions.
        val entry = RawFitnessEntry(
            key = "watch_night_sleep",
            time = 1_700_003_600L,
            value = """
                {
                  "bedtime": 1700000000,
                  "wake_up_time": 1700036000,
                  "timezone": 32,
                  "items": [
                    {"start_time": 1700000000, "end_time": 1700036000, "state": 2}
                  ]
                }
            """.trimIndent(),
        )
        val sessions = MiFitnessParsers.parseSleepSessions(listOf(entry))
        assertEquals(1, sessions.size)
        assertEquals(1_700_000_000L, sessions[0].startTime)
        assertEquals(1_700_036_000L, sessions[0].endTime)
    }

    @Test
    fun parseSleepSessions_multiSegmentDay_returnsOneSessionPerSegment() {
        val entry = RawFitnessEntry(
            key = "sleep",
            time = 1_700_003_600L,
            value = """
                {
                  "total_duration": 660,
                  "sleep_score": 76,
                  "segment_details": [
                    {
                      "bedtime": 1700000000,
                      "wake_up_time": 1700036000,
                      "timezone": 32,
                      "items": [
                        {"start_time": 1700000000, "end_time": 1700036000, "state": 2}
                      ]
                    },
                    {
                      "bedtime": 1700040000,
                      "wake_up_time": 1700043600,
                      "timezone": 32,
                      "items": [
                        {"start_time": 1700040000, "end_time": 1700043600, "state": 3}
                      ]
                    }
                  ]
                }
            """.trimIndent(),
        )
        val sessions = MiFitnessParsers.parseSleepSessions(listOf(entry))
        assertEquals(2, sessions.size)
        assertEquals(1_700_000_000L, sessions[0].startTime)
        assertEquals(1_700_036_000L, sessions[0].endTime)
        assertEquals(1_700_040_000L, sessions[1].startTime)
        assertEquals(1_700_043_600L, sessions[1].endTime)
    }

    // Issue #140: Band naps are stageless by design. Reporter's day:
    // overnight 00:35-07:36 staged, nap 12:48-13:31 with no stages.
    // Epoch base 1700000000 stands in for 00:35; offsets are exact.
    @Test
    fun parseSleepSessions_stagelessNapSegmentKeepsUnknownStage() {
        val entry = RawFitnessEntry(
            key = "sleep",
            time = 1_700_046_560L,
            value = """
                {
                  "total_duration": 464,
                  "segment_details": [
                    {
                      "bedtime": 1700000000,
                      "wake_up_time": 1700025260,
                      "timezone": 32,
                      "items": [
                        {"start_time": 1700000000, "end_time": 1700018000, "state": 2},
                        {"start_time": 1700018000, "end_time": 1700025260, "state": 3}
                      ]
                    },
                    {
                      "bedtime": 1700043980,
                      "wake_up_time": 1700046560,
                      "timezone": 32,
                      "items": []
                    }
                  ]
                }
            """.trimIndent(),
        )
        val sessions = MiFitnessParsers.parseSleepSessions(listOf(entry))
        assertEquals(2, sessions.size)
        assertEquals(1_700_000_000L, sessions[0].startTime)
        assertEquals(1_700_025_260L, sessions[0].endTime)
        assertEquals(2, sessions[0].stages.size)
        val nap = sessions[1]
        assertEquals(1_700_043_980L, nap.startTime)
        assertEquals(1_700_046_560L, nap.endTime)
        assertEquals(1_700_043_980L, nap.inBedStart)
        assertEquals(1_700_046_560L, nap.inBedEnd)
        assertEquals(1, nap.stages.size)
        assertEquals(0, nap.stages[0].stage)
        assertEquals(1_700_043_980L, nap.stages[0].startTime)
        assertEquals(1_700_046_560L, nap.stages[0].endTime)
    }

    @Test
    fun parseSleepSessions_anchorlessDaytimeRowDerivesBoundsFromItems() {
        // Official watch_daytime_sleep model is flat duration + items with
        // no bedtime/wake_up_time anchors (issue #140).
        val overnight = RawFitnessEntry(
            key = "sleep",
            time = 1_700_025_260L,
            value = """
                {
                  "segment_details": [
                    {
                      "bedtime": 1700000000,
                      "wake_up_time": 1700025260,
                      "timezone": 32,
                      "items": [
                        {"start_time": 1700000000, "end_time": 1700025260, "state": 2}
                      ]
                    }
                  ]
                }
            """.trimIndent(),
        )
        val nap = RawFitnessEntry(
            key = "watch_daytime_sleep",
            time = 1_700_046_560L,
            value = """
                {
                  "duration": 43,
                  "timezone": 32,
                  "items": [
                    {"start_time": 1700043980, "end_time": 1700045180, "state": 3},
                    {"start_time": 1700045180, "end_time": 1700046560, "state": 2}
                  ]
                }
            """.trimIndent(),
        )
        val sessions = MiFitnessParsers.parseSleepSessions(listOf(overnight, nap))
        assertEquals(2, sessions.size)
        assertEquals(1_700_043_980L, sessions[1].startTime)
        assertEquals(1_700_046_560L, sessions[1].endTime)
        assertEquals(1_700_043_980L, sessions[1].inBedStart)
        assertEquals(1_700_046_560L, sessions[1].inBedEnd)
        assertEquals(2, sessions[1].stages.size)
    }

    @Test
    fun parseSleepSessions_explicitAnchorsWinOverItemBounds() {
        val entry = RawFitnessEntry(
            key = "watch_daytime_sleep",
            time = 1_700_047_160L,
            value = """
                {
                  "bedtime": 1700043380,
                  "wake_up_time": 1700047160,
                  "timezone": 32,
                  "items": [
                    {"start_time": 1700043980, "end_time": 1700046560, "state": 3}
                  ]
                }
            """.trimIndent(),
        )
        val sessions = MiFitnessParsers.parseSleepSessions(listOf(entry))
        assertEquals(1, sessions.size)
        assertEquals(1_700_043_380L, sessions[0].startTime)
        assertEquals(1_700_047_160L, sessions[0].endTime)
        assertEquals(1_700_043_980L, sessions[0].stages[0].startTime)
        assertEquals(1_700_046_560L, sessions[0].stages[0].endTime)
    }

    @Test
    fun parseSleepSessions_phoneStagelessNapIsNotSynthesized() {
        // Phone-inferred stageless sleep must keep its downstream drop:
        // no unknown stage is synthesized for hlth.gen_* sessions.
        val entry = RawFitnessEntry(
            key = "sleep",
            sid = "default",
            time = 1_700_046_560L,
            value = """
                {
                  "segment_details": [
                    {
                      "sid": "hlth.gen_abc",
                      "bedtime": 1700043980,
                      "wake_up_time": 1700046560,
                      "timezone": 32,
                      "items": []
                    }
                  ]
                }
            """.trimIndent(),
        )
        val sessions = MiFitnessParsers.parseSleepSessions(listOf(entry))
        assertEquals(1, sessions.size)
        assertTrue(sessions[0].stages.isEmpty())
    }

    @Test
    fun parseSleepSessions_noAnchorsNoValidItemsYieldsNoSession() {
        // Duration plus row time cannot place a session (issue #140).
        val noItems = RawFitnessEntry(
            key = "watch_daytime_sleep",
            time = 1_700_046_560L,
            value = """{"duration": 43, "timezone": 32, "items": []}""",
        )
        val invalidItems = RawFitnessEntry(
            key = "watch_daytime_sleep",
            time = 1_700_046_560L,
            value = """
                {
                  "duration": 43,
                  "timezone": 32,
                  "items": [
                    {"start_time": 0, "end_time": 0, "state": 3}
                  ]
                }
            """.trimIndent(),
        )
        assertTrue(MiFitnessParsers.parseSleepSessions(listOf(noItems)).isEmpty())
        assertTrue(MiFitnessParsers.parseSleepSessions(listOf(invalidItems)).isEmpty())
    }

    @Test
    fun parseSleepSessions_stagelessNapDuplicateLosesToStagedNap() {
        // Same nap from two keys: the stageless copy must still dedupe
        // away against the staged one, unknown stage or not.
        val staged = RawFitnessEntry(
            key = "watch_daytime_sleep",
            time = 1_700_046_560L,
            value = """
                {
                  "duration": 43,
                  "timezone": 32,
                  "items": [
                    {"start_time": 1700043980, "end_time": 1700046560, "state": 3}
                  ]
                }
            """.trimIndent(),
        )
        val stageless = RawFitnessEntry(
            key = "sleep",
            time = 1_700_046_560L,
            value = """
                {
                  "segment_details": [
                    {
                      "bedtime": 1700043980,
                      "wake_up_time": 1700046560,
                      "timezone": 32,
                      "items": []
                    }
                  ]
                }
            """.trimIndent(),
        )
        val sessions = MiFitnessParsers.parseSleepSessions(listOf(stageless, staged))
        assertEquals(1, sessions.size)
        assertEquals(1_700_043_980L, sessions[0].startTime)
        assertTrue(sessions[0].stages.none { it.stage == 0 })
        assertEquals(3, sessions[0].stages[0].stage)
    }

    @Test
    fun parseSleepSession_envelopeWithoutSegments_returnsNull() {
        val empty = RawFitnessEntry(
            key = "sleep",
            time = 1_700_003_600L,
            value = """{"total_duration": 0, "segment_details": []}""",
        )
        assertEquals(null, MiFitnessParsers.parseSleepSession(empty))
        val bare = RawFitnessEntry(
            key = "sleep",
            time = 1_700_003_600L,
            value = """{"sleep_score": 76}""",
        )
        assertEquals(null, MiFitnessParsers.parseSleepSession(bare))
    }

    @Test
    fun parseSleepSessions_totalDurationAlias_acceptsSegmentWithoutDuration() {
        val entry = RawFitnessEntry(
            key = "sleep",
            time = 1_700_003_600L,
            value = """
                {
                  "total_duration": 18000,
                  "segment_details": [
                    {
                      "bedtime": 1700000000,
                      "wake_up_time": 1700000000,
                      "items": [
                        {"start_time": 1700000000, "end_time": 1700003600, "state": 3}
                      ]
                    }
                  ]
                }
            """.trimIndent(),
        )
        val sessions = MiFitnessParsers.parseSleepSessions(listOf(entry))
        assertEquals(1, sessions.size)
    }

    // Issue #62: phone-inferred sleep (`hlth.gen_*`, no stages/HR, longer
    // screen-off span) must not shadow or duplicate wearable sleep.
    @Test
    fun parseSleepSessions_phoneInferredSleepDroppedWhenWearableOverlaps() {
        val wearable = RawFitnessEntry(
            key = "sleep",
            sid = "913980351",
            time = 1_700_029_160L,
            value = """
                {
                  "bedtime": 1700000000,
                  "wake_up_time": 1700029160,
                  "duration": 486,
                  "sleep_deep_duration": 153,
                  "sleep_light_duration": 201,
                  "sleep_rem_duration": 132,
                  "avg_hr": 55,
                  "items": [
                    {"start_time": 1700000000, "end_time": 1700009180, "state": 2},
                    {"start_time": 1700009180, "end_time": 1700029160, "state": 3}
                  ]
                }
            """.trimIndent(),
        )
        val phone = RawFitnessEntry(
            key = "sleep",
            sid = "hlth.gen_abc",
            time = 1_700_032_700L,
            value = """
                {
                  "bedtime": 1699998000,
                  "wake_up_time": 1700032700,
                  "duration": 545,
                  "sleep_deep_duration": 0,
                  "sleep_light_duration": 0,
                  "sleep_rem_duration": 0,
                  "items": []
                }
            """.trimIndent(),
        )
        // Same wearable row twice: latest + by-time merge duplicates it.
        val sessions = MiFitnessParsers.parseSleepSessions(listOf(phone, wearable, wearable))
        assertEquals(1, sessions.size)
        assertEquals(1_700_000_000L, sessions[0].startTime)
        assertEquals(1_700_029_160L, sessions[0].endTime)
        assertEquals(2, sessions[0].stages.size)
    }

    @Test
    fun parseSleepSessions_phoneOnlySleepIsKept() {
        val phone = RawFitnessEntry(
            key = "sleep",
            sid = "hlth.gen_abc",
            time = 1_700_032_700L,
            value = """
                {
                  "bedtime": 1699998000,
                  "wake_up_time": 1700032700,
                  "duration": 545,
                  "sleep_deep_duration": 0,
                  "sleep_light_duration": 0,
                  "items": []
                }
            """.trimIndent(),
        )
        val sessions = MiFitnessParsers.parseSleepSessions(listOf(phone))
        assertEquals(1, sessions.size)
        assertEquals(1_699_998_000L, sessions[0].startTime)
        assertTrue(sessions[0].stages.isEmpty())
    }

    @Test
    fun parseSleepSessions_stagelessSleepDroppedWhenStagedOverlaps() {
        // No sid at all: stageless payload overlapping a staged session is
        // still the phone-inferred duplicate.
        val staged = RawFitnessEntry(
            key = "sleep",
            time = 1_700_036_000L,
            value = """
                {
                  "bedtime": 1700000000,
                  "wake_up_time": 1700036000,
                  "sleep_deep_duration": 120,
                  "sleep_light_duration": 240,
                  "items": [
                    {"start_time": 1700000000, "end_time": 1700036000, "state": 2}
                  ]
                }
            """.trimIndent(),
        )
        val stageless = RawFitnessEntry(
            key = "sleep",
            time = 1_700_039_600L,
            value = """
                {
                  "bedtime": 1699996400,
                  "wake_up_time": 1700039600,
                  "duration": 660,
                  "sleep_deep_duration": 0,
                  "sleep_light_duration": 0,
                  "items": []
                }
            """.trimIndent(),
        )
        val sessions = MiFitnessParsers.parseSleepSessions(listOf(stageless, staged))
        assertEquals(1, sessions.size)
        assertEquals(1_700_000_000L, sessions[0].startTime)
    }

    @Test
    fun parseHeartRate_readsTimezoneWhenPresent() {
        val samples = MiFitnessParsers.parseHeartRateSamples(
            listOf(
                RawFitnessEntry(
                    time = 1_700_000_000L,
                    value = """{"time":1700000010,"bpm":72,"timezone":28}""",
                ),
            ),
        )
        assertEquals(1, samples.size)
        assertEquals(28, samples[0].tzIn15Min)
    }

    @Test
    fun parseHeartRateSamples_readsManualSingleHeartRatePayload() {
        val entries = listOf(
            RawFitnessEntry(
                key = "single_heart_rate",
                time = 1_700_000_100L,
                value = """{"time":1700000000,"bpm":88,"timezone":28}""",
            ),
        )
        val samples = MiFitnessParsers.parseHeartRateSamples(entries)
        assertEquals(1, samples.size)
        assertEquals(1_700_000_000L, samples[0].timestamp)
        assertEquals(88, samples[0].bpm)
        assertEquals(28, samples[0].tzIn15Min)
    }

    @Test
    fun parseHeartRateSamples_readsHrAlias() {
        val entries = listOf(
            RawFitnessEntry(
                key = "single_heart_rate",
                time = 1_700_000_100L,
                value = """{"time":1700000000,"hr":77}""",
            ),
        )
        val samples = MiFitnessParsers.parseHeartRateSamples(entries)
        assertEquals(1, samples.size)
        assertEquals(77, samples[0].bpm)
    }

    @Test
    fun parseBloodPressure_fromMedicalKeyPayload() {
        val raw = listOf(
            RawFitnessEntry(
                key = "mc_blood_pressure",
                time = 1_700_000_000L,
                value = """{"time":1700000000,"systolic_pressure":118,"diastolic_pressure":76,"pulse":68}""",
            ),
        )
        val samples = MiFitnessParsers.parseBloodPressureSamples(raw)
        assertEquals(1, samples.size)
        assertEquals(118, samples[0].systolicMmhg)
        assertEquals(76, samples[0].diastolicMmhg)
        assertEquals(68, samples[0].pulseBpm)
    }

    @Test
    fun parseSleepSessions_openHealthKeyWithSubDataStages() {
        // HealthKit-open row (issue #52): summary fields as fieldName
        // entries in milliseconds, stages in subData sleep_state points.
        val entry = RawFitnessEntry(
            key = "com.xiaomi.sleep.health",
            sid = "2100177391",
            time = 1_700_029_160L,
            value = """
                {
                  "dataTypeName": "com.xiaomi.sleep.health",
                  "startTime": 1700000000000,
                  "endTime": 1700029160000,
                  "value": [
                    {"fieldName": "bedtime", "longValue": 1700000000000},
                    {"fieldName": "wakeup_time", "longValue": 1700029160000},
                    {"fieldName": "bed_timestamp", "longValue": 1699999800000},
                    {"fieldName": "out_bed_timestamp", "longValue": 1700029200000},
                    {"fieldName": "all_sleep_duration", "integerValue": 486},
                    {"fieldName": "sleep_deep_duration", "integerValue": 153},
                    {"fieldName": "sleep_light_duration", "integerValue": 201},
                    {"fieldName": "sleep_rem_duration", "integerValue": 132}
                  ],
                  "subData": {
                    "com.xiaomi.sleep_state.delta": {
                      "dataPoints": [
                        {
                          "startTime": 1700000000000,
                          "endTime": 1700009180000,
                          "value": [
                            {"fieldName": "sleep_state", "integerValue": 2}
                          ]
                        },
                        {
                          "startTime": 1700009180000,
                          "endTime": 1700029160000,
                          "value": [
                            {"fieldName": "sleep_state", "integerValue": 3}
                          ]
                        }
                      ]
                    }
                  }
                }
            """.trimIndent(),
        )
        val sessions = MiFitnessParsers.parseSleepSessions(listOf(entry))
        assertEquals(1, sessions.size)
        assertEquals(1_700_000_000L, sessions[0].startTime)
        assertEquals(1_700_029_160L, sessions[0].endTime)
        assertEquals(1_699_999_800L, sessions[0].inBedStart)
        assertEquals(2, sessions[0].stages.size)
        assertEquals(2, sessions[0].stages[0].stage)
        assertEquals(1_700_009_180L, sessions[0].stages[0].endTime)
    }

    @Test
    fun parseSleepSessions_openHealthKeyWithoutStagesKeepsSession() {
        val entry = RawFitnessEntry(
            key = "com.xiaomi.sleep.health",
            time = 1_700_029_160L,
            value = """
                {
                  "value": [
                    {"fieldName": "bedtime", "longValue": 1700000000000},
                    {"fieldName": "wakeup_time", "longValue": 1700029160000},
                    {"fieldName": "sleep_deep_duration", "integerValue": 100}
                  ]
                }
            """.trimIndent(),
        )
        val sessions = MiFitnessParsers.parseSleepSessions(listOf(entry))
        assertEquals(1, sessions.size)
        assertEquals(1, sessions[0].stages.size)
        assertEquals(0, sessions[0].stages[0].stage)
        assertEquals(1_700_000_000L, sessions[0].stages[0].startTime)
        assertEquals(1_700_029_160L, sessions[0].stages[0].endTime)
    }

    @Test
    fun parseHrvSamples_mergedDuplicateKeepsLegacyTimestampIdentity() {
        // Open-key session wins dedupe; HRV comes from the legacy duplicate
        // without an analysis timestamp. The sample must keep the legacy
        // end time, not the kept session's, or it gets a second HC ID.
        val legacy = RawFitnessEntry(
            key = "sleep",
            time = 1_700_036_000L,
            value = """
                {
                  "segment_details": [
                    {
                      "bedtime": 1700000000,
                      "wake_up_time": 1700036000,
                      "avg_hrv": 42,
                      "items": [
                        {"start_time": 1700000000, "end_time": 1700036000, "state": 2}
                      ]
                    }
                  ]
                }
            """.trimIndent(),
        )
        val open = RawFitnessEntry(
            key = "com.xiaomi.sleep.health",
            time = 1_700_029_160L,
            value = """
                {
                  "value": [
                    {"fieldName": "bedtime", "longValue": 1700000000000},
                    {"fieldName": "wakeup_time", "longValue": 1700029160000},
                    {"fieldName": "sleep_deep_duration", "integerValue": 100}
                  ],
                  "subData": {
                    "com.xiaomi.sleep_state.delta": {
                      "dataPoints": [
                        {
                          "startTime": 1700000000000,
                          "endTime": 1700014580000,
                          "value": [{"fieldName": "sleep_state", "integerValue": 2}]
                        },
                        {
                          "startTime": 1700014580000,
                          "endTime": 1700029160000,
                          "value": [{"fieldName": "sleep_state", "integerValue": 3}]
                        }
                      ]
                    }
                  }
                }
            """.trimIndent(),
        )
        // Two real stages: the open session must win dedupe over the
        // one-stage legacy session, so mergeHrv is actually exercised.
        val sessions = MiFitnessParsers.parseSleepSessions(listOf(legacy, open))
        assertEquals(1, sessions.size)
        assertEquals(1_700_029_160L, sessions[0].endTime)
        val samples = MiFitnessParsers.parseHrvSamples(listOf(legacy, open))
        assertEquals(1, samples.size)
        assertEquals(42.0, samples[0].hrvMs)
        assertEquals(1_700_036_000L, samples[0].timestamp)
    }

    @Test
    fun parseSleepSessions_itemStartEndAliasesAndMillisecondTimes() {
        // SleepStateItem start/end alternates + ms anchors (issue #52).
        val entry = RawFitnessEntry(
            key = "watch_night_sleep",
            time = 1_700_029_160L,
            value = """
                {
                  "bedtime": 1700000000000,
                  "wakeup_time": 1700029160000,
                  "duration": 486,
                  "sleep_deep_duration": 153,
                  "items": [
                    {"start": 1700000000000, "end": 1700009180000, "state": 2},
                    {"start": 1700009180000, "end": 1700029160000, "state": 3}
                  ]
                }
            """.trimIndent(),
        )
        val sessions = MiFitnessParsers.parseSleepSessions(listOf(entry))
        assertEquals(1, sessions.size)
        assertEquals(1_700_000_000L, sessions[0].startTime)
        assertEquals(1_700_029_160L, sessions[0].endTime)
        assertEquals(2, sessions[0].stages.size)
        assertEquals(1_700_009_180L, sessions[0].stages[1].startTime)
    }

    @Test
    fun parseSleepSessions_envelopeSegmentSidMarksPhoneSegment() {
        // Envelope row sid is "default"; segment sid identifies the
        // phone segment even when it carries stage items (issue #52).
        val entry = RawFitnessEntry(
            key = "sleep",
            sid = "default",
            time = 1_700_032_700L,
            value = """
                {
                  "sidList": ["hlth.gen_127924928775997", "2100177391"],
                  "total_duration": 486,
                  "segment_details": [
                    {
                      "sid": "hlth.gen_127924928775997",
                      "bedtime": 1699998000,
                      "wake_up_time": 1700032700,
                      "duration": 545,
                      "sleep_deep_duration": 10,
                      "items": [
                        {"start_time": 1699998000, "end_time": 1700032700, "state": 3}
                      ]
                    },
                    {
                      "sid": "2100177391",
                      "bedtime": 1700000000,
                      "wake_up_time": 1700029160,
                      "duration": 486,
                      "sleep_deep_duration": 153,
                      "sleep_light_duration": 201,
                      "sleep_rem_duration": 132,
                      "avg_hr": 55,
                      "items": [
                        {"start_time": 1700000000, "end_time": 1700029160, "state": 2}
                      ]
                    }
                  ]
                }
            """.trimIndent(),
        )
        val sessions = MiFitnessParsers.parseSleepSessions(listOf(entry))
        assertEquals(1, sessions.size)
        assertEquals(1_700_000_000L, sessions[0].startTime)
        assertEquals(1_700_029_160L, sessions[0].endTime)
    }
}
