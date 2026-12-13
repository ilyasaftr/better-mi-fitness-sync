package com.bettermifitness.sync.directble

import dev.whyoleg.cryptography.random.CryptographyRandom
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Instant

internal data class MiWearFrame(
    val type: Int,
    val sequence: Int,
    val body: ByteArray,
)

internal object MiWearFrameCodec {
    const val TYPE_NACK = 0
    const val TYPE_ACK = 1
    const val TYPE_SESSION_CONFIG = 2
    const val TYPE_DATA = 3
    const val CHANNEL_PROTOBUF = 1
    const val OPCODE_PLAIN = 1
    const val OPCODE_ENCRYPTED = 2
    const val SESSION_CONFIG_RESPONSE_OPCODE = 2
    const val TX_WINDOW = 32
    private const val HEADER_BYTES = 8
    private const val MAX_BODY_BYTES = 0xfc00
    private val SESSION_CONFIG_BODY = byteArrayOf(
        0x01, 0x01, 0x03, 0x00, 0x01, 0x00, 0x00, 0x02, 0x02, 0x00, 0x00,
        0xfc.toByte(), 0x03, 0x02, 0x00, 0x20, 0x00, 0x04, 0x02, 0x00, 0x10, 0x27,
    )

    fun sessionConfig(): ByteArray = encode(MiWearFrame(TYPE_SESSION_CONFIG, 0, SESSION_CONFIG_BODY))

    fun acknowledgement(sequence: Int): ByteArray = encode(MiWearFrame(TYPE_ACK, sequence, byteArrayOf()))

    fun resendSequences(next: Int, expected: Int): List<Int> {
        val pending = (next - expected) and 0xff
        if (pending !in 1..TX_WINDOW) return emptyList()
        return (0 until pending).map { (expected + it) and 0xff }
    }

    fun isSessionConfigResponse(frame: MiWearFrame): Boolean =
        frame.type == TYPE_SESSION_CONFIG &&
            frame.body.firstOrNull()?.toInt()?.and(0xff) == SESSION_CONFIG_RESPONSE_OPCODE

    fun data(sequence: Int, channel: Int, opcode: Int, payload: ByteArray): ByteArray =
        encode(MiWearFrame(TYPE_DATA, sequence, byteArrayOf(channel.toByte(), opcode.toByte()) + payload))

    fun encode(frame: MiWearFrame): ByteArray {
        require(frame.type in TYPE_NACK..TYPE_DATA)
        require(frame.sequence in 0..255)
        require(frame.body.size <= MAX_BODY_BYTES)
        val output = ByteArray(HEADER_BYTES + frame.body.size)
        output[0] = 0xa5.toByte()
        output[1] = 0xa5.toByte()
        output[2] = frame.type.toByte()
        output[3] = frame.sequence.toByte()
        output[4] = frame.body.size.toByte()
        output[5] = (frame.body.size ushr 8).toByte()
        frame.body.copyInto(output, destinationOffset = HEADER_BYTES)
        val crc = crc16Arc(frame.body)
        output[6] = crc.toByte()
        output[7] = (crc ushr 8).toByte()
        return output
    }

    fun decode(bytes: ByteArray): MiWearFrame? {
        if (bytes.size < HEADER_BYTES || bytes[0] != 0xa5.toByte() || bytes[1] != 0xa5.toByte()) {
            return null
        }
        val bodyLength = (bytes[4].toInt() and 0xff) or ((bytes[5].toInt() and 0xff) shl 8)
        if (bodyLength > MAX_BODY_BYTES || bytes.size != HEADER_BYTES + bodyLength) return null
        val body = bytes.copyOfRange(HEADER_BYTES, bytes.size)
        val expectedCrc = (bytes[6].toInt() and 0xff) or ((bytes[7].toInt() and 0xff) shl 8)
        if (crc16Arc(body) != expectedCrc || bytes[2].toInt() !in TYPE_NACK..TYPE_DATA) return null
        return MiWearFrame(
            type = bytes[2].toInt() and 0xff,
            sequence = bytes[3].toInt() and 0xff,
            body = body,
        )
    }

    fun crc16Arc(bytes: ByteArray): Int {
        var crc = 0
        bytes.forEach { byte ->
            crc = crc xor (byte.toInt() and 0xff)
            repeat(8) {
                crc = if ((crc and 1) != 0) {
                    (crc ushr 1) xor CRC16_ARC_POLYNOMIAL
                } else {
                    crc ushr 1
                }
            }
        }
        return crc and 0xffff
    }

    private const val CRC16_ARC_POLYNOMIAL = 0xa001
}

internal class MiWearFrameDecoder {
    private var pending = ByteArray(0)

    fun reset() {
        pending.fill(0)
        pending = ByteArray(0)
    }

    fun append(chunk: ByteArray): List<MiWearFrame> {
        pending += chunk
        val frames = mutableListOf<MiWearFrame>()
        while (pending.size >= 2) {
            val magicIndex = findMagic(pending)
            if (magicIndex < 0) {
                pending = if (pending.lastOrNull() == 0xa5.toByte()) byteArrayOf(0xa5.toByte()) else byteArrayOf()
                break
            }
            if (magicIndex > 0) pending = pending.copyOfRange(magicIndex, pending.size)
            if (pending.size < 8) break
            val bodyLength = (pending[4].toInt() and 0xff) or ((pending[5].toInt() and 0xff) shl 8)
            if (bodyLength > MAX_FRAME_BODY_BYTES) {
                pending = pending.copyOfRange(1, pending.size)
                continue
            }
            val frameLength = 8 + bodyLength
            if (pending.size < frameLength) break
            val candidate = pending.copyOfRange(0, frameLength)
            val frame = MiWearFrameCodec.decode(candidate)
            if (frame == null) {
                pending = pending.copyOfRange(1, pending.size)
            } else {
                pending = pending.copyOfRange(frameLength, pending.size)
                frames += frame
            }
        }
        return frames
    }

    private fun findMagic(bytes: ByteArray): Int {
        for (index in 0 until bytes.size - 1) {
            if (bytes[index] == 0xa5.toByte() && bytes[index + 1] == 0xa5.toByte()) return index
        }
        return -1
    }

    private companion object {
        const val MAX_FRAME_BODY_BYTES = 0xfc00
    }
}

internal class MiWearSequenceCounter(initialSequence: Int = 0) {
    private var nextSequence = initialSequence.also { require(it in 0..0xff) }

    fun next(): Int {
        val result = nextSequence
        nextSequence = (nextSequence + 1) and 0xff
        return result
    }

    fun peek(): Int = nextSequence
}

internal data class MiWearDeviceProfile(
    val deviceTypeCode: Int,
    val model: String,
    val phoneApiLevel: Float,
    val capabilityCode: Long,
    val regionCode: String,
)

internal data class MiWearClockInfo(
    val standardOffsetQuarterHours: Int,
    val daylightSavingOffsetQuarterHours: Int,
    val timeZoneId: String,
    val is24Hour: Boolean,
)

internal data class DirectBleDiagnostics(
    val stage: String,
    val retrievedConnectedCount: Int,
    val scanFoundCount: Int,
    val centralState: String,
    val authStep: String = "not_started",
    val authResponseType: Int? = null,
    val authResponseSubtype: Int? = null,
)

internal enum class DirectBleFailureKind {
    NOT_FOUND,
    TIMEOUT,
    AUTHENTICATION,
    CONNECTION,
}

internal sealed class DirectBleException(
    val kind: DirectBleFailureKind,
    diagnostics: DirectBleDiagnostics? = null,
    cause: Throwable? = null,
) : Exception(cause) {
    var diagnostics: DirectBleDiagnostics? = diagnostics
        private set

    fun attachDiagnosticsIfMissing(value: DirectBleDiagnostics?) {
        if (diagnostics == null) diagnostics = value
    }
}

internal class DirectBleDeviceNotFoundException : DirectBleException(DirectBleFailureKind.NOT_FOUND)

internal class DirectBleTimeoutException : DirectBleException(DirectBleFailureKind.TIMEOUT)

internal class DirectBleAuthenticationException : DirectBleException(DirectBleFailureKind.AUTHENTICATION)

internal class DirectBleTransportException(
    diagnostics: DirectBleDiagnostics?,
    cause: Throwable,
) : DirectBleException(DirectBleFailureKind.CONNECTION, diagnostics, cause)

internal suspend fun <T> withDirectBleTimeout(
    timeoutMillis: Long,
    block: suspend () -> T,
): T = try {
    withTimeout(timeoutMillis) { block() }
} catch (_: TimeoutCancellationException) {
    throw DirectBleTimeoutException()
}

internal enum class DirectBleProgress {
    SEARCHING,
    FOUND,
    CONNECTING,
    AUTHENTICATING,
    READING_BATTERY,
}

internal interface DirectBleTransport {
    fun diagnostics(): DirectBleDiagnostics? = null
    fun updateDiagnosticStage(progress: DirectBleProgress) = Unit
    fun updateDiagnosticStep(step: String) = Unit
    fun updateDiagnosticAuthResponse(type: Int?, subtype: Int?) = Unit
    suspend fun connect(target: DirectBleTarget, onProgress: (DirectBleProgress) -> Unit)
    suspend fun write(value: ByteArray)
    suspend fun receiveNotification(): ByteArray
    suspend fun readBatteryLevel(): Int?
    suspend fun disconnect()
}

internal class DirectBleTarget(
    val deviceId: String,
    val name: String,
    val model: String,
    val bluetoothAddress: String?,
    val region: String,
) {
    override fun toString(): String = "DirectBleTarget(name=$name, model=$model)"
}

internal fun matchesWearableName(advertisedName: String, expectedName: String): Boolean {
    val advertised = advertisedName.normalizedWearableName()
    val expected = expectedName.normalizedWearableName()
    return expected.length >= MIN_MATCHING_NAME_LENGTH &&
        (advertised == expected || advertised.startsWith(expected))
}

internal fun matchesWearableIdentity(advertisedName: String, target: DirectBleTarget): Boolean {
    if (matchesWearableName(advertisedName, target.name)) return true
    val addressSuffix = target.bluetoothAddress
        ?.filter(Char::isLetterOrDigit)
        ?.takeLast(MAC_SUFFIX_LENGTH)
        ?.lowercase()
    return addressSuffix != null && advertisedName.trim().lowercase().endsWith(addressSuffix)
}

internal fun matchesWearableAdvertisement(
    advertisedName: String,
    target: DirectBleTarget,
    advertisesMiWearService: Boolean,
): Boolean = advertisesMiWearService || matchesWearableIdentity(advertisedName, target)

internal fun <T> preferredWearableCandidate(
    candidates: List<T>,
    nameMatchesExpected: (T) -> Boolean,
): T? = candidates.firstOrNull(nameMatchesExpected) ?: candidates.firstOrNull()

private fun String.normalizedWearableName(): String =
    lowercase()
        .replace(Regex("^(xiaomi|mi)\\s*"), "")
        .filter(Char::isLetterOrDigit)

internal expect fun createPlatformDirectBleTransport(): DirectBleTransport
internal expect fun platformMiWearDeviceProfile(): MiWearDeviceProfile
internal expect fun platformMiWearClockInfo(instant: Instant): MiWearClockInfo

private class MiWearSessionRestartSignal : Exception()

internal class MiWearV2Connection(
    private val transport: DirectBleTransport,
    private val profile: MiWearDeviceProfile,
    private val onProgress: (DirectBleProgress) -> Unit,
) {
    private val frameDecoder = MiWearFrameDecoder()
    private val pendingFrames = ArrayDeque<MiWearFrame>()
    private val sequenceCounter = MiWearSequenceCounter()
    private val unacknowledgedFrames = linkedMapOf<Int, ByteArray>()
    private var sessionKeys: MiWearSessionKeys? = null
    private var authenticated = false

    suspend fun authenticate(authKey: ByteArray): MiWearSessionKeys {
        transport.connect(currentTarget ?: error("Missing BLE target"), onProgress)
        return authenticateCurrentSession(authKey, sessionConfigReceived = false)
    }

    private suspend fun authenticateCurrentSession(
        authKey: ByteArray,
        sessionConfigReceived: Boolean,
    ): MiWearSessionKeys {
        transport.updateDiagnosticStage(DirectBleProgress.AUTHENTICATING)
        transport.updateDiagnosticStep(if (sessionConfigReceived) "session-restart-auth" else "session-config")
        onProgress(DirectBleProgress.AUTHENTICATING)
        var derivedKeys: MiWearSessionKeys? = null
        var phoneNonce: ByteArray? = null
        var watchNonce: MiWearWatchNonce? = null
        var encryptedNonces: ByteArray? = null
        var deviceInfo: ByteArray? = null
        var ccmNonce: ByteArray? = null
        var encryptedDeviceInfo: ByteArray? = null
        try {
            if (!sessionConfigReceived) {
                transport.updateDiagnosticStep("session-config-sent")
                transport.updateDiagnosticAuthResponse(null, null)
                transport.write(MiWearFrameCodec.sessionConfig())
                transport.updateDiagnosticStep("session-config-wait")
                val sessionConfigResponse = nextFrame(
                    timeoutMillis = SESSION_TIMEOUT_MS,
                    predicate = MiWearFrameCodec::isSessionConfigResponse,
                )
                if (sessionConfigResponse == null) {
                    failAuthenticationTimeout("session-config-timeout")
                }
                transport.updateDiagnosticStep("session-config-accepted")
            }

            var keys: MiWearSessionKeys? = null
            var nonceAttempts = 0
            while (keys == null) {
                val phoneNonceBytes = CryptographyRandom.Default.nextBytes(AUTH_NONCE_BYTES)
                phoneNonce = phoneNonceBytes
                transport.updateDiagnosticStep("nonce-sent")
                transport.updateDiagnosticAuthResponse(null, null)
                sendPlainCommand(MiWearProto.phoneNonceCommand(phoneNonceBytes))

                transport.updateDiagnosticStep("watch-nonce-wait")
                val nonceResponse = nextCommand(timeoutMillis = AUTH_TIMEOUT_MS) { command ->
                    command.type == AUTH_COMMAND_TYPE
                }
                if (nonceResponse == null) {
                    failAuthenticationTimeout("watch-nonce-timeout")
                }
                if (nonceResponse.subtype == AUTH_PAIRING_SUBTYPE) {
                    clearWatchNonce(nonceResponse)
                    failAuthentication("pairing-confirmation-required")
                }
                if (nonceResponse.subtype != AUTH_NONCE_SUBTYPE) {
                    clearWatchNonce(nonceResponse)
                    failAuthentication("watch-nonce-rejected")
                }
                val receivedWatchNonce = nonceResponse.watchNonce
                if (receivedWatchNonce == null) {
                    failAuthentication("watch-nonce-response-invalid")
                }
                transport.updateDiagnosticStep("watch-nonce-received")
                watchNonce = receivedWatchNonce

                val candidateKeys = MiWearCrypto.deriveSessionKeys(
                    authKey,
                    phoneNonceBytes,
                    receivedWatchNonce.nonce,
                )
                val validProof = MiWearCrypto.verifyWatchProof(
                    decryptionKey = candidateKeys.decryptionKey,
                    watchNonce = receivedWatchNonce.nonce,
                    phoneNonce = phoneNonceBytes,
                    receivedHmac = receivedWatchNonce.hmac,
                )
                if (validProof) {
                    transport.updateDiagnosticStep("nonce-verified")
                    keys = candidateKeys
                } else {
                    candidateKeys.clear()
                    nonceAttempts++
                    if (nonceAttempts >= MAX_AUTH_NONCE_ATTEMPTS) {
                        failAuthentication("nonce-proof-mismatch")
                    }
                    transport.updateDiagnosticStep("nonce-proof-mismatch")
                    phoneNonceBytes.fill(0)
                    receivedWatchNonce.nonce.fill(0)
                    receivedWatchNonce.hmac.fill(0)
                    phoneNonce = null
                    watchNonce = null
                }
            }

            val session = keys
            derivedKeys = session
            sessionKeys = session
            val confirmedPhoneNonce = phoneNonce ?: error("Phone nonce is unavailable")
            val confirmedWatchNonce = watchNonce ?: error("Watch nonce is unavailable")
            val encryptedNonceProof = MiWearCrypto.hmacSha256(
                session.encryptionKey,
                confirmedPhoneNonce + confirmedWatchNonce.nonce,
            )
            encryptedNonces = encryptedNonceProof
            val deviceInfoBytes = MiWearProto.deviceInfo(profile)
            deviceInfo = deviceInfoBytes
            val ccmNonceBytes = session.encryptionNonce + ByteArray(CCM_NONCE_SUFFIX_BYTES)
            ccmNonce = ccmNonceBytes
            val encryptedDeviceInfoBytes = MiWearCrypto.encryptCcm(
                key = session.encryptionKey,
                nonce = ccmNonceBytes,
                plaintext = deviceInfoBytes,
            )
            encryptedDeviceInfo = encryptedDeviceInfoBytes
            transport.updateDiagnosticStep("auth-step3-sent")
            transport.updateDiagnosticAuthResponse(null, null)
            sendPlainCommand(
                MiWearProto.authStep3Command(encryptedNonceProof, encryptedDeviceInfoBytes),
            )
            transport.updateDiagnosticStep("auth-confirmation-wait")
            val confirmation = nextCommand(timeoutMillis = AUTH_TIMEOUT_MS) { command ->
                command.type == AUTH_COMMAND_TYPE && command.subtype != AUTH_NONCE_SUBTYPE
            }
            if (confirmation == null) {
                session.clear()
                failAuthenticationTimeout("auth-confirmation-timeout")
            }
            if (confirmation.subtype == AUTH_PAIRING_SUBTYPE) {
                clearWatchNonce(confirmation)
                session.clear()
                failAuthentication("pairing-confirmation-required")
            }
            if (confirmation.subtype != AUTH_STEP3_SUBTYPE) {
                clearWatchNonce(confirmation)
                session.clear()
                failAuthentication("auth-confirmation-rejected")
            }
            authenticated = true
            transport.updateDiagnosticStep("post-auth-init")
            sendPostAuthInitialization(session)
            return session
        } catch (error: Throwable) {
            derivedKeys?.clear()
            sessionKeys = null
            authenticated = false
            throw error
        } finally {
            phoneNonce?.fill(0)
            watchNonce?.let {
                it.nonce.fill(0)
                it.hmac.fill(0)
            }
            encryptedNonces?.fill(0)
            deviceInfo?.fill(0)
            ccmNonce?.fill(0)
            encryptedDeviceInfo?.fill(0)
        }
    }

    private fun failAuthentication(step: String): Nothing {
        transport.updateDiagnosticStep(step)
        throw DirectBleAuthenticationException()
    }

    private fun failAuthenticationTimeout(step: String): Nothing {
        transport.updateDiagnosticStep(step)
        throw DirectBleTimeoutException()
    }

    private fun clearWatchNonce(command: MiWearCommand) {
        command.watchNonce?.let {
            it.nonce.fill(0)
            it.hmac.fill(0)
        }
    }

    private suspend fun sendPostAuthInitialization(keys: MiWearSessionKeys) {
        listOf(
            MiWearProto.clockCommand(),
            MiWearProto.systemGet(DEVICE_INFO_SUBTYPE),
            MiWearProto.systemGet(DEVICE_STATE_SUBTYPE),
            MiWearProto.batteryRequest(),
        ).forEach { command -> sendEncryptedCommand(keys, command) }
    }

    suspend fun readBattery(keys: MiWearSessionKeys, authKey: ByteArray): Int {
        transport.updateDiagnosticStage(DirectBleProgress.READING_BATTERY)
        onProgress(DirectBleProgress.READING_BATTERY)
        var activeKeys = keys
        var sessionRestarts = 0
        while (true) {
            try {
                transport.updateDiagnosticStep("battery_response")
                nextBatteryResponse()?.let { return it }

                val standardLevel = try {
                    transport.readBatteryLevel()
                } catch (error: kotlinx.coroutines.CancellationException) {
                    throw error
                } catch (_: Exception) {
                    null
                }
                standardLevel?.takeIf { it in 0..100 }?.let { return it }

                transport.updateDiagnosticStep("battery_request_retry")
                sendEncryptedCommand(activeKeys, MiWearProto.batteryRequest())
                return nextBatteryResponse() ?: throw DirectBleTimeoutException()
            } catch (_: MiWearSessionRestartSignal) {
                if (sessionRestarts >= MAX_SESSION_RESTARTS) {
                    transport.updateDiagnosticStep("session_restart_limit")
                    throw DirectBleTimeoutException()
                }
                sessionRestarts++
                activeKeys = restartSession(authKey)
            }
        }
    }

    private suspend fun nextBatteryResponse(): Int? =
        nextCommand(timeoutMillis = BATTERY_TIMEOUT_MS) { command ->
            command.type == SYSTEM_COMMAND_TYPE && command.subtype == BATTERY_SUBTYPE
        }?.batteryPercent

    private suspend fun restartSession(authKey: ByteArray): MiWearSessionKeys {
        transport.updateDiagnosticStep("session_restart")
        sessionKeys?.clear()
        sessionKeys = null
        authenticated = false
        pendingFrames.clear()
        frameDecoder.reset()
        clearUnacknowledgedFrames()
        return authenticateCurrentSession(authKey, sessionConfigReceived = true)
    }

    fun clearSessionKeys() {
        sessionKeys?.clear()
        sessionKeys = null
        authenticated = false
        clearUnacknowledgedFrames()
    }

    private fun clearUnacknowledgedFrames() {
        unacknowledgedFrames.values.forEach { it.fill(0) }
        unacknowledgedFrames.clear()
    }

    private suspend fun sendPlainCommand(command: ByteArray) {
        val sequence = nextSequence()
        val frame = MiWearFrameCodec.data(
            sequence = sequence,
            channel = MiWearFrameCodec.CHANNEL_PROTOBUF,
            opcode = MiWearFrameCodec.OPCODE_PLAIN,
            payload = command,
        )
        try {
            rememberUnacknowledgedFrame(sequence, frame)
            transport.write(frame)
        } finally {
            command.fill(0)
            frame.fill(0)
        }
    }

    private suspend fun sendEncryptedCommand(keys: MiWearSessionKeys, command: ByteArray) {
        val encrypted = MiWearCrypto.encryptCtr(keys.encryptionKey, command)
        val sequence = nextSequence()
        val frame = MiWearFrameCodec.data(
            sequence = sequence,
            channel = MiWearFrameCodec.CHANNEL_PROTOBUF,
            opcode = MiWearFrameCodec.OPCODE_ENCRYPTED,
            payload = encrypted,
        )
        try {
            rememberUnacknowledgedFrame(sequence, frame)
            transport.write(frame)
        } finally {
            command.fill(0)
            encrypted.fill(0)
            frame.fill(0)
        }
    }

    private fun rememberUnacknowledgedFrame(sequence: Int, frame: ByteArray) {
        unacknowledgedFrames.put(sequence, frame.copyOf())?.fill(0)
        while (unacknowledgedFrames.size > MiWearFrameCodec.TX_WINDOW) {
            val oldestSequence = unacknowledgedFrames.keys.first()
            unacknowledgedFrames.remove(oldestSequence)?.fill(0)
        }
    }

    private fun acknowledgeFramesThrough(sequence: Int) {
        val queuedSequences = unacknowledgedFrames.keys.toList()
        val acknowledgedIndex = queuedSequences.indexOf(sequence)
        if (acknowledgedIndex < 0) return
        queuedSequences.take(acknowledgedIndex + 1).forEach { ackedSequence ->
            unacknowledgedFrames.remove(ackedSequence)?.fill(0)
        }
    }

    private suspend fun resendFramesFrom(expectedSequence: Int) {
        MiWearFrameCodec.resendSequences(sequenceCounter.peek(), expectedSequence).forEach { sequence ->
            unacknowledgedFrames[sequence]?.let { transport.write(it) }
        }
    }

    private suspend fun nextCommand(
        timeoutMillis: Long,
        predicate: (MiWearCommand) -> Boolean,
    ): MiWearCommand? {
        val deadline = currentTimeMillis() + timeoutMillis
        while (currentTimeMillis() < deadline) {
            val frame = nextFrame(timeoutMillis = (deadline - currentTimeMillis()).coerceAtLeast(1)) {
                true
            } ?: return null
            if (MiWearFrameCodec.isSessionConfigResponse(frame)) {
                if (authenticated) throw MiWearSessionRestartSignal()
                continue
            }
            if (frame.type != MiWearFrameCodec.TYPE_DATA || frame.body.size < DATA_PREFIX_BYTES) continue
            val channel = frame.body[0].toInt() and 0xff
            val opcode = frame.body[1].toInt() and 0xff
            if (channel != MiWearFrameCodec.CHANNEL_PROTOBUF) continue
            val payload = frame.body.copyOfRange(DATA_PREFIX_BYTES, frame.body.size)
            val plain = when (opcode) {
                MiWearFrameCodec.OPCODE_PLAIN -> payload
                MiWearFrameCodec.OPCODE_ENCRYPTED -> {
                    val keys = sessionKeys ?: continue
                    MiWearCrypto.decryptCtr(keys.decryptionKey, payload)
                }
                else -> {
                    payload.fill(0)
                    continue
                }
            }
            val command = try {
                MiWearProto.parseCommand(plain)
            } finally {
                if (plain !== payload) plain.fill(0)
                payload.fill(0)
            } ?: continue
            if (command.type == AUTH_COMMAND_TYPE) {
                transport.updateDiagnosticAuthResponse(command.type, command.subtype)
            }
            if (predicate(command)) return command
            command.watchNonce?.let {
                it.nonce.fill(0)
                it.hmac.fill(0)
            }
        }
        return null
    }

    private suspend fun nextFrame(
        timeoutMillis: Long,
        predicate: (MiWearFrame) -> Boolean,
    ): MiWearFrame? {
        val deadline = currentTimeMillis() + timeoutMillis
        while (currentTimeMillis() < deadline) {
            while (pendingFrames.isNotEmpty()) {
                val frame = pendingFrames.removeFirst()
                if (predicate(frame)) return frame
            }
            val remaining = (deadline - currentTimeMillis()).coerceAtLeast(1)
            val notification = withTimeoutOrNull(remaining) { transport.receiveNotification() } ?: return null
            val decoded = frameDecoder.append(notification)
            decoded.forEach { frame ->
                when (frame.type) {
                    MiWearFrameCodec.TYPE_DATA -> transport.write(
                        MiWearFrameCodec.acknowledgement(frame.sequence),
                    )
                    MiWearFrameCodec.TYPE_ACK -> acknowledgeFramesThrough(frame.sequence)
                    MiWearFrameCodec.TYPE_NACK -> resendFramesFrom(frame.sequence)
                }
            }
            pendingFrames.addAll(decoded)
        }
        return null
    }

    private fun nextSequence(): Int = sequenceCounter.next()

    private var currentTarget: DirectBleTarget? = null

    fun setTarget(target: DirectBleTarget) {
        currentTarget = target
    }

    private fun currentTimeMillis(): Long = kotlin.time.Clock.System.now().toEpochMilliseconds()

    private companion object {
        const val AUTH_COMMAND_TYPE = 1
        const val AUTH_NONCE_SUBTYPE = 26
        const val AUTH_STEP3_SUBTYPE = 27
        const val AUTH_PAIRING_SUBTYPE = 16
        const val SYSTEM_COMMAND_TYPE = 2
        const val BATTERY_SUBTYPE = 1
        const val DEVICE_INFO_SUBTYPE = 2
        const val DEVICE_STATE_SUBTYPE = 78
        const val AUTH_NONCE_BYTES = 16
        const val CCM_NONCE_SUFFIX_BYTES = 8
        const val DATA_PREFIX_BYTES = 2
        const val SESSION_TIMEOUT_MS = 8_000L
        const val AUTH_TIMEOUT_MS = 15_000L
        const val BATTERY_TIMEOUT_MS = 4_000L
        const val MAX_AUTH_NONCE_ATTEMPTS = 3
        const val MAX_SESSION_RESTARTS = 3
    }
}

internal class DirectBleConnector(
    private val transportFactory: () -> DirectBleTransport = ::createPlatformDirectBleTransport,
    private val profile: MiWearDeviceProfile = platformMiWearDeviceProfile(),
) {
    suspend fun connectAndReadBattery(
        target: DirectBleTarget,
        authKey: ByteArray,
        onProgress: (DirectBleProgress) -> Unit,
    ): Int {
        var transport: DirectBleTransport? = null
        var connection: MiWearV2Connection? = null
        var keys: MiWearSessionKeys? = null
        return try {
            val createdTransport = transportFactory()
            transport = createdTransport
            val createdConnection = MiWearV2Connection(createdTransport, profile, onProgress).apply {
                setTarget(target)
            }
            connection = createdConnection
            val authenticatedKeys = createdConnection.authenticate(authKey)
            keys = authenticatedKeys
            createdConnection.readBattery(authenticatedKeys, authKey)
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: DirectBleException) {
            error.attachDiagnosticsIfMissing(transport?.diagnostics())
            throw error
        } catch (error: Exception) {
            throw DirectBleTransportException(transport?.diagnostics(), error)
        } finally {
            connection?.clearSessionKeys()
            keys?.clear()
            authKey.fill(0)
            transport?.let {
                withContext(NonCancellable) {
                    try {
                        it.disconnect()
                    } catch (_: Exception) {
                        // Preserve the connection/authentication failure.
                    }
                }
            }
        }
    }
}

private const val MIN_MATCHING_NAME_LENGTH = 7
private const val MAC_SUFFIX_LENGTH = 4
