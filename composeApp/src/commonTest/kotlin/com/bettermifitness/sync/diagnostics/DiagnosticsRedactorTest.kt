package com.bettermifitness.sync.diagnostics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticsRedactorTest {

    @Test
    fun labeledCredentialFieldsLoseTheirValues() {
        val input = "login failed passToken=FAKEPASS123 serviceToken: FAKESERVICE456 " +
            "ssecurity=FAKESECURITY789 password=hunter2fake cUserId=99887766 " +
            "userId=1122334455 accountId=1122334455 deviceId=FAKEDEVICE42"
        val out = DiagnosticsRedactor.redact(input)
        for (secret in listOf(
            "FAKEPASS123", "FAKESERVICE456", "FAKESECURITY789", "hunter2fake",
            "99887766", "1122334455", "FAKEDEVICE42",
        )) {
            assertFalse(out.contains(secret), "leaked $secret in: $out")
        }
        assertTrue(out.contains("passToken=[redacted]"))
        assertTrue(out.contains("login failed"))
    }

    @Test
    fun jsonStyleSecretsLoseTheirValues() {
        val input = """{"passToken":"FAKEPASS123","region":"cn","password":"hunter2fake"}"""
        val out = DiagnosticsRedactor.redact(input)
        assertFalse(out.contains("FAKEPASS123"))
        assertFalse(out.contains("hunter2fake"))
        assertTrue(out.contains(""""region":"cn""""))
    }

    @Test
    fun cookieAndAuthorizationHeadersGoToEndOfLine() {
        val input = "Cookie: serviceToken=FAKECOOKIE1; userId=1122334455; locale=en\n" +
            "Authorization: Bearer FAKEBEARERTOKEN\n" +
            "next line stays"
        val out = DiagnosticsRedactor.redact(input)
        assertFalse(out.contains("FAKECOOKIE1"))
        assertFalse(out.contains("1122334455"))
        assertFalse(out.contains("FAKEBEARERTOKEN"))
        assertTrue(out.contains("next line stays"))
    }

    @Test
    fun bearerAndBasicCredentialsAreRemoved() {
        val out = DiagnosticsRedactor.redact(
            "retry with Bearer FAKEBEARER123 and Basic RkFLRTpTQ1JFVA==",
        )
        assertFalse(out.contains("FAKEBEARER123"))
        assertFalse(out.contains("RkFLRTpTQ1JFVA=="))
    }

    @Test
    fun verificationUrlQueryIsStripped() {
        val input = "Verify at: https://account.xiaomi.com/identity/authStart" +
            "?context=FAKECONTEXT&ticket=FAKETICKET&_locale=en"
        val out = DiagnosticsRedactor.redact(input)
        assertFalse(out.contains("FAKECONTEXT"))
        assertFalse(out.contains("FAKETICKET"))
        assertTrue(out.contains("https://account.xiaomi.com/identity/authStart?[redacted]"))
    }

    @Test
    fun urlUserinfoIsStripped() {
        val out = DiagnosticsRedactor.redact("GET https://fakeuser:fakepass@example.com/path failed")
        assertFalse(out.contains("fakeuser"))
        assertFalse(out.contains("fakepass"))
        assertTrue(out.contains("https://example.com/path"))
    }

    @Test
    fun emailAddressesAreRemoved() {
        val out = DiagnosticsRedactor.redact("code sent to fake.person+test@example.co.id today")
        assertFalse(out.contains("fake.person"))
        assertFalse(out.contains("example.co.id"))
        assertTrue(out.contains("code sent to [redacted] today"))
    }

    @Test
    fun labeledEmailAndPhoneAreRemoved() {
        val out = DiagnosticsRedactor.redact("email=fake@example.com phone=+6281234567890")
        assertFalse(out.contains("fake@example.com"))
        assertFalse(out.contains("6281234567890"))
    }

    @Test
    fun jwtAndLongOpaqueTokensAreRemoved() {
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMTIyMzM0NDU1In0.FAKESIGNATUREPART"
        val opaque = "FAKEOPAQUETOKEN0123456789abcdefghijklmnop"
        val out = DiagnosticsRedactor.redact("auth $jwt bare $opaque end")
        assertFalse(out.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse(out.contains(opaque))
        assertTrue(out.contains("end"))
    }

    @Test
    fun knownIdentifierIsRemovedWhereverItAppears() {
        val out = DiagnosticsRedactor.redact(
            "run for account 1122334455 failed; owner=1122334455",
            knownIdentifiers = listOf("1122334455"),
        )
        assertFalse(out.contains("1122334455"))
    }

    @Test
    fun ordinaryDiagnosticsTextSurvives() {
        val input = """
            ingest metric=heart_rate source=MI_CLOUD fetched=120 mapped=118 inserted=100 duplicate=18 corrected=0
            destination-write unreadable family=weight metric=weight fingerprint=mifit-weight-1700000000 error=unreadable
            history-probe before=1700000000 keys=[heart_rate=ok,steps=empty] decision=continue
            sync-run inserted=100 written=98 failed=2 error=Mi cloud error (70016)
            """.trimIndent()
        assertEquals(input, DiagnosticsRedactor.redact(input))
    }

    @Test
    fun signingAndCodeLabelsLoseTheirValues() {
        val input = "nonce=FAKENONCE1 _sign=FAKESIGN2 signature: FAKESIG3 " +
            "code=123456 verification_code=654321 verificationCode=111222"
        val out = DiagnosticsRedactor.redact(input)
        for (secret in listOf(
            "FAKENONCE1", "FAKESIGN2", "FAKESIG3", "123456", "654321", "111222",
        )) {
            assertFalse(out.contains(secret), "leaked $secret in: $out")
        }
        assertTrue(out.contains("nonce=[redacted]"))
    }

    @Test
    fun similarKeysAreNotRedacted() {
        val input = "author=ilyasaftr tokenCount=3 sessionState=active errorCode=70016"
        assertEquals(input, DiagnosticsRedactor.redact(input))
    }
}
