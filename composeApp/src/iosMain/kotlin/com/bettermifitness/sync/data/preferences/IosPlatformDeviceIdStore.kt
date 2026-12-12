package com.bettermifitness.sync.data.preferences

import com.bettermifitness.sync.data.secrets.KeychainSecretStore
import com.bettermifitness.sync.data.secrets.SecretStore

class IosPlatformDeviceIdStore(
    private val keychain: SecretStore = KeychainSecretStore(service = KEYCHAIN_SERVICE),
) : PlatformDeviceIdStore {

    override suspend fun loadStableDeviceId(): String? =
        keychain.get(KEYCHAIN_ACCOUNT)?.takeIf { it.isNotBlank() }

    override suspend fun saveDeviceId(deviceId: String) {
        if (keychain.get(KEYCHAIN_ACCOUNT) != deviceId) {
            keychain.put(KEYCHAIN_ACCOUNT, deviceId)
        }
    }

    private companion object {
        const val KEYCHAIN_SERVICE = "com.bettermifitness.sync.device-id"
        const val KEYCHAIN_ACCOUNT = "mi-device-id-v1"
    }
}
