package com.bettermifitness.sync.directble

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MiWearCryptoTest {
    @Test
    fun hmacSha256_matchesRfc4231CaseOne() = runTest {
        val actual = MiWearCrypto.hmacSha256(ByteArray(20) { 0x0b }, "Hi There".encodeToByteArray())

        assertHexEquals(
            "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7",
            actual,
        )
    }

    @Test
    fun hkdfExpand_matchesRfc5869AppendixA1() = runTest {
        val prk = hex("077709362c2e32df0ddc3f0dc47bba6390b6c73bb50f9c3122ec844ad7c2b3e5")
        val info = hex("f0f1f2f3f4f5f6f7f8f9")

        assertHexEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            MiWearCrypto.hkdfExpand(prk, info, 42),
        )
    }

    @Test
    fun sessionKeyDerivationAndWatchProof_matchPinnedVector() = runTest {
        val authKey = ByteArray(16) { it.toByte() }
        val phoneNonce = ByteArray(16) { (0x10 + it).toByte() }
        val watchNonce = ByteArray(16) { (0x20 + it).toByte() }
        val keys = MiWearCrypto.deriveSessionKeys(authKey, phoneNonce, watchNonce)
        try {
            assertHexEquals("d738074e6570abb50d001db70f497a37", keys.decryptionKey)
            assertHexEquals("923e295e02aecb7619a8e1b9f574c988", keys.encryptionKey)
            assertHexEquals("8676d225", keys.decryptionNonce)
            assertHexEquals("23869a15", keys.encryptionNonce)

            val proof = hex("17aa8eecac21d9d71cba6ea653d126d77abc2f4d0357f1cce01d433d40e42235")
            assertTrue(MiWearCrypto.verifyWatchProof(keys.decryptionKey, watchNonce, phoneNonce, proof))
            val phoneProofInput = phoneNonce + watchNonce
            try {
                assertHexEquals(
                    "7e6e4d786282c1af4441b2ed315da93c8ae2c820a72df584d62315d73913a9dc",
                    MiWearCrypto.hmacSha256(keys.encryptionKey, phoneProofInput),
                )
            } finally {
                phoneProofInput.fill(0)
            }
            assertFalse(MiWearCrypto.verifyWatchProof(keys.decryptionKey, watchNonce, phoneNonce, proof.copyOf().also {
                it[0] = (it[0].toInt() xor 1).toByte()
            }))
        } finally {
            keys.clear()
        }
    }

    @Test
    fun aesCtr_matchesNistSp80038aF51() = runTest {
        val key = hex("2b7e151628aed2a6abf7158809cf4f3c")
        val iv = hex("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff")
        val plaintext = hex("6bc1bee22e409f96e93d7e117393172aae2d8a571e03ac9c9eb76fac45af8e51")
        val ciphertext = MiWearCrypto.aesCtr(key, iv, plaintext)

        assertHexEquals("874d6191b620e3261bef6864990db6ce9806f66b7970fdff8617187bb9fffdff", ciphertext)
        assertContentEquals(plaintext, MiWearCrypto.aesCtr(key, iv, ciphertext))
    }

    @Test
    fun aesCcm_roundTripsAndRejectsTamperedTag() = runTest {
        val key = ByteArray(16) { it.toByte() }
        val nonce = ByteArray(12) { it.toByte() }
        val plaintext = "BLE auth vector".encodeToByteArray()
        val encrypted = MiWearCrypto.encryptCcm(key, nonce, plaintext)

        assertHexEquals("7159b647bdf5b0d95165ac837685f752f29e5d", encrypted)
        assertContentEquals(plaintext, MiWearCrypto.decryptCcm(key, nonce, encrypted))
        val tampered = encrypted.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        assertNull(MiWearCrypto.decryptCcm(key, nonce, tampered))
    }

    @Test
    fun authDeviceInfoCcm_matchesFreebandNonceAndTagVector() = runTest {
        val authKey = ByteArray(16) { it.toByte() }
        val phoneNonce = ByteArray(16) { (0x10 + it).toByte() }
        val watchNonce = ByteArray(16) { (0x20 + it).toByte() }
        val keys = MiWearCrypto.deriveSessionKeys(authKey, phoneNonce, watchNonce)
        val nonce = keys.encryptionNonce + ByteArray(8)
        val companion = hex("08011a0942616e6450726f626520ffffffff0f")
        try {
            assertHexEquals(
                "806ca21561ee28be15582142ea0d5b694f411f82ce2739",
                MiWearCrypto.encryptCcm(keys.encryptionKey, nonce, companion),
            )
        } finally {
            keys.clear()
            authKey.fill(0)
            phoneNonce.fill(0)
            watchNonce.fill(0)
            nonce.fill(0)
            companion.fill(0)
        }
    }

    @Test
    fun aesCcm_matchesIndependentFreebandVector() = runTest {
        val key = ByteArray(16) { it.toByte() }
        val nonce = ByteArray(12) { (48 + it).toByte() }
        val plaintext = "BandProbe companion device test vector!".encodeToByteArray()

        val encrypted = MiWearCrypto.encryptCcm(key, nonce, plaintext)

        assertHexEquals(
            "850f66ad737777e154492ec72450f2503e6b4f7795c9b01fc021a537c7bb8e9cb5fa31ab45db8b8c945215",
            encrypted,
        )
        assertContentEquals(plaintext, MiWearCrypto.decryptCcm(key, nonce, encrypted))
    }

    private fun assertHexEquals(expected: String, actual: ByteArray) {
        assertContentEquals(hex(expected), actual)
    }

    private fun hex(value: String): ByteArray =
        value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
