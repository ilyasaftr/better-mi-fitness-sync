package com.mifitness.miclient.auth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MiAccountAvatarTest {
    @Test
    fun parseIconAdds320Suffix() {
        val json = """{"code":0,"data":{"userName":"A","icon":"https://cdn.example.com/a/b.jpg"}}"""
        assertEquals("https://cdn.example.com/a/b_320.jpg", MiAccountAvatar.parseIconUrl(json))
    }

    @Test
    fun parseIconKeepsExistingSuffixAndRejectsErrors() {
        val ok = """{"code":0,"data":{"icon":"https://cdn.example.com/b_320.jpg"}}"""
        assertEquals("https://cdn.example.com/b_320.jpg", MiAccountAvatar.parseIconUrl(ok))
        assertNull(MiAccountAvatar.parseIconUrl("""{"code":1,"data":{"icon":"x.jpg"}}"""))
        assertNull(MiAccountAvatar.parseIconUrl("""{"code":0,"data":{}}"""))
        assertNull(MiAccountAvatar.parseIconUrl("not json"))
    }

    @Test
    fun signatureInputIsSorted() {
        val input = MiAccountAvatar.signatureInput(
            mapOf("userId" to "u", "flags" to "9", "sid" to "passportapi"),
            "secret",
        )
        assertEquals(
            "GET&/pass/v2/safe/user/coreInfo&flags=9&sid=passportapi&userId=u&secret",
            input,
        )
    }
}
