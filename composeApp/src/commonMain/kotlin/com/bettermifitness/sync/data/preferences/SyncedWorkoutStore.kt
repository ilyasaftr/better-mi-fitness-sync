package com.bettermifitness.sync.data.preferences

import com.bettermifitness.sync.health.WorkoutWritePlanner

/** Synced-workout marks plus the account generation they belong to. */
data class SyncedWorkoutState(
    val generation: Long,
    val entries: Map<String, WorkoutWritePlanner.SyncedEntry>,
)

/**
 * Persists which workouts were already written to Health, keyed by
 * [WorkoutWritePlanner.identity], so re-syncs skip unchanged workouts
 * instead of rewriting every per-second sample.
 *
 * Marks are bound to an account generation: logout / account change
 * advances the generation inside the same storage transaction that
 * clears the marks, so a sync still finishing after logout cannot
 * recreate the previous account's marks. Writers must pass the
 * generation captured when their sync started; stale writes are
 * rejected inside the transaction.
 */
interface SyncedWorkoutStore {
    suspend fun syncedWorkoutState(): SyncedWorkoutState

    /** Records [entries] as written; only call after a successful Health write. */
    suspend fun markWorkoutsSynced(
        entries: Map<String, WorkoutWritePlanner.SyncedEntry>,
        generation: Long,
    )

    /**
     * Forgets the marks for [identities]. Called before a destructive
     * rewrite so a failed replacement cannot leave a stale mark that
     * skips restoring the deleted workout.
     */
    suspend fun removeSyncedWorkouts(identities: Set<String>, generation: Long)

    /** Forgets all synced workouts so the next sync rewrites them. */
    suspend fun clearSyncedWorkouts()
}

/** Default for tests and callers without persistence: nothing is ever skipped. */
object NoOpSyncedWorkoutStore : SyncedWorkoutStore {
    override suspend fun syncedWorkoutState(): SyncedWorkoutState =
        SyncedWorkoutState(generation = 0, entries = emptyMap())

    override suspend fun markWorkoutsSynced(
        entries: Map<String, WorkoutWritePlanner.SyncedEntry>,
        generation: Long,
    ) = Unit

    override suspend fun removeSyncedWorkouts(
        identities: Set<String>,
        generation: Long,
    ) = Unit

    override suspend fun clearSyncedWorkouts() = Unit
}
