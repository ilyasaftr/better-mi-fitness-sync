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
) : SyncPreferencesPort, SyncedWorkoutStore {
    val lastSyncTime: Flow<String?> = dataStore.data.map { it[LAST_SYNC_KEY] }

    val lastBackgroundSyncTime: Flow<String?> = dataStore.data.map { it[LAST_BACKGROUND_SYNC_KEY] }

    /** Last run status code from [com.bettermifitness.sync.sync.SyncOutcome.toStatusCode]. */
    val lastSyncStatus: Flow<String?> = dataStore.data.map { it[LAST_SYNC_STATUS_KEY] }

    val lastSyncMessage: Flow<String?> = dataStore.data.map { it[LAST_SYNC_MESSAGE_KEY] }

    val lastBackgroundSyncStatus: Flow<String?> =
        dataStore.data.map { it[LAST_BACKGROUND_SYNC_STATUS_KEY] }

    val lastBackgroundSyncMessage: Flow<String?> =
        dataStore.data.map { it[LAST_BACKGROUND_SYNC_MESSAGE_KEY] }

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

    val directAutoSyncSettings: StateFlow<DirectAutoSyncSettings> = dataStore.data.map { prefs ->
        DirectAutoSyncSettings(
            enabled = prefs[DIRECT_AUTO_SYNC_KEY]?.toBooleanStrictOrNull() ?: false,
            writeLiveHeartRateToHealth =
                prefs[DIRECT_LIVE_HEART_RATE_HEALTH_WRITE_KEY]?.toBooleanStrictOrNull() ?: false,
            acknowledgementPolicy = DirectActivityAckPolicy.fromStorageKey(
                prefs[DIRECT_ACK_POLICY_KEY],
            ),
            selectedDeviceId = prefs[DIRECT_DEVICE_ID_KEY],
            lastSyncTime = prefs[DIRECT_LAST_SYNC_TIME_KEY],
            lastSyncStatus = prefs[DIRECT_LAST_SYNC_STATUS_KEY],
            lastSyncSummary = prefs[DIRECT_LAST_SYNC_SUMMARY_KEY],
            running = prefs[DIRECT_SYNC_RUNNING_KEY]?.toBooleanStrictOrNull() ?: false,
            progress = prefs[DIRECT_SYNC_PROGRESS_KEY],
            diagnosticLog = prefs[DIRECT_DIAGNOSTIC_LOG_KEY]
                ?.lineSequence()
                ?.filter(String::isNotBlank)
                ?.toList()
                .orEmpty(),
        )
    }.stateIn(
        scope = prefsScope,
        started = SharingStarted.Eagerly,
        initialValue = DirectAutoSyncSettings(),
    )

    /**
     * Hot snapshot shared by all screens: single DataStore subscription for the
     * whole process. Started eagerly so the first emission lands before screens
     * draw; collectors created later observe the latest value immediately.
     * Sync/config writes still go through the suspend setters below.
     */
    val snapshot: StateFlow<UserPrefsSnapshot> = combine(
        enabledMetrics,
        syncRangeDays,
        autoSync,
        lastSyncTime,
        lastBackgroundSyncTime,
        dynamicColor,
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
        )
    }.stateIn(
        scope = prefsScope,
        started = SharingStarted.Eagerly,
        initialValue = UserPrefsSnapshot(),
    )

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

    suspend fun setDirectAutoSync(enabled: Boolean) {
        dataStore.edit { it[DIRECT_AUTO_SYNC_KEY] = enabled.toString() }
    }

    suspend fun setDirectLiveHeartRateHealthWrite(enabled: Boolean) {
        dataStore.edit { it[DIRECT_LIVE_HEART_RATE_HEALTH_WRITE_KEY] = enabled.toString() }
    }

    suspend fun setDirectAcknowledgementPolicy(policy: DirectActivityAckPolicy) {
        dataStore.edit { it[DIRECT_ACK_POLICY_KEY] = policy.storageKey }
    }

    suspend fun setSelectedDirectDevice(deviceId: String?) {
        require(deviceId == null || deviceId.matches(DIRECT_DEVICE_ID_PATTERN))
        dataStore.edit { prefs ->
            if (deviceId == null) {
                prefs.remove(DIRECT_DEVICE_ID_KEY)
            } else {
                prefs[DIRECT_DEVICE_ID_KEY] = deviceId
            }
        }
    }

    suspend fun setDirectSyncProgress(progress: String?) {
        dataStore.edit { prefs ->
            prefs[DIRECT_SYNC_RUNNING_KEY] = (progress != null).toString()
            if (progress.isNullOrBlank()) {
                prefs.remove(DIRECT_SYNC_PROGRESS_KEY)
            } else {
                prefs[DIRECT_SYNC_PROGRESS_KEY] = progress.take(MAX_DIRECT_PROGRESS_CHARS)
            }
        }
    }

    suspend fun recordDirectSyncOutcome(
        timestamp: String,
        status: String,
        summary: String?,
    ) {
        dataStore.edit { prefs ->
            prefs[DIRECT_LAST_SYNC_TIME_KEY] = timestamp
            prefs[DIRECT_LAST_SYNC_STATUS_KEY] = status.take(MAX_DIRECT_STATUS_CHARS)
            if (summary.isNullOrBlank()) {
                prefs.remove(DIRECT_LAST_SYNC_SUMMARY_KEY)
            } else {
                prefs[DIRECT_LAST_SYNC_SUMMARY_KEY] = summary.take(MAX_DIRECT_SUMMARY_CHARS)
            }
            prefs[DIRECT_SYNC_RUNNING_KEY] = false.toString()
            prefs.remove(DIRECT_SYNC_PROGRESS_KEY)
        }
    }

    suspend fun appendDirectDiagnosticLines(lines: List<String>) {
        if (lines.isEmpty()) return
        dataStore.edit { prefs ->
            val previous = prefs[DIRECT_DIAGNOSTIC_LOG_KEY]
                ?.lineSequence()
                ?.filter(String::isNotBlank)
                ?.toList()
                .orEmpty()
            prefs[DIRECT_DIAGNOSTIC_LOG_KEY] = (previous + lines)
                .map { it.take(MAX_DIRECT_LOG_LINE_CHARS) }
                .takeLast(MAX_DIRECT_DIAGNOSTIC_LINES)
                .joinToString("\n")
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
            // Identity starts with the workout start time; keep the newest
            // entries so the set cannot grow without bound.
            prefs[SYNCED_WORKOUTS_KEY] = merged
                .sortedByDescending {
                    // Identity is the destination start; legacy
                    // entries carry start:activityType. Parse the
                    // start from either format.
                    it.substringBefore("=").substringBefore(":").toLongOrNull() ?: 0L
                }
                .take(MAX_SYNCED_WORKOUTS)
                .toSet()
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
        remove(DIRECT_AUTO_SYNC_KEY)
        remove(DIRECT_LIVE_HEART_RATE_HEALTH_WRITE_KEY)
        remove(DIRECT_ACK_POLICY_KEY)
        remove(DIRECT_DEVICE_ID_KEY)
        remove(DIRECT_LAST_SYNC_TIME_KEY)
        remove(DIRECT_LAST_SYNC_STATUS_KEY)
        remove(DIRECT_LAST_SYNC_SUMMARY_KEY)
        remove(DIRECT_SYNC_RUNNING_KEY)
        remove(DIRECT_SYNC_PROGRESS_KEY)
        remove(DIRECT_DIAGNOSTIC_LOG_KEY)
        // Synced-workout marks belong to the previous account; clearing
        // them on logout is also the escape hatch that forces workouts
        // to be rewritten on the next sync. Advancing the generation in
        // the same transaction stops a sync still finishing after
        // logout from recreating the previous account's marks.
        this[SYNCED_WORKOUTS_GENERATION_KEY] =
            (this[SYNCED_WORKOUTS_GENERATION_KEY] ?: 0L) + 1
        remove(SYNCED_WORKOUTS_KEY)
    }

    companion object {
        val ALL_METRIC_KEYS = setOf(
            "heart_rate",
            "resting_heart_rate",
            "sleep",
            "hrv",
            "steps",
            "distance",
            "active_calories",
            "spo2",
            "weight",
            "workouts",
            "blood_pressure",
            "temperature",
            "vo2_max",
        )

        private val LAST_SYNC_KEY = stringPreferencesKey("last_sync_time")
        private val LAST_BACKGROUND_SYNC_KEY = stringPreferencesKey("last_background_sync_time")
        private val LAST_SYNC_STATUS_KEY = stringPreferencesKey("last_sync_status")
        private val LAST_SYNC_MESSAGE_KEY = stringPreferencesKey("last_sync_message")
        private val LAST_BACKGROUND_SYNC_STATUS_KEY =
            stringPreferencesKey("last_background_sync_status")
        private val LAST_BACKGROUND_SYNC_MESSAGE_KEY =
            stringPreferencesKey("last_background_sync_message")
        private val AUTO_SYNC_KEY = stringPreferencesKey("auto_sync")
        private val ENABLED_METRICS_KEY = stringSetPreferencesKey("enabled_metrics")
        private val SYNC_RANGE_DAYS_KEY = intPreferencesKey("sync_range_days")
        private val DYNAMIC_COLOR_KEY = stringPreferencesKey("dynamic_color")
        private val DIRECT_AUTO_SYNC_KEY = stringPreferencesKey("direct_auto_sync")
        private val DIRECT_LIVE_HEART_RATE_HEALTH_WRITE_KEY =
            stringPreferencesKey("direct_live_hr_health_write")
        private val DIRECT_ACK_POLICY_KEY = stringPreferencesKey("direct_ack_policy")
        private val DIRECT_DEVICE_ID_KEY = stringPreferencesKey("direct_device_id")
        private val DIRECT_LAST_SYNC_TIME_KEY = stringPreferencesKey("direct_last_sync_time")
        private val DIRECT_LAST_SYNC_STATUS_KEY = stringPreferencesKey("direct_last_sync_status")
        private val DIRECT_LAST_SYNC_SUMMARY_KEY = stringPreferencesKey("direct_last_sync_summary")
        private val DIRECT_SYNC_RUNNING_KEY = stringPreferencesKey("direct_sync_running")
        private val DIRECT_SYNC_PROGRESS_KEY = stringPreferencesKey("direct_sync_progress")
        private val DIRECT_DIAGNOSTIC_LOG_KEY = stringPreferencesKey("direct_diagnostic_log")
        private val SYNCED_WORKOUTS_KEY = stringSetPreferencesKey("synced_workouts")
        private val SYNCED_WORKOUTS_GENERATION_KEY =
            longPreferencesKey("synced_workouts_generation")
        private const val MAX_SYNCED_WORKOUTS = 1000
        private const val MAX_DIRECT_DIAGNOSTIC_LINES = 240
        private const val MAX_DIRECT_LOG_LINE_CHARS = 600
        private const val MAX_DIRECT_PROGRESS_CHARS = 120
        private const val MAX_DIRECT_STATUS_CHARS = 64
        private const val MAX_DIRECT_SUMMARY_CHARS = 2_000
        val DIRECT_DEVICE_ID_PATTERN = Regex("[0-9a-f]{64}")
    }
}

enum class DirectActivityAckPolicy(val storageKey: String) {
    NEVER("never"),
    AFTER_SUCCESSFUL_HEALTH_WRITE("after_successful_health_write");

    companion object {
        fun fromStorageKey(value: String?): DirectActivityAckPolicy =
            entries.firstOrNull { it.storageKey == value } ?: NEVER
    }
}

data class DirectAutoSyncSettings(
    val enabled: Boolean = false,
    val writeLiveHeartRateToHealth: Boolean = false,
    val acknowledgementPolicy: DirectActivityAckPolicy = DirectActivityAckPolicy.NEVER,
    val selectedDeviceId: String? = null,
    val lastSyncTime: String? = null,
    val lastSyncStatus: String? = null,
    val lastSyncSummary: String? = null,
    val running: Boolean = false,
    val progress: String? = null,
    val diagnosticLog: List<String> = emptyList(),
)
