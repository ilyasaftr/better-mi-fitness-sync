package com.bettermifitness.sync.data.localstore

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.bettermifitness.sync.data.localstore.db.HealthRecordDatabase
import com.bettermifitness.sync.sync.SyncMethod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class LocalHealthRecordStoreTest {

    @Test
    fun repeatUpsertInsertsNothingNew() = runBlocking {
        withStore { store ->
            val record = record(fingerprint = "hr-1", timestamp = 1_700_000_000)
            assertEquals(UpsertResult(inserted = 1), store.upsert("account-a", listOf(record)))

            val repeat = store.upsert("account-a", listOf(record))
            assertEquals(UpsertResult(duplicatesSkipped = 1), repeat)
            assertEquals(1L, store.recordCount("account-a"))
            assertEquals(1L, store.pendingCount("account-a"))

            // Same fingerprint under another account is a different record.
            assertEquals(UpsertResult(inserted = 1), store.upsert("account-b", listOf(record)))
            assertEquals(1L, store.recordCount("account-b"))
        }
    }

    @Test
    fun identityCollisionDedupesUnderDifferentFingerprint() = runBlocking {
        withStore { store ->
            val first = record(fingerprint = "steps-a", metric = "steps", timestamp = 1_700_000_000, end = 1_700_000_900)
            val refetched = first.copy(fingerprint = "steps-b")
            store.upsert("account-a", listOf(first))

            val result = store.upsert("account-a", listOf(refetched))
            assertEquals(UpsertResult(duplicatesSkipped = 1), result)
            assertEquals(1L, store.recordCount("account-a"))

            // Point samples canonicalize end = start, so a stray end
            // time does not mint a second identity.
            val point = record(fingerprint = "hr-a", timestamp = 1_700_000_000)
            store.upsert("account-a", listOf(point))
            val pointRefetched = point.copy(fingerprint = "hr-b", endTimestampSeconds = 1_700_000_060)
            assertEquals(
                UpsertResult(duplicatesSkipped = 1),
                store.upsert("account-a", listOf(pointRefetched)),
            )
            assertEquals(2L, store.recordCount("account-a"))
        }
    }

    @Test
    fun sameIdentityDifferentValueAndSourceUpdatesOneRecord() = runBlocking {
        withStore { store ->
            val cloud = record(
                fingerprint = "cloud-steps-1",
                metric = "steps",
                timestamp = 1_700_000_000,
                end = 1_700_000_900,
                value = 1200.0,
            )
            store.upsert("account-a", listOf(cloud))
            store.markWritten(
                "account-a",
                "cloud-steps-1",
                externalId = "health-steps-1",
                writtenAtSeconds = 1_700_001_000,
            )

            // Same identity re-delivered by the other source after a
            // switch, with a corrected value: one record, back to
            // pending for rewrite, never a second Health write.
            val ble = cloud.copy(
                fingerprint = "ble-steps-1",
                value = 1180.0,
                source = SyncMethod.DIRECT_BLE,
                payloadJson = """{"value":1180.0}""",
            )
            assertEquals(UpsertResult(corrected = 1), store.upsert("account-a", listOf(ble)))
            assertEquals(1L, store.recordCount("account-a"))
            val pending = store.pendingForDestination("account-a").single()
            assertEquals(1180.0, pending.record.value)
            assertEquals(SyncMethod.DIRECT_BLE, pending.record.source)
            assertTrue(pending.needsRewrite)
            assertEquals("health-steps-1", pending.externalId)
            assertEquals(
                RecordIdentity.identityHash("account-a", cloud),
                pending.record.identityHash,
            )
        }
    }

    @Test
    fun differentIntervalIsDifferentIdentity() = runBlocking {
        withStore { store ->
            val first = record(
                fingerprint = "steps-1",
                metric = "steps",
                timestamp = 1_700_000_000,
                end = 1_700_000_900,
                value = 1200.0,
            )
            val second = first.copy(
                fingerprint = "steps-2",
                timestampSeconds = 1_700_000_900,
                endTimestampSeconds = 1_700_001_800,
                value = 900.0,
                payloadJson = """{"value":900.0}""",
            )
            assertEquals(UpsertResult(inserted = 1), store.upsert("account-a", listOf(first)))
            assertEquals(UpsertResult(inserted = 1), store.upsert("account-a", listOf(second)))
            assertEquals(2L, store.recordCount("account-a"))
        }
    }

    @Test
    fun destinationPendingWrittenAndFailedStates() = runBlocking {
        withStore { store ->
            val hr = record(fingerprint = "hr-1", timestamp = 1_700_000_000)
            val steps = record(fingerprint = "steps-1", metric = "steps", timestamp = 1_700_000_100)
            store.upsert("account-a", listOf(hr, steps))

            val pending = store.pendingForDestination("account-a")
            assertEquals(listOf("hr-1", "steps-1"), pending.map { it.record.fingerprint })
            assertTrue(pending.all { it.state == DestinationState.PENDING })
            assertTrue(pending.none { it.needsRewrite })

            store.markWritten("account-a", "hr-1", externalId = "health-hr-1", writtenAtSeconds = 1_700_001_000)
            store.markFailed("account-a", "steps-1", error = "health unavailable")

            // Written leaves the pending set; failed stays for retry.
            val retry = store.pendingForDestination("account-a")
            assertEquals(1, retry.size)
            assertEquals("steps-1", retry.single().record.fingerprint)
            assertEquals(DestinationState.FAILED, retry.single().state)
            assertEquals("health unavailable", retry.single().lastError)
            assertEquals(1L, store.pendingCount("account-a"))

            // Refetching the written record unchanged keeps it written.
            store.upsert("account-a", listOf(hr))
            assertEquals(1L, store.pendingCount("account-a"))
        }
    }

    @Test
    fun correctionReturnsDestinationToPendingForRewrite() = runBlocking {
        withStore { store ->
            val sleep = record(
                fingerprint = "sleep-1",
                metric = "sleep",
                timestamp = 1_700_000_000,
                end = 1_700_028_800,
                value = 480.0,
            )
            store.upsert("account-a", listOf(sleep))
            store.markWritten("account-a", "sleep-1", externalId = "health-sleep-1", writtenAtSeconds = 1_700_030_000)
            assertEquals(0L, store.pendingCount("account-a"))

            val corrected = sleep.copy(value = 465.0, payloadJson = """{"minutes":465}""")
            val result = store.upsert("account-a", listOf(corrected))
            assertEquals(UpsertResult(corrected = 1), result)
            assertEquals(1L, store.recordCount("account-a"))

            val pending = store.pendingForDestination("account-a").single()
            assertEquals(DestinationState.PENDING, pending.state)
            assertTrue(pending.needsRewrite)
            // The old destination ID survives so the writer can delete first.
            assertEquals("health-sleep-1", pending.externalId)
            assertEquals(465.0, pending.record.value)
            assertFalse(pending.record.payloadJson.contains("480"))
        }
    }

    @Test
    fun syncRunLogAndLatestTimestamp() = runBlocking {
        withStore { store ->
            assertNull(store.latestRecordTimestamp("account-a"))
            store.upsert(
                "account-a",
                listOf(
                    record(fingerprint = "hr-1", timestamp = 1_700_000_000),
                    record(fingerprint = "sleep-1", metric = "sleep", timestamp = 1_700_010_000, end = 1_700_038_800),
                ),
            )
            assertEquals(1_700_038_800L, store.latestRecordTimestamp("account-a"))

            store.startSyncRun(
                SyncRun(id = "run-1", accountId = "account-a", method = SyncMethod.MI_CLOUD, startedAtSeconds = 1_700_040_000),
            )
            store.finishSyncRun(
                SyncRun(
                    id = "run-1",
                    accountId = "account-a",
                    method = SyncMethod.MI_CLOUD,
                    startedAtSeconds = 1_700_040_000,
                    finishedAtSeconds = 1_700_040_060,
                    insertedCount = 2,
                    writtenCount = 2,
                ),
            )
            val runs = store.recentSyncRuns("account-a")
            assertEquals(1, runs.size)
            assertEquals(SyncMethod.MI_CLOUD, runs.single().method)
            assertEquals(2, runs.single().insertedCount)
            assertEquals(1_700_040_060L, runs.single().finishedAtSeconds)
            assertNull(runs.single().error)

            store.clearAccount("account-a")
            assertEquals(0L, store.recordCount("account-a"))
            assertEquals(0L, store.pendingCount("account-a"))
            assertTrue(store.recentSyncRuns("account-a").isEmpty())
        }
    }

    @Test
    fun databaseSizeBytesCountsUsedPagesAndShrinksAfterErase() = runBlocking {
        withStore { store ->
            val emptySize = store.databaseSizeBytes()
            assertTrue(emptySize > 0L)

            val records = (1..200).map { i ->
                record(fingerprint = "hr-$i", timestamp = 1_700_000_000L + i)
                    .copy(payloadJson = "x".repeat(2_048))
            }
            store.upsert("account-a", records)
            val filledSize = store.databaseSizeBytes()
            assertTrue(filledSize > emptySize + 200_000L)

            // Freed pages move to the freelist, so the logical used size
            // drops even though the file itself is not vacuumed.
            store.clearAccount("account-a")
            assertTrue(store.databaseSizeBytes() < filledSize)
        }
    }

    @Test
    fun usedBytesExcludesFreelist() {
        assertEquals(90_000L, LocalHealthRecordStore.usedBytes(100L, 1_000L, 10L))
        assertEquals(0L, LocalHealthRecordStore.usedBytes(5L, 1_000L, 10L))
    }

    @Test
    fun exportRecords_areAccountBoundOldestFirstAndSkipRetired() = runBlocking {
        withStore { store ->
            store.upsert(
                "account-a",
                listOf(
                    record(fingerprint = "hr-2", timestamp = 1_700_000_600),
                    record(fingerprint = "hr-1", timestamp = 1_700_000_000),
                    record(fingerprint = "hr-retired", timestamp = 1_700_001_200),
                ),
            )
            store.upsert(
                "account-b",
                listOf(record(fingerprint = "hr-other", timestamp = 1_700_000_000)),
            )
            store.finalizeRetired("account-a", listOf("hr-retired"))

            val exported = store.exportRecords("account-a")
            assertEquals(listOf("hr-1", "hr-2"), exported.map { it.fingerprint })
            assertEquals(
                listOf("hr-other"),
                store.exportRecords("account-b").map { it.fingerprint },
            )
            assertTrue(store.exportRecords("account-c").isEmpty())
        }
    }

    @Test
    fun oversizedPayloadRoundTripsThroughEveryReadPath() = runBlocking {
        withStore { store ->
            // Issue #135: a long GPS workout payload exceeds Android's
            // ~2 MB SQLite CursorWindow. The store must never select
            // payloadJson whole; metadata reads carry only its length
            // and the payload is reassembled from substr() chunks.
            // Multibyte characters straddle chunk boundaries here, so
            // character-counted chunks must still join exactly.
            val payload = buildString {
                append("""{"route":[""")
                repeat(90_000) { append("""{"timeSec":1700000000,"value":1.5},""") }
                append("\u6d4b\u8bd5".repeat(40_000))
                append("\uD83D\uDE00".repeat(40_000))
                append("]}")
            }
            assertTrue(payload.length > 2_000_000)
            val big = record(
                fingerprint = "workout-big",
                metric = "workouts",
                timestamp = 1_700_000_000,
                end = 1_700_007_200,
            ).copy(payloadJson = payload)
            store.upsert("account-a", listOf(big))

            // Duplicate detection reads the stored payload back.
            assertEquals(
                UpsertResult(duplicatesSkipped = 1),
                store.upsert("account-a", listOf(big)),
            )
            assertEquals(
                payload,
                store.pendingForDestination("account-a").single().record.payloadJson,
            )
            assertEquals(
                payload,
                store.pendingForDestination(
                    "account-a",
                    metrics = setOf("workouts"),
                ).single().record.payloadJson,
            )
            assertEquals(
                payload,
                store.recordWithDestination("account-a", "workout-big")
                    ?.record?.payloadJson,
            )
            assertEquals(
                payload,
                store.recordsWithDestinationInRange(
                    "account-a",
                    "workouts",
                    1_700_000_000,
                    1_700_010_000,
                ).single().record.payloadJson,
            )
            assertEquals(
                payload,
                store.exportRecords("account-a").single().payloadJson,
            )

            store.retireRecords("account-a", listOf("workout-big"), flagToSet = 1L)
            assertEquals(
                payload,
                store.retirePending("account-a", setOf("workouts"))
                    .single().record.payloadJson,
            )
        }
    }

    @Test
    fun legacyOversizedErrorTextIsCappedOnReadAndRepairedOnOpen() = runBlocking {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        try {
            HealthRecordDatabase.Schema.create(driver)
            val database = HealthRecordDatabase(driver)
            val store = LocalHealthRecordStore(database, driver)
            store.upsert(
                "account-a",
                listOf(record(fingerprint = "hr-1", timestamp = 1_700_000_000)),
            )
            // Simulate a row written before the store-boundary cap:
            // multi-megabyte error text in the destination row.
            val huge = "x".repeat(3_000_000)
            driver.execute(
                null,
                "UPDATE record_destination SET state = 'FAILED', lastError = ?",
                1,
            ) { bindString(0, huge) }
            // Read path caps in SQL, so the batch row stays small.
            val pending = store.pendingForDestination("account-a", limit = 10)
            assertEquals(500, pending.single().lastError?.length)
            // Opening the store again repairs the stored value.
            LocalHealthRecordStore(database, driver)
            val repaired = driver.executeQuery(
                null,
                "SELECT length(lastError) FROM record_destination",
                { cursor ->
                    cursor.next()
                    app.cash.sqldelight.db.QueryResult.Value(cursor.getLong(0))
                },
                0,
            ).value
            assertEquals(500L, repaired)
        } finally {
            driver.close()
        }
    }

    private fun record(
        fingerprint: String,
        metric: String = "heart_rate",
        timestamp: Long,
        end: Long? = null,
        value: Double? = 72.0,
    ) = LocalHealthRecord(
        fingerprint = fingerprint,
        metric = metric,
        timestampSeconds = timestamp,
        endTimestampSeconds = end,
        value = value,
        source = SyncMethod.MI_CLOUD,
        payloadJson = """{"value":$value}""",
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
