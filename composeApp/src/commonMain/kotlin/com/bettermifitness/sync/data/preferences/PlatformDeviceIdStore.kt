package com.bettermifitness.sync.data.preferences

/**
 * Platform-specific source or persistence for the stable Mi device identity.
 *
 * Android derives an ID from its app-scoped secure device ID and needs no
 * extra persistence. iOS reads and writes the ID in the Keychain.
 */
interface PlatformDeviceIdStore {
    /**
     * Distinguishes a confirmed missing ID from a failed read. An unavailable result lets
     * common resolution continue with a provisional local fallback without mirroring it.
     */
    suspend fun loadStableDeviceId(): PlatformDeviceIdResult

    suspend fun saveDeviceId(deviceId: String)
}

sealed interface PlatformDeviceIdResult {
    data class Available(val deviceId: String) : PlatformDeviceIdResult

    data object Missing : PlatformDeviceIdResult

    data object Unavailable : PlatformDeviceIdResult
}

internal object NoPlatformDeviceIdStore : PlatformDeviceIdStore {
    override suspend fun loadStableDeviceId(): PlatformDeviceIdResult = PlatformDeviceIdResult.Missing

    override suspend fun saveDeviceId(deviceId: String) = Unit
}
