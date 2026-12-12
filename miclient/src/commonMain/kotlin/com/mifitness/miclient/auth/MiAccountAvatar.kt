package com.mifitness.miclient.auth

import com.mifitness.miclient.createPlatformHttpClient
import com.mifitness.miclient.crypto.Hash
import com.mifitness.miclient.fds.FdsAes
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.encodeURLParameter
import kotlin.io.encoding.Base64
import kotlin.random.Random
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Mi Account avatar (`avatarAddress` in the official app).
 *
 * The health profile `icon` is empty for many accounts; the real avatar
 * lives in Mi Account coreInfo, which needs serviceToken/ssecurity minted
 * for sid `passportapi` (miothealth tokens get 401).
 *
 * Minting follows the APK's `XMPassport.loginByPassToken` shape exactly:
 * serviceLogin with only sid/_json/locale params and userId/passToken/
 * deviceId cookies. Adding callback/d params (as the health refresh does)
 * makes Xiaomi reject the passToken with 70016 for this sid, verified
 * against a real account. The STS `location` from that response sets the
 * serviceToken cookie.
 */
object MiAccountAvatar {
    private const val SID = "passportapi"
    private const val CORE_INFO_PATH = "/pass/v2/safe/user/coreInfo"
    private val coreInfoIv = "0102030405060708".encodeToByteArray()

    suspend fun fetchIconUrl(
        credentials: MiCredentials,
        onPassTokenRotated: suspend (String) -> Unit = {},
    ): String? {
        val client = createPlatformHttpClient()
        return try {
            val exchanged = exchangePassToken(client, credentials, onPassTokenRotated)
                ?: return null
            fetchCoreInfoIcon(client, exchanged)
        } finally {
            client.close()
        }
    }

    private suspend fun exchangePassToken(
        client: HttpClient,
        credentials: MiCredentials,
        onPassTokenRotated: suspend (String) -> Unit,
    ): MiCredentials? {
        val response = client.get(
            "https://account.xiaomi.com/pass/serviceLogin?sid=$SID&_json=true&_locale=en_US",
        ) {
            header(
                "Cookie",
                "userId=${credentials.userId}; passToken=${credentials.passToken}; " +
                    "deviceId=${credentials.deviceId}",
            )
        }
        if (response.status.value !in 200..299) return null
        val obj = runCatching {
            Json.parseToJsonElement(PassportAuthUtils.stripJsonPrefix(response.bodyAsText()))
                .jsonObject
        }.getOrNull() ?: return null
        if (obj["code"]?.jsonPrimitive?.content != "0") return null
        val ssecurity = obj["ssecurity"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: return null
        val rotated = obj["passToken"]?.jsonPrimitive?.content
            ?.takeIf { it.isNotBlank() && it != credentials.passToken }
            ?: cookieValue(response, "passToken")
                ?.takeIf { it.isNotBlank() && it != credentials.passToken }
        if (rotated != null) {
            // The old passToken is retired once Xiaomi issues a new one,
            // whether or not the rest of this fetch succeeds.
            withContext(NonCancellable) { onPassTokenRotated(rotated) }
        }
        val location = obj["location"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: return null
        val serviceToken = fetchServiceToken(client, location, credentials) ?: return null
        return credentials.copy(
            ssecurity = ssecurity,
            serviceToken = serviceToken,
            passToken = rotated ?: credentials.passToken,
            cUserId = obj["cUserId"]?.jsonPrimitive?.content
                ?.takeIf { it.isNotBlank() } ?: credentials.cUserId,
        )
    }

    /** Follow the STS location manually, collecting the serviceToken cookie. */
    private suspend fun fetchServiceToken(
        client: HttpClient,
        location: String,
        credentials: MiCredentials,
    ): String? {
        var url: String? = location
        repeat(5) {
            val current = url ?: return null
            val response = client.get(current) {
                header(
                    "Cookie",
                    "userId=${credentials.userId}; deviceId=${credentials.deviceId}",
                )
            }
            cookieValue(response, "serviceToken")?.takeIf { it.isNotBlank() }
                ?.let { return it }
            url = response.headers["Location"]
        }
        return null
    }

    private fun cookieValue(response: HttpResponse, name: String): String? =
        response.headers.getAll("Set-Cookie")
            ?.firstOrNull { it.startsWith("$name=") }
            ?.substringAfter('=')?.substringBefore(';')

    private suspend fun fetchCoreInfoIcon(
        client: HttpClient,
        cred: MiCredentials,
    ): String? {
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
        val signature = Base64.encode(
            Hash.sha1(signatureInput(encrypted, cred.ssecurity).encodeToByteArray()),
        )
        val query = (encrypted + ("signature" to signature)).entries.joinToString("&") { (k, v) ->
            "$k=${v.encodeURLParameter()}"
        }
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
        return parseIconUrl(decrypted)
    }

    internal fun signatureInput(encrypted: Map<String, String>, ssecurity: String): String =
        buildString {
            append("GET&").append(CORE_INFO_PATH)
            encrypted.entries.sortedBy { it.key }.forEach { (k, v) ->
                append('&').append(k).append('=').append(v)
            }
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
