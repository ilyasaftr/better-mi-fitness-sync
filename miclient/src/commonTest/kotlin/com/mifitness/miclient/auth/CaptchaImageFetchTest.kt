package com.mifitness.miclient.auth

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.cookies.AcceptAllCookiesStorage
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Picture captcha fetch, verified against the official passport SDK
 * (XMPassport.getCaptchaImage / CaptchaView): the image is shown even
 * when no `ick` comes back, `ick` is read from a merged cookie/header
 * map, and the fetch follows redirects. A valid picture must never be
 * discarded just because `ick` was not found in a clean header.
 */
class CaptchaImageFetchTest {

    private val captchaUrl = "/pass/getCode?icodeType=login"
    private val picture = byteArrayOf(1, 2, 3)

    @Test
    fun fetchCaptchaImage_ickInMergedSetCookieHeader_returnsImageAndIck() = runTest {
        // iOS/Darwin can deliver several cookies merged into one
        // Set-Cookie header; ick is not the first cookie in it.
        val client = HttpClient(MockEngine {
            respond(
                picture,
                HttpStatusCode.OK,
                headersOf(
                    HttpHeaders.SetCookie,
                    "deviceId=abc; Domain=.xiaomi.com; Path=/, " +
                        "ick=merged-ick; Domain=.xiaomi.com; Path=/",
                ),
            )
        })
        val image = MiAuth().fetchCaptchaImage(client, captchaUrl)
        assertTrue(image.bytes.contentEquals(picture))
        assertEquals("merged-ick", image.ick)
        client.close()
    }

    @Test
    fun fetchCaptchaImage_ickOnlyInCookieStorage_returnsImageAndIck() = runTest {
        // The cookie plugin consumed Set-Cookie into storage and the
        // response headers no longer carry it.
        val storage = AcceptAllCookiesStorage()
        storage.addCookie(
            Url("https://account.xiaomi.com/"),
            Cookie(name = "ick", value = "storage-ick", domain = ".xiaomi.com", path = "/"),
        )
        val client = HttpClient(MockEngine {
            respond(picture, HttpStatusCode.OK)
        }) {
            install(HttpCookies) { this.storage = storage }
        }
        val image = MiAuth().fetchCaptchaImage(client, captchaUrl)
        assertTrue(image.bytes.contentEquals(picture))
        assertEquals("storage-ick", image.ick)
        client.close()
    }

    @Test
    fun fetchCaptchaImage_noIckAnywhere_stillReturnsImage() = runTest {
        // Official CaptchaView displays the bitmap with a null ick and
        // simply omits the ick cookie on retry.
        val client = HttpClient(MockEngine {
            respond(picture, HttpStatusCode.OK)
        })
        val image = MiAuth().fetchCaptchaImage(client, captchaUrl)
        assertTrue(image.bytes.contentEquals(picture))
        assertEquals("", image.ick)
        client.close()
    }

    @Test
    fun fetchCaptchaImage_redirectHop_followsAndKeepsIck() = runTest {
        // Official getAsStream follows redirects; the passport client
        // does not, so the fetch must hop manually and keep the ick
        // set on the redirect response.
        // The passport client is built with followRedirects = false.
        val client = HttpClient(MockEngine { request ->
            if (request.url.encodedPath.endsWith("/pass/getCode")) {
                respond(
                    "",
                    HttpStatusCode.Found,
                    headersOf(
                        HttpHeaders.Location to listOf("/pass/getCodeImage"),
                        HttpHeaders.SetCookie to listOf("ick=redirect-ick; Domain=.xiaomi.com; Path=/"),
                    ),
                )
            } else {
                respond(picture, HttpStatusCode.OK)
            }
        }) {
            followRedirects = false
        }
        val image = MiAuth().fetchCaptchaImage(client, captchaUrl)
        assertTrue(image.bytes.contentEquals(picture))
        assertEquals("redirect-ick", image.ick)
        client.close()
    }

    @Test
    fun loginWithCaptcha_blankIck_stillSubmitsAndMapsNotRegistered() = runTest {
        // A picture shown without ick must still be submittable. Xiaomi
        // answers an unregistered username with 20003 once the captcha
        // is solved, which must read as not registered, not generic.
        val storage = AcceptAllCookiesStorage()
        val client = HttpClient(MockEngine {
            respond(
                """&&&START&&&{"code":20003,"desc":"username not exist"}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }) {
            install(HttpCookies) { this.storage = storage }
        }
        val challenge = LoginResult.CaptchaRequired(
            host = MiAuth(),
            client = client,
            cookieStorage = storage,
            email = "081877222",
            password = "secret",
            sid = "miothealth",
            callback = "https://sts-hlth.io.mi.com/healthapp/sts",
            meta = MetaLoginData(sign = "sign", qs = "qs", callback = "cb"),
            captchaUrl = captchaUrl,
            captchaType = "captcha",
            deviceId = "wb_0123456789abcdef0123456789abcdef",
        )
        val error = assertFailsWith<MiAuthException> {
            challenge.submitCode("1234", "")
        }
        assertTrue(
            error.message.orEmpty().contains("not registered", ignoreCase = true),
            error.message.orEmpty(),
        )
        client.close()
    }

    @Test
    fun friendlyLoginError_notRegisteredCode_saysNotRegistered() {
        assertTrue(
            PassportAuthUtils.friendlyLoginError(20003, "username not exist")
                .contains("not registered", ignoreCase = true),
        )
    }
}
