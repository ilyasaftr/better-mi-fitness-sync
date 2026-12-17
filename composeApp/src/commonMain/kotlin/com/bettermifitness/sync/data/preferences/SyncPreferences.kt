package com.bettermifitness.sync.data.preferences

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.bettermifitness.sync.health.WorkoutWritePlanner
import com.bettermifitness.sync.notifications.NotificationState
import com.bettermifitness.sync.notifications.NotificationStatePort
import com.bettermifitness.sync.sync.MetricKeys
import com.bettermifitness.sync.sync.SyncMethod
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn

/**
 * Process-wide scope for hot preference flows. Lives as long as the app;
 * cancelled only on process death (never in practice).
 */
private val prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

/**
 * User sync settings and last-sync timestamps (SRP: not credentials).
 *
 * Owns the single hot [snapshot] flow: one DataStore subscription for the whole
 * process (started via [start]), so screens never replay the cold-load pop-in.
 * Per DataStore docs, expose the flow and share it; collectors only observe.
 */
class SyncPreferences(
    private val dataStore: DataStore<Preferences>,
) : SyncPreferencesPort, SyncedWorkoutStore, HistorySyncStore, UserPrefsSnapshotPort,
    NotificationStatePort {
    val lastSyncTime: Flow<String?> = dataStore.data.map { it[LAST_SYNC_KEY] }

    val lastBackgroundSyncTime: Flow<String?> = dataStore.data.map { it[LAST_BACKGROUND_SYNC_KEY] }

    /** Last run status code from [com.bettermifitness.sync.sync.SyncOutcome.toStatusCode]. */
    val lastSyncStatus: Flow<String?> = dataStore.data.map { it[LAST_SYNC_STATUS_KEY] }

    val lastSyncMessage: Flow<String?> = dataStore.data.map { it[LAST_SYNC_MESSAGE_KEY] }

    val lastBackgroundSyncStatus: Flow<String?> =
        dataStore.data.map { it[LAST_BACKGROUND_SYNC_STATUS_KEY] }

    val lastBackgroundSyncMessage: Flow<String?> =
        dataStore.data.map { it[LAST_BACKGROUND_SYNC_MESSAGE_KEY] }

    /**
     * The one configured sync method (exactly one source per user).
     * Not exposed in UI yet; defaults to Mi Cloud so current behavior is
     * unchanged. Linked to the phone like other user settings, so it
     * survives logout.
     */
    override val syncMethod: Flow<SyncMethod> = dataStore.data.map {
        SyncMethod.fromStorage(it[SYNC_METHOD_KEY])
    }

    override val autoSync: Flow<Boolean> = dataStore.data.map {
        it[AUTO_SYNC_KEY]?.toBooleanStrictOrNull() ?: false
    }

    override val enabledMetrics: Flow<Set<String>> = dataStore.data.map {
        it[ENABLED_METRICS_KEY] ?: ALL_METRIC_KEYS
    }

    override val syncRangeDays: Flow<Int> = dataStore.data.map {
        it[SYNC_RANGE_DAYS_KEY] ?: 7
    }

    /** Material You dynamic color opt-in (Android 12+; phone setting, survives logout). */
    val dynamicColor: Flow<Boolean> = dataStore.data.map {
        it[DYNAMIC_COLOR_KEY]?.toBooleanStrictOrNull() ?: false
    }

    /** Session-expired / repeated-failure alerts; on unless turned off. */
    override val notificationsEnabled: Flow<Boolean> = dataStore.data.map {
        it[NOTIFICATIONS_ENABLED_KEY]?.toBooleanStrictOrNull() ?: true
    }

    /**
     * Hot snapshot shared by all screens: single DataStore subscription for the
     * whole process. Started eagerly so the first emission lands before screens
     * draw; collectors created later observe the latest value immediately.
     * Sync/config writes still go through the suspend setters below.
     */
    override val snapshot: StateFlow<UserPrefsSnapshot> = combine(
        enabledMetrics,
        syncRangeDays,
        autoSync,
        lastSyncTime,
        lastBackgroundSyncTime,
        dynamicColor,
        notificationsEnabled,
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        UserPrefsSnapshot(
            ready = true,
            enabledMetrics = values[0] as Set<String>,
            syncRangeDays = values[1] as Int,
            autoSync = values[2] as Boolean,
            lastSyncTime = values[3] as String?,
            lastBackgroundSyncTime = values[4] as String?,
            dynamicColor = values[5] as Boolean,
            notificationsEnabled = values[6] as Boolean,
        )
    }.stateIn(
        scope = prefsScope,
        started = SharingStarted.Eagerly,
        initialValue = UserPrefsSnapshot(),
    )

    override val historyState: Flow<HistorySyncState> = dataStore.data.map { prefs ->
        val status = prefs[HISTORY_STATUS_KEY]
            ?.let { name -> HistorySyncStatus.entries.firstOrNull { it.name == name } }
            ?: HistorySyncStatus.IDLE
        HistorySyncState(
            status = status,
            choice = HistoryRangeChoice.fromName(prefs[HISTORY_CHOICE_KEY]),
            startEpochSeconds = prefs[HISTORY_START_KEY],
            endEpochSeconds = prefs[HISTORY_END_KEY] ?: 0L,
            cursorEpochSeconds = prefs[HISTORY_CURSOR_KEY] ?: 0L,
            currentPeriodStartEpochSeconds = prefs[HISTORY_CURRENT_PERIOD_KEY] ?: 0L,
            periodsDone = prefs[HISTORY_PERIODS_DONE_KEY]?.toIntOrNull() ?: 0,
            totalPeriods = prefs[HISTORY_TOTAL_PERIODS_KEY]?.toIntOrNull() ?: 0,
            recordsSynced = prefs[HISTORY_RECORDS_KEY] ?: 0L,
            failedPeriodStarts = prefs[HISTORY_FAILED_KEY].orEmpty()
                .mapNotNull { it.toLongOrNull() }.toSet(),
            enabledMetrics = prefs[HISTORY_ENABLED_KEY] ?: emptySet(),
            userId = prefs[HISTORY_USER_KEY],
            foundData = prefs[HISTORY_FOUND_DATA_KEY]?.toBooleanStrictOrNull() ?: false,
            emptyStreak = prefs[HISTORY_EMPTY_STREAK_KEY]?.toIntOrNull() ?: 0,
            message = prefs[HISTORY_MESSAGE_KEY],
            completedAtEpochSeconds = prefs[HISTORY_COMPLETED_AT_KEY] ?: 0L,
            interrupted = prefs[HISTORY_INTERRUPTED_KEY]?.toBooleanStrictOrNull() ?: false,
        )
    }

    override suspend fun saveHistoryState(state: HistorySyncState) {
        dataStore.edit { prefs ->
            prefs[HISTORY_STATUS_KEY] = state.status.name
            prefs[HISTORY_CHOICE_KEY] = state.choice.name
            if (state.startEpochSeconds == null) {
                prefs.remove(HISTORY_START_KEY)
            } else {
                prefs[HISTORY_START_KEY] = state.startEpochSeconds
            }
            prefs[HISTORY_END_KEY] = state.endEpochSeconds
            prefs[HISTORY_CURSOR_KEY] = state.cursorEpochSeconds
            prefs[HISTORY_CURRENT_PERIOD_KEY] = state.currentPeriodStartEpochSeconds
            prefs[HISTORY_PERIODS_DONE_KEY] = state.periodsDone.toString()
            prefs[HISTORY_TOTAL_PERIODS_KEY] = state.totalPeriods.toString()
            prefs[HISTORY_RECORDS_KEY] = state.recordsSynced
            prefs[HISTORY_FAILED_KEY] = state.failedPeriodStarts.map { it.toString() }.toSet()
            prefs[HISTORY_ENABLED_KEY] = state.enabledMetrics
            if (state.userId == null) {
                prefs.remove(HISTORY_USER_KEY)
            } else {
                prefs[HISTORY_USER_KEY] = state.userId
            }
            prefs[HISTORY_FOUND_DATA_KEY] = state.foundData.toString()
            prefs[HISTORY_EMPTY_STREAK_KEY] = state.emptyStreak.toString()
            if (state.message.isNullOrBlank()) {
                prefs.remove(HISTORY_MESSAGE_KEY)
            } else {
                prefs[HISTORY_MESSAGE_KEY] = state.message.take(400)
            }
            prefs[HISTORY_COMPLETED_AT_KEY] = state.completedAtEpochSeconds
            prefs[HISTORY_INTERRUPTED_KEY] = state.interrupted.toString()
        }
    }

    override suspend fun clearHistoryState() {
        dataStore.edit { it.removeHistoryState() }
    }

    override suspend fun updateLastSync(timestamp: String) {
        dataStore.edit { it[LAST_SYNC_KEY] = timestamp }
    }

    override suspend fun updateLastBackgroundSync(timestamp: String) {
        dataStore.edit { it[LAST_BACKGROUND_SYNC_KEY] = timestamp }
    }

    override suspend fun updateLastSyncOutcome(status: String, message: String?) {
        dataStore.edit { prefs ->
            prefs[LAST_SYNC_STATUS_KEY] = status
            if (message.isNullOrBlank()) {
                prefs.remove(LAST_SYNC_MESSAGE_KEY)
            } else {
                prefs[LAST_SYNC_MESSAGE_KEY] = message.take(400)
            }
        }
    }

    override suspend fun updateLastBackgroundSyncOutcome(status: String, message: String?) {
        dataStore.edit { prefs ->
            prefs[LAST_BACKGROUND_SYNC_STATUS_KEY] = status
            if (message.isNullOrBlank()) {
                prefs.remove(LAST_BACKGROUND_SYNC_MESSAGE_KEY)
            } else {
                prefs[LAST_BACKGROUND_SYNC_MESSAGE_KEY] = message.take(400)
            }
        }
    }

    suspend fun setSyncMethod(method: SyncMethod) {
        dataStore.edit { it[SYNC_METHOD_KEY] = method.name }
    }

    suspend fun setAutoSync(enabled: Boolean) {
        dataStore.edit { it[AUTO_SYNC_KEY] = enabled.toString() }
    }

    suspend fun setMetricEnabled(key: String, enabled: Boolean) {
        dataStore.edit { preferences ->
            val current = preferences[ENABLED_METRICS_KEY] ?: ALL_METRIC_KEYS
            preferences[ENABLED_METRICS_KEY] =
                if (enabled) current + key else current - key
        }
    }

    suspend fun setDynamicColor(enabled: Boolean) {
        dataStore.edit { it[DYNAMIC_COLOR_KEY] = enabled.toString() }
    }

    override suspend fun setNotificationsEnabled(enabled: Boolean) {
        dataStore.edit { it[NOTIFICATIONS_ENABLED_KEY] = enabled.toString() }
    }

    override suspend fun loadNotificationState(): NotificationState {
        val prefs = dataStore.data.first()
        return NotificationState(
            enabled = prefs[NOTIFICATIONS_ENABLED_KEY]?.toBooleanStrictOrNull() ?: true,
            sessionExpiredNotifiedUserId = prefs[NOTIF_SESSION_USER_KEY],
            consecutiveAutoSyncFailures = prefs[NOTIF_FAILURE_STREAK_KEY] ?: 0,
            failureStreakStartedEpochSeconds = prefs[NOTIF_STREAK_STARTED_KEY] ?: 0L,
            lastAutoSyncSuccessEpochSeconds = prefs[NOTIF_LAST_SUCCESS_KEY] ?: 0L,
            lastSyncFailureNotifiedEpochSeconds = prefs[NOTIF_LAST_FAILURE_NOTIFIED_KEY] ?: 0L,
        )
    }

    override suspend fun saveNotificationState(state: NotificationState) {
        dataStore.edit { prefs ->
            prefs[NOTIFICATIONS_ENABLED_KEY] = state.enabled.toString()
            if (state.sessionExpiredNotifiedUserId == null) {
                prefs.remove(NOTIF_SESSION_USER_KEY)
            } else {
                prefs[NOTIF_SESSION_USER_KEY] = state.sessionExpiredNotifiedUserId
            }
            prefs[NOTIF_FAILURE_STREAK_KEY] = state.consecutiveAutoSyncFailures
            prefs[NOTIF_STREAK_STARTED_KEY] = state.failureStreakStartedEpochSeconds
            prefs[NOTIF_LAST_SUCCESS_KEY] = state.lastAutoSyncSuccessEpochSeconds
            prefs[NOTIF_LAST_FAILURE_NOTIFIED_KEY] =
                state.lastSyncFailureNotifiedEpochSeconds
        }
    }

    suspend fun setSyncRangeDays(days: Int) {
        dataStore.edit { it[SYNC_RANGE_DAYS_KEY] = days }
    }

    override suspend fun syncedWorkoutState(): SyncedWorkoutState {
        val prefs = dataStore.data.first()
        val raw = prefs[SYNCED_WORKOUTS_KEY].orEmpty()
        val entries = raw.mapNotNull { entry ->
            val parts = entry.split("=")
            if (parts.size != 3) return@mapNotNull null
            val summary = parts[1].toLongOrNull() ?: return@mapNotNull null
            val content = parts[2].toLongOrNull() ?: return@mapNotNull null
            parts[0] to WorkoutWritePlanner.SyncedEntry(summary, content)
        }.toMap()
        return SyncedWorkoutState(
            generation = prefs[SYNCED_WORKOUTS_GENERATION_KEY] ?: 0L,
            entries = entries,
        )
    }

    override suspend fun markWorkoutsSynced(
        entries: Map<String, WorkoutWritePlanner.SyncedEntry>,
        generation: Long,
    ) {
        if (entries.isEmpty()) return
        dataStore.edit { prefs ->
            // Reject marks from a sync that started before logout or an
            // account change advanced the generation.
            if ((prefs[SYNCED_WORKOUTS_GENERATION_KEY] ?: 0L) != generation) {
                return@edit
            }
            val merged = (prefs[SYNCED_WORKOUTS_KEY].orEmpty()
                .associateBy { it.substringBefore("=") } +
                entries.mapValues { (id, entry) ->
                    "$id=${entry.summaryFingerprint}=${entry.contentFingerprint}"
                }).values
            // No cap: an entire-history backfill can sync more workouts
            // than any fixed mark limit, and evicting old marks would
            // rewrite those workouts on the next run.
            prefs[SYNCED_WORKOUTS_KEY] = merged.toSet()
        }
    }

    override suspend fun removeSyncedWorkouts(
        identities: Set<String>,
        generation: Long,
    ) {
        if (identities.isEmpty()) return
        dataStore.edit { prefs ->
            if ((prefs[SYNCED_WORKOUTS_GENERATION_KEY] ?: 0L) != generation) {
                return@edit
            }
            val kept = prefs[SYNCED_WORKOUTS_KEY].orEmpty()
                .filterNot { it.substringBefore("=") in identities }
            if (kept.isEmpty()) {
                prefs.remove(SYNCED_WORKOUTS_KEY)
            } else {
                prefs[SYNCED_WORKOUTS_KEY] = kept.toSet()
            }
        }
    }

    override suspend fun clearSyncedWorkouts() {
        dataStore.edit { prefs ->
            prefs[SYNCED_WORKOUTS_GENERATION_KEY] =
                (prefs[SYNCED_WORKOUTS_GENERATION_KEY] ?: 0L) + 1
            prefs.remove(SYNCED_WORKOUTS_KEY)
        }
    }

    /**
     * Clears per-account sync history on logout / account change.
     *
     * User settings (enabled metrics, sync range, auto-sync) are linked to
     * the phone, not the Mi account, so they survive logout and expired
     * auth (issue #60); only the previous account's last-sync timestamps
     * and outcomes are removed.
     */
    suspend fun clearSyncHistory() {
        dataStore.edit { it.removeSyncHistory() }
    }

    /**
     * Removes sync-history keys from [this] edit, leaving user settings
     * untouched. Lets logout remove credentials and history in one
     * DataStore transaction (issue #60).
     */
    internal fun MutablePreferences.removeSyncHistory() {
        remove(LAST_SYNC_KEY)
        remove(LAST_BACKGROUND_SYNC_KEY)
        remove(LAST_SYNC_STATUS_KEY)
        remove(LAST_SYNC_MESSAGE_KEY)
        remove(LAST_BACKGROUND_SYNC_STATUS_KEY)
        remove(LAST_BACKGROUND_SYNC_MESSAGE_KEY)
        // Notification episode/streak belong to the previous account;
        // the notifications toggle itself is a phone setting and stays.
        remove(NOTIF_SESSION_USER_KEY)
        remove(NOTIF_FAILURE_STREAK_KEY)
        remove(NOTIF_STREAK_STARTED_KEY)
        remove(NOTIF_LAST_SUCCESS_KEY)
        remove(NOTIF_LAST_FAILURE_NOTIFIED_KEY)
        // Synced-workout marks belong to the previous account; clearing
        // them on logout is also the escape hatch that forces workouts
        // to be rewritten on the next sync. Advancing the generation in
        // the same transaction stops a sync still finishing after
        // logout from recreating the previous account's marks.
        this[SYNCED_WORKOUTS_GENERATION_KEY] =
            (this[SYNCED_WORKOUTS_GENERATION_KEY] ?: 0L) + 1
        remove(SYNCED_WORKOUTS_KEY)
        // History backfill state belongs to the previous account too.
        removeHistoryState()
    }

    internal fun MutablePreferences.removeHistoryState() {
        remove(HISTORY_STATUS_KEY)
        remove(HISTORY_CHOICE_KEY)
        remove(HISTORY_START_KEY)
        remove(HISTORY_END_KEY)
        remove(HISTORY_CURSOR_KEY)
        remove(HISTORY_CURRENT_PERIOD_KEY)
        remove(HISTORY_PERIODS_DONE_KEY)
        remove(HISTORY_TOTAL_PERIODS_KEY)
        remove(HISTORY_RECORDS_KEY)
        remove(HISTORY_FAILED_KEY)
        remove(HISTORY_ENABLED_KEY)
        remove(HISTORY_USER_KEY)
        remove(HISTORY_FOUND_DATA_KEY)
        remove(HISTORY_EMPTY_STREAK_KEY)
        remove(HISTORY_MESSAGE_KEY)
        remove(HISTORY_COMPLETED_AT_KEY)
        remove(HISTORY_INTERRUPTED_KEY)
    }

    companion object {
        val ALL_METRIC_KEYS: Set<String> = MetricKeys.ALL

        private val LAST_SYNC_KEY = stringPreferencesKey("last_sync_time")
        private val LAST_BACKGROUND_SYNC_KEY = stringPreferencesKey("last_background_sync_time")
        private val LAST_SYNC_STATUS_KEY = stringPreferencesKey("last_sync_status")
        private val LAST_SYNC_MESSAGE_KEY = stringPreferencesKey("last_sync_message")
        private val LAST_BACKGROUND_SYNC_STATUS_KEY =
            stringPreferencesKey("last_background_sync_status")
        private val LAST_BACKGROUND_SYNC_MESSAGE_KEY =
            stringPreferencesKey("last_background_sync_message")
        private val AUTO_SYNC_KEY = stringPreferencesKey("auto_sync")
        private val SYNC_METHOD_KEY = stringPreferencesKey("sync_method")
        private val ENABLED_METRICS_KEY = stringSetPreferencesKey("enabled_metrics")
        private val SYNC_RANGE_DAYS_KEY = intPreferencesKey("sync_range_days")
        private val DYNAMIC_COLOR_KEY = stringPreferencesKey("dynamic_color")
        private val NOTIFICATIONS_ENABLED_KEY =
            stringPreferencesKey("notifications_enabled")
        private val NOTIF_SESSION_USER_KEY =
            stringPreferencesKey("notif_session_expired_user")
        private val NOTIF_FAILURE_STREAK_KEY =
            intPreferencesKey("notif_auto_failure_streak")
        private val NOTIF_STREAK_STARTED_KEY =
            longPreferencesKey("notif_failure_streak_started")
        private val NOTIF_LAST_SUCCESS_KEY =
            longPreferencesKey("notif_last_auto_success")
        private val NOTIF_LAST_FAILURE_NOTIFIED_KEY =
            longPreferencesKey("notif_last_failure_notified")
        private val SYNCED_WORKOUTS_KEY = stringSetPreferencesKey("synced_workouts")
        private val SYNCED_WORKOUTS_GENERATION_KEY =
            longPreferencesKey("synced_workouts_generation")
        private val HISTORY_STATUS_KEY = stringPreferencesKey("history_sync_status")
        private val HISTORY_CHOICE_KEY = stringPreferencesKey("history_sync_choice")
        private val HISTORY_START_KEY = longPreferencesKey("history_sync_start")
        private val HISTORY_END_KEY = longPreferencesKey("history_sync_end")
        private val HISTORY_CURSOR_KEY = longPreferencesKey("history_sync_cursor")
        private val HISTORY_CURRENT_PERIOD_KEY =
            longPreferencesKey("history_sync_current_period")
        private val HISTORY_PERIODS_DONE_KEY =
            stringPreferencesKey("history_sync_periods_done")
        private val HISTORY_TOTAL_PERIODS_KEY =
            stringPreferencesKey("history_sync_total_periods")
        private val HISTORY_RECORDS_KEY =
            longPreferencesKey("history_sync_records")
        private val HISTORY_FAILED_KEY = stringSetPreferencesKey("history_sync_failed")
        private val HISTORY_ENABLED_KEY = stringSetPreferencesKey("history_sync_enabled")
        private val HISTORY_USER_KEY = stringPreferencesKey("history_sync_user")
        private val HISTORY_FOUND_DATA_KEY = stringPreferencesKey("history_sync_found_data")
        private val HISTORY_EMPTY_STREAK_KEY =
            stringPreferencesKey("history_sync_empty_streak")
        private val HISTORY_MESSAGE_KEY = stringPreferencesKey("history_sync_message")
        private val HISTORY_COMPLETED_AT_KEY =
            longPreferencesKey("history_sync_completed_at")
        private val HISTORY_INTERRUPTED_KEY =
            stringPreferencesKey("history_sync_interrupted")
    }
}
