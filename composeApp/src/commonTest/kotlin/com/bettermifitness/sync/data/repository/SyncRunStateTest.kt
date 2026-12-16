package com.bettermifitness.sync.data.repository

import com.bettermifitness.sync.data.SessionRefreshResult
import com.mifitness.miclient.api.MiApiException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest

/**
 * Per-run failure classification and auth-retry policy, extracted from
 * HealthRepository so the terminal/retryable rules are testable without
 * a session, store, or Health writer.
 */
class SyncRunStateTest {

    @Test
    fun authFailureAfterTransientRefresh_staysRetryable() = runTest {
        val tracker = RunFailureTracker()
        tracker.noteRefreshOutcome(SessionRefreshResult.TransientFailure("try later"))
        tracker.recordFailure(MiApiException.AuthExpired())
        val snapshot = tracker.snapshot()
        assertTrue(snapshot.authFailure)
        assertEquals(listOf(true), snapshot.retryableFlags)
        assertEquals("try later", tracker.friendlyMessage(MiApiException.AuthExpired()))
    }

    @Test
    fun authFailureAfterNeedsReLogin_isTerminal() = runTest {
        val tracker = RunFailureTracker()
        tracker.noteRefreshOutcome(SessionRefreshResult.NeedsReLogin("sign in again"))
        tracker.recordFailure(MiApiException.AuthExpired())
        val snapshot = tracker.snapshot()
        assertTrue(snapshot.authFailure)
        assertEquals(listOf(false), snapshot.retryableFlags)
    }

    @Test
    fun verificationRefresh_friendlyMessageCarriesUrl() = runTest {
        val tracker = RunFailureTracker()
        tracker.noteRefreshOutcome(
            SessionRefreshResult.NeedsVerification("verify", "https://example.com/verify"),
        )
        tracker.recordFailure(MiApiException.AuthExpired())
        assertEquals(
            "verify — Verify at: https://example.com/verify",
            tracker.friendlyMessage(MiApiException.AuthExpired()),
        )
        assertEquals(listOf(false), tracker.snapshot().retryableFlags)
    }

    @Test
    fun clearRefreshOutcome_dropsExplanationAndRetryableFlag() = runTest {
        val tracker = RunFailureTracker()
        tracker.noteRefreshOutcome(SessionRefreshResult.TransientFailure("try later"))
        tracker.clearRefreshOutcome()
        val failure = MiApiException.AuthExpired("expired")
        tracker.recordFailure(failure)
        assertEquals(listOf(false), tracker.snapshot().retryableFlags)
        assertEquals("expired", tracker.friendlyMessage(failure))
    }

    @Test
    fun rateLimit_keepsMaxRetryAfter() = runTest {
        val tracker = RunFailureTracker()
        tracker.recordFailure(MiApiException.RateLimited(retryAfterSeconds = 30))
        tracker.recordFailure(MiApiException.RateLimited(retryAfterSeconds = 10))
        tracker.recordFailure(MiApiException.RateLimited())
        val snapshot = tracker.snapshot()
        assertTrue(snapshot.rateLimitFailure)
        assertEquals(30L, snapshot.rateLimitRetryAfterSeconds)
        assertEquals(listOf(true, true, true), snapshot.retryableFlags)
    }

    @Test
    fun classification_followsRetryableFlag() = runTest {
        val tracker = RunFailureTracker()
        tracker.recordFailure(MiApiException.Network("down"))
        tracker.recordFailure(MiApiException.Server(404, "missing"))
        tracker.recordFailure(MiApiException.Server(500, "boom"))
        tracker.recordFailure(MiApiException.NotFound("gone"))
        tracker.recordFailure(IllegalStateException("local"))
        val snapshot = tracker.snapshot()
        assertEquals(listOf(true, false, true, false, true), snapshot.retryableFlags)
        assertEquals(false, snapshot.authFailure)
        assertEquals(false, snapshot.rateLimitFailure)
    }

    private fun executor(
        tracker: RunFailureTracker,
        refresh: suspend () -> SessionRefreshResult,
    ) = AuthRetryExecutor(SharedAuthRefresh(refresh), tracker)

    @Test
    fun authRetry_refreshSuccess_retriesExactlyOnce() = runTest {
        var refreshCalls = 0
        var blockCalls = 0
        val tracker = RunFailureTracker()
        val result = executor(tracker) {
            refreshCalls++
            SessionRefreshResult.Success
        }.execute {
            blockCalls++
            if (blockCalls == 1) throw MiApiException.AuthExpired()
            7
        }
        assertEquals(7, result)
        assertEquals(1, refreshCalls)
        assertEquals(2, blockCalls)
        assertEquals(emptyList(), tracker.snapshot().retryableFlags)
    }

    @Test
    fun authRetry_refreshFailure_rethrowsOriginal() = runTest {
        val original = MiApiException.AuthExpired("original")
        var blockCalls = 0
        val tracker = RunFailureTracker()
        val thrown = assertFailsWith<MiApiException.AuthExpired> {
            executor(tracker) { SessionRefreshResult.NeedsReLogin("dead") }.execute {
                blockCalls++
                throw original
            }
        }
        assertSame(original, thrown)
        assertEquals(1, blockCalls)
        tracker.recordFailure(thrown)
        assertTrue(tracker.snapshot().authFailure)
        assertEquals(listOf(false), tracker.snapshot().retryableFlags)
    }

    @Test
    fun authRetry_secondAuthFailure_doesNotRefreshAgain() = runTest {
        var refreshCalls = 0
        var blockCalls = 0
        val second = MiApiException.AuthExpired("second")
        val thrown = assertFailsWith<MiApiException.AuthExpired> {
            executor(RunFailureTracker()) {
                refreshCalls++
                SessionRefreshResult.Success
            }.execute {
                blockCalls++
                if (blockCalls == 1) throw MiApiException.AuthExpired("first")
                throw second
            }
        }
        assertSame(second, thrown)
        assertEquals(1, refreshCalls)
        assertEquals(2, blockCalls)
    }

    @Test
    fun authRetry_nonAuthFailure_neverRefreshes() = runTest {
        var refreshCalls = 0
        assertFailsWith<MiApiException.Network> {
            executor(RunFailureTracker()) {
                refreshCalls++
                SessionRefreshResult.Success
            }.execute {
                throw MiApiException.Network("down")
            }
        }
        assertEquals(0, refreshCalls)
    }

    @Test
    fun authRetry_cancellationPropagatesUnrecorded() = runTest {
        var refreshCalls = 0
        val tracker = RunFailureTracker()
        assertFailsWith<CancellationException> {
            executor(tracker) {
                refreshCalls++
                SessionRefreshResult.Success
            }.execute {
                throw CancellationException("cancelled")
            }
        }
        assertEquals(0, refreshCalls)
        assertEquals(emptyList(), tracker.snapshot().retryableFlags)
    }

    @Test
    fun authRetry_refreshCancellationPropagates() = runTest {
        val tracker = RunFailureTracker()
        assertFailsWith<CancellationException> {
            executor(tracker) { throw CancellationException("cancelled") }.execute {
                throw MiApiException.AuthExpired()
            }
        }
        assertEquals(emptyList(), tracker.snapshot().retryableFlags)
    }
}
