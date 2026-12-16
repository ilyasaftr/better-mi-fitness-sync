package com.bettermifitness.sync.data.repository

import com.mifitness.miclient.api.MiApiException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest

/**
 * Parallelism contracts for history sync: [mapConcurrent] caps concurrency
 * and preserves order/cancellation (workout enrichment), and [SharedFetch]
 * fetches sport records once while keeping per-consumer failure semantics
 * (overlap correction isolates failure, workouts metric reports it, auth
 * retry refetches).
 */
class ParallelFetchTest {

    @Test
    fun mapConcurrent_capsConcurrencyAndPreservesOrder() = runTest {
        val mutex = Mutex()
        var inFlight = 0
        var maxInFlight = 0
        val results = (0 until 10).toList().mapConcurrent(Semaphore(3)) { item ->
            mutex.withLock {
                inFlight++
                if (inFlight > maxInFlight) maxInFlight = inFlight
            }
            // Later items finish first; results must still be in input order.
            delay((10 - item) * 10L)
            mutex.withLock { inFlight-- }
            item * 2
        }
        assertEquals((0 until 10).map { it * 2 }, results)
        assertEquals(3, maxInFlight)
    }

    @Test
    fun mapConcurrent_cancellationPropagatesAndStopsQueuedWork() = runTest {
        val gate = CompletableDeferred<Unit>()
        var started = 0
        val job = async {
            (0 until 10).toList().mapConcurrent(Semaphore(3)) {
                started++
                gate.await()
                it
            }
        }
        // Let the first wave start, then cancel: queued items must never run.
        delay(100)
        job.cancel()
        assertFailsWith<kotlinx.coroutines.CancellationException> { job.await() }
        assertTrue(started <= 3, "started=$started")
    }

    @Test
    fun sharedFetch_concurrentConsumersFetchOnce() = runTest {
        var fetches = 0
        val shared = SharedFetch {
            fetches++
            delay(50)
            listOf("workout")
        }
        val results = (1..5).map { async { shared.get() } }.awaitAll()
        assertEquals(1, fetches)
        assertTrue(results.all { it == listOf("workout") })
    }

    @Test
    fun sharedFetch_nonAuthFailureIsCachedForEveryConsumer() = runTest {
        var fetches = 0
        val failure = MiApiException.Server(500, "boom")
        val shared = SharedFetch<List<String>> {
            fetches++
            throw failure
        }
        // Overlap-style consumer isolates the failure...
        val isolated = try {
            shared.get()
        } catch (_: Exception) {
            emptyList()
        }
        assertEquals(emptyList(), isolated)
        // ...while the workouts-style consumer still reports the same failure,
        // without a second request.
        val thrown = assertFailsWith<MiApiException.Server> { shared.get() }
        assertTrue(thrown === failure)
        assertEquals(1, fetches)
    }

    @Test
    fun sharedFetch_authExpiredIsNotCachedSoRetryRefetches() = runTest {
        var fetches = 0
        val shared = SharedFetch {
            fetches++
            if (fetches == 1) throw MiApiException.AuthExpired()
            listOf("workout")
        }
        assertFailsWith<MiApiException.AuthExpired> { shared.get() }
        assertEquals(listOf("workout"), shared.get())
        assertEquals(2, fetches)
    }
}
