package com.bettermifitness.sync.data.preferences

import com.bettermifitness.sync.health.WorkoutWritePlanner

/**
 * Persists which workouts were already written to Health, keyed by
 * [WorkoutWritePlanner.identity], so re-syncs skip unchanged workouts
 * instead of rewriting every per-second sample.
 */
interface SyncedWorkoutStore {
    suspend fun syncedWorkouts(): Map<String, WorkoutWritePlanner.SyncedEntry>

    /** Records [entries] as written; only call after a successful Health write. */
    suspend fun markWorkoutsSynced(entries: Map<String, WorkoutWritePlanner.SyncedEntry>)

    /** Forgets all synced workouts so the next sync rewrites them. */
    suspend fun clearSyncedWorkouts()
}

/** Default for tests and callers without persistence: nothing is ever skipped. */
object NoOpSyncedWorkoutStore : SyncedWorkoutStore {
    override suspend fun syncedWorkouts(): Map<String, WorkoutWritePlanner.SyncedEntry> =
        emptyMap()

    override suspend fun markWorkoutsSynced(
        entries: Map<String, WorkoutWritePlanner.SyncedEntry>,
    ) = Unit

    override suspend fun clearSyncedWorkouts() = Unit
}
