package com.bettermifitness.sync.directble

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.DelicateCryptographyApi
import dev.whyoleg.cryptography.algorithms.AES
import dev.whyoleg.cryptography.algorithms.HMAC
import dev.whyoleg.cryptography.algorithms.SHA256

@OptIn(DelicateCryptographyApi::class)
internal object MiWearCrypto {
    private val provider = CryptographyProvider.Default

    suspend fun hmacSha256(keyBytes: ByteArray, message: ByteArray): ByteArray {
        val algorithm = provider.get(HMAC)
        val key = algorithm.keyDecoder(SHA256)
            .decodeFromByteArray(HMAC.Key.Format.RAW, keyBytes)
        return key.signatureGenerator().generateSignature(message)
    }

    suspend fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(prk.isNotEmpty())
        require(length in 1..(255 * SHA256_BYTES))
        val output = ByteArray(length)
        var previous = byteArrayOf()
        var offset = 0
        var counter = 1

        while (offset < length) {
            val next = hmacSha256(prk, previous + info + byteArrayOf(counter.toByte()))
            previous.fill(0)
            previous = next
            val copyLength = minOf(previous.size, length - offset)
            previous.copyInto(output, destinationOffset = offset, endIndex = copyLength)
            offset += copyLength
            counter++
        }
        previous.fill(0)
        return output
    }

    suspend fun deriveSessionKeys(
        authKey: ByteArray,
        phoneNonce: ByteArray,
        watchNonce: ByteArray,
    ): MiWearSessionKeys {
        require(authKey.size == AUTH_KEY_BYTES)
        require(phoneNonce.size == NONCE_BYTES)
        require(watchNonce.size == NONCE_BYTES)

        val prk = hmacSha256(phoneNonce + watchNonce, authKey)
        try {
            val output = hkdfExpand(prk, AUTH_INFO, SESSION_OUTPUT_BYTES)
            return try {
                MiWearSessionKeys(
                    decryptionKey = output.copyOfRange(0, AES_KEY_BYTES),
                    encryptionKey = output.copyOfRange(AES_KEY_BYTES, AES_KEY_BYTES * 2),
                    decryptionNonce = output.copyOfRange(AES_KEY_BYTES * 2, AES_KEY_BYTES * 2 + NONCE_PREFIX_BYTES),
                    encryptionNonce = output.copyOfRange(
                        AES_KEY_BYTES * 2 + NONCE_PREFIX_BYTES,
                        AES_KEY_BYTES * 2 + NONCE_PREFIX_BYTES * 2,
                    ),
                )
            } finally {
                output.fill(0)
            }
        } finally {
            prk.fill(0)
        }
    }

    suspend fun encryptCtr(key: ByteArray, plaintext: ByteArray): ByteArray =
        cryptCtr(key, key, plaintext)

    suspend fun decryptCtr(key: ByteArray, ciphertext: ByteArray): ByteArray =
        cryptCtr(key, key, ciphertext)

    internal suspend fun aesCtr(key: ByteArray, iv: ByteArray, input: ByteArray): ByteArray =
        cryptCtr(key, iv, input)

    suspend fun encryptCcm(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        tagBytes: Int = CCM_TAG_BYTES,
    ): ByteArray {
        validateCcmInputs(key, nonce, tagBytes)
        val mac = ccmMac(key, nonce, plaintext, tagBytes)
        val encrypted = ccmCrypt(key, nonce, plaintext)
        val s0 = aesBlock(key, counterBlock(nonce, 0))
        val tag = ByteArray(tagBytes) { index -> (mac[index].toInt() xor s0[index].toInt()).toByte() }
        mac.fill(0)
        s0.fill(0)
        return encrypted + tag
    }

    suspend fun decryptCcm(
        key: ByteArray,
        nonce: ByteArray,
        ciphertextAndTag: ByteArray,
        tagBytes: Int = CCM_TAG_BYTES,
    ): ByteArray? {
        validateCcmInputs(key, nonce, tagBytes)
        if (ciphertextAndTag.size < tagBytes) return null
        val ciphertext = ciphertextAndTag.copyOfRange(0, ciphertextAndTag.size - tagBytes)
        val receivedTag = ciphertextAndTag.copyOfRange(ciphertextAndTag.size - tagBytes, ciphertextAndTag.size)
        val plaintext = ccmCrypt(key, nonce, ciphertext)
        val mac = ccmMac(key, nonce, plaintext, tagBytes)
        val s0 = aesBlock(key, counterBlock(nonce, 0))
        val expectedTag = ByteArray(tagBytes) { index -> (mac[index].toInt() xor s0[index].toInt()).toByte() }
        val valid = constantTimeEquals(receivedTag, expectedTag)
        receivedTag.fill(0)
        mac.fill(0)
        s0.fill(0)
        expectedTag.fill(0)
        if (!valid) {
            plaintext.fill(0)
            return null
        }
        return plaintext
    }

    suspend fun verifyWatchProof(
        decryptionKey: ByteArray,
        watchNonce: ByteArray,
        phoneNonce: ByteArray,
        receivedHmac: ByteArray,
    ): Boolean {
        val expected = hmacSha256(decryptionKey, watchNonce + phoneNonce)
        return try {
            constantTimeEquals(expected, receivedHmac)
        } finally {
            expected.fill(0)
        }
    }

    private suspend fun cryptCtr(key: ByteArray, iv: ByteArray, input: ByteArray): ByteArray {
        require(key.size == AES_KEY_BYTES)
        require(iv.size == AES_BLOCK_BYTES)
        val output = ByteArray(input.size)
        val counter = iv.copyOf()
        var offset = 0

        while (offset < input.size) {
            val stream = aesBlock(key, counter)
            val count = minOf(AES_BLOCK_BYTES, input.size - offset)
            repeat(count) { index ->
                output[offset + index] = (input[offset + index].toInt() xor stream[index].toInt()).toByte()
            }
            stream.fill(0)
            offset += count
            incrementCounter(counter)
        }
        counter.fill(0)
        return output
    }

    private suspend fun ccmCrypt(key: ByteArray, nonce: ByteArray, input: ByteArray): ByteArray {
        val output = ByteArray(input.size)
        var offset = 0
        var counter = 1
        while (offset < input.size) {
            val stream = aesBlock(key, counterBlock(nonce, counter))
            val count = minOf(AES_BLOCK_BYTES, input.size - offset)
            repeat(count) { index ->
                output[offset + index] = (input[offset + index].toInt() xor stream[index].toInt()).toByte()
            }
            stream.fill(0)
            offset += count
            counter++
        }
        return output
    }

    private suspend fun ccmMac(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        tagBytes: Int,
    ): ByteArray {
        require(plaintext.size <= MAX_CCM_PLAINTEXT)
        val lValue = AES_BLOCK_BYTES - 1 - nonce.size
        val flags = (((tagBytes - 2) / 2) shl 3) or (lValue - 1)
        val b0 = ByteArray(AES_BLOCK_BYTES)
        b0[0] = flags.toByte()
        nonce.copyInto(b0, destinationOffset = 1)
        encodeBigEndian(plaintext.size, b0, AES_BLOCK_BYTES - lValue, lValue)

        var state = aesBlock(key, b0)
        var offset = 0
        while (offset < plaintext.size) {
            val block = ByteArray(AES_BLOCK_BYTES)
            val count = minOf(AES_BLOCK_BYTES, plaintext.size - offset)
            plaintext.copyInto(block, destinationOffset = 0, startIndex = offset, endIndex = offset + count)
            xorInto(block, state)
            state.fill(0)
            state = aesBlock(key, block)
            block.fill(0)
            offset += count
        }
        b0.fill(0)
        return state
    }

    private suspend fun aesBlock(key: ByteArray, block: ByteArray): ByteArray {
        require(key.size == AES_KEY_BYTES)
        require(block.size == AES_BLOCK_BYTES)
        val algorithm = provider.get(AES.ECB)
        val decodedKey = algorithm.keyDecoder()
            .decodeFromByteArray(AES.Key.Format.RAW, key)
        return decodedKey.cipher(padding = false).encrypt(block)
    }

    private fun counterBlock(nonce: ByteArray, counter: Int): ByteArray {
        val lValue = AES_BLOCK_BYTES - 1 - nonce.size
        require(lValue in 2..8)
        val block = ByteArray(AES_BLOCK_BYTES)
        block[0] = (lValue - 1).toByte()
        nonce.copyInto(block, destinationOffset = 1)
        encodeBigEndian(counter, block, AES_BLOCK_BYTES - lValue, lValue)
        return block
    }

    private fun encodeBigEndian(value: Int, destination: ByteArray, offset: Int, size: Int) {
        for (index in 0 until size) {
            destination[offset + size - index - 1] = (value ushr (index * 8)).toByte()
        }
    }

    private fun incrementCounter(counter: ByteArray) {
        for (index in counter.indices.reversed()) {
            val incremented = (counter[index].toInt() and 0xff) + 1
            counter[index] = incremented.toByte()
            if (incremented <= 0xff) break
        }
    }

    private fun xorInto(destination: ByteArray, other: ByteArray) {
        repeat(destination.size) { index ->
            destination[index] = (destination[index].toInt() xor other[index].toInt()).toByte()
        }
    }

    private fun constantTimeEquals(left: ByteArray, right: ByteArray): Boolean {
        if (left.size != right.size) return false
        var difference = 0
        repeat(left.size) { index ->
            difference = difference or (left[index].toInt() xor right[index].toInt())
        }
        return difference == 0
    }

    private fun validateCcmInputs(key: ByteArray, nonce: ByteArray, tagBytes: Int) {
        require(key.size == AES_KEY_BYTES)
        require(nonce.size in 7..13)
        require(tagBytes in 4..16 && tagBytes % 2 == 0)
        require(AES_BLOCK_BYTES - 1 - nonce.size in 2..8)
    }

    private const val AUTH_KEY_BYTES = 16
    private const val NONCE_BYTES = 16
    private const val AES_KEY_BYTES = 16
    private const val AES_BLOCK_BYTES = 16
    private const val SHA256_BYTES = 32
    private const val SESSION_OUTPUT_BYTES = 64
    private const val NONCE_PREFIX_BYTES = 4
    private const val CCM_TAG_BYTES = 4
    private const val MAX_CCM_PLAINTEXT = 0x00ff_ffff
    private val AUTH_INFO = "miwear-auth".encodeToByteArray()
}

internal class MiWearSessionKeys(
    val decryptionKey: ByteArray,
    val encryptionKey: ByteArray,
    val decryptionNonce: ByteArray,
    val encryptionNonce: ByteArray,
) {
    fun clear() {
        decryptionKey.fill(0)
        encryptionKey.fill(0)
        decryptionNonce.fill(0)
        encryptionNonce.fill(0)
    }
}
