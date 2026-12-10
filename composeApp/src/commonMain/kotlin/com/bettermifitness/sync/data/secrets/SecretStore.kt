package com.bettermifitness.sync.data.secrets

/**
 * Encrypted key-value storage for secrets that must survive app restarts
 * (the saved sign-in password used for silent re-login).
 *
 * Android: AES-256-GCM with a non-exportable Android Keystore key; ciphertext lives in DataStore.
 * iOS: Keychain generic password, readable only after first unlock and never synced off device.
 */
interface SecretStore {
    suspend fun put(key: String, value: String)

    /** Returns null when missing, or when the value can no longer be decrypted (e.g. restored to another device). */
    suspend fun get(key: String): String?

    suspend fun remove(key: String)
}
