package com.mifitness.miclient.auth

import kotlin.random.Random
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * Pure helpers for Xiaomi passport auth (no HTTP).
 * Shared by [MiAuth] login, OTP, and STS paths.
 */
object PassportAuthUtils {
    val json: Json = Json { ignoreUnknownKeys = true }

    const val DEFAULT_SID = "miothealth"
    const val DEFAULT_STS_CALLBACK = "https://sts-hlth.io.mi.com/healthapp/sts"
    const val ACCOUNT_DOMAIN = "https://account.xiaomi.com"
    const val DEFAULT_USER_AGENT = "APP/com.xiaomi.miwatch.pro APPV/3.49.1 " +
        "iosPassportSDK/4.2.64 iOS/18.7.8 MK/aVBob25lMTQsMw== " +
        "DEVT/aVBob25l DEVS/aU9T BRA/QXBwbGU= L/en_US miHSTS"

    fun stripJsonPrefix(body: String): String = body.removePrefix("&&&START&&&").trim()

    fun absUrl(url: String): String {
        if (url.isEmpty()) return ""
        return if (url.startsWith("http")) url else "https://account.xiaomi.com$url"
    }

    /** Resolves a server captcha path against the account domain (APK ACCOUNT_DOMAIN). */
    fun absCaptchaUrl(url: String): String {
        if (url.isEmpty()) return ""
        return if (url.startsWith("http")) url else "$ACCOUNT_DOMAIN$url"
    }

    /** Picture codes the user can type; blank type is also a picture (working session proves it). */
    fun isPictureCaptchaType(type: String): Boolean =
        type.isBlank() || type == "captcha" || type == "captchaView" || type == "manMachine"

    fun resolveRegion(countryCode: String): String = when (countryCode.uppercase()) {
        "CN" -> "cn"
        "IN" -> "i2"
        "RU" -> "ru"
        "US", "BR", "CA", "MX" -> "us"
        "DE", "GB", "FR", "IT", "ES", "NL", "PL", "SE", "NO", "DK", "FI", "AT", "CH", "BE" -> "de"
        else -> "sg"
    }

    fun inferMaskedEmail(email: String): String {
        val parts = email.split("@")
        if (parts.size != 2 || parts[0].length < 3) return email
        return "${parts[0].take(3)}***@${parts[1]}"
    }

    /**
     * Classifies a non-zero passToken-refresh `serviceLogin` code.
     *
     * Only 70016 (authenticate failed) means the passToken is dead and only a fresh
     * sign-in helps — the APK maps it to InvalidCredentialException with no recovery.
     * Anything else (rate limit 70022, captcha 87001/81003, …) is transient: the stored
     * passToken may still be fine, so it must stay retryable instead of logging the
     * user out.
     */
    fun passTokenRefreshFailureKind(code: Int): MiAuthException.Kind =
        if (code == 70016) MiAuthException.Kind.InvalidCredential else MiAuthException.Kind.StsFailed

    fun friendlyLoginError(code: Int, desc: String): String = when (code) {
        // APK RESULT_CODE_USERNAME: distinct not-registered outcome,
        // reached once any picture captcha has been solved.
        20003 -> "This phone number or email is not registered with Xiaomi. Check it and try again."
        70016 -> "Incorrect email or password, or too many attempts. Wait a few minutes and try again."
        70022 -> "Login rate-limited by Xiaomi. Wait a few minutes, or use browser login."
        81003 -> "Captcha required — use the browser login flow instead."
        87001 -> "Two-factor authentication required — use the browser login flow."
        else -> "Login failed (code $code): $desc"
    }

    fun friendlySendOtpError(code: Int, desc: String): String = when (code) {
        70022 -> "Verification code is rate-limited by Xiaomi. Wait a while or use browser login."
        else -> "Could not send verification code (code $code): $desc"
    }

    /**
     * Parses `identity/list` options into verification channels.
     *
     * Xiaomi reports the channels an account can actually verify with as
     * flag values: 4 = phone (SMS), 8 = email. Assuming email for every
     * account breaks phone-primary accounts (common on CN), where the email
     * code is sent but verification is rejected. Unknown flags are ignored;
     * an empty/unparseable response yields an empty list so callers can fall
     * back to their previous default instead of guessing here.
     */
    fun parseIdentityOptions(body: String): List<OtpChannel> {
        val obj = try {
            json.parseToJsonElement(stripJsonPrefix(body)).jsonObject
        } catch (_: Exception) {
            return emptyList()
        }
        val options = try {
            obj["options"]?.jsonArray
        } catch (_: Exception) {
            null
        } ?: return emptyList()
        val flags = options.mapNotNull { element ->
            try {
                element.jsonPrimitive.intOrNull
                    ?: element.jsonPrimitive.content.toIntOrNull()
            } catch (_: Exception) {
                null
            }
        }.toSet()
        return OtpChannel.entries.filter { it.flag in flags }
    }

    fun friendlyCaptchaError(code: Int, desc: String): String = when (code) {
        87001 -> "That code did not match the picture — a fresh picture is shown, try again."
        70022 -> "Captcha is rate-limited by Xiaomi. Wait a few minutes, or use browser login."
        else -> "Captcha check failed (code $code): $desc"
    }

    fun extractCookieValue(setCookieHeaders: List<String>?, name: String): String? {
        return setCookieHeaders
            ?.firstOrNull { it.startsWith("$name=") || it.contains("$name=") }
            ?.substringAfter("$name=")
            ?.substringBefore(";")
    }

    /** Cookie values passport uses to signal "this credential is gone". */
    private val DEAD_COOKIE_VALUES = setOf("", "-", "expired", "deleted", "null")

    /**
     * Strict `Set-Cookie` lookup: matches only the cookie **name** (first `name=value` pair),
     * skips deletion cookies (`Max-Age=0`, empty/`EXPIRED` values).
     *
     * Needed because passport rotates `passToken` via `Set-Cookie` on `serviceLogin`
     * (APK merges response cookies into its header map — see `SimpleRequest.parseCookies`,
     * then reads them with `StringContent.getHeader("passToken")`).
     */
    fun setCookieValue(setCookieHeaders: List<String>, name: String): String? {
        for (header in setCookieHeaders) {
            // Some engines (iOS/Darwin) merge several cookies into one
            // Set-Cookie header: "a=1; Path=/, ick=2; Path=/". Split on
            // ", name=" boundaries only, so an Expires date comma
            // ("Wed, 21 Oct ...") never starts a new cookie.
            for (cookie in header.split(MERGED_COOKIE_BOUNDARY)) {
                val firstPair = cookie.substringBefore(';').trim()
                val eq = firstPair.indexOf('=')
                if (eq <= 0) continue
                if (!firstPair.substring(0, eq).trim().equals(name, ignoreCase = true)) continue
                if (Regex("""max-age\s*=\s*0(\D|$)""", RegexOption.IGNORE_CASE).containsMatchIn(cookie)) continue
                val value = firstPair.substring(eq + 1).trim().trim('"')
                if (value.lowercase() in DEAD_COOKIE_VALUES) continue
                return value
            }
        }
        return null
    }

    private val MERGED_COOKIE_BOUNDARY = Regex(""",\s*(?=[A-Za-z0-9!#$%&'*+\-.^_`|~]+=)""")

    fun parseJsonField(jsonString: String, field: String): String {
        return try {
            json.parseToJsonElement(jsonString).jsonObject[field]?.jsonPrimitive?.content ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    fun jsonUserId(obj: JsonObject): String {
        val el = obj["userId"] ?: return ""
        return try {
            el.jsonPrimitive.long.toString()
        } catch (_: Exception) {
            el.jsonPrimitive.content
        }
    }

    /** Matches Mi browser `d=` style ids: wb_ + 32 hex chars. */
    fun generateDeviceId(): String {
        val hex = buildString(32) {
            repeat(32) {
                append("0123456789abcdef"[Random.nextInt(16)])
            }
        }
        return "wb_$hex"
    }

    fun parseContext(url: String): String {
        val regex = Regex("[?&]context=([^&]+)")
        return regex.find(url)?.groupValues?.get(1) ?: ""
    }
}
