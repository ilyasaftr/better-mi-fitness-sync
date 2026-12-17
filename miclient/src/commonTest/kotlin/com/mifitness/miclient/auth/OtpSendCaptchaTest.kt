package com.mifitness.miclient.auth

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.cookies.AcceptAllCookiesStorage
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.client.request.forms.FormDataContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Xiaomi can gate the OTP send itself behind a picture captcha
 * (87001/20031 with a captcha URL). That must surface as a solvable
 * challenge on the same OTP session, not a generic send failure.
 */
class OtpSendCaptchaTest {

    private data class Recorded(
        val path: String,
        val body: String,
        val cookie: String,
    )

    private class Harness(
        val otp: LoginResult.OtpRequired,
        val client: HttpClient,
        val requests: List<Recorded>,
    )

    /**
     * Mock identity session: [sendResponse] answers each send-ticket post
     * from its form body; getCode rotates a fresh picture and `ick` per
     * fetch, like the real endpoint.
     */
    private fun harness(
        sendResponse: (path: String, body: String) -> String,
    ): Harness {
        val requests = mutableListOf<Recorded>()
        var pictureCount = 0
        val cookieStorage = AcceptAllCookiesStorage()
        val engine = MockEngine { request ->
            val form = (request.body as? FormDataContent)?.formData
            val body = listOf("retry", "icode", "_json", "ick")
                .mapNotNull { key -> form?.get(key)?.let { value -> key + "=" + value } }
                .joinToString("&")
            requests += Recorded(
                path = request.url.encodedPath,
                body = body,
                cookie = request.headers[HttpHeaders.Cookie].orEmpty(),
            )
            when {
                request.url.encodedPath.endsWith("/identity/list") -> respond(
                    """{"code":0,"options":[4,8]}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
                request.url.encodedPath.contains("sendEmailTicket") ||
                    request.url.encodedPath.contains("sendPhoneTicket") -> respond(
                    sendResponse(request.url.encodedPath, body),
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
                request.url.encodedPath.endsWith("/pass/getCode") -> {
                    pictureCount++
                    respond(
                        byteArrayOf(pictureCount.toByte()),
                        HttpStatusCode.OK,
                        headersOf(
                            HttpHeaders.SetCookie,
                            "ick=ick-$pictureCount; Domain=.xiaomi.com; Path=/",
                        ),
                    )
                }
                else -> respond("", HttpStatusCode.OK)
            }
        }
        val client = HttpClient(engine) {
            install(HttpCookies) { storage = cookieStorage }
        }
        val otp = LoginResult.OtpRequired(
            host = RealCaptchaHost(),
            client = client,
            cookieStorage = cookieStorage,
            email = "user@example.com",
            password = "pw",
            sid = "miothealth",
            callback = "https://sts-hlth.io.mi.com/healthapp/sts",
            notificationUrl = "https://account.xiaomi.com/identity/authStart?context=ctx123",
            maskedTarget = "use***@example.com",
            deviceId = "wb_0123456789abcdef0123456789abcdef",
        )
        return Harness(otp, client, requests)
    }

    @Test
    fun sendOtp_captchaResponse_surfacesChallengeInsteadOfGenericFailure() = runTest {
        val h = harness { _, _ ->
            """&&&START&&&{"code":87001,"desc":"need captcha",""" +
                """"captchaUrl":"/pass/getCode?icodeType=identity","type":"captcha"}"""
        }
        try {
            val result = h.otp.sendOtp(OtpChannel.Email)
            val challenge = assertIs<SendOtpResult.CaptchaRequired>(result).challenge
            assertEquals(OtpChannel.Email, challenge.channel)
            assertEquals(
                "https://account.xiaomi.com/pass/getCode?icodeType=identity",
                challenge.captchaUrl,
            )
            assertEquals("captcha", challenge.captchaType)
            assertTrue(challenge.isPictureCaptcha)
        } finally {
            h.client.close()
        }
    }

    @Test
    fun otpSendCaptcha_wrongCodeGetsFreshPictureThenCorrectCodeSends() = runTest {
        val h = harness { _, body ->
            when {
                body.contains("icode=1234") -> """{"code":0,"desc":"ok"}"""
                body.contains("icode=wrong") ->
                    """{"code":87001,"desc":"wrong captcha",""" +
                        """"captchaUrl":"/pass/getCode?icodeType=identity&fresh=1","type":"captcha"}"""
                else ->
                    """{"code":87001,"desc":"need captcha",""" +
                        """"captchaUrl":"/pass/getCode?icodeType=identity","type":"captcha"}"""
            }
        }
        try {
            val first = assertIs<SendOtpResult.CaptchaRequired>(
                h.otp.sendOtp(OtpChannel.Email),
            ).challenge
            val firstImage = first.fetchImage()
            assertEquals("ick-1", firstImage.ick)
            assertTrue(firstImage.bytes.isNotEmpty())

            // Wrong code: a fresh challenge with a fresh picture URL.
            val second = assertIs<SendOtpResult.CaptchaRequired>(
                first.submitCode("wrong", firstImage.ick),
            ).challenge
            assertTrue(second.captchaUrl.contains("fresh=1"), second.captchaUrl)
            val wrongPost = h.requests.last { it.path.contains("sendEmailTicket") }
            assertTrue(wrongPost.body.contains("icode=wrong"), wrongPost.body)
            assertTrue(wrongPost.body.contains("ick=ick-1"), wrongPost.body)
            assertTrue(wrongPost.cookie.contains("ick=ick-1"), wrongPost.cookie)

            val secondImage = second.fetchImage()
            assertEquals("ick-2", secondImage.ick)
            val sent = second.submitCode("1234", secondImage.ick)
            assertIs<SendOtpResult.Sent>(sent)
            val sentPost = h.requests.last { it.path.contains("sendEmailTicket") }
            assertTrue(sentPost.body.contains("icode=1234"), sentPost.body)
            assertTrue(sentPost.body.contains("ick=ick-2"), sentPost.body)
            assertTrue(sentPost.cookie.contains("ick=ick-2"), sentPost.cookie)
        } finally {
            h.client.close()
        }
    }

    @Test
    fun sendOtp_phoneNeedCaptchaInfoShape_surfacesChallenge() = runTest {
        // Ticket endpoints in the APK also carry the picture in `info`
        // under 20031 (need captcha), not only `captchaUrl` under 87001.
        val h = harness { _, _ ->
            """{"code":20031,"desc":"need captcha",""" +
                """"info":"/pass/getCode?icodeType=identity","type":"manMachine"}"""
        }
        try {
            val challenge = assertIs<SendOtpResult.CaptchaRequired>(
                h.otp.sendOtp(OtpChannel.Phone),
            ).challenge
            assertEquals(OtpChannel.Phone, challenge.channel)
            assertEquals(
                "https://account.xiaomi.com/pass/getCode?icodeType=identity",
                challenge.captchaUrl,
            )
            assertTrue(challenge.isPictureCaptcha)
        } finally {
            h.client.close()
        }
    }

    @Test
    fun sendOtp_plainSuccess_isSent() = runTest {
        val h = harness { _, _ -> """{"code":0,"desc":"ok"}""" }
        try {
            assertIs<SendOtpResult.Sent>(h.otp.sendOtp(OtpChannel.Email))
        } finally {
            h.client.close()
        }
    }

    @Test
    fun sendOtp_rateLimited_stillThrowsSendError() = runTest {
        val h = harness { _, _ -> """{"code":70022,"desc":"too many"}""" }
        try {
            val e = assertFailsWith<MiAuthException> { h.otp.sendOtp(OtpChannel.Email) }
            assertTrue(e.message.orEmpty().contains("rate-limited"), e.message.orEmpty())
            assertEquals(70022, e.businessCode)
        } finally {
            h.client.close()
        }
    }

    @Test
    fun sendOtp_captchaCodeWithoutPictureUrl_stillThrowsSendError() = runTest {
        // Nothing typable to show: keep the plain error instead of
        // inventing a picture URL Xiaomi did not issue.
        val h = harness { _, _ -> """{"code":87001,"desc":"need captcha"}""" }
        try {
            val e = assertFailsWith<MiAuthException> { h.otp.sendOtp(OtpChannel.Email) }
            assertTrue(e.message.orEmpty().contains("87001"), e.message.orEmpty())
        } finally {
            h.client.close()
        }
    }

    /** Reuses the real captcha image fetch so the ick rotation is exercised. */
    private class RealCaptchaHost : MiAuthHost {
        private val miAuth = MiAuth()

        override suspend fun fetchCaptchaImage(
            client: HttpClient,
            captchaUrl: String,
        ): LoginResult.CaptchaImage = miAuth.fetchCaptchaImage(client, captchaUrl)

        override suspend fun loginWithCaptcha(
            challenge: LoginResult.CaptchaRequired,
            code: String,
            ick: String,
        ): LoginResult = throw MiAuthException("not used")

        override suspend fun finishLoginAfterOtp(
            client: HttpClient,
            cookieStorage: AcceptAllCookiesStorage,
            email: String,
            password: String,
            deviceId: String,
            sid: String,
            callback: String,
            step1Token: String,
            meta: MetaLoginData?,
            step2code: String,
            userId: String,
        ): MiCredentials = throw MiAuthException("not used")

        override suspend fun followRedirectsCollectingServiceToken(
            client: HttpClient,
            startUrl: String,
        ): Pair<String, String> = "" to ""
    }
}
