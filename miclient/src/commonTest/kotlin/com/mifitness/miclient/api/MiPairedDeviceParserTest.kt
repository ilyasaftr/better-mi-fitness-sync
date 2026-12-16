package com.mifitness.miclient.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MiPairedDeviceParserTest {
    @Test
    fun parsesLinkedDevicesAndKeepsCredentialsOutOfToString() = runTest {
        val devices = MiPairedDeviceParser.parse(Json.parseToJsonElement(FIXTURE))

        assertEquals(1, devices.size)
        val device = devices.single()
        assertEquals("Smart Band 10", device.name)
        assertEquals("miwear.watch.o66gl", device.model)
        assertEquals("a1b2c3d4e5f6", device.bluetoothAddress)
        assertContentEquals(
            byteArrayOf(
                0x00, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77.toByte(),
                0x88.toByte(), 0x99.toByte(), 0xaa.toByte(), 0xbb.toByte(),
                0xcc.toByte(), 0xdd.toByte(), 0xee.toByte(), 0xff.toByte(),
            ),
            device.copyAuthKey(),
        )
        assertTrue(device.deviceId.matches(Regex("[0-9a-f]{64}")))
        assertFalse(device.toString().contains("00112233445566778899aabbccddeeff"))
        assertFalse(device.toString().contains("a1b2c3d4e5f6"))
        assertFalse(device.toString().contains("test-serial"))
        device.clearAuthKey()
        assertContentEquals(ByteArray(16), device.copyAuthKey())
    }

    @Test
    fun skipsSourcesWithMalformedKeys() = runTest {
        val response = Json.parseToJsonElement(
            """{"code":0,"result":{"list":[{"name":"Bad","model":"model","detail":{"encrypt_key":"not-a-key"}}]}}""",
        )

        assertTrue(MiPairedDeviceParser.parse(response).isEmpty())
    }

    @Test
    fun acceptsHexAuthKeyPrefixButNeverUsesBeaconKeyAsAuthKey() = runTest {
        val response = Json.parseToJsonElement(
            """
                {"code":0,"result":{"list":[
                  {"name":"Prefixed","model":"band","detail":{"encrypt_key":"0x00112233445566778899aabbccddeeff"}},
                  {"name":"Beacon only","model":"band","detail":{"beaconkey":"00112233445566778899aabbccddeeff"}}
                ]}}
            """.trimIndent(),
        )

        val devices = MiPairedDeviceParser.parse(response)

        assertEquals(1, devices.size)
        assertEquals("Prefixed", devices.single().name)
        assertContentEquals(
            byteArrayOf(
                0x00, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77.toByte(),
                0x88.toByte(), 0x99.toByte(), 0xaa.toByte(), 0xbb.toByte(),
                0xcc.toByte(), 0xdd.toByte(), 0xee.toByte(), 0xff.toByte(),
            ),
            devices.single().copyAuthKey(),
        )
        devices.forEach { it.clearAuthKey() }
    }

    @Test
    fun rejectsBusinessErrorsWithoutEchoingResponseData() = runTest {
        val response = Json.parseToJsonElement("""{"code":7,"message":"private response"}""")

        val error = assertFailsWith<IllegalArgumentException> { MiPairedDeviceParser.parse(response) }
        assertFalse(error.message.orEmpty().contains("private response"))
    }

    private companion object {
        const val FIXTURE = """
            {
              "code": 0,
              "result": {
                "list": [
                  {
                    "name": "Smart Band 10",
                    "model": "miwear.watch.o66gl",
                    "detail": {
                      "encrypt_key": "00112233445566778899aabbccddeeff",
                      "beaconkey": "ignored",
                      "irq_key": "ignored",
                      "mac": "a1b2c3d4e5f6",
                      "sn": "test-serial"
                    }
                  },
                  {
                    "name": "Unsupported",
                    "model": "miwear.watch.unknown",
                    "detail": {"encrypt_key": "invalid"}
                  }
                ]
              }
            }
        """
    }
}
