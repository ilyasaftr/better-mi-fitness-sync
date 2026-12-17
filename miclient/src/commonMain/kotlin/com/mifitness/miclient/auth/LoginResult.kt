package com.mifitness.miclient.auth

import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.AcceptAllCookiesStorage
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.Cookie
import io.ktor.http.Parameters
import io.ktor.http.Url
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Identity verification channel Xiaomi offers for an account.
 *
 * [flag] is the value `identity/list` reports in its `options` array and
 * the `_flag` verification posts carry: 4 = phone (SMS), 8 = email.
 */
enum class OtpChannel(val flag: Int, val sendPath: String, val verifyPath: String) {
    Phone(4, "sendPhoneTicket", "verifyPhone"),
    Email(8, "sendEmailTicket", "verifyEmail"),
}

/**
 * A typed picture captcha the user can solve in the shared captcha step.
 * Implemented by the password-login challenge and by the OTP-send
 * challenge, so both flows reuse one image load, refresh, and submit UI.
 */
interface PictureCaptcha {
    val captchaUrl: String
    val captchaType: String
    val isPictureCaptcha: Boolean get() = PassportAuthUtils.isPictureCaptchaType(captchaType)

    /** Downloads the image on the challenge session; `ick` stays bound to it. */
    suspend fun fetchImage(): LoginResult.CaptchaImage
}

/** Outcome of asking Xiaomi to send an OTP ticket. */
sealed class SendOtpResult {
    /** The code was sent; the user can type it now. */
    data object Sent : SendOtpResult()

    /**
     * Xiaomi wants a picture captcha before it sends the code (APK
     * NeedCaptchaException: 87001 wrong/need captcha, 20031 need captcha,
     * carrying `captchaUrl`/`info` plus `type`). Solve [challenge], then
     * its submit retries the same send on the same OTP session.
     */
    data class CaptchaRequired(val challenge: OtpSendCaptcha) : SendOtpResult()
}

/**
 * Picture captcha gating an OTP send, bound to the [LoginResult.OtpRequired]
 * session that asked for the code. The retry must stay on that session:
 * the `ick` from the picture and the identity context belong to it.
 */
class OtpSendCaptcha internal constructor(
    private val otp: LoginResult.OtpRequired,
    val channel: OtpChannel,
    override val captchaUrl: String,
    override val captchaType: String,
) : PictureCaptcha {
    override suspend fun fetchImage(): LoginResult.CaptchaImage =
        otp.fetchCaptchaImage(captchaUrl)

    /** Retries the send with the typed code; a wrong code returns a fresh challenge. */
    suspend fun submitCode(code: String, ick: String): SendOtpResult =
        otp.sendOtp(channel, icode = code.trim(), ick = ick)
}

/** Result of a login attempt. */
sealed class LoginResult {
    data class Success(val credentials: MiCredentials) : LoginResult()

    /** Captcha image bytes plus the `ick` session token from its response headers. */
    data class CaptchaImage(val bytes: ByteArray, val ick: String) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CaptchaImage) return false
            return bytes.contentEquals(other.bytes) && ick == other.ick
        }

        override fun hashCode(): Int = 31 * bytes.contentHashCode() + ick.hashCode()
    }

    /**
     * Mi requires a typed picture captcha. Call [fetchImage], show the bytes,
     * then [submitCode]. Holds the live HTTP session so the `ick` binding is kept.
     */
    data class CaptchaRequired(
        private val host: MiAuthHost,
        internal val client: HttpClient,
        internal val cookieStorage: AcceptAllCookiesStorage,
        val email: String,
        internal val password: String,
        internal val sid: String,
        internal val callback: String,
        internal val meta: MetaLoginData,
        override val captchaUrl: String,
        override val captchaType: String,
        val deviceId: String,
    ) : LoginResult(), PictureCaptcha {

        /** Downloads the image on this challenge's client; `ick` stays bound to it. */
        override suspend fun fetchImage(): CaptchaImage = host.fetchCaptchaImage(client, captchaUrl)

        /** Retries password login with the typed code on the same session. */
        suspend fun submitCode(code: String, ick: String): LoginResult =
            host.loginWithCaptcha(this, code.trim(), ick)
    }

    /**
     * Mi requires OTP. Call [sendOtp], then [verifyOtp].
     * Holds the live HTTP session so verification trust is not lost.
     */
    data class OtpRequired(
        private val host: MiAuthHost,
        internal val client: HttpClient,
        internal val cookieStorage: AcceptAllCookiesStorage,
        val email: String,
        internal val password: String,
        internal val sid: String,
        internal val callback: String,
        val notificationUrl: String,
        val maskedTarget: String,
        val deviceId: String,
    ) : LoginResult() {

        private val json = PassportAuthUtils.json
        private val userAgent = PassportAuthUtils.DEFAULT_USER_AGENT
        private val locale: String = deviceLocaleTag()
        private var sessionWarmed = false
        private var cachedChannels: List<OtpChannel>? = null

        // Passport trust-binding material captured on verify success.
        internal var lastStep1Token: String = ""
            private set
        internal var lastMeta: MetaLoginData? = null
            private set

        /**
         * Channels Xiaomi offers for this account, from `identity/list`.
         *
         * Phone-primary accounts (common on CN) may not offer email at all,
         * or may reject an email code even when one is sent, so the channel
         * must come from Xiaomi instead of being assumed. Falls back to
         * email when the list cannot be read, preserving previous behavior.
         */
        suspend fun availableChannels(): List<OtpChannel> {
            cachedChannels?.let { return it }
            warmVerificationSession()
            val channels = cachedChannels?.takeIf { it.isNotEmpty() }
                ?: listOf(OtpChannel.Email)
            cachedChannels = channels
            return channels
        }

        /**
         * Asks Xiaomi to send the code on [channel].
         *
         * Xiaomi can gate the send itself behind a picture captcha
         * (87001/20031 with a captcha URL, the APK NeedCaptchaException
         * shape). That is a solvable step, not a send failure, so it
         * returns [SendOtpResult.CaptchaRequired] bound to this session
         * instead of throwing and dropping the captcha URL. Solving it
         * retries here with [icode] as the typed code and [ick] as the
         * picture session token, sent as the `ick` cookie the APK posts
         * alongside `icode` and kept in the form for the identity page.
         */
        suspend fun sendOtp(
            channel: OtpChannel = OtpChannel.Email,
            icode: String = "",
            ick: String = "",
        ): SendOtpResult {
            if (notificationUrl.isEmpty()) {
                throw MiAuthException("No verification session from Xiaomi — try browser login.")
            }
            warmVerificationSession()
            // A captcha retry must not re-warm the channel page between
            // fetching the picture and posting its code: the session and
            // mask are already warm, and the ick binding is the state
            // that matters now.
            if (icode.isBlank()) warmChannelMask(channel)
            if (ick.isNotBlank()) PassportHttpSession.seedIckCookie(cookieStorage, ick)

            val response = client.submitForm(
                url = identityAuthUrl(channel.sendPath),
                formParameters = Parameters.build {
                    append("retry", "0")
                    append("icode", icode)
                    append("_json", "true")
                    val formIck = ick.ifBlank { ickCookie().orEmpty() }
                    if (formIck.isNotBlank()) append("ick", formIck)
                },
            ) {
                header("User-Agent", userAgent)
                header("Referer", verifyPageUrl(channel))
                header("X-Requested-With", "XMLHttpRequest")
            }
            val body = PassportAuthUtils.stripJsonPrefix(response.bodyAsText())
            val obj = json.parseToJsonElement(body).jsonObject
            val code = obj["code"]?.jsonPrimitive?.content?.toIntOrNull()
                ?: obj["code"]?.jsonPrimitive?.int
                ?: -1
            if (code == 0) return SendOtpResult.Sent
            val desc = obj["desc"]?.jsonPrimitive?.content
                ?: obj["description"]?.jsonPrimitive?.content
                ?: "unknown"
            captchaChallengeOrNull(code, channel, obj)?.let {
                return SendOtpResult.CaptchaRequired(it)
            }
            throw MiAuthException(
                PassportAuthUtils.friendlySendOtpError(code, desc),
                businessCode = code,
            )
        }

        /** Captcha image on this OTP session, shared with the password flow. */
        internal suspend fun fetchCaptchaImage(captchaUrl: String): CaptchaImage =
            host.fetchCaptchaImage(client, captchaUrl)

        /**
         * The send-ticket captcha shape: 87001 (wrong or missing captcha)
         * and 20031 (need captcha) carry the picture in `captchaUrl`, or
         * in `info` on the ticket endpoints the APK reads it from there,
         * plus an optional `type`. No picture URL means nothing typable
         * to show, so the caller keeps the plain send error.
         */
        private fun captchaChallengeOrNull(
            code: Int,
            channel: OtpChannel,
            obj: JsonObject,
        ): OtpSendCaptcha? {
            if (code != 87001 && code != 20031) return null
            fun field(name: String): String =
                obj[name]?.jsonPrimitive?.content.orEmpty()
                    .takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
                    .orEmpty()
            val captchaPath = field("captchaUrl").ifBlank {
                field("info").takeIf { it.startsWith("/") || it.startsWith("http") }.orEmpty()
            }
            if (captchaPath.isBlank()) return null
            return OtpSendCaptcha(
                otp = this,
                channel = channel,
                captchaUrl = PassportAuthUtils.absCaptchaUrl(captchaPath),
                captchaType = field("type"),
            )
        }

        /**
         * Verifies the OTP on [channel], marks this device as trusted,
         * completes identity redirects, then re-auths on the **same** cookie
         * jar + deviceId to mint serviceToken.
         */
        suspend fun verifyOtp(
            code: String,
            channel: OtpChannel = OtpChannel.Email,
        ): MiCredentials {
            warmVerificationSession()

            val response = client.submitForm(
                url = identityAuthUrl(channel.verifyPath, flag = channel.flag),
                formParameters = Parameters.build {
                    append("_flag", channel.flag.toString())
                    append("ticket", code.trim())
                    append("trust", "true")
                    append("_json", "true")
                    ickCookie()?.let { append("ick", it) }
                },
            ) {
                header("User-Agent", userAgent)
                header("Referer", verifyPageUrl(channel))
                header("X-Requested-With", "XMLHttpRequest")
            }
            val body = PassportAuthUtils.stripJsonPrefix(response.bodyAsText())
            val obj = json.parseToJsonElement(body).jsonObject
            val verifyCode = obj["code"]?.jsonPrimitive?.content?.toIntOrNull()
                ?: obj["code"]?.jsonPrimitive?.int
                ?: -1
            if (verifyCode != 0) {
                val desc = obj["desc"]?.jsonPrimitive?.content
                    ?: obj["description"]?.jsonPrimitive?.content
                    ?: "verification failed"
                throw MiAuthException("Verification failed (code $verifyCode): $desc")
            }

            val location = obj["location"]?.jsonPrimitive?.content
            if (!location.isNullOrEmpty()) {
                try {
                    host.followRedirectsCollectingServiceToken(
                        client,
                        PassportAuthUtils.absUrl(location),
                    )
                } catch (_: Exception) {
                    // Some locations are SPA pages, not STS — still continue.
                }
            } else {
                try {
                    val context = PassportAuthUtils.parseContext(notificationUrl)
                    if (context.isNotEmpty()) {
                        client.get(identityListUrl(context)) {
                            header("User-Agent", userAgent)
                            header("Referer", notificationUrl)
                        }
                    }
                } catch (_: Exception) {
                }
            }

            val inlineUserId = obj["userId"]?.jsonPrimitive?.content
            val inlinePass = obj["passToken"]?.jsonPrimitive?.content
            // Passport device trust binding: verify hands back step1Token
            // (response cookie/header) plus an optional fresh _sign/qs/callback triplet.
            val setCookies = (response.headers.getAll("Set-Cookie") ?: emptyList()) +
                (response.headers.getAll("set-cookie") ?: emptyList())
            lastStep1Token = PassportAuthUtils.setCookieValue(setCookies, "step1Token")
                ?: response.headers["step1Token"].orEmpty()
            val freshSign = obj["_sign"]?.jsonPrimitive?.content.orEmpty()
            val freshQs = obj["qs"]?.jsonPrimitive?.content.orEmpty()
            val freshCallback = obj["callback"]?.jsonPrimitive?.content.orEmpty()
            lastMeta = if (freshSign.isNotEmpty() && freshQs.isNotEmpty() && freshCallback.isNotEmpty()) {
                MetaLoginData(sign = freshSign, qs = freshQs, callback = freshCallback)
            } else {
                null
            }
            if (!inlineUserId.isNullOrEmpty() && !inlinePass.isNullOrEmpty()) {
                cookieStorage.addCookie(
                    Url("https://account.xiaomi.com/"),
                    Cookie(name = "userId", value = inlineUserId, domain = ".xiaomi.com", path = "/"),
                )
                cookieStorage.addCookie(
                    Url("https://account.xiaomi.com/"),
                    Cookie(name = "passToken", value = inlinePass, domain = ".xiaomi.com", path = "/"),
                )
            }

            return host.finishLoginAfterOtp(
                client = client,
                cookieStorage = cookieStorage,
                email = email,
                password = password,
                deviceId = deviceId,
                sid = sid,
                callback = callback,
                step1Token = lastStep1Token,
                meta = lastMeta,
                step2code = code.trim(),
                userId = inlineUserId.orEmpty(),
            )
        }

        private fun identityListUrl(context: String): String =
            "https://account.xiaomi.com/identity/list" +
                "?sid=$sid&supportedMask=0&_locale=$locale&context=$context"

        /**
         * Send/verify posts carry the identity session binding as query
         * params (sid/context/mask/locale), matching Xiaomi's own identity
         * page. Without the context, a code can be sent yet rejected at
         * verify time on accounts whose identity session is context-bound.
         */
        private fun identityAuthUrl(path: String, flag: Int? = null): String {
            val context = PassportAuthUtils.parseContext(notificationUrl)
            val flagParam = flag?.let { "&_flag=$it" }.orEmpty()
            return "https://account.xiaomi.com/identity/auth/$path" +
                "?_dc=${currentTimeMs()}&sid=$sid&context=$context&mask=0&_locale=$locale$flagParam"
        }

        private fun verifyPageUrl(channel: OtpChannel): String = notificationUrl
            .replace("/identity/authStart", "/identity/${channel.verifyPath}")
            .replace("/fe/service/identity/authStart", "/fe/service/identity/${channel.verifyPath}")

        private suspend fun ickCookie(): String? =
            cookieStorage.get(Url("https://account.xiaomi.com/"))
                .firstOrNull { it.name == "ick" }?.value?.takeIf { it.isNotBlank() }

        private suspend fun warmChannelMask(channel: OtpChannel) {
            try {
                client.get(
                    "https://account.xiaomi.com/identity/auth/${channel.verifyPath}" +
                        "?_flag=${channel.flag}&_json=true",
                ) {
                    header("User-Agent", userAgent)
                    header("Referer", notificationUrl)
                }
            } catch (_: Exception) {
            }
        }

        private suspend fun warmVerificationSession() {
            if (notificationUrl.isEmpty()) return
            if (sessionWarmed) return
            sessionWarmed = true

            try {
                client.get(notificationUrl) { header("User-Agent", userAgent) }
            } catch (_: Exception) {
            }

            val context = PassportAuthUtils.parseContext(notificationUrl)
            if (context.isNotEmpty()) {
                try {
                    val response = client.get(identityListUrl(context)) {
                        header("User-Agent", userAgent)
                        header("Referer", notificationUrl)
                    }
                    // identity/list also sets the identity_session cookie the
                    // verify post needs; the shared jar keeps it either way.
                    cachedChannels = PassportAuthUtils.parseIdentityOptions(response.bodyAsText())
                } catch (_: Exception) {
                }
            }
        }

        private fun currentTimeMs(): Long =
            com.mifitness.miclient.crypto.currentUnixSeconds() * 1000
    }
}

/**
 * Host used by OTP challenge to finish login without depending on the full [MiAuth] type.
 */
interface MiAuthHost {
    suspend fun fetchCaptchaImage(client: HttpClient, captchaUrl: String): LoginResult.CaptchaImage

    suspend fun loginWithCaptcha(
        challenge: LoginResult.CaptchaRequired,
        code: String,
        ick: String,
    ): LoginResult

    suspend fun finishLoginAfterOtp(
        client: HttpClient,
        cookieStorage: AcceptAllCookiesStorage,
        email: String,
        password: String,
        deviceId: String,
        sid: String,
        callback: String,
        step1Token: String = "",
        meta: MetaLoginData? = null,
        step2code: String = "",
        userId: String = "",
    ): MiCredentials

    suspend fun followRedirectsCollectingServiceToken(
        client: HttpClient,
        startUrl: String,
    ): Pair<String, String>
}

/**
 * Passport / STS failures.
 * [kind] lets the app decide re-login vs verification vs retry without parsing messages.
 */
class MiAuthException(
    message: String,
    val kind: Kind = Kind.Generic,
    val notificationUrl: String? = null,
    val businessCode: Int? = null,
) : Exception(message) {
    enum class Kind {
        Generic,
        /** passToken rejected / missing — full sign-in required. */
        InvalidCredential,
        /** Xiaomi securityStatus / notification challenge. */
        NeedsVerification,
        MissingDeviceId,
        MissingPassToken,
        StsFailed,
    }
}
