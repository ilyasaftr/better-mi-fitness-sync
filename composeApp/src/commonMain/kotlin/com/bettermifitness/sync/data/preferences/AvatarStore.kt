package com.bettermifitness.sync.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.first

/**
 * Cached Mi Account avatar image. The bytes are stored so Home does not
 * request the mi-img CDN on every launch; refreshed at most weekly, and
 * only for the account that cached it.
 *
 * Accounts with no avatar (empty icon) or a failing fetch get a separate
 * negative entry, retried at most daily. It is kept apart from the image
 * entry so a transient failure never evicts a usable stale avatar.
 */
class AvatarStore(private val dataStore: DataStore<Preferences>) {

    data class Cached(
        val userId: String,
        val iconUrl: String,
        val imageBase64: String,
        val fetchedAtEpochSeconds: Long,
    ) {
        fun isFresh(nowEpochSeconds: Long): Boolean =
            nowEpochSeconds - fetchedAtEpochSeconds in 0 until MAX_AGE_SECONDS
    }

    /** Last empty/failed fetch for [userId]; fresh for a day. */
    data class Negative(
        val userId: String,
        val fetchedAtEpochSeconds: Long,
    ) {
        fun isFresh(nowEpochSeconds: Long): Boolean =
            nowEpochSeconds - fetchedAtEpochSeconds in 0 until NEGATIVE_MAX_AGE_SECONDS
    }

    suspend fun load(): Cached? {
        val prefs = dataStore.data.first()
        val userId = prefs[USER_ID_KEY]?.takeIf { it.isNotBlank() } ?: return null
        val image = prefs[IMAGE_KEY]?.takeIf { it.isNotBlank() } ?: return null
        return Cached(
            userId = userId,
            iconUrl = prefs[ICON_URL_KEY].orEmpty(),
            imageBase64 = image,
            fetchedAtEpochSeconds = prefs[FETCHED_AT_KEY] ?: 0L,
        )
    }

    suspend fun loadNegative(): Negative? {
        val prefs = dataStore.data.first()
        val userId = prefs[NEGATIVE_USER_ID_KEY]?.takeIf { it.isNotBlank() } ?: return null
        return Negative(
            userId = userId,
            fetchedAtEpochSeconds = prefs[NEGATIVE_FETCHED_AT_KEY] ?: 0L,
        )
    }

    suspend fun save(cached: Cached) {
        dataStore.edit { prefs ->
            prefs[USER_ID_KEY] = cached.userId
            prefs[ICON_URL_KEY] = cached.iconUrl
            prefs[IMAGE_KEY] = cached.imageBase64
            prefs[FETCHED_AT_KEY] = cached.fetchedAtEpochSeconds
            prefs.remove(NEGATIVE_USER_ID_KEY)
            prefs.remove(NEGATIVE_FETCHED_AT_KEY)
        }
    }

    /**
     * Saves only if [activeUserId] still reports the account the image was
     * fetched for, re-checked immediately before the write. A logout or
     * account switch during the fetch discards the image instead of
     * caching one account's avatar under another session.
     */
    suspend fun saveIfActive(cached: Cached, activeUserId: () -> String?): Boolean {
        if (activeUserId() != cached.userId) return false
        save(cached)
        return true
    }

    /** Negative counterpart of [saveIfActive]; same discard rule. */
    suspend fun saveNegativeIfActive(
        userId: String,
        fetchedAtEpochSeconds: Long,
        activeUserId: () -> String?,
    ): Boolean {
        if (activeUserId() != userId) return false
        dataStore.edit { prefs ->
            prefs[NEGATIVE_USER_ID_KEY] = userId
            prefs[NEGATIVE_FETCHED_AT_KEY] = fetchedAtEpochSeconds
        }
        return true
    }

    internal fun MutablePreferences.removeAvatar() {
        remove(USER_ID_KEY)
        remove(ICON_URL_KEY)
        remove(IMAGE_KEY)
        remove(FETCHED_AT_KEY)
        remove(NEGATIVE_USER_ID_KEY)
        remove(NEGATIVE_FETCHED_AT_KEY)
    }

    companion object {
        const val MAX_AGE_SECONDS = 7L * 24 * 60 * 60
        const val NEGATIVE_MAX_AGE_SECONDS = 24L * 60 * 60
        private val USER_ID_KEY = stringPreferencesKey("avatar_user_id")
        private val ICON_URL_KEY = stringPreferencesKey("avatar_icon_url")
        private val IMAGE_KEY = stringPreferencesKey("avatar_image_base64")
        private val FETCHED_AT_KEY = longPreferencesKey("avatar_fetched_at")
        private val NEGATIVE_USER_ID_KEY = stringPreferencesKey("avatar_negative_user_id")
        private val NEGATIVE_FETCHED_AT_KEY = longPreferencesKey("avatar_negative_fetched_at")

        /**
         * Magic-byte check for the formats the mi-img CDN serves. Anything
         * else (an HTML error page with a 200, a truncated body) must not
         * be cached as the avatar.
         */
        fun isSupportedImage(bytes: ByteArray): Boolean {
            fun byteAt(index: Int): Int = bytes[index].toInt() and 0xFF
            val isJpeg = bytes.size >= 3 &&
                byteAt(0) == 0xFF && byteAt(1) == 0xD8 && byteAt(2) == 0xFF
            val isPng = bytes.size >= 8 &&
                byteAt(0) == 0x89 && byteAt(1) == 0x50 && byteAt(2) == 0x4E &&
                byteAt(3) == 0x47 && byteAt(4) == 0x0D && byteAt(5) == 0x0A &&
                byteAt(6) == 0x1A && byteAt(7) == 0x0A
            val isWebP = bytes.size >= 12 &&
                bytes.decodeToString(0, 4) == "RIFF" &&
                bytes.decodeToString(8, 12) == "WEBP"
            return isJpeg || isPng || isWebP
        }
    }
}
