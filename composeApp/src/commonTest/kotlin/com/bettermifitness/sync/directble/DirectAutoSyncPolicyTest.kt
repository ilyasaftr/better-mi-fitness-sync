package com.bettermifitness.sync.directble

import com.bettermifitness.sync.data.preferences.DirectAutoSyncSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DirectAutoSyncPolicyTest {
    @Test
    fun directSyncDefaultsOffAndNeverAcknowledges() {
        val settings = DirectAutoSyncSettings()

        assertFalse(settings.enabled)
        assertEquals("never", settings.acknowledgementPolicy.storageKey)
    }

    @Test
    fun reconnectRetriesOnlyTransientLinkFailuresOnce() {
        assertTrue(
            DirectAutoSyncPolicy.shouldRetryAfterDisconnect(
                DirectBleTransportException(null, IllegalStateException()),
                retries = 0,
            ),
        )
        assertTrue(
            DirectAutoSyncPolicy.shouldRetryAfterDisconnect(
                DirectBleTimeoutException(),
                retries = 0,
            ),
        )
        assertFalse(
            DirectAutoSyncPolicy.shouldRetryAfterDisconnect(
                DirectBleDeviceNotFoundException(),
                retries = 0,
            ),
        )
        assertFalse(
            DirectAutoSyncPolicy.shouldRetryAfterDisconnect(
                DirectBleAuthenticationException(),
                retries = 0,
            ),
        )
        assertFalse(
            DirectAutoSyncPolicy.shouldRetryAfterDisconnect(
                DirectBleActivityProtocolException("crc_invalid"),
                retries = 0,
            ),
        )
        assertFalse(
            DirectAutoSyncPolicy.shouldRetryAfterDisconnect(
                DirectBleTransportException(null, IllegalStateException()),
                retries = 1,
            ),
        )
    }

}
