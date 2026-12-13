package com.bettermifitness.sync.data.secrets

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DirectAuthKeyStoreTest {
    private class FakeSecretStore : SecretStore {
        val values = mutableMapOf<String, String>()

        override suspend fun put(key: String, value: String) {
            values[key] = value
        }

        override suspend fun get(key: String): String? = values[key]

        override suspend fun remove(key: String) {
            values.remove(key)
        }
    }

    @Test
    fun authKeysAreAccountAndDeviceBoundAndClearable() = runTest {
        val secrets = FakeSecretStore()
        val store = DirectAuthKeyStore(secrets)
        val firstKey = ByteArray(16) { it.toByte() }
        val secondKey = ByteArray(16) { (it + 16).toByte() }
        val firstDeviceId = "a".repeat(64)
        val secondDeviceId = "b".repeat(64)
        store.put("account-1", firstDeviceId, firstKey)
        store.put("account-2", firstDeviceId, secondKey)
        store.put("account-1", secondDeviceId, secondKey)

        assertContentEquals(firstKey, store.get("account-1", firstDeviceId))
        assertContentEquals(secondKey, store.get("account-2", firstDeviceId))
        assertNull(store.get("account-3", firstDeviceId))
        assertFalse(secrets.values.keys.any { "account-1" in it })

        store.clearAll()

        assertTrue(secrets.values.isEmpty())
        assertNull(store.get("account-1", firstDeviceId))
    }
}
