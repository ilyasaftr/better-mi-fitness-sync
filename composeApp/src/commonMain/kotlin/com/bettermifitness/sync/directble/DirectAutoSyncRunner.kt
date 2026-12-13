package com.bettermifitness.sync.directble

import com.bettermifitness.sync.data.preferences.DirectActivityAckPolicy
import com.bettermifitness.sync.data.preferences.SyncPreferences
import com.bettermifitness.sync.data.preferences.TokenStore
import com.bettermifitness.sync.data.secrets.DirectAuthKeyStore
import com.bettermifitness.sync.data.MiSessionManager
import com.bettermifitness.sync.health.HealthAvailability
import com.bettermifitness.sync.health.HealthSampleWriter
import com.bettermifitness.sync.i18n.L10n
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Instant

internal data class DirectAutoSyncRunResult(
    val status: String,
    val summary: String? = null,
)

private data class DirectAutoSyncRunContext(
    val diagnosticLines: MutableList<String>,
    var status: String = "failed",
    var summary: String? = null,
    var shouldRecord: Boolean = false,
    var accountId: String? = null,
)

private data class DirectAutoSyncFetchResult(
    val activity: DirectBleActivityFetchResult? = null,
    val failureStatus: String? = null,
    val failureCode: String? = null,
)

internal class DirectAutoSyncRunner(
    private val session: MiSessionManager,
    private val tokenStore: TokenStore,
    private val preferences: SyncPreferences,
    private val directAuthKeys: DirectAuthKeyStore,
    private val connector: DirectBleConnector,
    private val healthAvailability: HealthAvailability,
    private val healthWriter: HealthSampleWriter,
    private val activityStore: DirectActivityStore,
) {
    private val mutex = Mutex()
    private var activeJob: Job? = null

    fun cancelActive() {
        activeJob?.cancel(CancellationException("Direct auto-sync cancelled"))
    }

    suspend fun run(reason: String, ignoreCooldown: Boolean = false): DirectAutoSyncRunResult {
        if (!mutex.tryLock()) return DirectAutoSyncRunResult(STATUS_ALREADY_RUNNING)
        activeJob = currentCoroutineContext()[Job]
        val context = DirectAutoSyncRunContext(
            diagnosticLines = mutableListOf("direct auto-sync started reason=${reason.safeReason()}"),
        )
        try {
            return performRun(ignoreCooldown, context)
        } catch (error: CancellationException) {
            context.status = STATUS_CANCELLED
            context.summary = "Direct auto-sync was cancelled."
            throw error
        } catch (error: DirectBleException) {
            context.status = statusFor(error)
            context.summary = "Direct BLE failed code=${error.kind.name.lowercase()}."
            context.diagnosticLines += "direct auto-sync failed code=${error.kind.name.lowercase()}"
            return DirectAutoSyncRunResult(context.status, context.summary)
        } catch (_: Exception) {
            context.status = STATUS_FAILED
            context.summary = "Direct auto-sync failed before a Health result was available."
            context.diagnosticLines += "direct auto-sync failed code=unexpected_error"
            return DirectAutoSyncRunResult(context.status, context.summary)
        } finally {
            try {
                withContext(NonCancellable) {
                    val accountId = context.accountId
                    if (context.shouldRecord &&
                        (accountId == null || isAccountActive(accountId))
                    ) {
                        preferences.recordDirectSyncOutcome(
                            timestamp = Clock.System.now().toString(),
                            status = context.status,
                            summary = context.summary,
                        )
                        preferences.appendDirectDiagnosticLines(context.diagnosticLines)
                    }
                    preferences.setDirectSyncProgress(null)
                }
            } finally {
                activeJob = null
                mutex.unlock()
            }
        }
    }

    private suspend fun performRun(
        ignoreCooldown: Boolean,
        context: DirectAutoSyncRunContext,
    ): DirectAutoSyncRunResult {
        val settings = preferences.directAutoSyncSettings.first()
        if (!settings.enabled) return DirectAutoSyncRunResult(STATUS_DISABLED)
        val selectedDeviceId = settings.selectedDeviceId
        if (selectedDeviceId == null) {
            context.status = STATUS_NO_DEVICE
            context.summary = "No paired device selected for direct auto-sync."
            context.shouldRecord = true
            return DirectAutoSyncRunResult(context.status, context.summary)
        }
        if (!ignoreCooldown && withinCooldown(settings.lastSyncTime)) {
            context.diagnosticLines += "direct auto-sync skipped reason=event-cooldown"
            return DirectAutoSyncRunResult(STATUS_COOLDOWN)
        }

        context.shouldRecord = true
        preferences.setDirectSyncProgress(L10n.text(L10n.settingsDirectSearching))
        val accountId = tokenStore.miUserId.first() ?: session.activeUserIdOrNull
        if (accountId.isNullOrBlank()) {
            context.status = STATUS_NOT_LOGGED_IN
            context.summary = "A saved Mi Account identity is required to scope local activity."
            return DirectAutoSyncRunResult(context.status, context.summary)
        }
        context.accountId = accountId

        val target = activityStore.deviceProfile(accountId, selectedDeviceId)
        val fetch = fetchActivity(accountId, target, context)
        if (!isAccountActive(accountId) || !preferences.directAutoSyncSettings.first().enabled) {
            context.status = STATUS_CANCELLED
            context.summary = "Direct sync stopped because its account or opt-in state changed."
            return DirectAutoSyncRunResult(context.status, context.summary)
        }

        fetch.activity?.let { fresh ->
            val persisted = activityStore.persistPreview(
                accountId = accountId,
                deviceId = requireNotNull(target).deviceId,
                preview = fresh.preview,
            )
            val counts = activityStore.counts(accountId)
            context.diagnosticLines +=
                "direct local-store files=${persisted.storedFiles} " +
                    "parsed-records=${persisted.persistedParsedRecords} " +
                    "inserted=${persisted.insertedRecords} " +
                    "dedupe-skipped=${persisted.duplicatesSkipped} " +
                    "db-records=${counts.first} pending-health=${counts.second}"
        }
        return syncPendingRecords(accountId, target, fetch, context)
    }

    private suspend fun fetchActivity(
        accountId: String,
        target: DirectBleTarget?,
        context: DirectAutoSyncRunContext,
    ): DirectAutoSyncFetchResult {
        if (target == null) {
            context.diagnosticLines += "direct auto-sync BLE skipped reason=paired-profile-not-cached"
            return DirectAutoSyncFetchResult(
                failureStatus = STATUS_NO_DEVICE,
                failureCode = "paired_profile_not_cached",
            )
        }
        val authKey = directAuthKeys.get(accountId, target.deviceId)
            ?: run {
                context.diagnosticLines += "direct auto-sync BLE skipped reason=auth-key-not-stored"
                return DirectAutoSyncFetchResult(
                    failureStatus = STATUS_AUTH_KEY_MISSING,
                    failureCode = "auth_key_missing",
                )
            }

        try {
            preferences.setDirectSyncProgress(L10n.text(L10n.settingsDirectConnecting))
            var retries = 0
            while (true) {
                try {
                    val result = connector.connectAndFetchActivity(
                        target = target,
                        authKey = authKey,
                        onProgress = { progress ->
                            context.diagnosticLines +=
                                "direct auto-sync ble-stage=${progress.name.lowercase()}"
                        },
                        onLog = {},
                        lookbackDays = DirectAutoSyncPolicy.BACKGROUND_LOOKBACK_DAYS,
                        keepConnectionAlive = false,
                    )
                    return DirectAutoSyncFetchResult(activity = result)
                } catch (error: DirectBleException) {
                    if (!DirectAutoSyncPolicy.shouldRetryAfterDisconnect(error, retries)) throw error
                    retries++
                    context.diagnosticLines += "direct auto-sync reconnect retry=$retries"
                    delay(DirectAutoSyncPolicy.RECONNECT_RETRY_DELAY_MS)
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: DirectBleException) {
            val code = error.kind.name.lowercase()
            context.diagnosticLines += "direct auto-sync BLE failed code=$code"
            return DirectAutoSyncFetchResult(failureStatus = statusFor(error), failureCode = code)
        } catch (_: Exception) {
            context.diagnosticLines += "direct auto-sync BLE failed code=unexpected_error"
            return DirectAutoSyncFetchResult(
                failureStatus = STATUS_FAILED,
                failureCode = "unexpected_error",
            )
        } finally {
            authKey.fill(0)
        }
    }

    private suspend fun syncPendingRecords(
        accountId: String,
        target: DirectBleTarget?,
        fetch: DirectAutoSyncFetchResult,
        context: DirectAutoSyncRunContext,
    ): DirectAutoSyncRunResult {
        val pending = activityStore.pendingHealthData(accountId)
        val counts = activityStore.counts(accountId)
        context.diagnosticLines +=
            "direct local-store db-records=${counts.first} pending-health=${counts.second}"
        if (pending.records.isEmpty()) {
            val acknowledgementSummary = acknowledgeAfterPriorWrites(accountId, target, fetch, context)
            context.status = fetch.failureStatus ?: STATUS_SUCCESS
            context.summary = if (fetch.activity == null) {
                "No pending local Health records; direct BLE was unavailable (${fetch.failureCode})."
            } else {
                "Direct sync completed; no new Health records were available. $acknowledgementSummary"
            }
            return DirectAutoSyncRunResult(context.status, context.summary)
        }

        val readiness = healthAvailability.readiness()
        if (!readiness.isReady) {
            context.status = if (!readiness.available) STATUS_HEALTH_UNAVAILABLE else STATUS_HEALTH_PERMISSIONS
            context.summary = "Stored locally (${pending.records.size} records); ${readiness.statusDetail}"
            context.diagnosticLines += "direct health-write deferred reason=health-not-ready"
            return DirectAutoSyncRunResult(context.status, context.summary)
        }

        preferences.setDirectSyncProgress(L10n.text(L10n.settingsDirectHealthSyncing))
        val writeResult = MiWearDirectHealthSyncer(healthWriter).sync(
            pending.data,
            preferences.enabledMetrics.first(),
        ) { metric, index, total ->
            context.diagnosticLines +=
                "direct auto-sync health-progress metric=$metric index=$index total=$total"
        }
        writeResult.summaryLines().forEach(context.diagnosticLines::add)
        val markedWrites = activityStore.markSuccessfulMetricWrites(accountId, pending, writeResult)
        context.diagnosticLines += "direct local-store health-written-records=$markedWrites"
        val writeComplete = writeResult.isCompleteWrite()
        val acknowledgementSummary = acknowledgeAfterCurrentWrites(
            accountId = accountId,
            target = target,
            fetch = fetch,
            writeComplete = writeComplete,
            context = context,
        )

        val finalCounts = activityStore.counts(accountId)
        context.diagnosticLines +=
            "direct local-store db-records=${finalCounts.first} pending-health=${finalCounts.second}"
        context.status = when {
            !writeComplete || acknowledgementSummary.startsWith("app-file-ack failed") ->
                STATUS_PARTIAL
            fetch.failureStatus != null -> STATUS_PARTIAL
            else -> STATUS_SUCCESS
        }
        context.summary = buildString {
            fetch.activity?.let {
                appendLine("battery=${it.batteryPercent}%")
                appendLine("files=${it.preview.downloadedFileCount}/${it.preview.selectedFileCount}")
            } ?: appendLine("BLE fetch unavailable code=${fetch.failureCode}")
            appendLine("local-records=${finalCounts.first} pending-health=${finalCounts.second}")
            appendLine(acknowledgementSummary)
            append(writeResult.summaryText())
        }
        context.diagnosticLines += "direct auto-sync complete status=${context.status}"
        return DirectAutoSyncRunResult(context.status, context.summary)
    }

    private suspend fun acknowledgeAfterPriorWrites(
        accountId: String,
        target: DirectBleTarget?,
        fetch: DirectAutoSyncFetchResult,
        context: DirectAutoSyncRunContext,
    ): String {
        if (fetch.activity == null || target == null ||
            preferences.directAutoSyncSettings.first().acknowledgementPolicy !=
            DirectActivityAckPolicy.AFTER_SUCCESSFUL_HEALTH_WRITE
        ) {
            return "app-file-ack=not-sent"
        }
        activityStore.markFilesHealthWritten(accountId, target.deviceId)
        return acknowledgeStoredFiles(accountId, target, context.diagnosticLines)
    }

    private suspend fun acknowledgeAfterCurrentWrites(
        accountId: String,
        target: DirectBleTarget?,
        fetch: DirectAutoSyncFetchResult,
        writeComplete: Boolean,
        context: DirectAutoSyncRunContext,
    ): String {
        val currentSettings = preferences.directAutoSyncSettings.first()
        if (!writeComplete || fetch.activity == null || target == null) {
            if (currentSettings.acknowledgementPolicy ==
                DirectActivityAckPolicy.AFTER_SUCCESSFUL_HEALTH_WRITE
            ) {
                context.diagnosticLines += "direct app-file-ack decision=withheld reason=write-incomplete"
                return "app-file-ack withheld;local-store-or-health-write-incomplete"
            }
            return "app-file-ack=not-sent"
        }
        activityStore.markFilesHealthWritten(accountId, target.deviceId)
        if (currentSettings.acknowledgementPolicy != DirectActivityAckPolicy.AFTER_SUCCESSFUL_HEALTH_WRITE) {
            return "app-file-ack=not-sent"
        }
        return acknowledgeStoredFiles(accountId, target, context.diagnosticLines)
    }

    private fun DirectHealthSyncResult.isCompleteWrite(): Boolean =
        metrics.isNotEmpty() &&
            metrics.any { it.written > 0 } &&
            metrics.all { metric ->
                metric.failed == 0 &&
                    metric.skipped == 0 &&
                    metric.unsupported == 0 &&
                    metric.candidates == metric.written
            }

    private suspend fun isAccountActive(accountId: String): Boolean =
        tokenStore.miUserId.first() == accountId || session.activeUserIdOrNull == accountId

    private suspend fun acknowledgeStoredFiles(
        accountId: String,
        target: DirectBleTarget,
        diagnosticLines: MutableList<String>,
    ): String {
        val files = activityStore.readyFilesToAcknowledge(accountId)
            .filter { it.deviceId == target.deviceId }
        if (files.isEmpty()) {
            diagnosticLines += "direct app-file-ack decision=withheld reason=no-ready-files"
            return "app-file-ack withheld;no-fully-written-settled-files"
        }
        if (!isAccountActive(accountId)) {
            diagnosticLines += "direct app-file-ack decision=withheld reason=account-changed"
            return "app-file-ack withheld;account-changed"
        }
        val authKey = directAuthKeys.get(accountId, target.deviceId)
            ?: run {
                diagnosticLines += "direct app-file-ack decision=withheld reason=auth-key-unavailable"
                return "app-file-ack withheld;auth-key-unavailable"
            }
        try {
            preferences.setDirectSyncProgress(L10n.text(L10n.settingsDirectConnecting))
            connector.acknowledgeActivityFiles(
                target = target,
                authKey = authKey,
                fileIds = files.map { it.fileId },
                onLog = {},
                keepConnectionAlive = false,
            )
            files.forEach { file ->
                activityStore.markFileAckDelivered(accountId, file.deviceId, file.fileId)
            }
            diagnosticLines += "direct app-file-ack decision=sent files=${files.size} band-deletion-unconfirmed"
            return "app-file-ack transport-delivered=${files.size};band-deletion-unconfirmed"
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            diagnosticLines += "direct app-file-ack decision=failed code=acknowledgement-transport"
            return "app-file-ack failed;files-retained-if-band-did-not-accept"
        } finally {
            authKey.fill(0)
        }
    }

    private fun statusFor(error: DirectBleException): String = when (error.kind) {
        DirectBleFailureKind.AUTHENTICATION -> STATUS_AUTHENTICATION_FAILED
        DirectBleFailureKind.NOT_FOUND -> STATUS_DEVICE_NOT_FOUND
        DirectBleFailureKind.TIMEOUT -> STATUS_TIMEOUT
        else -> STATUS_FAILED
    }

    private fun withinCooldown(timestamp: String?): Boolean {
        val lastRun = timestamp?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return false
        return Clock.System.now().epochSeconds - lastRun.epochSeconds <
            DirectAutoSyncPolicy.EVENT_COOLDOWN_SECONDS
    }

    private fun String.safeReason(): String =
        take(48).filter { it.isLetterOrDigit() || it == '-' || it == '_' }.ifBlank { "unknown" }

    private companion object {
        const val STATUS_DISABLED = "disabled"
        const val STATUS_ALREADY_RUNNING = "already_running"
        const val STATUS_COOLDOWN = "cooldown"
        const val STATUS_NO_DEVICE = "no_device"
        const val STATUS_NOT_LOGGED_IN = "not_logged_in"
        const val STATUS_AUTH_KEY_MISSING = "auth_key_missing"
        const val STATUS_HEALTH_UNAVAILABLE = "health_unavailable"
        const val STATUS_HEALTH_PERMISSIONS = "health_permissions_required"
        const val STATUS_AUTHENTICATION_FAILED = "authentication_failed"
        const val STATUS_DEVICE_NOT_FOUND = "device_not_found"
        const val STATUS_TIMEOUT = "timeout"
        const val STATUS_PARTIAL = "partial_success"
        const val STATUS_SUCCESS = "success"
        const val STATUS_FAILED = "failed"
        const val STATUS_CANCELLED = "cancelled"
    }
}
