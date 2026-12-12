package com.bettermifitness.sync.data.preferences

import android.content.Context
import android.provider.Settings
import java.security.MessageDigest

class AndroidPlatformDeviceIdStore(
    private val context: Context,
) : PlatformDeviceIdStore {
    override suspend fun loadStableDeviceId(): PlatformDeviceIdResult {
        val androidId = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID,
        )
        return AndroidDeviceIdDerivation.fromAndroidId(androidId)
            ?.let { PlatformDeviceIdResult.Available(it) }
            ?: PlatformDeviceIdResult.Missing
    }

    override suspend fun saveDeviceId(deviceId: String) = Unit
}

internal object AndroidDeviceIdDerivation {
    private const val APP_SALT = "better-mi-fitness-sync-device-id-v1:"
    private const val BROKEN_ANDROID_ID = "9774d56d682e549c"
    private const val HEX = "0123456789abcdef"

    fun fromAndroidId(androidId: String?): String? {
        if (androidId.isNullOrBlank() || androidId.equals(BROKEN_ANDROID_ID, ignoreCase = true)) {
            return null
        }

        val digest = MessageDigest.getInstance("SHA-256")
            .digest((APP_SALT + androidId).encodeToByteArray())
        val hex = buildString(32) {
            for (index in 0 until 16) {
                val byte = digest[index].toInt() and 0xff
                append(HEX[byte ushr 4])
                append(HEX[byte and 0x0f])
            }
        }
        return "wb_$hex"
    }
}
