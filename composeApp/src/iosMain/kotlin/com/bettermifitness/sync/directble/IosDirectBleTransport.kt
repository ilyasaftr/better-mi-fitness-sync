package com.bettermifitness.sync.directble

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toNSTimeZone
import kotlin.time.Instant
import platform.CoreBluetooth.CBAdvertisementDataLocalNameKey
import platform.CoreBluetooth.CBAdvertisementDataServiceUUIDsKey
import platform.CoreBluetooth.CBCentralManager
import platform.CoreBluetooth.CBCentralManagerDelegateProtocol
import platform.CoreBluetooth.CBCentralManagerOptionRestoreIdentifierKey
import platform.CoreBluetooth.CBCentralManagerRestoredStatePeripheralsKey
import platform.CoreBluetooth.CBCentralManagerStatePoweredOff
import platform.CoreBluetooth.CBCentralManagerStatePoweredOn
import platform.CoreBluetooth.CBCentralManagerStateResetting
import platform.CoreBluetooth.CBCentralManagerStateUnauthorized
import platform.CoreBluetooth.CBCentralManagerStateUnsupported
import platform.CoreBluetooth.CBCharacteristic
import platform.CoreBluetooth.CBCharacteristicWriteWithoutResponse
import platform.CoreBluetooth.CBPeripheral
import platform.CoreBluetooth.CBPeripheralStateConnected
import platform.CoreBluetooth.CBPeripheralDelegateProtocol
import platform.CoreBluetooth.CBService
import platform.CoreBluetooth.CBUUID
import platform.Foundation.NSData
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSError
import platform.Foundation.NSNumber
import platform.Foundation.NSLocale
import platform.Foundation.NSUUID
import platform.Foundation.NSUserDefaults
import platform.Foundation.currentLocale
import platform.Foundation.preferredLanguages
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
private const val SCAN_LOG_INTERVAL = 25
private const val WRITE_TIMEOUT_MS = 5_000L
private const val BATTERY_READ_TIMEOUT_MS = 3_000L
private const val BATTERY_DISCOVERY_TIMEOUT_MS = 2_000L
private const val MIN_WRITE_CHUNK_BYTES = 20
private const val PERIPHERAL_IDENTIFIER_PREFERENCE_PREFIX = "direct_ble_peripheral."
private const val IOS_RESTORE_IDENTIFIER = "com.bettermifitness.sync.directble.central"
private const val IOS_HOLD_SESSION_KEY = "direct_ble_hold_session"
private const val IOS_APP_CAPABILITY = 0xFFFF_FFFFL
private const val SECONDS_PER_QUARTER_HOUR = 900
private const val SECONDS_BETWEEN_UNIX_AND_COCOA_EPOCH = 978_307_200.0

internal actual fun createPlatformDirectBleTransport(): DirectBleTransport =
    IosDirectBleTransportHolder.getOrCreate(restorationEnabled = false)

private object IosDirectBleTransportHolder {
    private var transport: IosDirectBleTransport? = null

    fun initialize(restorationEnabled: Boolean) {
        if (transport == null) transport = IosDirectBleTransport(restorationEnabled)
    }

    fun getOrCreate(restorationEnabled: Boolean): IosDirectBleTransport {
        initialize(restorationEnabled)
        return requireNotNull(transport)
    }
}

internal object IosDirectBleBackgroundController {
    fun initialize(restorationEnabled: Boolean) {
        IosDirectBleTransportHolder.initialize(restorationEnabled)
    }

    fun setAutoReconnectEnabled(enabled: Boolean) {
        IosDirectBleTransportHolder.getOrCreate(restorationEnabled = true)
            .setAutoReconnectEnabled(enabled)
    }

    fun setBackgroundEventHandler(handler: () -> Unit) {
        IosDirectBleTransportHolder.getOrCreate(restorationEnabled = true)
            .setBackgroundEventHandler(handler)
    }
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun platformMiWearClockInfo(instant: Instant): MiWearClockInfo {
    val dateSeconds = instant.toEpochMilliseconds().toDouble() / 1_000.0
    val date = NSDate(timeIntervalSinceReferenceDate = dateSeconds - SECONDS_BETWEEN_UNIX_AND_COCOA_EPOCH)
    val kotlinTimeZone = TimeZone.currentSystemDefault()
    val timeZone = kotlinTimeZone.toNSTimeZone()
    val daylightSavingSeconds = timeZone.daylightSavingTimeOffsetForDate(date).toInt()
    val standardOffsetSeconds = timeZone.secondsFromGMTForDate(date).toInt() - daylightSavingSeconds
    val hourFormat = NSDateFormatter.dateFormatFromTemplate("j", 0uL, NSLocale.currentLocale).orEmpty()
    return MiWearClockInfo(
        standardOffsetQuarterHours = standardOffsetSeconds / SECONDS_PER_QUARTER_HOUR,
        daylightSavingOffsetQuarterHours = daylightSavingSeconds / SECONDS_PER_QUARTER_HOUR,
        timeZoneId = kotlinTimeZone.id,
        is24Hour = 'a' !in hourFormat,
    )
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun platformMiWearDeviceProfile(): MiWearDeviceProfile = MiWearDeviceProfile(
    deviceTypeCode = 1,
    model = UIDevice.currentDevice.model.ifBlank { "iPhone" },
    phoneApiLevel = UIDevice.currentDevice.systemVersion.substringBefore('.').toFloatOrNull() ?: 0f,
    capabilityCode = IOS_APP_CAPABILITY,
    regionCode = (NSLocale.preferredLanguages.firstOrNull() as? String)
        ?.substringBefore('-')
        ?.take(2)
        ?.uppercase()
        ?: "EN",
)

private class IosDirectBleTransport(restorationEnabled: Boolean) : DirectBleTransport {
    private val delegate = IosCoreBluetoothDelegate(restorationEnabled)

    override fun diagnostics(): DirectBleDiagnostics = delegate.diagnostics()

    override fun updateDiagnosticStage(progress: DirectBleProgress) {
        delegate.updateDiagnosticStage(progress)
    }

    override fun updateDiagnosticStep(step: String) {
        delegate.updateDiagnosticStep(step)
    }

    override fun updateDiagnosticAuthResponse(type: Int?, subtype: Int?) {
        delegate.updateDiagnosticAuthResponse(type, subtype)
    }

    override fun setDiagnosticLogSink(sink: (String) -> Unit) {
        delegate.setDiagnosticLogSink(sink)
    }

    override fun setRealtimeStreaming(enabled: Boolean) {
        delegate.setRealtimeStreaming(enabled)
    }

    override suspend fun connect(
        target: DirectBleTarget,
        onProgress: (DirectBleProgress) -> Unit,
    ) = delegate.connect(target, onProgress)
    override suspend fun write(value: ByteArray) = delegate.write(value)
    override suspend fun receiveNotification(): ByteArray = delegate.receiveNotification()
    override suspend fun readBatteryLevel(): Int? = delegate.readBatteryLevel()
    override suspend fun disconnect() = delegate.disconnect()
    override suspend fun retainConnection() = delegate.retainConnection()

    fun setAutoReconnectEnabled(enabled: Boolean) = delegate.setAutoReconnectEnabled(enabled)
    fun setBackgroundEventHandler(handler: () -> Unit) = delegate.setBackgroundEventHandler(handler)
}

@OptIn(ExperimentalForeignApi::class)
private class IosCoreBluetoothDelegate(restorationEnabled: Boolean) : NSObject(),
    CBCentralManagerDelegateProtocol,
    CBPeripheralDelegateProtocol {
    private val central = CBCentralManager(
        delegate = this,
        queue = dispatch_get_main_queue(),
        options = if (restorationEnabled) {
            mapOf(CBCentralManagerOptionRestoreIdentifierKey to IOS_RESTORE_IDENTIFIER)
        } else {
            null
        },
    )
    private var notifications = Channel<ByteArray>(Channel.UNLIMITED)
    private var batteryReads = Channel<ByteArray>(Channel.BUFFERED)
    private var writeReady = Channel<Unit>(Channel.CONFLATED)
    private val writeMutex = Mutex()
    private val reconnectScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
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
    private var diagnosticStage = "idle"
    private var diagnosticAuthStep = "not_started"
    private var diagnosticAuthResponseType: Int? = null
    private var diagnosticAuthResponseSubtype: Int? = null
    private var retrievedConnectedCount = 0
    private var scanFoundCount = 0
    private var diagnosticCentralState = "unknown"
    private var diagnosticLogSink: (String) -> Unit = {}
    private var realtimeStreaming = false
    private var autoReconnectEnabled = false
    private var holdSession = false
    private var operationActive = false
    private var reconnectAttempt = 0
    private var reconnectJob: Job? = null
    private var backgroundEventHandler: () -> Unit = DirectAutoSyncLifecycle::onBluetoothEvent

    fun diagnostics(): DirectBleDiagnostics = DirectBleDiagnostics(
        stage = diagnosticStage,
        retrievedConnectedCount = retrievedConnectedCount,
        scanFoundCount = scanFoundCount,
        centralState = diagnosticCentralState,
        authStep = diagnosticAuthStep,
        authResponseType = diagnosticAuthResponseType,
        authResponseSubtype = diagnosticAuthResponseSubtype,
    )

    fun updateDiagnosticStage(progress: DirectBleProgress) {
        diagnosticStage = progress.name.lowercase()
    }

    fun updateDiagnosticStep(step: String) {
        diagnosticAuthStep = step
    }

    fun updateDiagnosticAuthResponse(type: Int?, subtype: Int?) {
        diagnosticAuthResponseType = type
        diagnosticAuthResponseSubtype = subtype
    }

    fun setDiagnosticLogSink(sink: (String) -> Unit) {
        diagnosticLogSink = sink
    }

    fun setRealtimeStreaming(enabled: Boolean) {
        realtimeStreaming = enabled
    }

    fun setBackgroundEventHandler(handler: () -> Unit) {
        backgroundEventHandler = handler
    }

    fun setAutoReconnectEnabled(enabled: Boolean) {
        autoReconnectEnabled = enabled
        if (enabled) {
            val wasHolding = holdSession ||
                NSUserDefaults.standardUserDefaults.boolForKey(IOS_HOLD_SESSION_KEY)
            holdSession = false
            NSUserDefaults.standardUserDefaults.setBool(false, forKey = IOS_HOLD_SESSION_KEY)
            if (wasHolding) disconnectNow()
            diagnosticLogSink(
                "ios direct background reconnect enabled=true strategy=opportunistic-reconnect " +
                    "hold-session=false restore-identifier=stable",
            )
        } else {
            holdSession = false
            NSUserDefaults.standardUserDefaults.setBool(false, forKey = IOS_HOLD_SESSION_KEY)
            reconnectJob?.cancel()
            reconnectJob = null
            disconnectNow()
            diagnosticLogSink("ios direct background reconnect enabled=false")
        }
    }

    suspend fun connect(target: DirectBleTarget, onProgress: (DirectBleProgress) -> Unit) {
        this.target = target
        operationActive = true
        diagnosticStage = "waiting_for_bluetooth"
        diagnosticAuthStep = "not_started"
        diagnosticAuthResponseType = null
        diagnosticAuthResponseSubtype = null
        retrievedConnectedCount = 0
        scanFoundCount = 0
        notifications.close()
        batteryReads.close()
        writeReady.close()
        notifications = Channel(Channel.UNLIMITED)
        batteryReads = Channel(Channel.BUFFERED)
        writeReady = Channel(Channel.CONFLATED)
        connected = CompletableDeferred()
        notificationsReady = CompletableDeferred()
        batteryReady = CompletableDeferred()
        withDirectBleTimeout(CONNECTION_TIMEOUT_MS) { poweredOn.await() }
        diagnosticCentralState = centralStateName(central)
        diagnosticLogSink("central state=$diagnosticCentralState")
        val selected = findPeripheral(target, onProgress)
        peripheral = selected
        selected.delegate = this
        diagnosticStage = "connecting"
        onProgress(DirectBleProgress.CONNECTING)
        diagnosticLogSink("connect requested")
        if (selected.state == CBPeripheralStateConnected) {
            diagnosticLogSink("connected peripheral reused=true")
            connected.complete(Unit)
        } else {
            central.connectPeripheral(selected, options = null)
            withDirectBleTimeout(CONNECTION_TIMEOUT_MS) { connected.await() }
        }
        if (!notificationsReady.isCompleted) {
            diagnosticStage = "discovering_services"
            diagnosticLogSink("service discovery requested services=FE95,180F")
            selected.discoverServices(listOf(FE95_SERVICE, BATTERY_SERVICE))
        }
        withDirectBleTimeout(CONNECTION_TIMEOUT_MS) { notificationsReady.await() }
        diagnosticStage = "notifications_ready"
    }

    private suspend fun findPeripheral(
        target: DirectBleTarget,
        onProgress: (DirectBleProgress) -> Unit,
    ): CBPeripheral {
        diagnosticStage = "retrieve_connected"
        onProgress(DirectBleProgress.SEARCHING)
        val connectedPeripherals = central.retrieveConnectedPeripheralsWithServices(listOf(FE95_SERVICE))
            .filterIsInstance<CBPeripheral>()
        retrievedConnectedCount = connectedPeripherals.size
        diagnosticLogSink("retrieved-connected service=FE95 count=$retrievedConnectedCount")
        preferredWearableCandidate(connectedPeripherals) { candidate ->
            nameMatches(candidate.name.orEmpty(), target)
        }?.let { connected ->
            diagnosticStage = "connected_peripheral_found"
            diagnosticLogSink("retrieved-connected candidate=matched")
            onProgress(DirectBleProgress.FOUND)
            return connected
        }

        knownPeripheral(target)?.let { known ->
            diagnosticStage = "known_peripheral_found"
            diagnosticLogSink("known peripheral identifier retrieved=true")
            onProgress(DirectBleProgress.FOUND)
            return known
        }

        preferredScanPeripheral = CompletableDeferred()
        firstScanPeripheral = CompletableDeferred()
        diagnosticStage = "scan"
        diagnosticLogSink("scan started service-filter=none")
        central.scanForPeripheralsWithServices(null, options = null)
        val selected = try {
            withTimeout(SCAN_TIMEOUT_MS) {
                withTimeoutOrNull(SCAN_NAME_PREFERENCE_MS) { preferredScanPeripheral.await() }
                    ?: firstScanPeripheral.await()
            }
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            diagnosticStage = "scan_not_found"
            throw DirectBleDeviceNotFoundException()
        } finally {
            central.stopScan()
        }
        diagnosticStage = "scan_candidate_found"
        onProgress(DirectBleProgress.FOUND)
        return selected
    }

    private fun knownPeripheral(target: DirectBleTarget): CBPeripheral? {
        val identifier = NSUserDefaults.standardUserDefaults.stringForKey(
            PERIPHERAL_IDENTIFIER_PREFERENCE_PREFIX + target.deviceId,
        ) ?: return null
        return central.retrievePeripheralsWithIdentifiers(listOf(NSUUID(identifier)))
            .filterIsInstance<CBPeripheral>()
            .firstOrNull()
    }

    suspend fun write(value: ByteArray) {
        val connectedPeripheral = peripheral ?: error("Bluetooth is not connected")
        val characteristic = writeCharacteristic ?: error("Band write channel is unavailable")
        val mtu = connectedPeripheral.maximumWriteValueLengthForType(CBCharacteristicWriteWithoutResponse).toInt()
        val chunkSize = mtu.coerceAtLeast(MIN_WRITE_CHUNK_BYTES)
        val chunks = (value.size + chunkSize - 1) / chunkSize
        if (!realtimeStreaming) {
            diagnosticLogSink(
                "gatt write uuid=${characteristic.UUID.UUIDString} bytes=${value.size} chunks=$chunks " +
                    "mode=without-response",
            )
        }
        writeMutex.withLock {
            var offset = 0
            while (offset < value.size) {
                while (!connectedPeripheral.canSendWriteWithoutResponse) {
                    withDirectBleTimeout(WRITE_TIMEOUT_MS) { writeReady.receive() }
                }
                val end = minOf(value.size, offset + chunkSize)
                connectedPeripheral.writeValue(
                    value.copyOfRange(offset, end).toNSData(),
                    forCharacteristic = characteristic,
                    type = CBCharacteristicWriteWithoutResponse,
                )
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
        disconnectNow()
    }

    suspend fun retainConnection() {
        operationActive = false
        holdSession = autoReconnectEnabled
        NSUserDefaults.standardUserDefaults.setBool(holdSession, forKey = IOS_HOLD_SESSION_KEY)
        if (holdSession) {
            diagnosticLogSink("ios direct connection held for background reconnect")
            peripheral
                ?.takeIf { it.state != CBPeripheralStateConnected }
                ?.let(::scheduleReconnect)
        } else {
            disconnectNow()
        }
    }

    private fun disconnectNow() {
        operationActive = false
        holdSession = false
        NSUserDefaults.standardUserDefaults.setBool(false, forKey = IOS_HOLD_SESSION_KEY)
        reconnectJob?.cancel()
        reconnectJob = null
        central.stopScan()
        peripheral?.let(central::cancelPeripheralConnection)
        peripheral = null
        writeCharacteristic = null
        notifyCharacteristic = null
        batteryCharacteristic = null
        notifications.close()
        batteryReads.close()
        writeReady.close()
    }

    override fun centralManagerDidUpdateState(central: CBCentralManager) {
        diagnosticCentralState = centralStateName(central)
        diagnosticLogSink("central state=$diagnosticCentralState")
        if (central.state == CBCentralManagerStatePoweredOn) {
            poweredOn.complete(Unit)
            peripheral?.let(::scheduleReconnect)
        }
    }

    @ObjCSignatureOverride
    override fun centralManager(
        central: CBCentralManager,
        willRestoreState: Map<Any?, *>,
    ) {
        val restoredPeripherals = willRestoreState[CBCentralManagerRestoredStatePeripheralsKey]
            ?.let { it as? List<*> }
            .orEmpty()
            .filterIsInstance<CBPeripheral>()
        diagnosticLogSink("ios central state restored peripherals=${restoredPeripherals.size}")
        restoredPeripherals.firstOrNull()?.let { restored ->
            peripheral = restored
            restored.delegate = this
            backgroundEventHandler()
        }
    }

    override fun centralManager(
        central: CBCentralManager,
        didDiscoverPeripheral: CBPeripheral,
        advertisementData: Map<Any?, *>,
        RSSI: NSNumber,
    ) {
        val expectedTarget = target ?: return
        scanFoundCount++
        if (scanFoundCount == 1 || scanFoundCount % SCAN_LOG_INTERVAL == 0) {
            diagnosticLogSink("scan result count=$scanFoundCount")
        }
        val advertisedName = advertisementData[CBAdvertisementDataLocalNameKey] as? String
        val name = advertisedName ?: didDiscoverPeripheral.name.orEmpty()
        val nameMatchesTarget = nameMatches(name, expectedTarget)
        if (!matchesWearableAdvertisement(name, expectedTarget, advertisesFe95(advertisementData))) return
        diagnosticLogSink("scan candidate matched result=$scanFoundCount name-match=$nameMatchesTarget")
        firstScanPeripheral.complete(didDiscoverPeripheral)
        if (nameMatchesTarget) preferredScanPeripheral.complete(didDiscoverPeripheral)
    }

    override fun centralManager(central: CBCentralManager, didConnectPeripheral: CBPeripheral) {
        diagnosticStage = "connected"
        diagnosticLogSink("connect callback success")
        peripheral = didConnectPeripheral
        reconnectAttempt = 0
        reconnectJob = null
        target?.let { selectedTarget ->
            NSUserDefaults.standardUserDefaults.setObject(
                didConnectPeripheral.identifier.UUIDString,
                forKey = PERIPHERAL_IDENTIFIER_PREFERENCE_PREFIX + selectedTarget.deviceId,
            )
        }
        if (operationActive) {
            connected.complete(Unit)
        } else {
            didConnectPeripheral.delegate = this
            diagnosticLogSink("background reconnect service discovery requested")
            didConnectPeripheral.discoverServices(listOf(FE95_SERVICE, BATTERY_SERVICE))
        }
    }

    override fun centralManager(
        central: CBCentralManager,
        didFailToConnectPeripheral: CBPeripheral,
        error: NSError?,
    ) {
        diagnosticStage = "connect_failed"
        diagnosticLogSink("connect callback failed code=${error?.code ?: "none"}")
        if (operationActive) {
            connected.completeExceptionally(IllegalStateException("Could not connect to the band"))
        } else {
            scheduleReconnect(didFailToConnectPeripheral)
        }
    }

    override fun centralManager(
        central: CBCentralManager,
        didDisconnectPeripheral: CBPeripheral,
        timestamp: Double,
        isReconnecting: Boolean,
        error: NSError?,
    ) {
        diagnosticLogSink("disconnect callback code=${error?.code ?: 0} reconnecting=$isReconnecting")
        if (didDisconnectPeripheral == peripheral) {
            writeCharacteristic = null
            notifyCharacteristic = null
            batteryCharacteristic = null
            notifications.close()
            batteryReads.close()
            writeReady.close()
        }
        if (!operationActive && autoReconnectEnabled && holdSession) {
            scheduleReconnect(didDisconnectPeripheral)
        }
    }

    override fun peripheral(peripheral: CBPeripheral, didDiscoverServices: NSError?) {
        if (didDiscoverServices != null) {
            diagnosticStage = "service_discovery_failed"
            diagnosticLogSink("service discovery failed code=${didDiscoverServices.code}")
            notificationsReady.completeExceptionally(IllegalStateException("Band services are unavailable"))
            return
        }
        val services = peripheral.services.orEmpty().filterIsInstance<CBService>()
        services.forEach { diagnosticLogSink("service discovered uuid=${it.UUID.UUIDString}") }
        val channelService = services.firstOrNull { it.UUID.isEqual(FE95_SERVICE) }
        if (channelService == null) {
            diagnosticStage = "channel_unavailable"
            notificationsReady.completeExceptionally(IllegalStateException("Band BLE channel is unavailable"))
            return
        }
        diagnosticStage = "discovering_characteristics"
        diagnosticLogSink(
            "characteristic discovery requested service=${channelService.UUID.UUIDString} " +
                "uuids=005E,005F",
        )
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
            diagnosticStage = "characteristic_discovery_failed"
            diagnosticLogSink("characteristic discovery failed code=${error.code}")
            notificationsReady.completeExceptionally(IllegalStateException("Band characteristics are unavailable"))
            return
        }
        val characteristics = didDiscoverCharacteristicsForService.characteristics.orEmpty()
            .filterIsInstance<CBCharacteristic>()
        characteristics.forEach { characteristic ->
            diagnosticLogSink(
                "characteristic discovered uuid=${characteristic.UUID.UUIDString} " +
                    "properties=${characteristic.properties}",
            )
        }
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
            diagnosticStage = "channel_unavailable"
            notificationsReady.completeExceptionally(IllegalStateException("Band BLE channel is unavailable"))
            return
        }
        notifyCharacteristic = notify
        writeCharacteristic = write
        diagnosticStage = "enabling_notifications"
        diagnosticLogSink("notification enable requested uuid=${notify.UUID.UUIDString}")
        peripheral.setNotifyValue(true, forCharacteristic = notify)
    }

    @ObjCSignatureOverride
    override fun peripheral(
        peripheral: CBPeripheral,
        didUpdateNotificationStateForCharacteristic: CBCharacteristic,
        error: NSError?,
    ) {
        if (didUpdateNotificationStateForCharacteristic.UUID.isEqual(V2_NOTIFY_CHARACTERISTIC)) {
            diagnosticLogSink(
                "notification state uuid=${didUpdateNotificationStateForCharacteristic.UUID.UUIDString} " +
                    "enabled=${didUpdateNotificationStateForCharacteristic.isNotifying} " +
                    "code=${error?.code ?: 0}",
            )
            if (error == null && didUpdateNotificationStateForCharacteristic.isNotifying) {
                diagnosticStage = "notifications_ready"
                notificationsReady.complete(Unit)
                if (!operationActive && autoReconnectEnabled) {
                    diagnosticLogSink("background reconnect ready; activity sync requested")
                    backgroundEventHandler()
                }
            } else {
                diagnosticStage = "notification_setup_failed"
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
        if (error != null) {
            diagnosticLogSink(
                "characteristic update failed uuid=${didUpdateValueForCharacteristic.UUID.UUIDString} " +
                    "code=${error.code}",
            )
            return
        }
        val value = didUpdateValueForCharacteristic.value?.toByteArray() ?: return
        when {
            didUpdateValueForCharacteristic.UUID.isEqual(V2_NOTIFY_CHARACTERISTIC) -> {
            if (!realtimeStreaming) {
                diagnosticLogSink(
                    "notification received uuid=${didUpdateValueForCharacteristic.UUID.UUIDString} " +
                        "bytes=${value.size}",
                )
            }
                if (operationActive) {
                    notifications.trySend(value)
                }
            }
            didUpdateValueForCharacteristic.UUID.isEqual(BATTERY_LEVEL_CHARACTERISTIC) -> {
                diagnosticLogSink(
                    "battery notification uuid=${didUpdateValueForCharacteristic.UUID.UUIDString} bytes=${value.size}",
                )
                if (operationActive) batteryReads.trySend(value)
            }
        }
    }

    override fun peripheralIsReadyToSendWriteWithoutResponse(peripheral: CBPeripheral) {
        if (peripheral == this.peripheral) {
            if (!realtimeStreaming) diagnosticLogSink("write ready without response")
            writeReady.trySend(Unit)
        }
    }

    private fun nameMatches(advertisedName: String, expected: DirectBleTarget): Boolean {
        return matchesWearableIdentity(advertisedName, expected)
    }

    private fun advertisesFe95(advertisementData: Map<Any?, *>): Boolean {
        val serviceUuids = advertisementData[CBAdvertisementDataServiceUUIDsKey] as? List<*>
        return serviceUuids?.filterIsInstance<CBUUID>()?.any { it.isEqual(FE95_SERVICE) } == true
    }

    private fun centralStateName(central: CBCentralManager): String = when (central.state) {
        CBCentralManagerStatePoweredOn -> "poweredOn"
        CBCentralManagerStatePoweredOff -> "poweredOff"
        CBCentralManagerStateUnauthorized -> "unauthorized"
        CBCentralManagerStateUnsupported -> "unsupported"
        CBCentralManagerStateResetting -> "resetting"
        else -> "unknown"
    }

    private fun scheduleReconnect(disconnectedPeripheral: CBPeripheral) {
        if (!autoReconnectEnabled || !holdSession || reconnectJob?.isActive == true) return
        val delayMillis = (1_000L shl reconnectAttempt.coerceAtMost(5)).coerceAtMost(60_000L)
        reconnectAttempt++
        diagnosticLogSink("background reconnect scheduled attempt=$reconnectAttempt delay-ms=$delayMillis")
        reconnectJob = reconnectScope.launch {
            delay(delayMillis)
            if (autoReconnectEnabled && holdSession && !operationActive) {
                central.connectPeripheral(disconnectedPeripheral, options = null)
            }
        }
    }

    private fun ByteArray.toNSData(): NSData = usePinned { pinned ->
        NSData.create(bytes = pinned.addressOf(0), length = size.convert())
    }

    private fun NSData.toByteArray(): ByteArray {
        val count = length.toInt()
        return if (count == 0) byteArrayOf() else bytes!!.reinterpret<ByteVar>().readBytes(count)
    }

}
