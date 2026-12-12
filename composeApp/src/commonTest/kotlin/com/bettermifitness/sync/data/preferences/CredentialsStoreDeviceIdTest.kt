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
    }

    @Test
    fun savingCredentialsDoesNotReplaceExistingDeviceId() = runTest {
        val existing = "wb_existing-device-id"
        val dataStore = FakeDataStore(initialDeviceId = existing)
        val credentials = CredentialsStore(dataStore)

        credentials.saveCredentials(
            MiCredentials(
                userId = "12345",
                ssecurity = "ssecurity",
                serviceToken = "service-token",
                passToken = "pass-token",
                deviceId = "wb_new-device-id",
                region = "sg",
                cUserId = "",
            ),
        )

        assertEquals(existing, dataStore.deviceId())
    }

    @Test
    fun platformIdIsRestoredIntoDataStore() = runTest {
        val restored = "wb_keychain-device-id"
        val dataStore = FakeDataStore()
        val platformStore = FakePlatformDeviceIdStore(stableDeviceId = restored)

        val deviceId = CredentialsStore(dataStore, platformStore).ensureDeviceId()

        assertEquals(restored, deviceId)
        assertEquals(restored, dataStore.deviceId())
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
        assertEquals(listOf(browserId), platformStore.savedDeviceIds)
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
    fun platformSaveFailureDoesNotBlockStoredOrCommittedDeviceIds() = runTest {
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

        val recovered = "wb_recovered-platform-id"
        newPlatformStore.saveFailure = null
        newPlatformStore.stableDeviceId = recovered
        assertEquals(recovered, newCredentials.ensureDeviceId())
        assertEquals(recovered, newDataStore.deviceId())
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
    fun pendingFallbackBackfillRecoversTrustedPlatformIdAfterTemporaryReadFailure() = runTest {
        val provisional = "wb_provisional-fallback"
        val trusted = "wb_previously-trusted"
        val dataStore = FakeDataStore(
            initialDeviceId = provisional,
            initialDeviceIdPendingPlatform = true,
        )
        val platformStore = FakePlatformDeviceIdStore(stableDeviceId = trusted).apply {
            loadUnavailable = true
        }
        val credentials = CredentialsStore(dataStore, platformStore)

        credentials.backfillPlatformDeviceIdIfPresent()
        assertEquals(provisional, dataStore.deviceId())
        assertTrue(dataStore.deviceIdPendingPlatform())
        assertTrue(platformStore.savedDeviceIds.isEmpty())

        platformStore.loadUnavailable = false
        credentials.backfillPlatformDeviceIdIfPresent()

        assertEquals(trusted, dataStore.deviceId())
        assertFalse(dataStore.deviceIdPendingPlatform())
        assertTrue(platformStore.savedDeviceIds.isEmpty())
    }

    @Test
    fun pendingFallbackBecomesAuthoritativeWhenPlatformConfirmsMissing() = runTest {
        val provisional = "wb_provisional-fallback"
        val dataStore = FakeDataStore(
            initialDeviceId = provisional,
            initialDeviceIdPendingPlatform = true,
        )
        val platformStore = FakePlatformDeviceIdStore()

        val deviceId = CredentialsStore(dataStore, platformStore).ensureDeviceId()

        assertEquals(provisional, deviceId)
        assertFalse(dataStore.deviceIdPendingPlatform())
        assertEquals(listOf(provisional), platformStore.savedDeviceIds)
    }

    @Test
    fun authenticatedSessionKeepsProvisionalIdUntilLogout() = runTest {
        val provisional = "wb_provisional-session-id"
        val trusted = "wb_previously-trusted"
        val dataStore = FakeDataStore(
            initialDeviceId = provisional,
            initialDeviceIdPendingPlatform = true,
        )
        val platformStore = FakePlatformDeviceIdStore(stableDeviceId = trusted)
        val credentials = CredentialsStore(dataStore, platformStore)
        credentials.saveCredentials(
            MiCredentials(
                userId = "12345",
                ssecurity = "ssecurity",
                serviceToken = "service-token",
                passToken = "pass-token",
                deviceId = provisional,
                region = "sg",
                cUserId = "",
            ),
        )

        assertEquals(provisional, credentials.ensureDeviceId())
        credentials.backfillPlatformDeviceIdIfPresent()
        assertEquals(provisional, dataStore.deviceId())
        assertTrue(dataStore.deviceIdPendingPlatform())
        assertTrue(platformStore.savedDeviceIds.isEmpty())

        credentials.clearCredentials()
        assertEquals(trusted, credentials.ensureDeviceId())
        assertEquals(trusted, dataStore.deviceId())
        assertFalse(dataStore.deviceIdPendingPlatform())
    }

    @Test
    fun activeSessionBackfillsItsIdOnlyWhenPlatformConfirmsMissing() = runTest {
        val provisional = "wb_provisional-session-id"
        val dataStore = FakeDataStore(
            initialDeviceId = provisional,
            initialDeviceIdPendingPlatform = true,
        )
        val platformStore = FakePlatformDeviceIdStore()
        val credentials = CredentialsStore(dataStore, platformStore)
        credentials.saveCredentials(
            MiCredentials(
                userId = "12345",
                ssecurity = "ssecurity",
                serviceToken = "service-token",
                passToken = "pass-token",
                deviceId = provisional,
                region = "sg",
                cUserId = "",
            ),
        )

        assertEquals(provisional, credentials.ensureDeviceId())

        assertEquals(provisional, dataStore.deviceId())
        assertEquals(provisional, credentials.loadCredentials()?.deviceId)
        assertFalse(dataStore.deviceIdPendingPlatform())
        assertEquals(listOf(provisional), platformStore.savedDeviceIds)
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
        assertEquals(listOf(deviceId), platformStore.savedDeviceIds)
        assertFalse(dataStore.deviceIdPendingPlatform())
    }
}
