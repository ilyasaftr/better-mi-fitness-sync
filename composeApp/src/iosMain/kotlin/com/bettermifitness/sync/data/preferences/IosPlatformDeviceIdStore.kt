package com.bettermifitness.sync.data.preferences

import com.bettermifitness.sync.data.secrets.KeychainAccessException
import com.bettermifitness.sync.data.secrets.KeychainSecretStore

class IosPlatformDeviceIdStore : PlatformDeviceIdStore {
    private val keychain = KeychainSecretStore(service = KEYCHAIN_SERVICE)

    override suspend fun loadStableDeviceId(): PlatformDeviceIdResult =
        try {
            keychain.getStrict(KEYCHAIN_ACCOUNT)
                ?.takeIf { it.isNotBlank() }
                ?.let { PlatformDeviceIdResult.Available(it) }
                ?: PlatformDeviceIdResult.Missing
        } catch (_: KeychainAccessException) {
            // Keep sign-in usable, but let the resolver mark its fallback provisional.
            PlatformDeviceIdResult.Unavailable
        }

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
