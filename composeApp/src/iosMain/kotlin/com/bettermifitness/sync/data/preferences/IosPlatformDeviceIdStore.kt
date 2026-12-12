package com.bettermifitness.sync.data.preferences

import com.bettermifitness.sync.data.secrets.KeychainAccessException
import com.bettermifitness.sync.data.secrets.KeychainSecretStore

class IosPlatformDeviceIdStore : PlatformDeviceIdStore {
    private val keychain = KeychainSecretStore(service = KEYCHAIN_SERVICE)

    override suspend fun loadStableDeviceId(): String? =
        try {
            keychain.getStrict(KEYCHAIN_ACCOUNT)?.takeIf { it.isNotBlank() }
        } catch (_: KeychainAccessException) {
            // Keychain access may be unavailable under a re-signer; the resolver falls back
            // to a browser candidate or generated ID, and KeychainSecretStore logs the OSStatus.
            null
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
