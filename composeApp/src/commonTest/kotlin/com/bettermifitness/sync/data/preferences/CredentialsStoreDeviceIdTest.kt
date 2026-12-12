package com.bettermifitness.sync.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.mifitness.miclient.auth.MiCredentials
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CredentialsStoreDeviceIdTest {
    private class FakeDataStore(
        initialDeviceId: String? = null,
        initialDeviceIdPendingPlatform: Boolean = false,
    ) : DataStore<Preferences> {
        private val deviceIdKey = stringPreferencesKey("device_id")
        private val deviceIdPendingPlatformKey = booleanPreferencesKey("device_id_pending_platform")
        private val state: MutableStateFlow<Preferences> = MutableStateFlow(
            mutablePreferencesOf().apply {
                initialDeviceId?.let { this[deviceIdKey] = it }
                if (initialDeviceIdPendingPlatform) {
                    this[deviceIdPendingPlatformKey] = true
                }
            },
        )

        override val data: Flow<Preferences> = state

        override suspend fun updateData(
            transform: suspend (Preferences) -> Preferences,
        ): Preferences {
            val updated = transform(state.value)
            state.value = updated
            return updated
        }

        fun deviceId(): String? = state.value[deviceIdKey]

        fun deviceIdPendingPlatform(): Boolean = state.value[deviceIdPendingPlatformKey] == true
    }

    private class FakePlatformDeviceIdStore(
        var stableDeviceId: String? = null,
    ) : PlatformDeviceIdStore {
        var loadCount = 0
        var loadFailure: Throwable? = null
        var loadUnavailable = false
        var saveFailure: Throwable? = null
        val savedDeviceIds = mutableListOf<String>()

        override suspend fun loadStableDeviceId(): PlatformDeviceIdResult {
            loadFailure?.let { throw it }
            loadCount++
            if (loadUnavailable) return PlatformDeviceIdResult.Unavailable
            return stableDeviceId
                ?.let { PlatformDeviceIdResult.Available(it) }
                ?: PlatformDeviceIdResult.Missing
        }

        override suspend fun saveDeviceId(deviceId: String) {
            saveFailure?.let { throw it }
            savedDeviceIds += deviceId
            stableDeviceId = deviceId
        }
    }

    private enum class PostLogoutPlatformState {
        SAME_ID,
        DIFFERENT_ID,
        MISSING,
        UNAVAILABLE,
    }

    private fun loginCredentials(deviceId: String) = MiCredentials(
        userId = "12345",
        ssecurity = "ssecurity",
        serviceToken = "service-token",
        passToken = "pass-token",
        deviceId = deviceId,
        region = "sg",
        cUserId = "",
    )

    private suspend fun assertLogoutLoginKeepsDeviceId(state: PostLogoutPlatformState) {
        val dataStore = FakeDataStore()
        val platformStore = FakePlatformDeviceIdStore().apply { loadUnavailable = true }
        val credentials = CredentialsStore(dataStore, platformStore)
        val firstLoginId = credentials.ensureDeviceId()

        assertTrue(dataStore.deviceIdPendingPlatform())
        credentials.saveCredentials(loginCredentials(firstLoginId))
        assertFalse(dataStore.deviceIdPendingPlatform())
        assertEquals(listOf(firstLoginId), platformStore.savedDeviceIds)
        assertTrue(TokenStore(dataStore, credentials = credentials).clear())

        when (state) {
            PostLogoutPlatformState.SAME_ID -> {
                platformStore.stableDeviceId = firstLoginId
                platformStore.loadUnavailable = false
            }
            PostLogoutPlatformState.DIFFERENT_ID -> {
                platformStore.stableDeviceId = "wb_different-keychain-id"
                platformStore.loadUnavailable = false
            }
            PostLogoutPlatformState.MISSING -> {
                platformStore.stableDeviceId = null
                platformStore.loadUnavailable = false
            }
            PostLogoutPlatformState.UNAVAILABLE -> {
                platformStore.stableDeviceId = null
                platformStore.loadUnavailable = true
                platformStore.saveFailure = IllegalStateException("Keychain unavailable")
            }
        }

        val loadCountBeforeRelogin = platformStore.loadCount
        val reloginId = credentials.ensureDeviceId()

        assertEquals(firstLoginId, reloginId)
        assertEquals(loadCountBeforeRelogin, platformStore.loadCount)
        credentials.saveCredentials(loginCredentials(reloginId))
        assertEquals(firstLoginId, dataStore.deviceId())
        assertEquals(firstLoginId, credentials.loadCredentials()?.deviceId)
        assertFalse(dataStore.deviceIdPendingPlatform())
    }

    @Test
    fun existingDataStoreIdWinsAndBackfillsPlatformStore() = runTest {
        val existing = "wb_existing-device-id"
        val dataStore = FakeDataStore(initialDeviceId = existing)
        val platformStore = FakePlatformDeviceIdStore(stableDeviceId = "wb_different-id")

        val deviceId = CredentialsStore(dataStore, platformStore).ensureDeviceId()

        assertEquals(existing, deviceId)
        assertEquals(0, platformStore.loadCount)
        assertEquals(listOf(existing), platformStore.savedDeviceIds)
    }

    @Test
    fun startupBackfillOnlyCopiesAnExistingId() = runTest {
        val existing = "wb_existing-device-id"
        val platformStore = FakePlatformDeviceIdStore()
        val credentials = CredentialsStore(FakeDataStore(existing), platformStore)

        credentials.backfillPlatformDeviceIdIfPresent()

        assertEquals(listOf(existing), platformStore.savedDeviceIds)
        assertEquals(0, platformStore.loadCount)

        val emptyPlatformStore = FakePlatformDeviceIdStore()
        val emptyCredentials = CredentialsStore(FakeDataStore(), emptyPlatformStore)
        emptyCredentials.backfillPlatformDeviceIdIfPresent()

        assertTrue(emptyPlatformStore.savedDeviceIds.isEmpty())
        assertEquals(0, emptyPlatformStore.loadCount)

        val pendingPlatformStore = FakePlatformDeviceIdStore(stableDeviceId = "wb_keychain-id")
        val pendingCredentials = CredentialsStore(
            FakeDataStore("wb_provisional-id", initialDeviceIdPendingPlatform = true),
            pendingPlatformStore,
        )
        pendingCredentials.backfillPlatformDeviceIdIfPresent()

        assertTrue(pendingPlatformStore.savedDeviceIds.isEmpty())
        assertEquals(0, pendingPlatformStore.loadCount)
    }

    @Test
    fun successfulAuthPromotesTheDeviceIdUsedByLogin() = runTest {
        val usedByLogin = "wb_authenticated-device-id"
        val dataStore = FakeDataStore(initialDeviceIdPendingPlatform = true)
        val credentials = CredentialsStore(dataStore)

        credentials.saveCredentials(loginCredentials(usedByLogin))

        assertEquals(usedByLogin, dataStore.deviceId())
        assertFalse(dataStore.deviceIdPendingPlatform())
    }

    @Test
    fun emptyDataStoreAfterReinstallRestoresAvailablePlatformId() = runTest {
        val restored = "wb_keychain-device-id"
        val dataStore = FakeDataStore()
        val platformStore = FakePlatformDeviceIdStore(stableDeviceId = restored)

        val deviceId = CredentialsStore(dataStore, platformStore).ensureDeviceId()

        assertEquals(restored, deviceId)
        assertEquals(restored, dataStore.deviceId())
        assertFalse(dataStore.deviceIdPendingPlatform())
        assertTrue(platformStore.savedDeviceIds.isEmpty())
    }

    @Test
    fun browserCandidateCannotReplaceExistingDeviceId() = runTest {
        val existing = "wb_existing-device-id"
        val dataStore = FakeDataStore(initialDeviceId = existing)
        val platformStore = FakePlatformDeviceIdStore()

        val deviceId = CredentialsStore(dataStore, platformStore)
            .restoreDeviceId("wb_browser-device-id")

        assertEquals(existing, deviceId)
        assertEquals(existing, dataStore.deviceId())
        assertEquals(listOf(existing), platformStore.savedDeviceIds)
    }

    @Test
    fun platformIdTakesPrecedenceOverBrowserCandidate() = runTest {
        val stable = "wb_platform-device-id"
        val dataStore = FakeDataStore()
        val platformStore = FakePlatformDeviceIdStore(stableDeviceId = stable)

        val deviceId = CredentialsStore(dataStore, platformStore)
            .restoreDeviceId("wb_browser-device-id")

        assertEquals(stable, deviceId)
        assertEquals(stable, dataStore.deviceId())
        assertTrue(platformStore.savedDeviceIds.isEmpty())
    }

    @Test
    fun browserCandidateIsPersistedWhenNoStoredOrPlatformIdExists() = runTest {
        val browserId = "wb_browser-device-id"
        val dataStore = FakeDataStore()
        val platformStore = FakePlatformDeviceIdStore()

        val deviceId = CredentialsStore(dataStore, platformStore).restoreDeviceId(browserId)

        assertEquals(browserId, deviceId)
        assertEquals(browserId, dataStore.deviceId())
        assertTrue(dataStore.deviceIdPendingPlatform())
        assertTrue(platformStore.savedDeviceIds.isEmpty())
    }

    @Test
    fun signedOutBootstrapLeavesMissingIdForPlatformResolution() = runTest {
        val stable = "wb_platform-device-id"
        val dataStore = FakeDataStore()
        val platformStore = FakePlatformDeviceIdStore(stableDeviceId = stable)
        val credentials = CredentialsStore(dataStore, platformStore)

        assertTrue(TokenStore(dataStore, credentials = credentials).clear())
        assertEquals(null, dataStore.deviceId())
        assertEquals(stable, credentials.ensureDeviceId())
        assertEquals(stable, dataStore.deviceId())
        assertEquals(1, platformStore.loadCount)
    }

    @Test
    fun platformSaveFailureDoesNotBlockSuccessfulAuthPromotion() = runTest {
        val existing = "wb_existing-device-id"
        val existingStore = FakePlatformDeviceIdStore().apply {
            saveFailure = IllegalStateException("Keychain unavailable")
        }
        val existingCredentials = CredentialsStore(FakeDataStore(existing), existingStore)

        assertEquals(existing, existingCredentials.ensureDeviceId())

        val newDataStore = FakeDataStore()
        val newPlatformStore = FakePlatformDeviceIdStore().apply {
            saveFailure = IllegalStateException("Keychain unavailable")
        }
        val newCredentials = CredentialsStore(newDataStore, newPlatformStore)
        val generated = newCredentials.ensureDeviceId()

        assertNotNull(Regex("^wb_[0-9a-f]{32}$").matchEntire(generated))
        assertEquals(generated, newDataStore.deviceId())
        assertTrue(newDataStore.deviceIdPendingPlatform())

        newCredentials.saveCredentials(loginCredentials(generated))

        assertEquals(generated, newDataStore.deviceId())
        assertEquals(generated, newCredentials.loadCredentials()?.deviceId)
        assertFalse(newDataStore.deviceIdPendingPlatform())
    }

    @Test
    fun platformSaveCancellationIsNotSwallowed() = runTest {
        val platformStore = FakePlatformDeviceIdStore().apply {
            saveFailure = CancellationException("cancelled")
        }
        val credentials = CredentialsStore(FakeDataStore("wb_existing-device-id"), platformStore)
        var cancellation: CancellationException? = null

        try {
            credentials.ensureDeviceId()
        } catch (e: CancellationException) {
            cancellation = e
        }

        assertNotNull(cancellation)
    }

    @Test
    fun unavailablePlatformReadPersistsProvisionalRandomFallback() = runTest {
        val dataStore = FakeDataStore()
        val platformStore = FakePlatformDeviceIdStore().apply {
            loadUnavailable = true
        }
        val credentials = CredentialsStore(dataStore, platformStore)

        val deviceId = credentials.ensureDeviceId()

        assertNotNull(Regex("^wb_[0-9a-f]{32}$").matchEntire(deviceId))
        assertEquals(deviceId, dataStore.deviceId())
        assertTrue(dataStore.deviceIdPendingPlatform())
        assertTrue(platformStore.savedDeviceIds.isEmpty())
    }

    @Test
    fun pendingIdStaysFixedThroughoutOtpAndBrowserFallback() = runTest {
        val provisional = "wb_provisional-fallback"
        val dataStore = FakeDataStore(
            initialDeviceId = provisional,
            initialDeviceIdPendingPlatform = true,
        )
        val platformStore = FakePlatformDeviceIdStore(stableDeviceId = "wb_recovered-keychain-id")
        val credentials = CredentialsStore(dataStore, platformStore)

        assertEquals(provisional, credentials.ensureDeviceId())
        assertEquals(provisional, credentials.restoreDeviceId("wb_browser-redirect-id"))
        credentials.backfillPlatformDeviceIdIfPresent()

        assertEquals(provisional, dataStore.deviceId())
        assertTrue(dataStore.deviceIdPendingPlatform())
        assertEquals(0, platformStore.loadCount)
        assertTrue(platformStore.savedDeviceIds.isEmpty())
    }

    @Test
    fun logoutLoginKeepsDeviceIdWhenKeychainHasSameId() = runTest {
        assertLogoutLoginKeepsDeviceId(PostLogoutPlatformState.SAME_ID)
    }

    @Test
    fun logoutLoginKeepsDeviceIdWhenKeychainHasDifferentId() = runTest {
        assertLogoutLoginKeepsDeviceId(PostLogoutPlatformState.DIFFERENT_ID)
    }

    @Test
    fun logoutLoginKeepsDeviceIdWhenKeychainItemIsMissing() = runTest {
        assertLogoutLoginKeepsDeviceId(PostLogoutPlatformState.MISSING)
    }

    @Test
    fun logoutLoginKeepsDeviceIdWhenKeychainIsUnavailable() = runTest {
        assertLogoutLoginKeepsDeviceId(PostLogoutPlatformState.UNAVAILABLE)
    }

    @Test
    fun unexpectedPlatformReadFailureStillPropagates() = runTest {
        val dataStore = FakeDataStore()
        val platformStore = FakePlatformDeviceIdStore().apply {
            loadFailure = IllegalStateException("unexpected read failure")
        }
        val credentials = CredentialsStore(dataStore, platformStore)
        var failure: IllegalStateException? = null

        try {
            credentials.ensureDeviceId()
        } catch (e: IllegalStateException) {
            failure = e
        }

        assertNotNull(failure)
        assertEquals(null, dataStore.deviceId())
    }

    @Test
    fun missingPlatformIdFallsBackToRandomAndPersistsIt() = runTest {
        val dataStore = FakeDataStore()
        val platformStore = FakePlatformDeviceIdStore(stableDeviceId = " ")

        val deviceId = CredentialsStore(dataStore, platformStore).ensureDeviceId()

        assertNotNull(Regex("^wb_[0-9a-f]{32}$").matchEntire(deviceId))
        assertEquals(deviceId, dataStore.deviceId())
        assertTrue(dataStore.deviceIdPendingPlatform())
        assertTrue(platformStore.savedDeviceIds.isEmpty())
    }
}
