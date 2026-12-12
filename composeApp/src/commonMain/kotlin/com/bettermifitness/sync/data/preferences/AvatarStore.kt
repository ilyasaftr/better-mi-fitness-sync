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

    suspend fun save(cached: Cached) {
        dataStore.edit { prefs ->
            prefs[USER_ID_KEY] = cached.userId
            prefs[ICON_URL_KEY] = cached.iconUrl
            prefs[IMAGE_KEY] = cached.imageBase64
            prefs[FETCHED_AT_KEY] = cached.fetchedAtEpochSeconds
        }
    }

    internal fun MutablePreferences.removeAvatar() {
        remove(USER_ID_KEY)
        remove(ICON_URL_KEY)
        remove(IMAGE_KEY)
        remove(FETCHED_AT_KEY)
    }

    companion object {
        const val MAX_AGE_SECONDS = 7L * 24 * 60 * 60
        private val USER_ID_KEY = stringPreferencesKey("avatar_user_id")
        private val ICON_URL_KEY = stringPreferencesKey("avatar_icon_url")
        private val IMAGE_KEY = stringPreferencesKey("avatar_image_base64")
        private val FETCHED_AT_KEY = longPreferencesKey("avatar_fetched_at")
    }
}
