package com.bettermifitness.sync.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AvatarStoreTest {

    private class FakeDataStore : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        override val data: Flow<Preferences> = state

        override suspend fun updateData(
            transform: suspend (Preferences) -> Preferences,
        ): Preferences {
            val mutable = mutablePreferencesOf()
            for ((key, value) in state.value.asMap()) {
                @Suppress("UNCHECKED_CAST")
                mutable[key as Preferences.Key<Any?>] = value
            }
            val updated = transform(mutable)
            state.value = updated
            return updated
        }
    }

    @Test
    fun negativeCacheExpiresAfterADay() = runTest {
        val store = AvatarStore(FakeDataStore())
        val fetchedAt = 1_700_000_000L
        assertTrue(store.saveNegativeIfActive("user-a", fetchedAt) { "user-a" })

        val negative = store.loadNegative()
        assertEquals("user-a", negative?.userId)
        assertTrue(negative!!.isFresh(fetchedAt))
        assertTrue(negative.isFresh(fetchedAt + AvatarStore.NEGATIVE_MAX_AGE_SECONDS - 1))
        assertFalse(negative.isFresh(fetchedAt + AvatarStore.NEGATIVE_MAX_AGE_SECONDS))
        // A clock before the fetch is not fresh either.
        assertFalse(negative.isFresh(fetchedAt - 1))
    }

    @Test
    fun negativeCacheKeepsStaleImageAndSuccessClearsNegative() = runTest {
        val store = AvatarStore(FakeDataStore())
        store.save(AvatarStore.Cached("user-a", "https://cdn.example.com/a.jpg", "aW1n", 100L))
        assertTrue(store.saveNegativeIfActive("user-a", 200L) { "user-a" })
        // The usable stale image survives the failed refresh.
        assertEquals("aW1n", store.load()?.imageBase64)

        store.save(AvatarStore.Cached("user-a", "https://cdn.example.com/b.jpg", "aW1nMg==", 300L))
        assertNull(store.loadNegative())
        assertEquals("aW1nMg==", store.load()?.imageBase64)
    }

    @Test
    fun saveDiscardedWhenAccountChanged() = runTest {
        val store = AvatarStore(FakeDataStore())
        val cached = AvatarStore.Cached("user-a", "https://cdn.example.com/a.jpg", "aW1n", 100L)
        // Logout (no active account) and account switch both discard.
        assertFalse(store.saveIfActive(cached) { null })
        assertFalse(store.saveIfActive(cached) { "user-b" })
        assertNull(store.load())

        assertFalse(store.saveNegativeIfActive("user-a", 100L) { "user-b" })
        assertNull(store.loadNegative())

        assertTrue(store.saveIfActive(cached) { "user-a" })
        assertEquals("user-a", store.load()?.userId)
    }

    @Test
    fun supportedImageMagicBytes() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        val png = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00,
        )
        val webp = "RIFF".encodeToByteArray() + byteArrayOf(0x24, 0, 0, 0) +
            "WEBP".encodeToByteArray()
        assertTrue(AvatarStore.isSupportedImage(jpeg))
        assertTrue(AvatarStore.isSupportedImage(png))
        assertTrue(AvatarStore.isSupportedImage(webp))
    }

    @Test
    fun invalidBytesRejected() {
        assertFalse(AvatarStore.isSupportedImage(ByteArray(0)))
        assertFalse(AvatarStore.isSupportedImage("<html>error</html>".encodeToByteArray()))
        assertFalse(AvatarStore.isSupportedImage(byteArrayOf(0xFF.toByte(), 0xD8.toByte())))
        // RIFF container that is not WebP (e.g. WAV).
        val wav = "RIFF".encodeToByteArray() + byteArrayOf(0x24, 0, 0, 0) +
            "WAVE".encodeToByteArray()
        assertFalse(AvatarStore.isSupportedImage(wav))
        // GIF is not a format the CDN serves here; letter fallback instead.
        assertFalse(AvatarStore.isSupportedImage("GIF89a".encodeToByteArray()))
    }
}
