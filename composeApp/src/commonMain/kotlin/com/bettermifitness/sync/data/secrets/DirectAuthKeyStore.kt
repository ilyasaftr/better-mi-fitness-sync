package com.bettermifitness.sync.data.secrets

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.SHA256
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Stores Xiaomi BLE auth keys in the platform SecretStore. The encrypted manifest keeps the
 * per-account/per-device secret names discoverable for logout cleanup.
 */
class DirectAuthKeyStore(
    private val secrets: SecretStore,
) {
    private val mutex = Mutex()
    private val hasher = CryptographyProvider.Default.get(SHA256).hasher()

    suspend fun put(
        accountId: String,
        deviceId: String,
        authKey: ByteArray,
        isAccountActive: () -> Boolean = { true },
    ): Boolean = mutex.withLock {
        require(accountId.isNotBlank())
        require(deviceId.matches(DEVICE_ID_PATTERN))
        require(authKey.size == AUTH_KEY_BYTES)
        if (!isAccountActive()) return@withLock false

        val accountHash = hasher.hash(accountId.encodeToByteArray()).toHex()
        val secretName = secretName(accountHash, deviceId)
        val indexedNames = readIndex().toMutableSet().apply { add(secretName) }
        secrets.put(INDEX_SECRET, indexedNames.sorted().joinToString(INDEX_SEPARATOR))
        secrets.put(secretName, authKey.toHex())
        true
    }

    suspend fun get(accountId: String, deviceId: String): ByteArray? = mutex.withLock {
        if (accountId.isBlank() || !deviceId.matches(DEVICE_ID_PATTERN)) return@withLock null
        val accountHash = hasher.hash(accountId.encodeToByteArray()).toHex()
        secrets.get(secretName(accountHash, deviceId))
            ?.takeIf { value -> value.length == AUTH_KEY_HEX_LENGTH && value.all { it.isHexDigit() } }
            ?.hexToBytes()
    }

    suspend fun clearAll() = mutex.withLock {
        val indexedNames = readIndex()
        var firstFailure: Exception? = null
        indexedNames.forEach { name ->
            try {
                secrets.remove(name)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (firstFailure == null) firstFailure = error
            }
        }
        firstFailure?.let { throw it }
        secrets.remove(INDEX_SECRET)
    }

    private suspend fun readIndex(): Set<String> =
        secrets.get(INDEX_SECRET)
            ?.split(INDEX_SEPARATOR)
            ?.filter { it.matches(SECRET_NAME_PATTERN) }
            ?.toSet()
            .orEmpty()

    private fun secretName(accountHash: String, deviceId: String): String =
        "${SECRET_PREFIX}${accountHash}_$deviceId"

    private companion object {
        const val INDEX_SECRET = "direct_ble_auth_index"
        const val SECRET_PREFIX = "direct_ble_auth_"
        const val INDEX_SEPARATOR = ","
        const val AUTH_KEY_BYTES = 16
        const val AUTH_KEY_HEX_LENGTH = AUTH_KEY_BYTES * 2
        val DEVICE_ID_PATTERN = Regex("[0-9a-f]{64}")
        val SECRET_NAME_PATTERN = Regex("direct_ble_auth_[0-9a-f]{64}_[0-9a-f]{64}")
    }
}

private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

private fun ByteArray.toHex(): String = joinToString("") { byte ->
    (byte.toInt() and 0xff).toString(16).padStart(2, '0')
}

private fun String.hexToBytes(): ByteArray =
    chunked(2).map { it.toInt(16).toByte() }.toByteArray()
