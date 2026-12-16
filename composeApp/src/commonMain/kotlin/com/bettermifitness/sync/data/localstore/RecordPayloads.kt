package com.bettermifitness.sync.data.localstore

import com.bettermifitness.sync.data.api.SleepSession
import com.bettermifitness.sync.sync.MetricKeys
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Versioned payload envelope and unreadable-record detection for the
 * local store, split out of [CloudRecordMapper].
 */
internal object RecordPayloads {

    private const val METRIC_BP_SYSTOLIC = MetricKeys.BLOOD_PRESSURE_SYSTOLIC
    private const val METRIC_BP_DIASTOLIC = MetricKeys.BLOOD_PRESSURE_DIASTOLIC
    private const val METRIC_BODY_TEMPERATURE = MetricKeys.BODY_TEMPERATURE
    private const val METRIC_SKIN_TEMPERATURE = MetricKeys.SKIN_TEMPERATURE

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Pending records that cannot produce a Health sample: undecodable
     * payload, missing required sibling, or missing typed value. The
     * destination writer marks these FAILED instead of WRITTEN, so a
     * record Health never received stays retryable and visible.
     * [records] is pending plus already-written siblings. Reasons never
     * contain payload content.
     */
    fun unreadableReasons(
        family: String,
        pending: List<LocalHealthRecord>,
        records: List<LocalHealthRecord>,
    ): Map<String, String> {
        val byTimestamp = records.groupBy { it.timestampSeconds }
        return pending.mapNotNull { record ->
            val siblings = byTimestamp[record.timestampSeconds].orEmpty()
            val reason = when (family) {
                CloudRecordMapper.METRIC_SLEEP -> runCatching {
                    decodePayload(SleepSession.serializer(), record.payloadJson)
                }.exceptionOrNull()?.let { "Unreadable sleep payload: ${it.message}" }
                CloudRecordMapper.METRIC_WEIGHT -> if (
                    siblings.none { it.metric == CloudRecordMapper.METRIC_WEIGHT && it.value != null }
                ) {
                    "Missing weight sibling"
                } else {
                    null
                }
                CloudRecordMapper.METRIC_BLOOD_PRESSURE -> if (
                    siblings.none { it.metric == METRIC_BP_SYSTOLIC && it.value != null } ||
                    siblings.none { it.metric == METRIC_BP_DIASTOLIC && it.value != null }
                ) {
                    "Missing blood pressure sibling"
                } else {
                    null
                }
                CloudRecordMapper.METRIC_TEMPERATURE -> if (
                    siblings.none {
                        (it.metric == METRIC_BODY_TEMPERATURE ||
                            it.metric == METRIC_SKIN_TEMPERATURE) && it.value != null
                    }
                ) {
                    "Missing temperature value"
                } else {
                    null
                }
                CloudRecordMapper.METRIC_DISTANCE, CloudRecordMapper.METRIC_ACTIVE_CALORIES ->
                    if (record.value == null || record.endTimestampSeconds == null) {
                        "Missing record value"
                    } else {
                        null
                    }
                else -> if (record.value == null) "Missing record value" else null
            }
            reason?.let { record.fingerprint to it }
        }.toMap()
    }

    @Serializable
    private data class PayloadEnvelope<T>(val v: Int, val data: T)

    private const val PAYLOAD_VERSION = 1

    fun <T> encodePayload(serializer: KSerializer<T>, value: T): String =
        json.encodeToString(
            PayloadEnvelope.serializer(serializer),
            PayloadEnvelope(PAYLOAD_VERSION, value),
        )

    /**
     * Decodes a versioned payload envelope, or a legacy unversioned
     * payload written before the envelope existed. An unknown future
     * version throws instead of silently dropping the record.
     */
    fun <T> decodePayload(serializer: KSerializer<T>, payloadJson: String): T {
        val element = json.parseToJsonElement(payloadJson)
        if (element is JsonObject && "v" in element && "data" in element) {
            val version = element.getValue("v").jsonPrimitive.intOrNull
            require(version == PAYLOAD_VERSION) {
                "Unsupported payload version: $version"
            }
            return json.decodeFromJsonElement(serializer, element.getValue("data"))
        }
        return json.decodeFromJsonElement(serializer, element)
    }

}
