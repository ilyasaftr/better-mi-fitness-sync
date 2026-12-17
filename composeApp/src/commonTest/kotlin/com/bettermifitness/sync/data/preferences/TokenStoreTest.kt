package com.bettermifitness.sync.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import com.bettermifitness.sync.data.ReloginStatePort
import com.bettermifitness.sync.data.SilentRelogin
import com.bettermifitness.sync.data.secrets.SecretStore
import com.mifitness.miclient.auth.MiCredentials
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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

        /** When set, the update after this many successful ones throws. */
        var failUpdateCountdown: Int? = null
        var failUpdateTimes: Int = 1

        override suspend fun updateData(
            transform: suspend (Preferences) -> Preferences,
        ): Preferences {
            failUpdateCountdown?.let { countdown ->
                if (countdown == 0) {
                    failUpdateTimes--
                    failUpdateCountdown = if (failUpdateTimes > 0) 0 else null
                    throw IllegalStateException("DataStore write failed")
                }
                failUpdateCountdown = countdown - 1
            }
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
    fun clear_bumpsManualSyncEpochInSameTransaction() = runTest {
        val store = TokenStore(FakeDataStore())
        val credentials = MiCredentials(
            userId = "12345",
            ssecurity = "ssecurity",
            serviceToken = "token",
            passToken = "pass",
            deviceId = "device-abc",
            region = "sg",
            cUserId = "c-123",
        )
        store.saveCredentials(credentials)

        // Queued under epoch 0 while signed in.
        val binding = store.manualSyncBinding()
        assertEquals(ManualSyncBinding("12345", 0L), binding)
        assertTrue(isManualSyncEpochCurrent(binding?.epoch, store.manualSyncEpoch()))

        store.clear()

        // Logout bumped the epoch with the credential removal: the
        // queued work is stale and there is no binding while out.
        assertEquals(1L, store.manualSyncEpoch())
        assertNull(store.manualSyncBinding())
        assertFalse(isManualSyncEpochCurrent(binding?.epoch, store.manualSyncEpoch()))
        // Work queued by a build without epochs is stale too.
        assertFalse(isManualSyncEpochCurrent(null, store.manualSyncEpoch()))

        // Same account signs back in: new binding, new epoch, and the
        // pre-logout capture still does not match.
        store.saveCredentials(credentials)
        assertEquals(ManualSyncBinding("12345", 1L), store.manualSyncBinding())
        assertFalse(isManualSyncEpochCurrent(binding?.epoch, store.manualSyncEpoch()))
        assertTrue(isManualSyncEpochCurrent(1L, store.manualSyncEpoch()))

        // Every logout bumps again.
        store.clear()
        assertEquals(2L, store.manualSyncEpoch())
    }

    private class FakeSecretStore : SecretStore {
        val values = mutableMapOf<String, String>()
        var failRemove = false
        override suspend fun put(key: String, value: String) {
            values[key] = value
        }

        override suspend fun get(key: String): String? = values[key]
        override suspend fun remove(key: String) {
            if (failRemove) throw IllegalStateException("secret removal failed")
            values.remove(key)
        }
    }

    private class FakeReloginState : ReloginStatePort {
        override suspend fun lastAttemptEpochSeconds(): Long? = null
        override suspend fun recordAttempt(epochSeconds: Long) = Unit
        override suspend fun isBlocked(): Boolean = false
        override suspend fun setBlocked(blocked: Boolean) = Unit
        override suspend fun reset() = Unit
    }

    private fun silentRelogin(secrets: FakeSecretStore) = SilentRelogin(
        secrets = secrets,
        state = FakeReloginState(),
        login = { _, _, _ -> error("not used") },
    )

    @Test
    fun clear_removesSavedSignInPassword() = runTest {
        val secrets = FakeSecretStore()
        val relogin = silentRelogin(secrets)
        val store = TokenStore(FakeDataStore(), silentRelogin = relogin)
        relogin.remember("user@example.com", "secret")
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

        store.clear()

        assertTrue(secrets.values.isEmpty())
        assertNull(store.loadCredentials())
    }

    @Test
    fun clear_secretRemovalFailure_stillSignsOut() = runTest {
        val secrets = FakeSecretStore()
        val relogin = silentRelogin(secrets)
        val store = TokenStore(FakeDataStore(), silentRelogin = relogin)
        relogin.remember("user@example.com", "secret")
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
        secrets.failRemove = true

        // Cleanup failure must not keep the account signed in; the orphaned
        // secret is retried on the next signed-out start.
        store.clear()

        assertNull(store.loadCredentials())
        assertNull(store.token.first())
    }

    @Test
    fun clear_removalWriteFailure_markerBlocksRestoreUntilRetry() = runTest {
        val fake = FakeDataStore()
        val store = TokenStore(fake)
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

        // Marker write succeeds, credential-removal writes keep failing
        // (past clear()'s retries): logout is committed because the
        // retained credentials cannot be restored.
        fake.failUpdateCountdown = 1
        fake.failUpdateTimes = 3
        assertTrue(store.clear())
        assertNull(store.loadCredentials())
        assertNull(store.token.first())
        assertNull(store.miUserId.first())

        // The signed-out retry finishes the removal; a new sign-in then works.
        assertTrue(store.clear())
        store.saveCredentials(
            MiCredentials(
                userId = "67890",
                ssecurity = "ssecurity2",
                serviceToken = "token2",
                passToken = "pass2",
                deviceId = "device-abc",
                region = "de",
                cUserId = "",
            ),
        )
        assertEquals("67890", store.loadCredentials()?.userId)
    }

    @Test
    fun clear_markerWriteFailure_reportsLogoutNotCommitted() = runTest {
        val fake = FakeDataStore()
        val store = TokenStore(fake)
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

        // Even the logout marker cannot be written: the stored session is
        // still restorable, so logout must not be reported as complete.
        fake.failUpdateCountdown = 0
        assertFalse(store.clear())
        assertNotNull(store.loadCredentials())
    }

    @Test
    fun saveCredentials_afterPendingLogout_clearsPreviousSyncHistory() = runTest {
        val fake = FakeDataStore()
        val store = TokenStore(fake)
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
        store.updateLastSync("2026-12-09T10:00:00")
        store.setAutoSync(true)

        // Logout marker commits but removal keeps failing.
        fake.failUpdateCountdown = 1
        fake.failUpdateTimes = 3
        assertTrue(store.clear())

        // Immediate sign-in as another account, no restart in between: the
        // pending cleanup finishes atomically, history does not carry over,
        // phone settings survive.
        store.saveCredentials(
            MiCredentials(
                userId = "67890",
                ssecurity = "ssecurity2",
                serviceToken = "token2",
                passToken = "pass2",
                deviceId = "device-abc",
                region = "de",
                cUserId = "",
            ),
        )
        assertEquals("67890", store.loadCredentials()?.userId)
        assertNull(store.lastSyncTime.first())
        assertEquals(true, store.autoSync.first())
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
