package com.mifitness.miclient.auth

import com.mifitness.miclient.createPlatformHttpClient
import com.mifitness.miclient.crypto.Hash
import com.mifitness.miclient.fds.FdsAes
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.encodeURLParameter
import kotlin.io.encoding.Base64
import kotlin.random.Random
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Mi Account avatar (`avatarAddress` in the official app).
 *
 * The health profile `icon` is empty for many accounts; the real avatar
 * lives in Mi Account coreInfo, which needs serviceToken/ssecurity minted
 * for sid `passportapi` (miothealth tokens get 401). The callback for that
 * sid is server-issued: the meta-login response for `passportapi` carries
 * it, so fetch that first, then exchange the passToken, then call
 * coreInfo with AES-encrypted params (APK `XMPassport.getXiaomiUserCoreInfo`,
 * flags BASE_INFO|SETTING_INFO = 9).
 */
object MiAccountAvatar {
    private const val SID = "passportapi"
    private const val CORE_INFO_PATH = "/pass/v2/safe/user/coreInfo"
    private val coreInfoIv = "0102030405060708".encodeToByteArray()

    suspend fun fetchIconUrl(
        auth: MiAuth,
        credentials: MiCredentials,
        onPassTokenRotated: suspend (String) -> Unit = {},
    ): String? {
        val callback = fetchMetaCallback() ?: return null
        val exchanged = auth.refreshWithPassToken(
            credentials,
            sid = SID,
            callback = callback,
            onPassTokenRotated = onPassTokenRotated,
        )
        return fetchCoreInfoIcon(exchanged)
    }

    private suspend fun fetchMetaCallback(): String? {
        val client = createPlatformHttpClient()
        return try {
            val body = client.get(
                "https://account.xiaomi.com/pass/serviceLogin?sid=$SID&_json=true",
            ).bodyAsText()
            val obj = Json.parseToJsonElement(PassportAuthUtils.stripJsonPrefix(body)).jsonObject
            obj["callback"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        } finally {
            client.close()
        }
    }

    private suspend fun fetchCoreInfoIcon(cred: MiCredentials): String? {
        val key = Base64.decode(cred.ssecurity)
        val plain = mapOf(
            "flags" to "9",
            "sid" to SID,
            "transId" to transId(),
            "userId" to cred.userId,
        )
        val encrypted = plain.mapValues { (_, value) ->
            Base64.encode(FdsAes.encrypt(key, value.encodeToByteArray(), coreInfoIv))
        }
        val signature = Base64.encode(Hash.sha1(signatureInput(encrypted, cred.ssecurity).encodeToByteArray()))
        val query = (encrypted + ("signature" to signature)).entries.joinToString("&") { (k, v) ->
            "$k=${v.encodeURLParameter()}"
        }
        val client = createPlatformHttpClient()
        return try {
            val response = client.get("https://api.account.xiaomi.com$CORE_INFO_PATH?$query") {
                header(
                    "Cookie",
                    "serviceToken=${cred.serviceToken}; cUserId=${cred.cUserId}; " +
                        "userId=${cred.userId}; uLocale=en_US; deviceId=${cred.deviceId}",
                )
            }
            if (response.status.value !in 200..299) return null
            val body = response.bodyAsText().trim()
            if (body.isEmpty()) return null
            val decrypted = FdsAes.decrypt(key, Base64.decode(body), coreInfoIv).decodeToString()
            parseIconUrl(decrypted)
        } finally {
            client.close()
        }
    }

    internal fun signatureInput(encrypted: Map<String, String>, ssecurity: String): String =
        buildString {
            append("GET&").append(CORE_INFO_PATH)
            encrypted.entries.sortedBy { it.key }.forEach { (k, v) -> append('&').append(k).append('=').append(v) }
            append('&').append(ssecurity)
        }

    /** `data.icon`, with the official `_320` size suffix before the extension. */
    internal fun parseIconUrl(decryptedJson: String): String? {
        val obj = runCatching { Json.parseToJsonElement(decryptedJson).jsonObject }.getOrNull()
            ?: return null
        if (obj["code"]?.jsonPrimitive?.content != "0") return null
        val icon = obj["data"]?.jsonObject?.get("icon")?.jsonPrimitive?.content
            ?.takeIf { it.isNotBlank() } ?: return null
        return withSizeSuffix(icon)
    }

    internal fun withSizeSuffix(icon: String): String {
        val dot = icon.lastIndexOf('.')
        val slash = icon.lastIndexOf('/')
        if (dot <= slash || icon.substring(0, dot).endsWith("_320")) return icon
        return icon.substring(0, dot) + "_320" + icon.substring(dot)
    }

    private fun transId(): String {
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        return buildString { repeat(15) { append(chars[Random.nextInt(chars.length)]) } }
    }
}
