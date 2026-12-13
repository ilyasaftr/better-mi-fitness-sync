package com.bettermifitness.sync.directble

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import platform.CoreBluetooth.CBAdvertisementDataLocalNameKey
import platform.CoreBluetooth.CBCentralManager
import platform.CoreBluetooth.CBCentralManagerDelegateProtocol
import platform.CoreBluetooth.CBCentralManagerStatePoweredOn
import platform.CoreBluetooth.CBCharacteristic
import platform.CoreBluetooth.CBCharacteristicWriteWithResponse
import platform.CoreBluetooth.CBPeripheral
import platform.CoreBluetooth.CBPeripheralDelegateProtocol
import platform.CoreBluetooth.CBService
import platform.CoreBluetooth.CBUUID
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSNumber
import platform.Foundation.create
import platform.UIKit.UIDevice
import platform.darwin.dispatch_get_main_queue
import platform.darwin.NSObject

@OptIn(ExperimentalForeignApi::class)
private val FE95_SERVICE = CBUUID.UUIDWithString("FE95")

@OptIn(ExperimentalForeignApi::class)
private val V2_NOTIFY_CHARACTERISTIC = CBUUID.UUIDWithString("005E")

@OptIn(ExperimentalForeignApi::class)
private val V2_WRITE_CHARACTERISTIC = CBUUID.UUIDWithString("005F")

@OptIn(ExperimentalForeignApi::class)
private val BATTERY_SERVICE = CBUUID.UUIDWithString("180F")

@OptIn(ExperimentalForeignApi::class)
private val BATTERY_LEVEL_CHARACTERISTIC = CBUUID.UUIDWithString("2A19")

private const val CONNECTION_TIMEOUT_MS = 20_000L
private const val SCAN_TIMEOUT_MS = 20_000L
private const val SCAN_NAME_PREFERENCE_MS = 1_500L
private const val WRITE_TIMEOUT_MS = 5_000L
private const val BATTERY_READ_TIMEOUT_MS = 3_000L
private const val BATTERY_DISCOVERY_TIMEOUT_MS = 2_000L
private const val MIN_WRITE_CHUNK_BYTES = 20
private const val MAC_SUFFIX_LENGTH = 4

internal actual fun createPlatformDirectBleTransport(): DirectBleTransport = IosDirectBleTransport()

@OptIn(ExperimentalForeignApi::class)
internal actual fun platformMiWearDeviceProfile(): MiWearDeviceProfile = MiWearDeviceProfile(
    deviceTypeCode = 1,
    model = UIDevice.currentDevice.model.ifBlank { "iPhone" },
)

private class IosDirectBleTransport : DirectBleTransport {
    private val delegate = IosCoreBluetoothDelegate()

    override suspend fun connect(
        target: DirectBleTarget,
        onProgress: (DirectBleProgress) -> Unit,
    ) = delegate.connect(target, onProgress)
    override suspend fun write(value: ByteArray) = delegate.write(value)
    override suspend fun receiveNotification(): ByteArray = delegate.receiveNotification()
    override suspend fun readBatteryLevel(): Int? = delegate.readBatteryLevel()
    override suspend fun disconnect() = delegate.disconnect()
}

@OptIn(ExperimentalForeignApi::class)
private class IosCoreBluetoothDelegate : NSObject(),
    CBCentralManagerDelegateProtocol,
    CBPeripheralDelegateProtocol {
    private val central = CBCentralManager(delegate = this, queue = dispatch_get_main_queue())
    private val notifications = Channel<ByteArray>(Channel.UNLIMITED)
    private val batteryReads = Channel<ByteArray>(Channel.BUFFERED)
    private val writeCallbacks = Channel<Boolean>(Channel.BUFFERED)
    private val writeMutex = Mutex()
    private var poweredOn = CompletableDeferred<Unit>()
    private var preferredScanPeripheral = CompletableDeferred<CBPeripheral>()
    private var firstScanPeripheral = CompletableDeferred<CBPeripheral>()
    private var connected = CompletableDeferred<Unit>()
    private var notificationsReady = CompletableDeferred<Unit>()
    private var batteryReady = CompletableDeferred<Unit>()
    private var peripheral: CBPeripheral? = null
    private var target: DirectBleTarget? = null
    private var writeCharacteristic: CBCharacteristic? = null
    private var notifyCharacteristic: CBCharacteristic? = null
    private var batteryCharacteristic: CBCharacteristic? = null

    suspend fun connect(target: DirectBleTarget, onProgress: (DirectBleProgress) -> Unit) {
        this.target = target
        connected = CompletableDeferred()
        notificationsReady = CompletableDeferred()
        batteryReady = CompletableDeferred()
        withDirectBleTimeout(CONNECTION_TIMEOUT_MS) { poweredOn.await() }
        val selected = findPeripheral(target, onProgress)
        peripheral = selected
        selected.delegate = this
        onProgress(DirectBleProgress.CONNECTING)
        central.connectPeripheral(selected, options = null)
        withDirectBleTimeout(CONNECTION_TIMEOUT_MS) { connected.await() }
        selected.discoverServices(listOf(FE95_SERVICE, BATTERY_SERVICE))
        withDirectBleTimeout(CONNECTION_TIMEOUT_MS) { notificationsReady.await() }
    }

    private suspend fun findPeripheral(
        target: DirectBleTarget,
        onProgress: (DirectBleProgress) -> Unit,
    ): CBPeripheral {
        onProgress(DirectBleProgress.SEARCHING)
        val connectedPeripherals = central.retrieveConnectedPeripheralsWithServices(listOf(FE95_SERVICE))
            .filterIsInstance<CBPeripheral>()
        preferredWearableCandidate(connectedPeripherals) { candidate ->
            nameMatches(candidate.name.orEmpty(), target)
        }?.let { connected ->
            onProgress(DirectBleProgress.FOUND)
            return connected
        }

        preferredScanPeripheral = CompletableDeferred()
        firstScanPeripheral = CompletableDeferred()
        central.scanForPeripheralsWithServices(listOf(FE95_SERVICE), options = null)
        val selected = try {
            withTimeout(SCAN_TIMEOUT_MS) {
                withTimeoutOrNull(SCAN_NAME_PREFERENCE_MS) { preferredScanPeripheral.await() }
                    ?: firstScanPeripheral.await()
            }
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            throw DirectBleDeviceNotFoundException()
        } finally {
            central.stopScan()
        }
        onProgress(DirectBleProgress.FOUND)
        return selected
    }

    suspend fun write(value: ByteArray) {
        val connectedPeripheral = peripheral ?: error("Bluetooth is not connected")
        val characteristic = writeCharacteristic ?: error("Band write channel is unavailable")
        val mtu = connectedPeripheral.maximumWriteValueLengthForType(CBCharacteristicWriteWithResponse).toInt()
        val chunkSize = mtu.coerceAtLeast(MIN_WRITE_CHUNK_BYTES)
        writeMutex.withLock {
            var offset = 0
            while (offset < value.size) {
                val end = minOf(value.size, offset + chunkSize)
                connectedPeripheral.writeValue(
                    value.copyOfRange(offset, end).toNSData(),
                    forCharacteristic = characteristic,
                    type = CBCharacteristicWriteWithResponse,
                )
                if (!withDirectBleTimeout(WRITE_TIMEOUT_MS) { writeCallbacks.receive() }) {
                    error("Band write failed")
                }
                offset = end
            }
        }
    }

    suspend fun receiveNotification(): ByteArray = notifications.receive()

    suspend fun readBatteryLevel(): Int? {
        val connectedPeripheral = peripheral ?: return null
        withTimeoutOrNull(BATTERY_DISCOVERY_TIMEOUT_MS) { batteryReady.await() }
        val characteristic = batteryCharacteristic ?: return null
        connectedPeripheral.readValueForCharacteristic(characteristic)
        val bytes = withTimeoutOrNull(BATTERY_READ_TIMEOUT_MS) { batteryReads.receive() } ?: return null
        return bytes.firstOrNull()?.toInt()?.and(0xff)?.takeIf { it in 0..100 }
    }

    suspend fun disconnect() {
        central.stopScan()
        peripheral?.let(central::cancelPeripheralConnection)
        peripheral = null
        writeCharacteristic = null
        notifyCharacteristic = null
        batteryCharacteristic = null
    }

    override fun centralManagerDidUpdateState(central: CBCentralManager) {
        if (central.state == CBCentralManagerStatePoweredOn) {
            poweredOn.complete(Unit)
        }
    }

    override fun centralManager(
        central: CBCentralManager,
        didDiscoverPeripheral: CBPeripheral,
        advertisementData: Map<Any?, *>,
        RSSI: NSNumber,
    ) {
        val expectedTarget = target ?: return
        firstScanPeripheral.complete(didDiscoverPeripheral)
        val advertisedName = advertisementData[CBAdvertisementDataLocalNameKey] as? String
        val name = advertisedName ?: didDiscoverPeripheral.name.orEmpty()
        if (nameMatches(name, expectedTarget)) preferredScanPeripheral.complete(didDiscoverPeripheral)
    }

    override fun centralManager(central: CBCentralManager, didConnectPeripheral: CBPeripheral) {
        connected.complete(Unit)
    }

    override fun centralManager(
        central: CBCentralManager,
        didFailToConnectPeripheral: CBPeripheral,
        error: NSError?,
    ) {
        connected.completeExceptionally(IllegalStateException("Could not connect to the band"))
    }

    override fun centralManager(
        central: CBCentralManager,
        didDisconnectPeripheral: CBPeripheral,
        timestamp: Double,
        isReconnecting: Boolean,
        error: NSError?,
    ) {
        notifications.close()
    }

    override fun peripheral(peripheral: CBPeripheral, didDiscoverServices: NSError?) {
        if (didDiscoverServices != null) {
            notificationsReady.completeExceptionally(IllegalStateException("Band services are unavailable"))
            return
        }
        val services = peripheral.services.orEmpty().filterIsInstance<CBService>()
        val channelService = services.firstOrNull { it.UUID.isEqual(FE95_SERVICE) }
        if (channelService == null) {
            notificationsReady.completeExceptionally(IllegalStateException("Band BLE channel is unavailable"))
            return
        }
        peripheral.discoverCharacteristics(
            listOf(V2_NOTIFY_CHARACTERISTIC, V2_WRITE_CHARACTERISTIC),
            forService = channelService,
        )
        services.firstOrNull { it.UUID.isEqual(BATTERY_SERVICE) }?.let { batteryService ->
            peripheral.discoverCharacteristics(listOf(BATTERY_LEVEL_CHARACTERISTIC), forService = batteryService)
        } ?: batteryReady.complete(Unit)
    }

    override fun peripheral(
        peripheral: CBPeripheral,
        didDiscoverCharacteristicsForService: CBService,
        error: NSError?,
    ) {
        if (error != null) {
            notificationsReady.completeExceptionally(IllegalStateException("Band characteristics are unavailable"))
            return
        }
        val characteristics = didDiscoverCharacteristicsForService.characteristics.orEmpty()
            .filterIsInstance<CBCharacteristic>()
        if (didDiscoverCharacteristicsForService.UUID.isEqual(BATTERY_SERVICE)) {
            batteryCharacteristic = characteristics.firstOrNull {
                it.UUID.isEqual(BATTERY_LEVEL_CHARACTERISTIC)
            }
            batteryReady.complete(Unit)
            return
        }
        val notify = characteristics.firstOrNull { it.UUID.isEqual(V2_NOTIFY_CHARACTERISTIC) }
        val write = characteristics.firstOrNull { it.UUID.isEqual(V2_WRITE_CHARACTERISTIC) }
        if (notify == null || write == null) {
            notificationsReady.completeExceptionally(IllegalStateException("Band BLE channel is unavailable"))
            return
        }
        notifyCharacteristic = notify
        writeCharacteristic = write
        peripheral.setNotifyValue(true, forCharacteristic = notify)
    }

    @ObjCSignatureOverride
    override fun peripheral(
        peripheral: CBPeripheral,
        didUpdateNotificationStateForCharacteristic: CBCharacteristic,
        error: NSError?,
    ) {
        if (didUpdateNotificationStateForCharacteristic.UUID.isEqual(V2_NOTIFY_CHARACTERISTIC)) {
            if (error == null && didUpdateNotificationStateForCharacteristic.isNotifying) {
                notificationsReady.complete(Unit)
            } else {
                notificationsReady.completeExceptionally(
                    IllegalStateException("Could not enable band notifications"),
                )
            }
        }
    }

    @ObjCSignatureOverride
    override fun peripheral(
        peripheral: CBPeripheral,
        didUpdateValueForCharacteristic: CBCharacteristic,
        error: NSError?,
    ) {
        if (error != null) return
        val value = didUpdateValueForCharacteristic.value?.toByteArray() ?: return
        when {
            didUpdateValueForCharacteristic.UUID.isEqual(V2_NOTIFY_CHARACTERISTIC) ->
                notifications.trySend(value)
            didUpdateValueForCharacteristic.UUID.isEqual(BATTERY_LEVEL_CHARACTERISTIC) ->
                batteryReads.trySend(value)
        }
    }

    @ObjCSignatureOverride
    override fun peripheral(
        peripheral: CBPeripheral,
        didWriteValueForCharacteristic: CBCharacteristic,
        error: NSError?,
    ) {
        writeCallbacks.trySend(error == null)
    }

    private fun nameMatches(advertisedName: String, expected: DirectBleTarget): Boolean {
        val advertised = advertisedName.trim().lowercase()
        val suffix = expected.bluetoothAddress?.filter(Char::isLetterOrDigit)?.takeLast(MAC_SUFFIX_LENGTH)
        return matchesWearableName(advertised, expected.name) ||
            (suffix != null && advertised.endsWith(suffix.lowercase()))
    }

    private fun ByteArray.toNSData(): NSData = usePinned { pinned ->
        NSData.create(bytes = pinned.addressOf(0), length = size.convert())
    }

    private fun NSData.toByteArray(): ByteArray {
        val count = length.toInt()
        return if (count == 0) byteArrayOf() else bytes!!.reinterpret<ByteVar>().readBytes(count)
    }

}
