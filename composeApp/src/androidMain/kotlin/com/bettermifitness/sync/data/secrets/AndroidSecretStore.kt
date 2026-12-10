package com.bettermifitness.sync.data.secrets

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * AES-256-GCM with a non-exportable Android Keystore key. Each value is stored in DataStore as
 * Base64(iv || ciphertext). The key never leaves the Keystore, so DataStore contents copied to
 * another device (for example through auto-backup) cannot be decrypted and read back as null.
 */
class AndroidSecretStore(
    private val dataStore: DataStore<Preferences>,
) : SecretStore {

    override suspend fun put(key: String, value: String) {
        val blob = withContext(Dispatchers.IO) { encrypt(value.encodeToByteArray()) }
        dataStore.edit { it[prefKey(key)] = Base64.getEncoder().encodeToString(blob) }
    }

    override suspend fun get(key: String): String? {
        val encoded = dataStore.data.first()[prefKey(key)] ?: return null
        return withContext(Dispatchers.IO) {
            runCatching { decrypt(Base64.getDecoder().decode(encoded)).decodeToString() }.getOrNull()
        }
    }

    override suspend fun remove(key: String) {
        dataStore.edit { it.remove(prefKey(key)) }
    }

    private fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // The Keystore picks a random IV; it is prepended so each encryption is unique.
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        return cipher.iv + cipher.doFinal(plain)
    }

    private fun decrypt(blob: ByteArray): ByteArray {
        require(blob.size > IV_BYTES) { "Ciphertext too short" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, blob.copyOfRange(0, IV_BYTES)))
        return cipher.doFinal(blob, IV_BYTES, blob.size - IV_BYTES)
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setKeySize(KEY_BITS)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            .apply { init(spec) }
            .generateKey()
    }

    private fun prefKey(key: String) = stringPreferencesKey("secret_$key")

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "bettermifitness_secret_store"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val KEY_BITS = 256
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}
