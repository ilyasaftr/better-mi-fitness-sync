package com.bettermifitness.sync.directble

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.text.format.DateFormat
import androidx.core.content.ContextCompat
import com.bettermifitness.sync.di.androidAppContext
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Instant

internal actual fun createPlatformDirectBleTransport(): DirectBleTransport = AndroidDirectBleTransport()

internal actual fun platformMiWearDeviceProfile(): MiWearDeviceProfile = MiWearDeviceProfile(
    deviceTypeCode = 0,
    model = Build.MODEL.orEmpty().ifBlank { "Android" },
    phoneApiLevel = Build.VERSION.SDK_INT.toFloat(),
    capabilityCode = 224L,
    regionCode = Locale.getDefault().language.take(2).uppercase(Locale.ROOT),
)

internal actual fun platformMiWearClockInfo(instant: Instant): MiWearClockInfo {
    val javaInstant = java.time.Instant.ofEpochMilli(instant.toEpochMilliseconds())
    val timeZone = java.time.ZoneId.systemDefault()
    val rules = timeZone.rules
    val daylightSavingSeconds = rules.getDaylightSavings(javaInstant).seconds.toInt()
    val standardOffsetSeconds = rules.getStandardOffset(javaInstant).totalSeconds
    return MiWearClockInfo(
        standardOffsetQuarterHours = standardOffsetSeconds / SECONDS_PER_QUARTER_HOUR,
        daylightSavingOffsetQuarterHours = daylightSavingSeconds / SECONDS_PER_QUARTER_HOUR,
        timeZoneId = timeZone.id,
        is24Hour = DateFormat.is24HourFormat(androidAppContext()),
    )
}

private const val SECONDS_PER_QUARTER_HOUR = 900

private class AndroidDirectBleTransport : DirectBleTransport {
    private val context = androidAppContext()
    private val manager = context.getSystemService(BluetoothManager::class.java)
    private val notifications = Channel<ByteArray>(Channel.UNLIMITED)
    private val batteryReads = Channel<ByteArray>(Channel.BUFFERED)
    private val writeCallbacks = Channel<UUID>(Channel.BUFFERED)
    private val writeMutex = Mutex()
    private var gatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var notifyCharacteristic: BluetoothGattCharacteristic? = null
    private var batteryCharacteristic: BluetoothGattCharacteristic? = null
    private var scanner: android.bluetooth.le.BluetoothLeScanner? = null
    private var activeScanCallback: ScanCallback? = null
    private var connected = CompletableDeferred<Unit>()
    private var notificationReady = CompletableDeferred<Unit>()
    private var disconnectResult = CompletableDeferred<Unit>()
    private var diagnosticStage = "idle"
    private var diagnosticAuthStep = "not_started"
    private var diagnosticAuthResponseType: Int? = null
    private var diagnosticAuthResponseSubtype: Int? = null
    private var retrievedConnectedCount = 0
    private var scanFoundCount = 0
    private var diagnosticCentralState = "unknown"
    private var diagnosticLogSink: (String) -> Unit = {}
    private var realtimeStreaming = false

    override fun diagnostics(): DirectBleDiagnostics = DirectBleDiagnostics(
        stage = diagnosticStage,
        retrievedConnectedCount = retrievedConnectedCount,
        scanFoundCount = scanFoundCount,
        centralState = diagnosticCentralState,
        authStep = diagnosticAuthStep,
        authResponseType = diagnosticAuthResponseType,
        authResponseSubtype = diagnosticAuthResponseSubtype,
    )

    override fun updateDiagnosticStage(progress: DirectBleProgress) {
        diagnosticStage = progress.name.lowercase()
    }

    override fun updateDiagnosticStep(step: String) {
        diagnosticAuthStep = step
    }

    override fun updateDiagnosticAuthResponse(type: Int?, subtype: Int?) {
        diagnosticAuthResponseType = type
        diagnosticAuthResponseSubtype = subtype
    }

    override fun setDiagnosticLogSink(sink: (String) -> Unit) {
        diagnosticLogSink = sink
    }

    override fun setRealtimeStreaming(enabled: Boolean) {
        realtimeStreaming = enabled
    }

    override suspend fun connect(target: DirectBleTarget, onProgress: (DirectBleProgress) -> Unit) {
        diagnosticStage = "checking_permissions"
        diagnosticAuthStep = "not_started"
        diagnosticAuthResponseType = null
        diagnosticAuthResponseSubtype = null
        diagnosticLogSink("central state=checking")
        requirePermissions()
        val adapter = manager.adapter ?: run {
            diagnosticCentralState = "unavailable"
            diagnosticLogSink("central state=unavailable")
            error("Bluetooth is unavailable")
        }
        diagnosticCentralState = if (adapter.isEnabled) "poweredOn" else "poweredOff"
        diagnosticLogSink("central state=$diagnosticCentralState")
        if (!adapter.isEnabled) error("Bluetooth is turned off")

        val device = findDevice(adapter, target, onProgress)
        connected = CompletableDeferred()
        notificationReady = CompletableDeferred()
        disconnectResult = CompletableDeferred()
        diagnosticStage = "connecting"
        onProgress(DirectBleProgress.CONNECTING)
        diagnosticLogSink("connect requested transport=LE")
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        withDirectBleTimeout(CONNECTION_TIMEOUT_MS) { connected.await() }
        diagnosticStage = "discovering_services"
        diagnosticLogSink("service discovery requested")
        gatt?.discoverServices() ?: error("Could not discover BLE services")
        withDirectBleTimeout(CONNECTION_TIMEOUT_MS) { notificationReady.await() }
    }

    override suspend fun write(value: ByteArray) {
        val connection = gatt ?: error("Bluetooth is not connected")
        val characteristic = writeCharacteristic ?: error("Band write channel is unavailable")
        val chunkSize = DEFAULT_WRITE_CHUNK_BYTES
        writeMutex.withLock {
            val chunks = (value.size + chunkSize - 1) / chunkSize
            if (!realtimeStreaming) {
                diagnosticLogSink(
                    "gatt write uuid=${characteristic.uuid} bytes=${value.size} chunks=$chunks mode=with-response",
                )
            }
            var offset = 0
            while (offset < value.size) {
                val end = minOf(value.size, offset + chunkSize)
                val chunk = value.copyOfRange(offset, end)
                val accepted = if (Build.VERSION.SDK_INT >= ANDROID_13_API) {
                    connection.writeCharacteristic(
                        characteristic,
                        chunk,
                        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
                    ) == BluetoothStatusCodes.SUCCESS
                } else {
                    characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    characteristic.value = chunk
                    connection.writeCharacteristic(characteristic)
                }
                if (!accepted) error("Could not write to the band")
                val completedUuid = withDirectBleTimeout(WRITE_TIMEOUT_MS) { writeCallbacks.receive() }
                if (completedUuid != characteristic.uuid) error("Band write did not complete")
                offset = end
            }
        }
    }

    override suspend fun receiveNotification(): ByteArray = notifications.receive()

    override suspend fun readBatteryLevel(): Int? {
        val connection = gatt ?: return null
        val characteristic = batteryCharacteristic ?: return null
        val accepted = connection.readCharacteristic(characteristic)
        if (!accepted) return null
        val bytes = withTimeoutOrNull(BATTERY_READ_TIMEOUT_MS) { batteryReads.receive() } ?: return null
        return bytes.firstOrNull()?.toInt()?.and(0xff)?.takeIf { it in 0..100 }
    }

    override suspend fun disconnect() {
        stopScan()
        gatt?.disconnect()
        withTimeoutOrNull(DISCONNECT_TIMEOUT_MS) { disconnectResult.await() }
        gatt?.close()
        gatt = null
        writeCharacteristic = null
        notifyCharacteristic = null
        batteryCharacteristic = null
    }

    private suspend fun findDevice(
        adapter: BluetoothAdapter,
        target: DirectBleTarget,
        onProgress: (DirectBleProgress) -> Unit,
    ): BluetoothDevice {
        retrievedConnectedCount = 0
        scanFoundCount = 0
        diagnosticStage = "retrieve_connected"
        onProgress(DirectBleProgress.SEARCHING)
        val connectedDevices = manager.getConnectedDevices(BluetoothProfile.GATT)
        retrievedConnectedCount = connectedDevices.size
        diagnosticLogSink("retrieved-connected service=GATT count=$retrievedConnectedCount")
        val connectedDevice = preferredWearableCandidate(
            connectedDevices.filter { matchesTarget(it, target) },
        ) { device ->
            device.name?.let { matchesName(it, target) } == true
        }
        if (connectedDevice != null) {
            diagnosticStage = "connected_peripheral_found"
            diagnosticLogSink("retrieved-connected candidate=matched")
            onProgress(DirectBleProgress.FOUND)
            return connectedDevice
        }

        diagnosticStage = "scan"
        val bleScanner = adapter.bluetoothLeScanner ?: error("Bluetooth scanning is unavailable")
        val found = CompletableDeferred<BluetoothDevice>()
        diagnosticLogSink("scan started service=FE95")
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                scanFoundCount++
                if (scanFoundCount == 1 || scanFoundCount % SCAN_LOG_INTERVAL == 0) {
                    diagnosticLogSink("scan result count=$scanFoundCount")
                }
                val device = result.device
                val expectedAddress = target.bluetoothAddress
                val addressMatches = expectedAddress != null &&
                    expectedAddress.equals(device.address, ignoreCase = true)
                val advertisementName = result.scanRecord?.deviceName
                val localName = advertisementName ?: runCatching { device.name }.getOrNull()
                val nameMatches = localName?.let { matchesName(it, target) } == true
                if ((addressMatches || nameMatches) && !found.isCompleted) {
                    diagnosticLogSink("scan candidate matched result=$scanFoundCount")
                    found.complete(device)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                diagnosticStage = "scan_failed"
                diagnosticLogSink("scan failed code=$errorCode")
                found.completeExceptionally(IllegalStateException("Bluetooth scan failed ($errorCode)"))
            }
        }
        scanner = bleScanner
        activeScanCallback = callback
        try {
            bleScanner.startScan(
                listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(FE95_SERVICE_UUID)).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                callback,
            )
            val selected = try {
                withDirectBleTimeout(SCAN_TIMEOUT_MS) { found.await() }
            } catch (_: DirectBleTimeoutException) {
                diagnosticStage = "scan_not_found"
                diagnosticLogSink("timeout stage=scan code=scan_not_found")
                throw DirectBleDeviceNotFoundException()
            }
            diagnosticStage = "scan_candidate_found"
            onProgress(DirectBleProgress.FOUND)
            return selected
        } finally {
            bleScanner.stopScan(callback)
            activeScanCallback = null
            scanner = null
        }
    }

    private fun matchesName(advertised: String, target: DirectBleTarget): Boolean {
        val model = target.model.substringAfterLast('.').lowercase()
        val candidate = advertised.trim().lowercase()
        return matchesWearableIdentity(candidate, target) ||
            (model.isNotBlank() && candidate.contains(model))
    }

    private fun matchesTarget(device: BluetoothDevice, target: DirectBleTarget): Boolean {
        val addressMatches = target.bluetoothAddress?.equals(device.address, ignoreCase = true) == true
        val nameMatches = device.name?.let { matchesName(it, target) } == true
        return addressMatches || nameMatches
    }

    private fun stopScan() {
        val currentScanner = scanner
        val callback = activeScanCallback
        if (currentScanner != null && callback != null) {
            try {
                currentScanner.stopScan(callback)
            } catch (_: SecurityException) {
                // Bluetooth permission may be revoked while scanning.
            }
        }
        activeScanCallback = null
        scanner = null
    }

    private fun requirePermissions() {
        val required = if (Build.VERSION.SDK_INT >= ANDROID_12_API) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (required.any { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }) {
            error("Bluetooth permission is required")
        }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            diagnosticLogSink("gatt connection callback status=$status state=$newState")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                diagnosticStage = "gatt_connect_failed"
                connected.completeExceptionally(IllegalStateException("Bluetooth connection failed"))
                disconnectResult.complete(Unit)
                return
            }
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> connected.complete(Unit)
                BluetoothProfile.STATE_DISCONNECTED -> {
                    disconnectResult.complete(Unit)
                    notifications.close()
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            diagnosticLogSink("service discovery callback status=$status")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                diagnosticStage = "service_discovery_failed"
                notificationReady.completeExceptionally(IllegalStateException("Band services are unavailable"))
                return
            }
            gatt.services.orEmpty().forEach { service ->
                diagnosticLogSink("service discovered uuid=${service.uuid}")
                service.characteristics.orEmpty().forEach { characteristic ->
                    diagnosticLogSink("characteristic discovered uuid=${characteristic.uuid}")
                }
            }
            diagnosticStage = "enabling_notifications"
            val service = gatt.getService(FE95_SERVICE_UUID)
            val write = service?.getCharacteristic(V2_WRITE_UUID)
            val notify = service?.getCharacteristic(V2_NOTIFY_UUID)
            if (write == null || notify == null) {
                notificationReady.completeExceptionally(IllegalStateException("Band BLE channel is unavailable"))
                return
            }
            writeCharacteristic = write
            notifyCharacteristic = notify
            batteryCharacteristic = gatt.getService(BATTERY_SERVICE_UUID)?.getCharacteristic(BATTERY_LEVEL_UUID)
            if (!gatt.setCharacteristicNotification(notify, true)) {
                diagnosticLogSink("notifications local-enable failed uuid=${notify.uuid}")
                notificationReady.completeExceptionally(IllegalStateException("Could not enable band notifications"))
                return
            }
            diagnosticLogSink("notifications local-enable requested uuid=${notify.uuid}")
            val descriptor = notify.getDescriptor(CLIENT_CONFIGURATION_UUID)
            if (descriptor == null) {
                diagnosticLogSink("notification descriptor unavailable uuid=${notify.uuid}")
                notificationReady.completeExceptionally(IllegalStateException("Band notifications are unavailable"))
                return
            }
            val accepted = if (Build.VERSION.SDK_INT >= ANDROID_13_API) {
                gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                    BluetoothStatusCodes.SUCCESS
            } else {
                descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                gatt.writeDescriptor(descriptor)
            }
            if (!accepted) notificationReady.completeExceptionally(
                IllegalStateException("Could not enable band notifications"),
            )
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            if (descriptor.uuid == CLIENT_CONFIGURATION_UUID) {
                diagnosticLogSink(
                    "notification descriptor callback uuid=${descriptor.uuid} status=$status",
                )
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    diagnosticStage = "notifications_ready"
                    diagnosticLogSink("notifications enabled uuid=$V2_NOTIFY_UUID")
                    notificationReady.complete(Unit)
                } else {
                    diagnosticStage = "notification_setup_failed"
                    notificationReady.completeExceptionally(
                        IllegalStateException("Could not enable band notifications"),
                    )
                }
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (!realtimeStreaming) {
                diagnosticLogSink("gatt write callback uuid=${characteristic.uuid} status=$status")
            }
            if (status == BluetoothGatt.GATT_SUCCESS) writeCallbacks.trySend(characteristic.uuid)
            else writeCallbacks.close(IllegalStateException("Band write failed"))
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            if (characteristic.uuid == BATTERY_LEVEL_UUID) {
                diagnosticLogSink("battery read callback uuid=${characteristic.uuid} status=$status bytes=${value.size}")
            }
            if (characteristic.uuid == BATTERY_LEVEL_UUID && status == BluetoothGatt.GATT_SUCCESS) {
                batteryReads.trySend(value.copyOf())
            }
        }

        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (characteristic.uuid == BATTERY_LEVEL_UUID) {
                diagnosticLogSink(
                    "battery read callback uuid=${characteristic.uuid} status=$status " +
                        "bytes=${characteristic.value?.size ?: 0}",
                )
            }
            if (characteristic.uuid == BATTERY_LEVEL_UUID && status == BluetoothGatt.GATT_SUCCESS) {
                characteristic.value?.let { batteryReads.trySend(it.copyOf()) }
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (characteristic.uuid == V2_NOTIFY_UUID) {
                if (!realtimeStreaming) {
                    diagnosticLogSink("notification received uuid=${characteristic.uuid} bytes=${value.size}")
                }
                notifications.trySend(value.copyOf())
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (characteristic.uuid == V2_NOTIFY_UUID) {
                characteristic.value?.let {
                    if (!realtimeStreaming) {
                        diagnosticLogSink("notification received uuid=${characteristic.uuid} bytes=${it.size}")
                    }
                    notifications.trySend(it.copyOf())
                }
            }
        }
    }

    private companion object {
        val FE95_SERVICE_UUID: UUID = UUID.fromString("0000fe95-0000-1000-8000-00805f9b34fb")
        val V2_NOTIFY_UUID: UUID = UUID.fromString("0000005e-0000-1000-8000-00805f9b34fb")
        val V2_WRITE_UUID: UUID = UUID.fromString("0000005f-0000-1000-8000-00805f9b34fb")
        val BATTERY_SERVICE_UUID: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
        val BATTERY_LEVEL_UUID: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
        val CLIENT_CONFIGURATION_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val ANDROID_12_API = 31
        const val ANDROID_13_API = 33
        const val SCAN_TIMEOUT_MS = 20_000L
        const val CONNECTION_TIMEOUT_MS = 20_000L
        const val WRITE_TIMEOUT_MS = 5_000L
        const val BATTERY_READ_TIMEOUT_MS = 3_000L
        const val DISCONNECT_TIMEOUT_MS = 2_000L
        const val DEFAULT_WRITE_CHUNK_BYTES = 20
        const val SCAN_LOG_INTERVAL = 25
    }
}
