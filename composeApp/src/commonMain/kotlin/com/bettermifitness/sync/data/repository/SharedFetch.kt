package com.bettermifitness.sync.data.repository

import com.mifitness.miclient.api.MiApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/**
 * Fetch-once sharing between metrics (sleep/HRV) with auth-retry semantics.
 *
 * A successful result is cached and shared. A non-auth failure is cached too,
 * so the second metric reports the same recorded failure without a duplicate
 * request. [MiApiException.AuthExpired] is deliberately not cached: after
 * `executeWithAuthRetry` refreshes the session, the retry must fetch again
 * rather than observe the pre-refresh failure.
 */
internal class SharedFetch<T>(private val fetch: suspend () -> T) {
    private val mutex = Mutex()
    private var cached: T? = null
    private var failure: Exception? = null

    suspend fun get(): T = mutex.withLock {
        cached?.let { return it }
        failure?.let { throw it }
        try {
            fetch().also { cached = it }
        } catch (e: MiApiException.AuthExpired) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = e
            throw e
        }
    }
}

/**
 * Order-preserving parallel map bounded by [semaphore]: at most as many
 * [transform] calls run at once as the semaphore has permits, results come
 * back in input order, and cancellation of the caller cancels in-flight and
 * queued work instead of being swallowed.
 */
internal suspend fun <T, R> List<T>.mapConcurrent(
    semaphore: Semaphore,
    transform: suspend (T) -> R,
): List<R> = coroutineScope {
    map { item -> async { semaphore.withPermit { transform(item) } } }.awaitAll()
}
