package com.bettermifitness.sync.sync

import com.bettermifitness.sync.data.preferences.CredentialsPort
import com.bettermifitness.sync.data.preferences.HistoryRangeChoice
import com.bettermifitness.sync.data.preferences.HistorySyncState
import com.bettermifitness.sync.data.preferences.HistorySyncStatus
import com.bettermifitness.sync.data.preferences.HistorySyncStore
import com.bettermifitness.sync.data.preferences.SyncPreferencesPort
import com.bettermifitness.sync.data.preferences.SyncSessionPort
import com.bettermifitness.sync.data.repository.HealthSyncRunner
import com.bettermifitness.sync.data.repository.SyncProgress
import com.bettermifitness.sync.data.repository.SyncRunResult
import com.bettermifitness.sync.health.HealthAvailability
import com.bettermifitness.sync.health.HealthPermissionRequester
import com.bettermifitness.sync.health.HealthQuotaExceededException
import com.mifitness.miclient.api.MiApiException
import com.mifitness.miclient.auth.MiCredentials
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class HistoryPeriodPlannerTest {

    @Test
    fun totalPeriods_roundsUp() {
        val day = 24L * 60L * 60L
        assertEquals(3, HistoryPeriodPlanner.totalPeriods(0L, 90L * day))
        assertEquals(4, HistoryPeriodPlanner.totalPeriods(0L, 91L * day))
        assertEquals(0, HistoryPeriodPlanner.totalPeriods(10L, 10L))
    }

    @Test
    fun nextPeriod_newestFirstAndClampsToStart() {
        val period = HistoryPeriodPlanner.PERIOD_SECONDS
        assertEquals(
            (2 * period)..(3 * period),
            HistoryPeriodPlanner.nextPeriod(3 * period, 0L),
        )
        assertEquals(5L..period, HistoryPeriodPlanner.nextPeriod(period, 5L))
        assertEquals(null, HistoryPeriodPlanner.nextPeriod(5L, 5L))
    }

    @Test
    fun resolveStart_choices() {
        val now = 1_000_000_000L
        val day = 24L * 60L * 60L
        assertEquals(null, HistoryPeriodPlanner.resolveStart(HistoryRangeChoice.ENTIRE, now, null))
        assertEquals(now - 90L * day, HistoryPeriodPlanner.resolveStart(HistoryRangeChoice.DAYS_90, now, null))
        assertEquals(now - 365L * day, HistoryPeriodPlanner.resolveStart(HistoryRangeChoice.YEAR_1, now, null))
        assertEquals(42L, HistoryPeriodPlanner.resolveStart(HistoryRangeChoice.CUSTOM, now, 42L))
        assertEquals(now, HistoryPeriodPlanner.resolveStart(HistoryRangeChoice.CUSTOM, now, now + day))
    }

    @Test
    fun resolveEnd_customRangeClamps() {
        val now = 1_000_000_000L
        val day = 24L * 60L * 60L
        // Non-custom choices always end now.
        assertEquals(
            now,
            HistoryPeriodPlanner.resolveEnd(HistoryRangeChoice.DAYS_90, now, now - 90L * day, 42L),
        )
        // Custom end in the past is kept, future end clamps to now.
        assertEquals(
            now - 30L * day,
            HistoryPeriodPlanner.resolveEnd(
                HistoryRangeChoice.CUSTOM, now, now - 90L * day, now - 30L * day,
            ),
        )
        assertEquals(
            now,
            HistoryPeriodPlanner.resolveEnd(HistoryRangeChoice.CUSTOM, now, 42L, now + day),
        )
        // Inverted pair still yields a valid range after the start.
        assertEquals(
            101L,
            HistoryPeriodPlanner.resolveEnd(HistoryRangeChoice.CUSTOM, now, 100L, 50L),
        )
        // Missing custom end falls back to now.
        assertEquals(
            now,
            HistoryPeriodPlanner.resolveEnd(HistoryRangeChoice.CUSTOM, now, 42L, null),
        )
    }

}

class HistorySyncEngineTest {

    @Test
    fun start90Days_runsThreePeriodsAndCompletes() = runBlocking {
        val runner = RecordingRunner { _, _ -> success(records = 5) }
        val engine = engine(runner)
        engine.start(HistoryRangeChoice.DAYS_90)
        val done = awaitStatus(engine, HistorySyncStatus.COMPLETED)
        assertEquals(3, done.periodsDone)
        assertEquals(3, done.totalPeriods)
        assertTrue(done.foundData)
        assertEquals(3, runner.windows.size)
        assertTrue(runner.windows.all { it.second })
    }

    @Test
    fun partialPeriod_isRetriedAfterCursorAndCompletes() = runBlocking {
        var calls = 0
        val runner = RecordingRunner { _, _ ->
            calls++
            if (calls == 1) {
                SyncRunResult(2, 1, 1, 3, true, false, listOf("timeout"))
            } else {
                success(records = 2)
            }
        }
        val engine = engine(runner)
        engine.start(HistoryRangeChoice.DAYS_90)
        val done = awaitStatus(engine, HistorySyncStatus.COMPLETED)
        assertEquals(3, done.periodsDone)
        assertTrue(done.failedPeriodStarts.isEmpty())
        // 3 main periods + 1 retry of the partial one.
        assertEquals(4, runner.windows.size)
    }

    @Test
    fun entireHistory_stopsWhenProbeFindsNothingOlder() = runBlocking {
        var calls = 0
        // Data in the first period, then empty; probe says nothing
        // older exists, so one empty period ends the run.
        val runner = RecordingRunner(
            handler = { _, _ ->
                calls++
                success(records = if (calls == 1) 10 else 0)
            },
            hasOlder = { false },
        )
        val engine = engine(runner)
        engine.start(HistoryRangeChoice.ENTIRE)
        val done = awaitStatus(engine, HistorySyncStatus.COMPLETED)
        assertEquals(2, done.periodsDone)
        assertTrue(done.foundData)
    }

    @Test
    fun entireHistory_crossesLongEmptyGapWhenProbeFindsOlder() = runBlocking {
        var calls = 0
        // 20 empty periods (past the old 12-period cap), then data
        // again, then empty with nothing older.
        val runner = RecordingRunner(
            handler = { _, _ ->
                calls++
                success(records = if (calls == 1 || calls == 22) 10 else 0)
            },
            hasOlder = { calls < 22 },
        )
        val engine = engine(runner)
        engine.start(HistoryRangeChoice.ENTIRE)
        val done = awaitStatus(engine, HistorySyncStatus.COMPLETED)
        assertEquals(23, done.periodsDone)
        assertTrue(done.foundData)
    }

    @Test
    fun entireHistory_noDataAtAllStopsAfterProbe() = runBlocking {
        val runner = RecordingRunner(
            handler = { _, _ -> success(records = 0) },
            hasOlder = { false },
        )
        val engine = engine(runner)
        engine.start(HistoryRangeChoice.ENTIRE)
        val done = awaitStatus(engine, HistorySyncStatus.COMPLETED)
        assertEquals(1, done.periodsDone)
        assertEquals(false, done.foundData)
    }

    @Test
    fun stopThenResume_keepsProgress() = runBlocking {
        val runner = RecordingRunner { _, _ ->
            delay(120)
            success(records = 1)
        }
        val engine = engine(runner)
        engine.start(HistoryRangeChoice.YEAR_1)
        withTimeout(5_000) {
            engine.state.first { it.periodsDone >= 1 }
        }
        engine.stop()
        val stopped = awaitStatus(engine, HistorySyncStatus.STOPPED)
        assertTrue(stopped.periodsDone >= 1)
        engine.resume()
        val done = awaitStatus(engine, HistorySyncStatus.COMPLETED)
        assertEquals(done.totalPeriods, done.periodsDone)
    }

    @Test
    fun interruptedStop_isMarkedForAutoResume_userStopIsNot() = runBlocking {
        val runner = RecordingRunner { _, _ ->
            delay(120)
            success(records = 1)
        }
        val engine = engine(runner)
        engine.start(HistoryRangeChoice.YEAR_1)
        withTimeout(5_000) { engine.state.first { it.periodsDone >= 1 } }
        engine.stop(interrupted = true)
        val stopped = awaitStatus(engine, HistorySyncStatus.STOPPED)
        assertTrue(stopped.interrupted)

        engine.resume()
        withTimeout(5_000) {
            engine.state.first { it.status == HistorySyncStatus.RUNNING }
        }
        engine.stop()
        val userStopped = awaitStatus(engine, HistorySyncStatus.STOPPED)
        assertEquals(false, userStopped.interrupted)
    }

    @Test
    fun completedHistory_skipsForegroundAutoSync() = runBlocking {
        val runner = RecordingRunner { _, _ -> success(records = 1) }
        val engine = engine(runner)
        assertEquals(false, engine.shouldSkipForegroundAutoSync())
        engine.start(HistoryRangeChoice.DAYS_90)
        awaitStatus(engine, HistorySyncStatus.COMPLETED)
        assertTrue(engine.shouldSkipForegroundAutoSync())
    }

    @Test
    fun rateLimitedPeriod_waitsAndRetriesInPlace() = runBlocking {
        var calls = 0
        val runner = RecordingRunner { _, _ ->
            calls++
            if (calls == 1) {
                SyncRunResult(
                    attempted = 1,
                    succeeded = 0,
                    failed = 1,
                    totalRecords = 0,
                    hadRetryableFailure = true,
                    hadAuthFailure = false,
                    errorMessages = listOf("Mi cloud rate limited"),
                    hadRateLimitFailure = true,
                    rateLimitRetryAfterSeconds = 2L,
                )
            } else {
                success(records = 5)
            }
        }
        val delays = mutableListOf<Long>()
        val engine = engine(runner, delays = delays)
        engine.start(HistoryRangeChoice.DAYS_90)
        val done = awaitStatus(engine, HistorySyncStatus.COMPLETED)
        assertEquals(3, done.periodsDone)
        // First period ran twice (429 then success), then the rest.
        assertEquals(4, runner.windows.size)
        // Retry-After 2s is below the 5s exponential floor.
        assertEquals(listOf(5_000L), delays)
    }

    @Test
    fun rateLimitedPeriod_exhaustsRetriesThenFailedPeriodBackstop() = runBlocking {
        val runner = RecordingRunner { _, _ ->
            SyncRunResult(
                attempted = 1,
                succeeded = 0,
                failed = 1,
                totalRecords = 0,
                hadRetryableFailure = true,
                hadAuthFailure = false,
                errorMessages = listOf("Mi cloud rate limited"),
                hadRateLimitFailure = true,
            )
        }
        val delays = mutableListOf<Long>()
        val engine = engine(runner, delays = delays)
        engine.start(HistoryRangeChoice.DAYS_90)
        val done = awaitStatus(engine, HistorySyncStatus.FAILED)
        // 3 periods, each 1 attempt + 4 bounded retries, landing in
        // the failed-period backstop; the backstop retry of the first
        // failed period backs off the same way, then halts as FAILED.
        assertEquals(20, runner.windows.size)
        assertEquals(16, delays.size)
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 40_000L), delays.take(4))
        assertEquals(3, done.failedPeriodStarts.size)
    }

    @Test
    fun rateLimitedProbe_waitsAndRetries() = runBlocking {
        var periodCalls = 0
        var probeCalls = 0
        val runner = RecordingRunner(
            handler = { _, _ ->
                periodCalls++
                success(records = if (periodCalls == 1) 10 else 0)
            },
            hasOlder = {
                probeCalls++
                if (probeCalls == 1) {
                    throw MiApiException.RateLimited(retryAfterSeconds = 30L)
                }
                false
            },
        )
        val delays = mutableListOf<Long>()
        val engine = engine(runner, delays = delays)
        engine.start(HistoryRangeChoice.ENTIRE)
        val done = awaitStatus(engine, HistorySyncStatus.COMPLETED)
        assertEquals(2, done.periodsDone)
        assertEquals(2, probeCalls)
        // Retry-After 30s honored over the 5s exponential floor.
        assertEquals(listOf(30_000L), delays)
    }

    @Test
    fun quotaExceededPeriod_pausesAndResumesSamePeriod() = runBlocking {
        var calls = 0
        val runner = RecordingRunner { _, _ ->
            calls++
            if (calls == 1) {
                throw HealthQuotaExceededException(retryAfterMs = 60_000)
            }
            success(records = 5)
        }
        val delays = mutableListOf<Long>()
        val engine = engine(runner, delays = delays)
        engine.start(HistoryRangeChoice.DAYS_90)
        val done = awaitStatus(engine, HistorySyncStatus.COMPLETED)
        assertEquals(3, done.periodsDone)
        assertTrue(done.failedPeriodStarts.isEmpty())
        // First period ran twice (quota pause, then resume), then rest.
        assertEquals(4, runner.windows.size)
        assertEquals(listOf(60_000L), delays)
    }

    @Test
    fun quotaExceededPeriod_capEndsRunResumable() = runBlocking {
        val runner = RecordingRunner { _, _ ->
            throw HealthQuotaExceededException(retryAfterMs = 60_000)
        }
        val delays = mutableListOf<Long>()
        val engine = engine(runner, delays = delays)
        engine.start(HistoryRangeChoice.DAYS_90)
        val done = awaitStatus(engine, HistorySyncStatus.FAILED)
        // Capped waits, then the run ends without failing the period:
        // cursor unadvanced, no failed period, resumable.
        assertEquals(HistorySyncEngine.MAX_QUOTA_WAITS_PER_RUN, delays.size)
        assertEquals(0, done.periodsDone)
        assertTrue(done.failedPeriodStarts.isEmpty())
        assertTrue(done.canResume)
        assertTrue(done.message!!.contains("quota"))
    }

    @Test
    fun quotaWait_stopCancelsImmediately() = runBlocking {
        val runner = RecordingRunner { _, _ ->
            throw HealthQuotaExceededException(retryAfterMs = 900_000)
        }
        // Real cancellable delay runs during the quota wait.
        val engine = engine(runner, delayOverride = { delay(it) })
        engine.start(HistoryRangeChoice.DAYS_90)
        withTimeout(10_000) {
            engine.state.first {
                it.message?.contains("Waiting for Health Connect quota") == true
            }
        }
        engine.stop()
        val done = awaitStatus(engine, HistorySyncStatus.STOPPED)
        assertEquals(0, done.periodsDone)
    }

    @Test
    fun directBleMethod_historyDoesNotRun() = runBlocking {
        val runner = RecordingRunner { _, _ -> success(records = 5) }
        val engine = engine(runner, method = SyncMethod.DIRECT_BLE)
        engine.start(HistoryRangeChoice.DAYS_90)
        delay(300)
        assertTrue(runner.windows.isEmpty())
        assertEquals(HistorySyncStatus.IDLE, engine.state.value.status)
        engine.resume()
        delay(300)
        assertTrue(runner.windows.isEmpty())
        assertTrue(runner.sources.isEmpty())
    }

    private suspend fun awaitStatus(
        engine: HistorySyncEngine,
        status: HistorySyncStatus,
    ): HistorySyncState = withTimeout(10_000) {
        engine.state.first { it.status == status }
    }

    private fun success(records: Int) = SyncRunResult(
        attempted = 1,
        succeeded = 1,
        failed = 0,
        totalRecords = records,
        hadRetryableFailure = false,
        hadAuthFailure = false,
        errorMessages = emptyList(),
    )

    private fun engine(
        runner: HealthSyncRunner,
        delays: MutableList<Long>? = null,
        method: SyncMethod = SyncMethod.MI_CLOUD,
        delayOverride: (suspend (Long) -> Unit)? = null,
    ): HistorySyncEngine {
        val prefs = FakePrefs(method)
        val session = FakeSession()
        val coordinator = SyncCoordinator(
            session = session,
            syncPreferences = prefs,
            healthAvailability = FakeHealth(),
            healthPermissions = FakeHealth(),
            runners = mapOf(
                SyncMethod.MI_CLOUD to MiCloudSyncRunner(
                    session = session,
                    credentials = FakeCredentials(),
                    repository = runner,
                ),
                SyncMethod.DIRECT_BLE to DirectBleSyncRunner(),
            ),
        )
        return HistorySyncEngine(
            coordinator = coordinator,
            store = FakeStore(),
            session = FakeSession(),
            syncPreferences = prefs,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            rateLimitDelay = { ms -> delayOverride?.invoke(ms) ?: delays?.add(ms) },
        )
    }

    private class RecordingRunner(
        private val hasOlder: () -> Boolean = { false },
        private val handler: suspend (from: String, windowBound: Boolean) -> SyncRunResult,
    ) : HealthSyncRunner {
        val windows = mutableListOf<Pair<String, Boolean>>()
        val sources = mutableListOf<SyncMethod>()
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
            windows += from to windowBound
            sources += source
            return handler(from, windowBound)
        }
        override suspend fun hasHistoryDataBefore(
            endEpochSeconds: Long,
            enabled: Set<String>,
        ): Boolean = hasOlder()
        override fun resetProgress() = Unit
    }

    private class FakeStore : HistorySyncStore {
        private val state = MutableStateFlow(HistorySyncState())
        override val historyState: Flow<HistorySyncState> = state
        override suspend fun saveHistoryState(state: HistorySyncState) {
            this.state.value = state
        }
        override suspend fun clearHistoryState() {
            state.value = HistorySyncState()
        }
    }

    private class FakeSession : SyncSessionPort {
        override val activeUserIdOrNull: String = "user-1"
        override suspend fun ensureActive(): Boolean = true
    }

    private class FakeCredentials : CredentialsPort {
        override val token: Flow<String?> = MutableStateFlow("token")
        override suspend fun loadCredentials(): MiCredentials? = null
        override suspend fun saveCredentials(credentials: MiCredentials) = Unit
    }

    private class FakePrefs(
        method: SyncMethod = SyncMethod.MI_CLOUD,
    ) : SyncPreferencesPort {
        override val syncMethod = MutableStateFlow(method)
        override val autoSync = MutableStateFlow(false)
        override val enabledMetrics = MutableStateFlow(setOf("steps", "sleep"))
        override val syncRangeDays = MutableStateFlow(30)
        override suspend fun updateLastSync(timestamp: String) = Unit
        override suspend fun updateLastBackgroundSync(timestamp: String) = Unit
        override suspend fun updateLastSyncOutcome(status: String, message: String?) = Unit
        override suspend fun updateLastBackgroundSyncOutcome(
            status: String,
            message: String?,
        ) = Unit
    }

    private class FakeHealth : HealthAvailability, HealthPermissionRequester {
        override suspend fun isAvailable(): Boolean = true
        override suspend fun availabilityHint(): String? = null
        override fun healthServiceName(): String = "Test Health"
        override fun openHealthService() = Unit
        override suspend fun hasWritePermissions(): Boolean = true
        override suspend fun hasWeightReadPermissions(): Boolean = true
        override suspend fun requestPermissions() = Unit
    }
}
