package com.bettermifitness.sync.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import com.mifitness.miclient.auth.MiCredentials
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Issue #60: settings belong to the phone, not the Mi account, so logout /
 * account change (including after expired auth) must not reset them.
 */
class TokenStoreTest {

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
    fun clear_keepsSettingsAndDeviceId_removesAccountAndHistory() = runTest {
        val store = TokenStore(FakeDataStore())
        store.saveCredentials(
            MiCredentials(
                userId = "12345",
                ssecurity = "ssecurity",
                serviceToken = "token",
                passToken = "pass",
                deviceId = "device-abc",
                region = "sg",
                cUserId = "c-123",
            ),
        )
        store.setSyncRangeDays(30)
        store.setAutoSync(true)
        store.setMetricEnabled("sleep", false)
        store.setMetricEnabled("workouts", false)
        store.updateLastSync("2026-12-09T10:00:00")
        store.updateLastBackgroundSync("2026-12-09T11:00:00")
        store.sync.updateLastSyncOutcome("success", "ok")

        store.clear()

        // Settings survive: linked to the phone, not the account.
        assertEquals(30, store.syncRangeDays.first())
        assertEquals(true, store.autoSync.first())
        val enabled = store.enabledMetrics.first()
        assertTrue("sleep" !in enabled)
        assertTrue("workouts" !in enabled)
        assertTrue("heart_rate" in enabled)

        // Account data is gone.
        assertNull(store.token.first())
        assertNull(store.miUserId.first())
        assertNull(store.loadCredentials())

        // Previous account's sync history is gone.
        assertNull(store.lastSyncTime.first())
        assertNull(store.lastBackgroundSyncTime.first())
        assertNull(store.sync.lastSyncStatus.first())

        // Trusted device identity survives for the next sign-in.
        assertEquals("device-abc", store.credentials.loadDeviceId())
    }

    @Test
    fun clear_thenLoginWithAnotherAccount_keepsSettings() = runTest {
        val store = TokenStore(FakeDataStore())
        store.setSyncRangeDays(90)
        store.setAutoSync(true)

        store.clear()
        store.saveCredentials(
            MiCredentials(
                userId = "67890",
                ssecurity = "ssecurity2",
                serviceToken = "token2",
                passToken = "pass2",
                deviceId = "",
                region = "de",
                cUserId = "",
            ),
        )

        assertEquals(90, store.syncRangeDays.first())
        assertEquals(true, store.autoSync.first())
        assertEquals("67890", store.miUserId.first())
    }
}
