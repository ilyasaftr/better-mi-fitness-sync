package com.bettermifitness.sync.data.preferences

/**
 * Platform-specific source or persistence for the stable Mi device identity.
 *
 * Android derives an ID from its app-scoped secure device ID and needs no
 * extra persistence. iOS reads and writes the ID in the Keychain.
 */
interface PlatformDeviceIdStore {
    /** Returns null only when no stable ID exists; throw when the source cannot be read safely. */
    suspend fun loadStableDeviceId(): String?

    suspend fun saveDeviceId(deviceId: String)
}

internal object NoPlatformDeviceIdStore : PlatformDeviceIdStore {
    override suspend fun loadStableDeviceId(): String? = null

    override suspend fun saveDeviceId(deviceId: String) = Unit
}
