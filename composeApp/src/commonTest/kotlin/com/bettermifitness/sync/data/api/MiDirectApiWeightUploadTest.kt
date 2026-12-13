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
            "\"basal_metabolism\":1600",
            "\"fat_mass\":14.0",
        ).forEach { assertTrue(it in payload, "missing $it in $payload") }
        assertTrue("\"basal_metabolism\":1600," in payload)
        assertFalse("\"basal_metabolism\":1600.0" in payload)
        assertTrue(Json.parseToJsonElement(payload).toString().startsWith("{"))

        val fractionalBasal = WeightUploadPayload.valueJson(
            WeightMeasurement(1_700_000_000L, 70.0, basalMetabolismKcal = 1_600.5),
        )
        assertTrue("\"basal_metabolism\":1600.5" in fractionalBasal)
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
