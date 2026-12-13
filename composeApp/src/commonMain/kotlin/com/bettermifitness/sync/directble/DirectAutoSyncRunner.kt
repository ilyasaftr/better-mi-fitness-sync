package com.bettermifitness.sync.directble

import com.bettermifitness.sync.DirectAutoSyncPlatform
import com.bettermifitness.sync.data.MiSessionManager
import com.bettermifitness.sync.data.preferences.DirectActivityAckPolicy
import com.bettermifitness.sync.data.preferences.SyncPreferences
import com.bettermifitness.sync.data.preferences.TokenStore
import com.bettermifitness.sync.data.secrets.DirectAuthKeyStore
import com.bettermifitness.sync.health.HealthAvailability
import com.bettermifitness.sync.health.HealthSampleWriter
import com.bettermifitness.sync.i18n.L10n
import com.mifitness.miclient.api.MiPairedDevice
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

internal class DirectAutoSyncRunner(
    private val session: MiSessionManager,
    private val tokenStore: TokenStore,
    private val preferences: SyncPreferences,
    private val directAuthKeys: DirectAuthKeyStore,
    private val connector: DirectBleConnector,
    private val healthAvailability: HealthAvailability,
    private val healthWriter: HealthSampleWriter,
    private val directRecords: DirectRecordStore,
) {
    private val mutex = Mutex()
    private var activeJob: Job? = null

    fun cancelActive() {
        activeJob?.cancel(CancellationException("Direct auto-sync cancelled"))
    }

    @Suppress("ReturnCount")
    suspend fun run(reason: String, ignoreCooldown: Boolean = false): DirectAutoSyncRunResult {
        if (!mutex.tryLock()) return DirectAutoSyncRunResult(STATUS_ALREADY_RUNNING)
        activeJob = currentCoroutineContext()[Job]
        val diagnosticLines = mutableListOf("direct auto-sync started reason=${reason.safeReason()}")
        var status = STATUS_FAILED
        var summary: String? = null
        var shouldRecord = false
        var runAccountId: String? = null
        try {
            val settings = preferences.directAutoSyncSettings.first()
            if (!settings.enabled) return DirectAutoSyncRunResult(STATUS_DISABLED)
            if (settings.selectedDeviceId == null) {
                status = STATUS_NO_DEVICE
                summary = "No paired device selected for direct auto-sync."
                shouldRecord = true
                return DirectAutoSyncRunResult(status, summary)
            }
            if (!ignoreCooldown && withinCooldown(settings.lastSyncTime)) {
                diagnosticLines += "direct auto-sync skipped reason=event-cooldown"
                return DirectAutoSyncRunResult(STATUS_COOLDOWN)
            }

            shouldRecord = true
            preferences.setDirectSyncProgress(L10n.text(L10n.settingsDirectSearching))
            if (!session.ensureActive()) {
                status = STATUS_NOT_LOGGED_IN
                summary = "Mi Account session is unavailable."
                return DirectAutoSyncRunResult(status, summary)
            }
            val accountId = session.activeUserIdOrNull
                ?: return DirectAutoSyncRunResult(STATUS_NOT_LOGGED_IN).also {
                    status = STATUS_NOT_LOGGED_IN
                    summary = "Mi Account session is unavailable."
                }
            runAccountId = accountId
            val readiness = healthAvailability.readiness()
            if (!readiness.isReady) {
                status = if (!readiness.available) STATUS_HEALTH_UNAVAILABLE else STATUS_HEALTH_PERMISSIONS
                summary = readiness.statusDetail
                return DirectAutoSyncRunResult(status, summary)
            }
            val api = session.apiFor(accountId)
                ?: return DirectAutoSyncRunResult(STATUS_NOT_LOGGED_IN).also {
                    status = STATUS_NOT_LOGGED_IN
                    summary = "Mi Account session is unavailable."
                }
            val devices = api.getPairedDevices()
            try {
                val device = devices.firstOrNull { it.deviceId == settings.selectedDeviceId }
                    ?: run {
                        status = STATUS_NO_DEVICE
                        summary = "Selected paired device is no longer available in the Mi Account."
                        return DirectAutoSyncRunResult(status, summary)
                    }
                val credentials = tokenStore.loadCredentials()
                    ?.takeIf { it.userId == accountId }
                val region = credentials?.region
                    ?.takeIf { it.length == 2 && it.all(Char::isLetter) }
                    ?.uppercase()
                    ?: "CN"
                val target = device.toDirectTarget(region)
                preferences.setDirectSyncProgress(L10n.text(L10n.settingsDirectConnecting))
                var reconnectRetries = 0
                var fetchedResult: DirectBleActivityFetchResult? = null
                while (fetchedResult == null) {
                    val authKey = directAuthKeys.get(accountId, device.deviceId) ?: device.copyAuthKey()
                    try {
                        fetchedResult = connector.connectAndFetchActivity(
                            target = target,
                            authKey = authKey,
                            onProgress = { progress ->
                                diagnosticLines += "direct auto-sync ble-stage=${progress.name.lowercase()}"
                            },
                            onLog = {},
                            lookbackDays = DirectAutoSyncPolicy.BACKGROUND_LOOKBACK_DAYS,
                            keepConnectionAlive = DirectAutoSyncPlatform.shouldKeepConnectionAlive(),
                        )
                    } catch (error: DirectBleException) {
                        if (!DirectAutoSyncPolicy.shouldRetryAfterDisconnect(error, reconnectRetries)) {
                            throw error
                        }
                        reconnectRetries++
                        diagnosticLines += "direct auto-sync reconnect retry=$reconnectRetries"
                        delay(DirectAutoSyncPolicy.RECONNECT_RETRY_DELAY_MS)
                    } finally {
                        authKey.fill(0)
                    }
                }
                val fetched = requireNotNull(fetchedResult)
                if (session.activeUserIdOrNull != accountId ||
                    !preferences.directAutoSyncSettings.first().enabled
                ) {
                    status = STATUS_CANCELLED
                    summary = "Direct sync stopped because its account or opt-in state changed."
                    return DirectAutoSyncRunResult(status, summary)
                }

                val storedSummary = directRecords.storePreview(accountId, fetched.preview)
                diagnosticLines += "direct auto-sync ${storedSummary.summaryLine()}"
                preferences.setDirectSyncProgress(L10n.text(L10n.settingsDirectHealthSyncing))
                val enabledMetrics = preferences.enabledMetrics.first()
                val writeResult = MiWearDirectHealthSyncer(healthWriter).sync(
                    fetched.preview,
                    enabledMetrics,
                ) { metric, index, total ->
                    diagnosticLines += "direct auto-sync health-progress metric=$metric index=$index total=$total"
                }
                writeResult.summaryLines().forEach(diagnosticLines::add)
                val writtenTypes = writeResult.metrics
                    .filter { it.failed == 0 && it.skipped == 0 && it.unsupported == 0 }
                    .map { if (it.metric == "workouts") "workout" else it.metric }
                    .toSet()
                val localSummary = directRecords.markWritten(accountId, writtenTypes)
                diagnosticLines += "direct auto-sync ${localSummary.summaryLine()}" 

                var acknowledgementSummary = "app-file-ack=not-sent"
                val currentAckPolicy = preferences.directAutoSyncSettings.first().acknowledgementPolicy
                val acknowledgeIds = if (
                    session.activeUserIdOrNull == accountId &&
                    preferences.directAutoSyncSettings.first().enabled &&
                    currentAckPolicy == DirectActivityAckPolicy.AFTER_SUCCESSFUL_HEALTH_WRITE
                ) {
                    DirectAutoSyncPolicy.acknowledgementFileIds(
                        preview = fetched.preview,
                        result = writeResult,
                        nowEpochSeconds = Clock.System.now().epochSeconds,
                    )
                } else {
                    emptyList()
                }
                if (acknowledgeIds.isNotEmpty()) {
                    preferences.setDirectSyncProgress(L10n.text(L10n.settingsDirectConnecting))
                    val acknowledgementKey =
                        directAuthKeys.get(accountId, device.deviceId) ?: device.copyAuthKey()
                    try {
                        connector.acknowledgeActivityFiles(
                            target = target,
                            authKey = acknowledgementKey,
                            fileIds = acknowledgeIds,
                            onLog = {},
                            keepConnectionAlive = DirectAutoSyncPlatform.shouldKeepConnectionAlive(),
                        )
                        acknowledgementSummary =
                            "app-file-ack transport-delivered=${acknowledgeIds.size};band-deletion-unconfirmed"
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        acknowledgementSummary = "app-file-ack failed;files-retained-if-band-did-not-accept"
                    } finally {
                        acknowledgementKey.fill(0)
                    }
                } else if (
                    currentAckPolicy == DirectActivityAckPolicy.AFTER_SUCCESSFUL_HEALTH_WRITE
                ) {
                    acknowledgementSummary =
                        "app-file-ack withheld;write-incomplete-or-unsupported-or-file-not-settled"
                }

                val incomplete = writeResult.metrics.any { metric ->
                    metric.failed > 0 || metric.skipped > 0 || metric.unsupported > 0
                }
                status = if (incomplete || acknowledgementSummary.startsWith("app-file-ack failed")) {
                    STATUS_PARTIAL
                } else {
                    STATUS_SUCCESS
                }
                summary = buildString {
                    appendLine("battery=${fetched.batteryPercent}%")
                    appendLine("files=${fetched.preview.downloadedFileCount}/${fetched.preview.selectedFileCount}")
                    appendLine(acknowledgementSummary)
                    appendLine(localSummary.summaryLine())
                    append(writeResult.summaryText())
                }
                diagnosticLines += "direct auto-sync complete status=$status"
                diagnosticLines += "direct auto-sync $acknowledgementSummary"
                return DirectAutoSyncRunResult(status, summary)
            } finally {
                devices.forEach(MiPairedDevice::clearAuthKey)
            }
        } catch (error: CancellationException) {
            status = STATUS_CANCELLED
            summary = "Direct auto-sync was cancelled."
            throw error
        } catch (error: DirectBleException) {
            status = when (error.kind) {
                DirectBleFailureKind.AUTHENTICATION -> STATUS_AUTHENTICATION_FAILED
                DirectBleFailureKind.NOT_FOUND -> STATUS_DEVICE_NOT_FOUND
                DirectBleFailureKind.TIMEOUT -> STATUS_TIMEOUT
                else -> STATUS_FAILED
            }
            summary = "Direct BLE failed code=${error.kind.name.lowercase()}."
            diagnosticLines += "direct auto-sync failed code=${error.kind.name.lowercase()}"
            return DirectAutoSyncRunResult(status, summary)
        } catch (_: Exception) {
            status = STATUS_FAILED
            summary = "Direct auto-sync failed before a Health result was available."
            diagnosticLines += "direct auto-sync failed code=unexpected_error"
            return DirectAutoSyncRunResult(status, summary)
        } finally {
            try {
                withContext(NonCancellable) {
                    if (shouldRecord &&
                        (runAccountId == null || session.activeUserIdOrNull == runAccountId)
                    ) {
                        preferences.recordDirectSyncOutcome(
                            timestamp = Clock.System.now().toString(),
                            status = status,
                            summary = summary,
                        )
                        preferences.appendDirectDiagnosticLines(diagnosticLines)
                    }
                    preferences.setDirectSyncProgress(null)
                }
            } finally {
                activeJob = null
                mutex.unlock()
            }
        }
    }

    private fun withinCooldown(timestamp: String?): Boolean {
        val lastRun = timestamp?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return false
        return Clock.System.now().epochSeconds - lastRun.epochSeconds < DirectAutoSyncPolicy.EVENT_COOLDOWN_SECONDS
    }

    private fun String.safeReason(): String =
        take(48).filter { it.isLetterOrDigit() || it == '-' || it == '_' }.ifBlank { "unknown" }

    private companion object {
        const val STATUS_DISABLED = "disabled"
        const val STATUS_ALREADY_RUNNING = "already_running"
        const val STATUS_COOLDOWN = "cooldown"
        const val STATUS_NO_DEVICE = "no_device"
        const val STATUS_NOT_LOGGED_IN = "not_logged_in"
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

private fun MiPairedDevice.toDirectTarget(region: String) = DirectBleTarget(
    deviceId = deviceId,
    name = name,
    model = model,
    bluetoothAddress = bluetoothAddress,
    region = region,
)
