package com.mifitness.miclient.api

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.SHA256
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A paired wearable source. Its BLE key is deliberately not a data-class field, so normal
 * `toString()` output cannot accidentally disclose credentials.
 */
class MiPairedDevice internal constructor(
    val deviceId: String,
    val name: String,
    val model: String,
    val bluetoothAddress: String?,
    private val keyBytes: ByteArray,
) {
    fun copyAuthKey(): ByteArray = keyBytes.copyOf()

    fun clearAuthKey() {
        keyBytes.fill(0)
    }

    override fun toString(): String = "MiPairedDevice(name=$name, model=$model)"
}

object MiPairedDeviceParser {
    private val jsonHash = CryptographyProvider.Default.get(SHA256).hasher()

    suspend fun parse(response: JsonElement): List<MiPairedDevice> {
        val root = response.asObject() ?: return emptyList()
        val code = root["code"]?.jsonPrimitive?.content?.toIntOrNull()
        require(code == null || code == 0) { "Mi source list request failed" }

        val sources = root["result"]?.asObject()?.get("list") as? JsonArray ?: return emptyList()
        return sources.mapNotNull { source ->
            val sourceObject = source.asObject() ?: return@mapNotNull null
            val detail = sourceObject["detail"].asObject() ?: return@mapNotNull null
            val authKey = detail["encrypt_key"]?.jsonPrimitive?.content
                ?.normalizeAuthKey()
                ?: return@mapNotNull null
            val name = sourceObject.stringValue("name").orEmpty()
            val model = sourceObject.stringValue("model").orEmpty()
            if (name.isBlank() && model.isBlank()) return@mapNotNull null

            val mac = detail.stringValue("mac")?.takeIf { it.isNotBlank() }
            val serial = detail.stringValue("sn")?.takeIf { it.isNotBlank() }
            val identity = serial ?: mac ?: "$name|$model"
            MiPairedDevice(
                deviceId = jsonHash.hash(identity.encodeToByteArray()).toHex(),
                name = name.ifBlank { model },
                model = model,
                bluetoothAddress = mac,
                keyBytes = authKey.hexToBytes(),
            )
        }
    }

    private fun String.normalizeAuthKey(): String? {
        val normalized = trim().let { value ->
            if (value.startsWith("0x", ignoreCase = true)) value.drop(2) else value
        }
        return normalized.takeIf { value ->
            value.length == AUTH_KEY_HEX_LENGTH && value.all { it.isHexDigit() }
        }
    }

    private fun String.hexToBytes(): ByteArray =
        chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun ByteArray.toHex(): String = joinToString("") { byte ->
        (byte.toInt() and 0xff).toString(16).padStart(2, '0')
    }

    private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    private fun JsonElement?.asObject(): JsonObject? =
        (this as? JsonObject) ?: runCatching { this?.jsonObject }.getOrNull()

    private fun JsonObject.stringValue(key: String): String? =
        this[key]?.let { value -> runCatching { value.jsonPrimitive.content }.getOrNull() }

    private const val AUTH_KEY_HEX_LENGTH = 32
}
