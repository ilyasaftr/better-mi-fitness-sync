package com.bettermifitness.sync.data.localstore

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.bettermifitness.sync.data.localstore.db.HealthRecordDatabase
import com.bettermifitness.sync.sync.SyncMethod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class DiagnosticsStoreCountsTest {

    @Test
    fun countsGroupByMetricAndStateAcrossAccounts() = runBlocking {
        withStore { store ->
            store.upsert(
                "account-a",
                listOf(
                    record("hr-1", "heart_rate", 1_700_000_000),
                    record("hr-2", "heart_rate", 1_700_000_060),
                    record("steps-1", "steps", 1_700_000_000, end = 1_700_000_900),
                ),
            )
            store.upsert(
                "account-b",
                listOf(record("hr-3", "heart_rate", 1_700_000_120)),
            )
            store.markWritten(
                "account-a",
                "hr-1",
                externalId = "health-hr-1",
                writtenAtSeconds = 1_700_001_000,
            )

            val counts = store.recordCountsByMetricAndState()
            assertTrue(
                MetricStateCount("heart_rate", "HEALTH", "PENDING", 2) in counts,
                "counts were $counts",
            )
            assertTrue(
                MetricStateCount("heart_rate", "HEALTH", "WRITTEN", 1) in counts,
                "counts were $counts",
            )
            assertTrue(
                MetricStateCount("steps", "HEALTH", "PENDING", 1) in counts,
                "counts were $counts",
            )
            assertEquals(4L, store.totalRecordCount())
        }
    }

    @Test
    fun recentRunsAcrossAccountsNewestFirst() = runBlocking {
        withStore { store ->
            store.startSyncRun(
                SyncRun(
                    id = "run-old",
                    accountId = "account-a",
                    method = SyncMethod.MI_CLOUD,
                    startedAtSeconds = 1_700_000_000,
                ),
            )
            store.startSyncRun(
                SyncRun(
                    id = "run-new",
                    accountId = "account-b",
                    method = SyncMethod.MI_CLOUD,
                    startedAtSeconds = 1_700_100_000,
                ),
            )
            val runs = store.recentSyncRunsAllAccounts(limit = 1)
            assertEquals(listOf("run-new"), runs.map { it.id })
        }
    }

    private fun record(
        fingerprint: String,
        metric: String,
        timestamp: Long,
        end: Long? = null,
    ) = LocalHealthRecord(
        fingerprint = fingerprint,
        metric = metric,
        timestampSeconds = timestamp,
        endTimestampSeconds = end,
        value = 72.0,
        source = SyncMethod.MI_CLOUD,
        payloadJson = "{}",
        observedAtSeconds = timestamp + 60,
    )

    private suspend fun withStore(block: suspend (LocalHealthRecordStore) -> Unit) {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            HealthRecordDatabase.Schema.create(driver)
            block(LocalHealthRecordStore(HealthRecordDatabase(driver), driver))
        } finally {
            driver.close()
        }
    }
}
