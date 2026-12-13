package com.bettermifitness.sync.directble

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.BackoffPolicy
import androidx.work.WorkerParameters
import com.bettermifitness.sync.data.preferences.SyncPreferences
import com.bettermifitness.sync.i18n.L10n
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.mp.KoinPlatform
import java.util.concurrent.TimeUnit

internal object DirectBleAutoSyncScheduler {
    const val ACTION_SCAN_RESULTS = "com.bettermifitness.sync.DIRECT_BLE_SCAN_RESULTS"
    const val UNIQUE_WORK_NAME = "direct-ble-background-sync"
    private const val PENDING_INTENT_REQUEST_CODE = 41_029
    private const val FE95_SERVICE_UUID = "0000fe95-0000-1000-8000-00805f9b34fb"

    @Volatile
    var isScanArmed: Boolean = false
        private set

    fun configure(context: Context, enabled: Boolean) {
        if (!enabled) {
            stopScan(context)
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)
            isScanArmed = false
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            (
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) !=
                    PackageManager.PERMISSION_GRANTED ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
                    PackageManager.PERMISSION_GRANTED
                )
        ) {
            isScanArmed = false
            return
        }
        val scanner = context.getSystemService(BluetoothManager::class.java)
            ?.adapter
            ?.bluetoothLeScanner
        if (scanner == null) {
            isScanArmed = false
            return
        }
        try {
            val filter = ScanFilter.Builder()
                .setServiceUuid(ParcelUuid.fromString(FE95_SERVICE_UUID))
                .build()
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .build()
            val result = scanner.startScan(listOf(filter), settings, scanPendingIntent(context))
            isScanArmed = result == 0 ||
                result == android.bluetooth.le.ScanCallback.SCAN_FAILED_ALREADY_STARTED
        } catch (_: SecurityException) {
            isScanArmed = false
        } catch (_: IllegalStateException) {
            isScanArmed = false
        }
    }

    fun enqueueSync(context: Context) {
        val request = OneTimeWorkRequestBuilder<DirectBleAutoSyncWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            UNIQUE_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request,
        )
    }

    private fun stopScan(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val scanner = context.getSystemService(BluetoothManager::class.java)
            ?.adapter
            ?.bluetoothLeScanner
            ?: return
        try {
            scanner.stopScan(scanPendingIntent(context))
        } catch (_: SecurityException) {
            isScanArmed = false
        }
    }

    private fun scanPendingIntent(context: Context): android.app.PendingIntent {
        val mutabilityFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // BluetoothLeScanner supplies scan-result extras when it sends this explicit broadcast.
            android.app.PendingIntent.FLAG_MUTABLE
        } else {
            0
        }
        return android.app.PendingIntent.getBroadcast(
            context,
            PENDING_INTENT_REQUEST_CODE,
            Intent(context, DirectBleAutoSyncReceiver::class.java).setAction(ACTION_SCAN_RESULTS),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or mutabilityFlag,
        )
    }
}

internal class DirectBleAutoSyncReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            DirectBleAutoSyncScheduler.ACTION_SCAN_RESULTS -> {
                if (scanResults(intent).isNotEmpty()) {
                    DirectBleAutoSyncScheduler.enqueueSync(context.applicationContext)
                }
            }
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            BluetoothAdapter.ACTION_STATE_CHANGED,
            -> {
                val pending = goAsync()
                CoroutineScope(Dispatchers.Main + SupervisorJob()).launch {
                    try {
                        DirectAutoSyncLifecycle.restoreNow()
                    } catch (_: Exception) {
                        // The next app launch can restore the scan if boot setup is deferred.
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }

    private fun scanResults(intent: Intent): List<ScanResult> {
        if (intent.getIntExtra(
                android.bluetooth.le.BluetoothLeScanner.EXTRA_ERROR_CODE,
                0,
            ) != 0
        ) {
            return emptyList()
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(
                android.bluetooth.le.BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT,
                ScanResult::class.java,
            ).orEmpty()
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra<ScanResult>(
                android.bluetooth.le.BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT,
            ).orEmpty()
        }
    }
}

internal class DirectBleAutoSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        return try {
            val koin = KoinPlatform.getKoin()
            val settings = koin.get<SyncPreferences>().directAutoSyncSettings.first()
            if (!settings.enabled) return Result.success()
            setForeground(foregroundInfo())
            val result = koin.get<DirectAutoSyncRunner>().run(
                reason = "android-pending-intent-scan",
                ignoreCooldown = runAttemptCount > 0,
            )
            if (result.status in TRANSIENT_STATUSES && runAttemptCount < MAX_RETRIES) {
                Result.retry()
            } else {
                Result.success()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.success()
        }
    }

    private fun foregroundInfo(): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    L10n.text(L10n.settingsDirectAutoSync),
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        val notification = NotificationCompat.Builder(applicationContext, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(L10n.text(L10n.settingsDirectAutoSync))
            .setContentText(L10n.text(L10n.settingsDirectAutoSyncRunning))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private companion object {
        const val NOTIFICATION_CHANNEL_ID = "direct_ble_auto_sync"
        const val NOTIFICATION_ID = 41_030
        const val MAX_RETRIES = 2
        val TRANSIENT_STATUSES = setOf("timeout", "device_not_found", "failed")
    }
}
