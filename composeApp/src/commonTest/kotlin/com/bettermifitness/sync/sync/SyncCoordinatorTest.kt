package com.bettermifitness.sync.sync

import com.bettermifitness.sync.data.preferences.CredentialsPort
import com.bettermifitness.sync.data.preferences.SyncPreferences
import com.bettermifitness.sync.data.preferences.SyncPreferencesPort
import com.bettermifitness.sync.data.preferences.SyncSessionPort
import com.bettermifitness.sync.data.repository.HealthSyncRunner
import com.bettermifitness.sync.data.repository.SyncProgress
import com.bettermifitness.sync.data.repository.SyncRunResult
import com.bettermifitness.sync.health.HealthAvailability
import com.bettermifitness.sync.health.HealthPermissionRequester
import com.mifitness.miclient.auth.MiCredentials
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking

/**
 * Policy tests for [SyncCoordinator] with pure in-memory fakes (no DataStore / network).
 */
class SyncCoordinatorTest {

    @Test
    fun requireAutoSync_whenDisabled_skipsDataSyncButStillRollsSession() = runBlocking {
        val prefs = FakePrefs(autoSync = false)
        prefs.lastStatus = SyncOutcome.STATUS_SUCCESS
        val session = FakeSession(true)
        val outcome = coordinator(prefs = prefs, token = "t", session = session).run(
            requireAutoSync = true,
            requestHealthPermissions = false,
            userInitiated = false,
        )
        assertEquals(SyncOutcome.Skipped, outcome)
        // The iOS foreground auto-sync path hits this when the toggle is off:
        // a no-op run must leave the manual Success result alone.
        assertEquals(SyncOutcome.STATUS_SUCCESS, prefs.lastStatus)
        assertEquals(null, prefs.lastBgStatus)
        // …but the passport session is still rolled forward so the login outlives
        // weeks without a data sync.
        assertEquals(1, session.staleRefreshes)
    }

    @Test
    fun missingToken_userInitiated_notLoggedIn() = runBlocking {
        val prefs = FakePrefs()
        val outcome = coordinator(prefs = prefs, token = null).run(
            requestHealthPermissions = false,
            userInitiated = true,
        )
        assertEquals(SyncOutcome.NotLoggedIn, outcome)
        assertEquals(SyncOutcome.STATUS_NOT_LOGGED_IN, prefs.lastStatus)
    }

    @Test
    fun healthUnavailable() = runBlocking {
        val prefs = FakePrefs()
        val health = FakeHealth(available = false)
        val outcome = coordinator(prefs = prefs, token = "t", health = health).run(
            requestHealthPermissions = false,
            userInitiated = true,
        )
        assertEquals(SyncOutcome.HealthUnavailable, outcome)
    }

    @Test
    fun permissionDenied_failedNonRetryable() = runBlocking {
        val prefs = FakePrefs()
        val health = FakeHealth(available = true, permissionError = "denied")
        val outcome = coordinator(prefs = prefs, token = "t", health = health).run(
            requestHealthPermissions = true,
            userInitiated = true,
        )
        assertIs<SyncOutcome.Failed>(outcome)
        assertEquals(false, outcome.retryable)
        assertTrue(outcome.message!!.contains("denied"))
    }

    @Test
    fun fullSuccess_persistsOutcome() = runBlocking {
        val prefs = FakePrefs()
        val runner = FakeSyncRunner(
            result = SyncRunResult(
                attempted = 2,
                succeeded = 2,
                failed = 0,
                totalRecords = 10,
                hadRetryableFailure = false,
                hadAuthFailure = false,
                errorMessages = emptyList(),
            ),
        )
        val outcome = coordinator(prefs = prefs, token = "t", runner = runner).run(
            requestHealthPermissions = false,
            userInitiated = true,
            resetProgress = true,
        )
        assertEquals(SyncOutcome.Success, outcome)
        assertTrue(runner.resetCalled)
        assertEquals("success", prefs.lastStatus)
    }

    @Test
    fun partialSuccess_mapsCorrectly() = runBlocking {
        val prefs = FakePrefs()
        val runner = FakeSyncRunner(
            result = SyncRunResult(
                attempted = 3,
                succeeded = 2,
                failed = 1,
                totalRecords = 5,
                hadRetryableFailure = true,
                hadAuthFailure = false,
                errorMessages = listOf("timeout"),
            ),
        )
        val outcome = coordinator(prefs = prefs, token = "t", runner = runner).run(
            requestHealthPermissions = false,
            userInitiated = true,
        )
        assertIs<SyncOutcome.PartialSuccess>(outcome)
        assertEquals(2, outcome.succeeded)
        assertEquals(1, outcome.failed)
        assertEquals(false, outcome.shouldRetryBackground())
    }

    @Test
    fun totalRetryableFailure_shouldRetryBackground() = runBlocking {
        val prefs = FakePrefs()
        val runner = FakeSyncRunner(
            result = SyncRunResult(
                attempted = 1,
                succeeded = 0,
                failed = 1,
                totalRecords = 0,
                hadRetryableFailure = true,
                hadAuthFailure = false,
                errorMessages = listOf("network"),
            ),
        )
        val outcome = coordinator(prefs = prefs, token = "t", runner = runner).run(
            requestHealthPermissions = false,
            userInitiated = true,
        )
        assertIs<SyncOutcome.Failed>(outcome)
        assertTrue(outcome.shouldRetryBackground())
    }

    @Test
    fun emptyEnabledMetrics_skips() = runBlocking {
        val prefs = FakePrefs(enabled = emptySet())
        val outcome = coordinator(prefs = prefs, token = "t").run(
            requestHealthPermissions = false,
            userInitiated = true,
        )
        assertEquals(SyncOutcome.Skipped, outcome)
    }

    @Test
    fun skippedRun_leavesLastSyncPrefsUntouched() = runBlocking {
        val prefs = FakePrefs()
        prefs.lastStatus = SyncOutcome.STATUS_SUCCESS
        val outcome = coordinator(prefs = prefs, token = "t", runner = FakeSyncRunner()).run(
            requestHealthPermissions = false,
            userInitiated = false,
            requireAutoSync = false,
        )
        // Empty repository result maps to Skipped, which must not clobber the prior Success.
        assertEquals(SyncOutcome.Skipped, outcome)
        assertEquals(SyncOutcome.STATUS_SUCCESS, prefs.lastStatus)
    }

    @Test
    fun backgroundRun_recordsBackgroundKeysOnly() = runBlocking {
        val prefs = FakePrefs()
        val runner = FakeSyncRunner(
            result = SyncRunResult(
                attempted = 2,
                succeeded = 2,
                failed = 0,
                totalRecords = 10,
                hadRetryableFailure = false,
                hadAuthFailure = false,
                errorMessages = emptyList(),
            ),
        )
        val outcome = coordinator(prefs = prefs, token = "t", runner = runner).run(
            requestHealthPermissions = false,
            recordAsBackground = true,
            userInitiated = false,
        )
        assertEquals(SyncOutcome.Success, outcome)
        assertEquals(SyncOutcome.STATUS_SUCCESS, prefs.lastBgStatus)
        assertEquals(null, prefs.lastStatus)
    }

    @Test
    fun accountChangesMidRun_skipsWithoutStamping() = runBlocking {
        val prefs = FakePrefs()
        prefs.lastStatus = SyncOutcome.STATUS_SUCCESS
        val session = FakeSession(true)
        session.activeUserId = "111"
        val runner = FakeSyncRunner(
            result = SyncRunResult(
                attempted = 2,
                succeeded = 2,
                failed = 0,
                totalRecords = 10,
                hadRetryableFailure = false,
                hadAuthFailure = false,
                errorMessages = emptyList(),
            ),
            // Logout lands while the run is in flight.
            onSync = { session.activeUserId = null },
        )
        val outcome = coordinator(prefs = prefs, token = "t", session = session, runner = runner).run(
            requestHealthPermissions = false,
            userInitiated = true,
        )
        // Clean Skipped: no last-sync stamp, prior outcome untouched.
        assertEquals(SyncOutcome.Skipped, outcome)
        assertEquals(null, prefs.lastSyncStamp)
        assertEquals(SyncOutcome.STATUS_SUCCESS, prefs.lastStatus)
    }

    @Test
    fun sessionChangedResult_skipsWithoutStamping() = runBlocking {
        val prefs = FakePrefs()
        prefs.lastStatus = SyncOutcome.STATUS_SUCCESS
        val session = FakeSession(true)
        // Same account signed back in: the account id matches again,
        // only the repository's generation-level flag sees the change.
        session.activeUserId = "111"
        val runner = FakeSyncRunner(
            result = SyncRunResult(
                attempted = 1,
                succeeded = 1,
                failed = 0,
                totalRecords = 5,
                hadRetryableFailure = false,
                hadAuthFailure = false,
                errorMessages = emptyList(),
                skipped = 1,
                sessionChanged = true,
            ),
        )
        val outcome = coordinator(prefs = prefs, token = "t", session = session, runner = runner).run(
            requestHealthPermissions = false,
            userInitiated = true,
        )
        assertEquals(SyncOutcome.Skipped, outcome)
        assertEquals(null, prefs.lastSyncStamp)
        assertEquals(SyncOutcome.STATUS_SUCCESS, prefs.lastStatus)
    }

    @Test
    fun concurrentRun_secondReturnsAlreadyRunning() = runBlocking {
        val hold = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val prefs = FakePrefs()
        val runner = BlockingSyncRunner(hold, release)
        val coord = coordinator(prefs = prefs, token = "t", runner = runner)
        val first = async {
            coord.run(requestHealthPermissions = false, userInitiated = true)
        }
        hold.await()
        assertTrue(coord.isRunning.value)
        val second = coord.run(requestHealthPermissions = false, userInitiated = true)
        assertEquals(SyncOutcome.AlreadyRunning, second)
        // AlreadyRunning must not overwrite last sync prefs
        assertEquals(null, prefs.lastStatus)
        release.complete(Unit)
        assertIs<SyncOutcome.Success>(first.await())
        assertEquals(false, coord.isRunning.value)
        assertEquals(SyncOutcome.STATUS_SUCCESS, prefs.lastStatus)
    }

    @Test
    fun historyProbe_waitsForRegularRun() = runBlocking {
        val hold = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val runner = BlockingSyncRunner(hold, release, attempted = 0)
        val coord = coordinator(prefs = FakePrefs(), token = "t", runner = runner)
        val first = async {
            coord.run(requestHealthPermissions = false, userInitiated = true)
        }
        hold.await()
        val probe = async { coord.hasHistoryDataBefore(1_700_000_000, setOf("steps")) }
        // The probe must queue behind the run instead of reaching the
        // runner (and the Mi session) while the run holds the lock.
        delay(50)
        assertEquals(0, runner.probeCalls)
        assertEquals(false, probe.isCompleted)
        release.complete(Unit)
        assertEquals(SyncOutcome.Skipped, first.await())
        assertTrue(probe.await())
        assertEquals(1, runner.probeCalls)
    }

    @Test
    fun activeSession_rollsPassportForwardBeforeSyncing() = runBlocking {
        val session = FakeSession(ok = true)
        val runner = FakeSyncRunner()
        coordinator(prefs = FakePrefs(), token = "t", session = session, runner = runner).run(
            requestHealthPermissions = false,
            userInitiated = true,
        )
        assertEquals(1, session.staleRefreshes)
    }

    @Test
    fun inactiveSession_doesNotAttemptPassportRefresh() = runBlocking {
        val session = FakeSession(ok = false)
        val outcome = coordinator(prefs = FakePrefs(), token = "t", session = session).run(
            requestHealthPermissions = false,
            userInitiated = true,
        )
        assertEquals(SyncOutcome.NotLoggedIn, outcome)
        assertEquals(0, session.staleRefreshes)
    }

    @Test
    fun directBleMethod_blocksCloudSyncBeforeAnyCloudWork() = runBlocking {
        val prefs = FakePrefs(method = SyncMethod.DIRECT_BLE)
        val session = FakeSession(true)
        val runner = FakeSyncRunner()
        val outcome = coordinator(prefs = prefs, token = "t", session = session, runner = runner).run(
            requestHealthPermissions = false,
            userInitiated = true,
        )
        // Exactly one source: Bluetooth mode never falls back to cloud,
        // not even a session refresh.
        assertEquals(SyncOutcome.Skipped, outcome)
        assertEquals(0, runner.syncCalls)
        assertEquals(0, session.ensureActiveCalls)
        assertEquals(0, session.staleRefreshes)
        assertEquals(null, prefs.lastStatus)
    }

    @Test
    fun miCloudMethod_allowsCloudSync() = runBlocking {
        val prefs = FakePrefs(method = SyncMethod.MI_CLOUD)
        val runner = FakeSyncRunner()
        coordinator(prefs = prefs, token = "t", runner = runner).run(
            requestHealthPermissions = false,
            userInitiated = true,
        )
        assertEquals(1, runner.syncCalls)
        // The cloud runner threads its method through as the source
        // recorded on ingested records and sync-run rows.
        assertEquals(SyncMethod.MI_CLOUD, runner.lastSource)
    }

    @Test
    fun dispatch_picksRunnerForConfiguredMethod() = runBlocking {
        val cloud = FakeSourceRunner(SyncMethod.MI_CLOUD)
        val ble = FakeSourceRunner(
            SyncMethod.DIRECT_BLE,
            result = SyncSourceRunResult.Skipped,
        )
        val runners = mapOf(
            SyncMethod.MI_CLOUD to cloud,
            SyncMethod.DIRECT_BLE to ble,
        )
        val cloudOutcome = coordinator(
            prefs = FakePrefs(method = SyncMethod.MI_CLOUD),
            token = "t",
            runners = runners,
        ).run(requestHealthPermissions = false, userInitiated = true)
        // Empty result maps to Skipped; dispatch is proven by the
        // call counts, not the outcome.
        assertEquals(SyncOutcome.Skipped, cloudOutcome)
        assertEquals(1, cloud.runCalls)
        assertEquals(0, ble.runCalls)

        val bleOutcome = coordinator(
            prefs = FakePrefs(method = SyncMethod.DIRECT_BLE),
            token = "t",
            runners = runners,
        ).run(requestHealthPermissions = false, userInitiated = true)
        assertEquals(SyncOutcome.Skipped, bleOutcome)
        assertEquals(1, cloud.runCalls)
        assertEquals(1, ble.runCalls)
    }

    @Test
    fun missingRunnerForMethod_skipsWithoutFallback() = runBlocking {
        val cloud = FakeSourceRunner(SyncMethod.MI_CLOUD)
        val outcome = coordinator(
            prefs = FakePrefs(method = SyncMethod.DIRECT_BLE),
            token = "t",
            runners = mapOf(SyncMethod.MI_CLOUD to cloud),
        ).run(requestHealthPermissions = false, userInitiated = true)
        // Exactly one source: no registered BLE runner must not run
        // the cloud runner instead.
        assertEquals(SyncOutcome.Skipped, outcome)
        assertEquals(0, cloud.runCalls)
    }

    @Test
    fun directBleStub_returnsSkipped() = runBlocking {
        val stub = DirectBleSyncRunner()
        assertEquals(SyncMethod.DIRECT_BLE, stub.method)
        assertEquals(
            SyncOutcome.Skipped,
            stub.preflight(userInitiated = true, requireAutoSync = false),
        )
        val result = stub.run(
            SyncSourceRequest(from = "from", to = "to", enabled = setOf("steps")),
        )
        assertEquals(SyncSourceRunResult.Skipped, result)
    }

    private fun coordinator(
        prefs: FakePrefs,
        token: String?,
        sessionOk: Boolean = true,
        session: FakeSession = FakeSession(sessionOk),
        health: FakeHealth = FakeHealth(),
        runner: HealthSyncRunner = FakeSyncRunner(),
        runners: Map<SyncMethod, SyncSourceRunner>? = null,
    ) = SyncCoordinator(
        session = session,
        syncPreferences = prefs,
        healthAvailability = health,
        healthPermissions = health,
        runners = runners ?: mapOf(
            SyncMethod.MI_CLOUD to MiCloudSyncRunner(
                session = session,
                credentials = FakeCredentials(token),
                repository = runner,
            ),
            SyncMethod.DIRECT_BLE to DirectBleSyncRunner(),
        ),
    )

    private class FakeSession(private val ok: Boolean) : SyncSessionPort {
        var staleRefreshes = 0
        var ensureActiveCalls = 0
        var activeUserId: String? = null
        override val activeUserIdOrNull: String? get() = activeUserId
        override suspend fun ensureActive(): Boolean {
            ensureActiveCalls++
            return ok
        }
        override suspend fun refreshSessionIfStale() {
            staleRefreshes++
        }
    }

    private class FakeCredentials(token: String?) : CredentialsPort {
        override val token: Flow<String?> = MutableStateFlow(token)
        override suspend fun loadCredentials(): MiCredentials? = null
        override suspend fun saveCredentials(credentials: MiCredentials) = Unit
    }

    private class FakePrefs(
        autoSync: Boolean = true,
        enabled: Set<String> = SyncPreferences.ALL_METRIC_KEYS,
        rangeDays: Int = 7,
        method: SyncMethod = SyncMethod.MI_CLOUD,
    ) : SyncPreferencesPort {
        override val syncMethod = MutableStateFlow(method)
        override val autoSync = MutableStateFlow(autoSync)
        override val enabledMetrics = MutableStateFlow(enabled)
        override val syncRangeDays = MutableStateFlow(rangeDays)
        var lastStatus: String? = null
        var lastMessage: String? = null
        var lastBgStatus: String? = null
        var lastBgMessage: String? = null
        var lastSyncStamp: String? = null
        var lastBgSyncStamp: String? = null

        override suspend fun updateLastSync(timestamp: String) {
            lastSyncStamp = timestamp
        }
        override suspend fun updateLastBackgroundSync(timestamp: String) {
            lastBgSyncStamp = timestamp
        }
        override suspend fun updateLastSyncOutcome(status: String, message: String?) {
            lastStatus = status
            lastMessage = message
        }
        override suspend fun updateLastBackgroundSyncOutcome(status: String, message: String?) {
            lastBgStatus = status
            lastBgMessage = message
        }
    }

    private class FakeHealth(
        var available: Boolean = true,
        var permissionError: String? = null,
    ) : HealthAvailability, HealthPermissionRequester {
        override suspend fun isAvailable(): Boolean = available
        override suspend fun availabilityHint(): String? = if (available) null else "missing"
        override fun healthServiceName(): String = "Test Health"
        override fun openHealthService() = Unit
        override suspend fun hasWritePermissions(): Boolean = available && permissionError == null
        override suspend fun hasWeightReadPermissions(): Boolean = true
        override suspend fun requestPermissions() {
            permissionError?.let { throw Exception(it) }
        }
    }

    private class FakeSyncRunner(
        private val onSync: () -> Unit = {},
        private val result: SyncRunResult = SyncRunResult(
            attempted = 0,
            succeeded = 0,
            failed = 0,
            totalRecords = 0,
            hadRetryableFailure = false,
            hadAuthFailure = false,
            errorMessages = emptyList(),
        ),
    ) : HealthSyncRunner {
        var resetCalled = false
        var syncCalls = 0
        var lastSource: SyncMethod? = null
        private val progress = MutableStateFlow(SyncProgress())
        override val syncProgress: StateFlow<SyncProgress> = progress.asStateFlow()
        override suspend fun syncAll(
            from: String,
            to: String,
            enabled: Set<String>,
            expectedUserId: String?,
            windowBound: Boolean,
            source: SyncMethod,
        ): SyncRunResult {
            syncCalls++
            lastSource = source
            onSync()
            return result
        }
        override fun resetProgress() {
            resetCalled = true
        }
    }

    private class BlockingSyncRunner(
        private val hold: kotlinx.coroutines.CompletableDeferred<Unit>,
        private val release: kotlinx.coroutines.CompletableDeferred<Unit>,
        private val attempted: Int = 1,
    ) : HealthSyncRunner {
        var probeCalls = 0
        private val progress = MutableStateFlow(SyncProgress())
        override val syncProgress: StateFlow<SyncProgress> = progress.asStateFlow()
        override suspend fun hasHistoryDataBefore(
            endEpochSeconds: Long,
            enabled: Set<String>,
        ): Boolean {
            probeCalls++
            return true
        }
        override suspend fun syncAll(
            from: String,
            to: String,
            enabled: Set<String>,
            expectedUserId: String?,
            windowBound: Boolean,
            source: SyncMethod,
        ): SyncRunResult {
            hold.complete(Unit)
            release.await()
            return SyncRunResult(
                attempted = attempted,
                succeeded = attempted,
                failed = 0,
                totalRecords = 1,
                hadRetryableFailure = false,
                hadAuthFailure = false,
                errorMessages = emptyList(),
            )
        }
        override fun resetProgress() = Unit
    }

    private class FakeSourceRunner(
        override val method: SyncMethod,
        private val result: SyncSourceRunResult = SyncSourceRunResult.Completed(
            SyncRunResult(
                attempted = 0,
                succeeded = 0,
                failed = 0,
                totalRecords = 0,
                hadRetryableFailure = false,
                hadAuthFailure = false,
                errorMessages = emptyList(),
            ),
        ),
    ) : SyncSourceRunner {
        var runCalls = 0
        override val syncProgress: StateFlow<SyncProgress> =
            MutableStateFlow(SyncProgress()).asStateFlow()
        override suspend fun run(request: SyncSourceRequest): SyncSourceRunResult {
            runCalls++
            return result
        }
    }
}
