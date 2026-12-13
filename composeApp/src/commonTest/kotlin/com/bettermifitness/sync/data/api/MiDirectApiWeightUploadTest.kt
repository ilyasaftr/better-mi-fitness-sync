package com.bettermifitness.sync.data.api

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MiDirectApiWeightUploadTest {

    @Test
    fun valueJson_includesCompositionAndDerivedMasses() {
        val payload = WeightUploadPayload.valueJson(
            WeightMeasurement(
                timestamp = 1_700_000_000L,
                weightKg = 70.0,
                bodyFatPercent = 20.0,
                leanBodyMassKg = 54.0,
                bmi = 23.1,
                bodyWaterMassKg = 39.2,
                boneMassKg = 2.8,
                basalMetabolismKcal = 1_600.0,
                tzIn15Min = 28,
            ),
        )

        listOf(
            "\"weight\":70.0",
            "\"time\":1700000000",
            "\"timezone\":28",
            "\"body_fat_rate\":20.0",
            "\"fat_free_body\":54.0",
            "\"bmi\":23.1",
            "\"body_moisture_mass\":39.2",
            "\"moisture_rate\":56.0",
            "\"bone_mass\":2.8",
            // muscle_mass = lean - bone = 54.0 - 2.8; rate = 51.2 / 70 * 100
            "\"muscle_mass\":51.2",
            "\"muscle_rate\":73.14285714285714",
            "\"basal_metabolism\":1600",
            "\"fat_mass\":14.0",
        ).forEach { assertTrue(it in payload, "missing $it in $payload") }
        assertTrue("\"basal_metabolism\":1600," in payload)
        assertFalse("\"basal_metabolism\":1600.0" in payload)
        assertTrue(Json.parseToJsonElement(payload).toString().startsWith("{"))

        val fractionalBasal = WeightUploadPayload.valueJson(
            WeightMeasurement(1_700_000_000L, 70.0, basalMetabolismKcal = 1_600.5),
        )
        assertTrue("\"basal_metabolism\":1601" in fractionalBasal)
    }

    @Test
    fun valueJson_derivesMuscleFromLeanWithoutBone() {
        val payload = WeightUploadPayload.valueJson(
            WeightMeasurement(
                timestamp = 1_700_000_000L,
                weightKg = 80.0,
                leanBodyMassKg = 60.0,
            ),
        )

        assertTrue("\"fat_free_body\":60.0" in payload, payload)
        assertTrue("\"muscle_mass\":60.0" in payload, payload)
        assertTrue("\"muscle_rate\":75.0" in payload, payload)
    }

    @Test
    fun valueJson_prefersRealMuscleValuesOverDerivation() {
        val payload = WeightUploadPayload.valueJson(
            WeightMeasurement(
                timestamp = 1_700_000_000L,
                weightKg = 70.0,
                leanBodyMassKg = 54.0,
                boneMassKg = 2.8,
                muscleMassKg = 50.0,
                musclePercent = 71.4,
            ),
        )

        assertTrue("\"muscle_mass\":50.0" in payload, payload)
        assertTrue("\"muscle_rate\":71.4" in payload, payload)
        assertFalse("51.2" in payload, payload)
    }

    @Test
    fun valueJson_dropsImplausibleDerivedMuscleOnly() {
        // Lean almost equal to weight: derived rate above 95% is not sane.
        val tooHigh = WeightUploadPayload.valueJson(
            WeightMeasurement(
                timestamp = 1_700_000_000L,
                weightKg = 70.0,
                leanBodyMassKg = 69.0,
                bodyFatPercent = 20.0,
            ),
        )
        assertFalse("muscle_mass" in tooHigh, tooHigh)
        assertFalse("muscle_rate" in tooHigh, tooHigh)
        assertTrue("\"fat_free_body\":69.0" in tooHigh, tooHigh)
        assertTrue("\"body_fat_rate\":20.0" in tooHigh, tooHigh)

        // Lean far below weight: derived rate below 30% is not sane either.
        val tooLow = WeightUploadPayload.valueJson(
            WeightMeasurement(
                timestamp = 1_700_000_000L,
                weightKg = 70.0,
                leanBodyMassKg = 15.0,
            ),
        )
        assertFalse("muscle_mass" in tooLow, tooLow)
        assertFalse("muscle_rate" in tooLow, tooLow)
    }

    @Test
    fun rejectedCompositionCanRetryWithWeightOnlyPayload() {
        val measurement = WeightMeasurement(
            timestamp = 1_700_000_000L,
            weightKg = 70.0,
            bodyFatPercent = 20.0,
        )
        val rejected = Json.parseToJsonElement("""{"code":1}""")
        val accepted = Json.parseToJsonElement("""{"code":0}""")
        val fallback = WeightUploadPayload.valueJson(measurement, includeComposition = false)

        assertTrue(WeightUploadPayload.hasComposition(measurement))
        assertTrue(WeightUploadPayload.shouldRetryWithoutComposition(rejected))
        assertTrue(WeightUploadPayload.isAccepted(accepted))
        assertFalse(WeightUploadPayload.hasComposition(WeightMeasurement(1L, 70.0)))
        assertTrue("\"weight\":70.0" in fallback)
        assertTrue("\"time\":1700000000" in fallback)
        assertFalse("body_fat_rate" in fallback)
    }

    @Test
    fun compositionFieldNames_listsPresentFieldsWithoutValues() {
        val fields = WeightUploadPayload.compositionFieldNames(
            WeightMeasurement(
                timestamp = 1_700_000_000L,
                weightKg = 70.0,
                bodyFatPercent = 20.0,
                leanBodyMassKg = 54.0,
            ),
        )

        assertTrue("body_fat_rate" in fields)
        assertTrue("fat_free_body" in fields)
        assertTrue("fat_mass" in fields)
        assertTrue("muscle_mass" in fields)
        assertTrue("muscle_rate" in fields)
        assertFalse("bone_mass" in fields)
        assertFalse(fields.any { it.contains("20") || it.contains("54") })
    }

    @Test
    fun rejectionInfo_parsesCodeAndMessage() {
        val rejected = Json.parseToJsonElement("""{"code":1001,"message":"bad field"}""")
        val msgOnly = Json.parseToJsonElement("""{"code":2,"msg":"nope"}""")
        val accepted = Json.parseToJsonElement("""{"code":0}""")

        assertTrue(WeightUploadPayload.rejectionCode(rejected) == 1001)
        assertTrue(WeightUploadPayload.rejectionMessage(rejected) == "bad field")
        assertTrue(WeightUploadPayload.rejectionMessage(msgOnly) == "nope")
        assertTrue(WeightUploadPayload.rejectionMessage(accepted) == null)
    }
}
