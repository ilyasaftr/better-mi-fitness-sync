package com.bettermifitness.sync.data.preferences

import com.bettermifitness.sync.data.secrets.KeychainSecretStore

class IosPlatformDeviceIdStore : PlatformDeviceIdStore {
    private val keychain = KeychainSecretStore(service = KEYCHAIN_SERVICE)

    override suspend fun loadStableDeviceId(): String? =
        keychain.getStrict(KEYCHAIN_ACCOUNT)?.takeIf { it.isNotBlank() }

    override suspend fun saveDeviceId(deviceId: String) {
        if (keychain.getStrict(KEYCHAIN_ACCOUNT) != deviceId) {
            keychain.put(KEYCHAIN_ACCOUNT, deviceId)
        }
    }

    private companion object {
        const val KEYCHAIN_SERVICE = "com.bettermifitness.sync.device-id"
        const val KEYCHAIN_ACCOUNT = "mi-device-id-v1"
    }
}
