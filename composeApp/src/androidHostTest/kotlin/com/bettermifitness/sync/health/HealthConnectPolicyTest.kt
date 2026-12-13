package com.bettermifitness.sync.health

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HealthConnectPolicyTest {
    @Test
    fun missingReadPermissionDoesNotBlockWriteAccess() {
        val permissions = HealthConnectPermissionSets(
            write = setOf("write_steps", "write_weight"),
            read = setOf("read_weight"),
        )

        assertEquals(setOf("write_steps", "write_weight", "read_weight"), permissions.requested)
        assertTrue(permissions.hasAllWritePermissions(setOf("write_steps", "write_weight")))
        assertEquals(emptySet(), permissions.missingWritePermissions(setOf("write_steps", "write_weight")))
    }

    @Test
    fun missingWritePermissionStillBlocksWriteAccess() {
        val permissions = HealthConnectPermissionSets(
            write = setOf("write_steps", "write_weight"),
            read = setOf("read_weight"),
        )
        val granted = setOf("write_steps", "read_weight")

        assertFalse(permissions.hasAllWritePermissions(granted))
        assertEquals(setOf("write_weight"), permissions.missingWritePermissions(granted))
    }

    @Test
    fun failedChunkDoesNotPreventLaterChunks() = runBlocking {
        val attempted = mutableListOf<List<Int>>()
        val failures = mutableListOf<Exception>()

        forEachChunkBestEffort(
            values = listOf(1, 2, 3, 4, 5),
            chunkSize = 2,
            action = { chunk ->
                attempted += chunk
                if (chunk.first() == 1) error("delete failed")
            },
            onFailure = failures::add,
        )

        assertEquals(listOf(listOf(1, 2), listOf(3, 4), listOf(5)), attempted)
        assertEquals(1, failures.size)
    }

    @Test
    fun cancellationStopsChunkProcessing() {
        val attempted = mutableListOf<List<Int>>()

        assertFailsWith<CancellationException> {
            runBlocking {
                forEachChunkBestEffort(
                    values = listOf(1, 2, 3),
                    chunkSize = 1,
                    action = { chunk ->
                        attempted += chunk
                        throw CancellationException("cancelled")
                    },
                    onFailure = {},
                )
            }
        }

        assertEquals(listOf(listOf(1)), attempted)
    }
}
