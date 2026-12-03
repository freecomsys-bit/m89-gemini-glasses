package com.fersaiyan.cyanbridge.devices.eyevue

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueFrame
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueFrameDecoder
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevuePhotoAssembler
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueProtocol
import com.fersaiyan.cyanbridge.shared.devices.eyevue.JieliRcsp
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class EyevueGattState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR,
}

/** One characteristic of the link, with what its notification channel did during the capture. */
private class GattChannelRecord(
    val uuid: UUID,
    val properties: Int,
) {
    var notifyCount = 0
    var byteCount = 0
    var firstHex: String? = null
    var lastHex: String? = null

    /** Notifications counted inside the window opened by the last shutter command. */
    var afterShutterCount = 0
    var firstAfterShutterHex: String? = null

    /** Diagnostic CCCD subscription result: "ok", "fail(…)". */
    var subscription = "vendor"
}

/** Native GATT transport for the Eyevue AA12/AA13/AA14 service. */
class EyevueGattClient(
    private val context: Context,
) {
    companion object {
        private const val TAG = "EyevueGatt"
        private val SERVICE_UUID: UUID = UUID.fromString(EyevueProtocol.SERVICE_UUID)
        private val COMMAND_WRITE_UUID: UUID = UUID.fromString(EyevueProtocol.COMMAND_WRITE_UUID)
        private val COMMAND_NOTIFY_UUID: UUID = UUID.fromString(EyevueProtocol.COMMAND_NOTIFY_UUID)
        private val PHOTO_NOTIFY_UUID: UUID = UUID.fromString(EyevueProtocol.PHOTO_NOTIFY_UUID)
        private val CCCD_UUID: UUID = UUID.fromString(EyevueProtocol.CCCD_UUID)
        private val RCSP_SERVICE_UUID: UUID = UUID.fromString(JieliRcsp.SERVICE_UUID)
        private val RCSP_WRITE_UUID: UUID = UUID.fromString(JieliRcsp.WRITE_UUID)
        private val RCSP_NOTIFY_UUID: UUID = UUID.fromString(JieliRcsp.NOTIFY_UUID)
        private const val OPERATION_TIMEOUT_MS = 10_000L
        /** Vendor sends one AA13 frame every 50 ms; going faster overruns the glasses' queue. */
        private const val WRITE_PACING_MS = 50L
        /** The vendor subscribes AA15 half a second after AA14, not back to back. */
        private const val NOTIFY_SUBSCRIBE_GAP_MS = 500L
        private val ENABLE_NOTIFICATION_VALUE = byteArrayOf(0x01, 0x00)
        private val ENABLE_INDICATION_VALUE = byteArrayOf(0x02, 0x00)
        /** Notifications this soon after a shutter are attributed to that command. */
        private const val SHUTTER_WINDOW_MS = 6_000L
        /** How many recent AA14 command ids the diagnostics keep. */
        private const val AA14_COMMAND_HISTORY = 8
        /** A diagnostic CCCD write on an unknown channel gives up after this. */
        private const val EXTRA_CHANNEL_TIMEOUT_MS = 3_000L
        /** Bytes of a notification quoted in the diagnostics line. */
        private const val HEX_PREVIEW_BYTES = 16
        /** Bluetooth base UUID tail: a 16-bit UUID shows as its four hex digits. */
        private const val BASE_UUID_SUFFIX = "-0000-1000-8000-00805f9b34fb"
    }

    private val operationMutex = Mutex()
    private val decoder = EyevueFrameDecoder()
    private val photoAssembler = EyevuePhotoAssembler()
    private val _state = MutableStateFlow(EyevueGattState.DISCONNECTED)
    private val _frames = MutableSharedFlow<EyevueFrame>(extraBufferCapacity = 64)
    private val _photos = MutableSharedFlow<ByteArray>(extraBufferCapacity = 1)

    val state: StateFlow<EyevueGattState> = _state.asStateFlow()
    val frames: SharedFlow<EyevueFrame> = _frames.asSharedFlow()
    val photos: SharedFlow<ByteArray> = _photos.asSharedFlow()

    @Volatile internal var photoListener: ((ByteArray) -> Unit)? = null

    /**
     * Receives every glasses-mic 0x46 payload on the GATT thread while set. Voice frames then
     * bypass [frames]: at 50 notifies per second its 64-slot buffer dropped audio.
     */
    @Volatile internal var voiceListener: ((ByteArray) -> Unit)? = null

    /** Receives every JieLi RCSP (AE02) notification while set. */
    @Volatile internal var rcspListener: ((ByteArray) -> Unit)? = null

    /** The negotiated ATT MTU (23 until the glasses accept a larger one). */
    @Volatile var mtu: Int = 23
        private set
    @Volatile internal var photoPacketListener: ((ByteArray) -> Unit)? = null

    // ── Photo-channel diagnosis (2.5.3-m89g-diag) ──
    // The vendor app assumes AA12/AA13/AA14/AA15; this build records what the M89-S link really
    // offers and which of its channels answers a shutter, so one test shows the real photo path.

    /** AA15 packets received for the current capture (drives the shutter retry ladder). */
    @Volatile var photoPacketCount: Int = 0
        private set

    /** Every characteristic of the link, keyed by UUID string, in discovery order. */
    private val channelLock = Any()
    private val channels = LinkedHashMap<String, GattChannelRecord>()
    private val serviceChannels = LinkedHashMap<String, MutableList<String>>()
    private val aa14Commands = ArrayDeque<Int>()

    /** Compact service/characteristic dump, e.g. `AA12[AA13W,AA14N,AA15N] AE00[AE01w,AE02N]`. */
    @Volatile private var channelInventory: String = ""
    @Volatile private var lastLinkError: String? = null
    @Volatile private var lastLinkErrorAtMs = 0L
    @Volatile private var shutterAt = 0L
    @Volatile private var shutterLabel = ""
    @Volatile private var lastNotifyChannel: String? = null

    internal fun resetPhotoStream() {
        photoAssembler.reset()
        photoPacketCount = 0
        synchronized(channelLock) {
            channels.values.forEach { channel ->
                channel.notifyCount = 0
                channel.byteCount = 0
                channel.firstHex = null
                channel.lastHex = null
                channel.afterShutterCount = 0
                channel.firstAfterShutterHex = null
            }
            aa14Commands.clear()
            shutterAt = 0L
            shutterLabel = ""
            lastNotifyChannel = null
        }
    }

    /**
     * A new capture's report must describe this capture only: an error string left over from an
     * earlier write (for example before the glasses connected) is dropped, not shown as its cause.
     */
    fun markCaptureStart() {
        lastLinkError = null
        lastLinkErrorAtMs = 0L
    }

    private fun recordLinkError(message: String) {
        lastLinkError = message
        lastLinkErrorAtMs = SystemClock.elapsedRealtime()
    }

    private fun clearLinkError() {
        lastLinkError = null
        lastLinkErrorAtMs = 0L
    }

    /** Whether the link this client reports as connected really holds an open BluetoothGatt. */
    private fun linkState(): String {
        val openGatt = gatt != null
        val state = _state.value
        val usable = openGatt && writeCharacteristic != null && notifyCharacteristic != null
        return "link=${state.name.lowercase()}/gatt=${if (openGatt) "open" else "closed"}" +
            "/chr=${if (usable) "ok" else "missing"}/mtu=$mtu"
    }

    /**
     * Opens the shutter window: notifications for the next [SHUTTER_WINDOW_MS] are counted per
     * characteristic, which answers "did the glasses send the photo on AA15 or somewhere else".
     */
    fun markShutterSent(label: String) {
        synchronized(channelLock) {
            shutterAt = SystemClock.elapsedRealtime()
            shutterLabel = label
            channels.values.forEach { channel ->
                channel.afterShutterCount = 0
                channel.firstAfterShutterHex = null
            }
        }
        Log.i(TAG, "Eyevue shutter sent ($label); watching every notify channel for ${SHUTTER_WINDOW_MS}ms")
    }

    /** Compact GATT inventory of this link (empty before service discovery). */
    fun gattInventory(): String = channelInventory

    /**
     * Multi-clause state of the photo path, appended to capture failures and shown in its dialog:
     * AA15 counters, the AA14 commands seen, every channel that notified, which channels answered
     * the shutter, the GATT inventory and the last link error. Kept to one line so a Toast can show
     * it; the full UUID list is in logcat under tag EyevueGatt.
     */
    fun photoDiagnostics(): String = synchronized(channelLock) {
        val aa15 = channels[PHOTO_NOTIFY_UUID.toString()]
        val aa14 = channels[COMMAND_NOTIFY_UUID.toString()]
        val notify = channels.values
            .filter { it.notifyCount > 0 }
            .joinToString(",") { "${label(it.uuid)}x${it.notifyCount}" }
            .ifEmpty { "none" }
        val afterShutter = channels.values
            .filter { it.afterShutterCount > 0 }
            .joinToString(",") { "${label(it.uuid)}x${it.afterShutterCount}" }
            .ifEmpty { "none" }
        val commands = aa14Commands.joinToString(",") { "%02X".format(it) }.ifEmpty { "none" }
        buildString {
            append("photo=").append(label(PHOTO_NOTIFY_UUID))
            append(" n=").append(aa15?.notifyCount ?: 0)
            append(" b=").append(aa15?.byteCount ?: 0)
            append(" first=").append(aa15?.firstHex ?: "none")
            append(" cmds=").append(label(COMMAND_NOTIFY_UUID)).append('[').append(commands).append(']')
            append(" n=").append(aa14?.notifyCount ?: 0)
            append(" notify=").append(notify)
            append(" afterShutter[").append(shutterLabel.ifEmpty { "none" }).append("]=").append(afterShutter)
            append(" last=").append(lastNotifyChannel ?: "none")
            append(" ").append(photoAssembler.diagnostics)
            append(" ").append(linkState())
            append(" gatt=").append(channelInventory.ifEmpty { "not-discovered" })
            val error = lastLinkError
            append(" err=").append(
                when {
                    error == null -> "none"
                    lastLinkErrorAtMs <= 0L -> error
                    else -> "$error (+${(SystemClock.elapsedRealtime() - lastLinkErrorAtMs) / 1000}s)"
                },
            )
        }
    }

    /** Records one notification against its characteristic and, in the shutter window, per command. */
    private fun recordNotification(characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        val now = SystemClock.elapsedRealtime()
        val key = characteristic.uuid.toString()
        val hex = previewHex(value)
        var inShutterWindow = false
        var firstInWindow = false
        var logOutsideWindow = false
        synchronized(channelLock) {
            val record = channels[key]
                ?: GattChannelRecord(characteristic.uuid, characteristic.properties)
                    .also { channels[key] = it }
            record.notifyCount++
            record.byteCount += value.size
            if (record.firstHex == null) record.firstHex = hex
            record.lastHex = hex
            inShutterWindow = shutterAt != 0L && now - shutterAt <= SHUTTER_WINDOW_MS
            if (inShutterWindow) {
                record.afterShutterCount++
                if (record.firstAfterShutterHex == null) {
                    record.firstAfterShutterHex = hex
                    firstInWindow = true
                }
            } else if (record.notifyCount <= 3) {
                // A channel we do not otherwise understand: show its first few packets only.
                logOutsideWindow = true
            }
            lastNotifyChannel = "${label(characteristic.uuid)}(${value.size}B)"
        }
        if (firstInWindow) {
            Log.i(TAG, "Eyevue shutter-window first notify ${label(characteristic.uuid)} len=${value.size} hex=$hex")
        } else if (logOutsideWindow) {
            Log.i(TAG, "Eyevue notify on ${label(characteristic.uuid)} len=${value.size} hex=$hex")
        }
    }

    private fun recordAa14Command(commandId: Int) {
        synchronized(channelLock) {
            aa14Commands.addLast(commandId)
            while (aa14Commands.size > AA14_COMMAND_HISTORY) aa14Commands.removeFirst()
        }
    }

    private fun previewHex(value: ByteArray): String =
        value.take(HEX_PREVIEW_BYTES).joinToString("") { "%02X".format(it) }

    /** AA14 for the Bluetooth base UUIDs, otherwise the first four bytes of the UUID. */
    private fun label(uuid: UUID): String {
        val text = uuid.toString().lowercase()
        return if (text.length == 36 && text.startsWith("0000") && text.endsWith(BASE_UUID_SUFFIX)) {
            text.substring(4, 8).uppercase()
        } else {
            text.substring(0, 8).uppercase()
        }
    }

    @Volatile
    private var gatt: BluetoothGatt? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var notifyCharacteristic: BluetoothGattCharacteristic? = null
    private var photoNotifyCharacteristic: BluetoothGattCharacteristic? = null
    private var rcspWriteCharacteristic: BluetoothGattCharacteristic? = null
    private var rcspNotifyCharacteristic: BluetoothGattCharacteristic? = null
    private var rcspNotificationsEnabled = false

    /**
     * True once this GATT link passed JieLi RCSP auth. The vendor SDK authenticates once per link
     * (`isDeviceAuthPass`), so later RCSP sessions on the same link skip auth. Cleared with the link.
     */
    @Volatile var rcspAuthenticated = false
        private set

    fun markRcspAuthenticated() {
        if (gatt != null) rcspAuthenticated = true
    }

    /** When the last AA13 command was written, for [WRITE_PACING_MS]. */
    private var lastCommandWriteAt = 0L

    private var connectContinuation: CancellableContinuation<Unit>? = null
    private var serviceContinuation: CancellableContinuation<Unit>? = null
    private var descriptorContinuation: CancellableContinuation<Unit>? = null
    private var pendingWrite: CompletableDeferred<Boolean>? = null

    @SuppressLint("MissingPermission")
    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(
            callbackGatt: BluetoothGatt,
            status: Int,
            newState: Int,
        ) {
            if (callbackGatt !== gatt) return
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.i(TAG, "GATT connected: ${callbackGatt.device.address} status=$status")
                connectContinuation?.let { continuation ->
                    connectContinuation = null
                    if (continuation.isActive) continuation.resume(Unit)
                }
                return
            }

            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                Log.i(TAG, "GATT disconnected: status=$status")
                recordLinkError("gatt disconnected (status=$status)")
                connectContinuation?.let { continuation ->
                    connectContinuation = null
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            IOException("Eyevue GATT disconnected during connect (status=$status)"),
                        )
                    }
                }
                pendingWrite?.complete(false)
                pendingWrite = null
                serviceContinuation?.let { continuation ->
                    serviceContinuation = null
                    if (continuation.isActive) {
                        continuation.resumeWithException(IOException("Eyevue GATT disconnected"))
                    }
                }
                descriptorContinuation?.let { continuation ->
                    descriptorContinuation = null
                    if (continuation.isActive) {
                        continuation.resumeWithException(IOException("Eyevue GATT disconnected"))
                    }
                }
                closeGatt()
                _state.value = EyevueGattState.DISCONNECTED
            }
        }

        override fun onServicesDiscovered(callbackGatt: BluetoothGatt, status: Int) {
            if (callbackGatt !== gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.i(TAG, "Eyevue services discovered: ${callbackGatt.services.size}")
                resolveCharacteristics(callbackGatt)
                serviceContinuation?.let { continuation ->
                    serviceContinuation = null
                    if (continuation.isActive) continuation.resume(Unit)
                }
            } else {
                serviceContinuation?.let { continuation ->
                    serviceContinuation = null
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            IOException("Eyevue service discovery failed (status=$status)"),
                        )
                    }
                }
            }
        }

        override fun onDescriptorWrite(
            callbackGatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            if (callbackGatt !== gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                descriptorContinuation?.let { continuation ->
                    descriptorContinuation = null
                    if (continuation.isActive) continuation.resume(Unit)
                }
            } else {
                descriptorContinuation?.let { continuation ->
                    descriptorContinuation = null
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            IOException("Eyevue notification setup failed (status=$status)"),
                        )
                    }
                }
            }
        }

        override fun onMtuChanged(callbackGatt: BluetoothGatt, newMtu: Int, status: Int) {
            if (callbackGatt !== gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) mtu = newMtu
            Log.i(TAG, "Eyevue MTU ${newMtu} status=$status")
        }

        override fun onCharacteristicWrite(
            callbackGatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (callbackGatt !== gatt) return
            val write = pendingWrite ?: return
            pendingWrite = null
            write.complete(status == BluetoothGatt.GATT_SUCCESS)
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            callbackGatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (callbackGatt !== gatt) return
            handleNotification(characteristic, characteristic.value.copyOf())
        }

        override fun onCharacteristicChanged(
            callbackGatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (callbackGatt !== gatt) return
            handleNotification(characteristic, value.copyOf())
        }

        private fun handleNotification(
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            val voice = voiceListener
            recordNotification(characteristic, value)
            when (characteristic.uuid) {
                COMMAND_NOTIFY_UUID -> {
                    decoder.append(value).forEach { frame ->
                        recordAa14Command(frame.commandId)
                        if (voice != null && frame.commandId == EyevueProtocol.CMD_RECEIVE_VOICE_DATA) {
                            voice(frame.payload)
                        } else {
                            _frames.tryEmit(frame)
                        }
                    }
                }
                RCSP_NOTIFY_UUID -> rcspListener?.invoke(value)
                PHOTO_NOTIFY_UUID -> {
                    photoPacketCount++
                    photoPacketListener?.invoke(value)
                    photoAssembler.append(value)?.let { image ->
                        photoListener?.invoke(image)
                        _photos.tryEmit(image)
                    }
                }
                else -> Unit // recordNotification logged the channel and the bytes.
            }
        }
    }

    /**
     * Connects to the glasses. With [requireVendorService] false (firmware update) the JieLi AE00
     * service alone is enough: the update loader exposes only that service.
     */
    @SuppressLint("MissingPermission")
    suspend fun connect(address: String, requireVendorService: Boolean = true): Result<Unit> {
        if (!hasConnectPermission()) {
            return Result.failure(SecurityException("BLUETOOTH_CONNECT permission is required"))
        }
        val normalizedAddress = address.trim()
        if (normalizedAddress.isBlank()) {
            return Result.failure(IllegalArgumentException("Eyevue Bluetooth address is empty"))
        }

        return try {
            operationMutex.withLock {
                if (_state.value == EyevueGattState.CONNECTED) return@withLock
                disconnect()
                _state.value = EyevueGattState.CONNECTING

                val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE)
                    as? android.bluetooth.BluetoothManager
                    ?: throw IOException("BluetoothManager is unavailable")
                val adapter = bluetoothManager.adapter
                    ?: throw IOException("BluetoothAdapter is unavailable")
                val device = adapter.getRemoteDevice(normalizedAddress)

                withTimeout(OPERATION_TIMEOUT_MS) {
                    suspendCancellableCoroutine<Unit> { continuation ->
                        connectContinuation = continuation
                        continuation.invokeOnCancellation {
                            connectContinuation = null
                            closeGatt()
                        }
                        val opened = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
                        } else {
                            @Suppress("DEPRECATION")
                            device.connectGatt(context, false, callback)
                        }
                        gatt = opened
                        if (opened == null) {
                            connectContinuation = null
                            continuation.resumeWithException(IOException("connectGatt returned null"))
                        }
                    }
                }

                val connectedGatt = gatt ?: throw IOException("Eyevue GATT object is missing")
                withTimeout(OPERATION_TIMEOUT_MS) {
                    suspendCancellableCoroutine<Unit> { continuation ->
                        serviceContinuation = continuation
                        continuation.invokeOnCancellation {
                            serviceContinuation = null
                            closeGatt()
                        }
                        if (!connectedGatt.discoverServices()) {
                            serviceContinuation = null
                            continuation.resumeWithException(IOException("discoverServices returned false"))
                        }
                    }
                }

                val rcspOnly = !requireVendorService && writeCharacteristic == null && rcspWriteCharacteristic != null
                if (!rcspOnly) {
                    val commandWrite = writeCharacteristic
                        ?: throw IOException("Eyevue AA13 write characteristic was not found")
                    val commandNotify = notifyCharacteristic
                        ?: throw IOException("Eyevue AA14 notify characteristic was not found")
                    val photoNotify = photoNotifyCharacteristic
                        ?: throw IOException("Eyevue AA15 photo characteristic was not found")

                    requestLinkQuality(connectedGatt)
                    enableNotifications(connectedGatt, commandNotify, "AA14")
                    // The vendor enables the photo channel in a separate step, 500 ms later.
                    delay(NOTIFY_SUBSCRIBE_GAP_MS)
                    enableNotifications(connectedGatt, photoNotify, "AA15")
                    // Diagnostic build: subscribe every other notifiable channel as well, so the
                    // shutter's answer can be seen on whichever characteristic really carries it.
                    enableDiagnosticChannels(connectedGatt)
                    commandWrite.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                }
                _state.value = EyevueGattState.CONNECTED
                clearLinkError()
            }
            Result.success(Unit)
        } catch (timeout: TimeoutCancellationException) {
            closeGatt()
            _state.value = EyevueGattState.ERROR
            recordLinkError("connect: timed out (${timeout.message})")
            Result.failure(IOException("Eyevue GATT operation timed out", timeout))
        } catch (error: Throwable) {
            closeGatt()
            _state.value = EyevueGattState.ERROR
            recordLinkError("connect: ${error.message}")
            Result.failure(error)
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun write(packet: ByteArray): Result<Unit> {
        if (!hasConnectPermission()) {
            recordLinkError("write: BLUETOOTH_CONNECT permission missing")
            return Result.failure(SecurityException("BLUETOOTH_CONNECT permission is required"))
        }
        if (_state.value != EyevueGattState.CONNECTED) {
            recordLinkError("write: GATT not connected (${linkState()})")
            return Result.failure(IOException("Eyevue GATT is not connected"))
        }
        val outcome = operationMutex.withLock {
            val characteristic = writeCharacteristic
                ?: return@withLock Result.failure(IOException("Eyevue AA13 characteristic is unavailable"))
            val sinceLast = SystemClock.elapsedRealtime() - lastCommandWriteAt
            if (lastCommandWriteAt != 0L && sinceLast in 0 until WRITE_PACING_MS) {
                delay(WRITE_PACING_MS - sinceLast)
            }
            writeLocked(characteristic, packet, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                .also { lastCommandWriteAt = SystemClock.elapsedRealtime() }
        }
        outcome.exceptionOrNull()?.let { recordLinkError("write: ${it.message}") }
        return outcome
    }

    /** True when the glasses expose the JieLi RCSP service (AE00). */
    fun hasRcsp(): Boolean = rcspWriteCharacteristic != null && rcspNotifyCharacteristic != null

    /** Turns on AE02 notifications once per connection. */
    @SuppressLint("MissingPermission")
    suspend fun enableRcsp(): Result<Unit> = runCatching {
        operationMutex.withLock {
            if (rcspNotificationsEnabled) return@withLock
            val currentGatt = gatt ?: throw IOException("Eyevue GATT is closed")
            val notify = rcspNotifyCharacteristic ?: throw IOException("The glasses have no JieLi AE00 service")
            enableNotifications(currentGatt, notify, "AE02")
            rcspNotificationsEnabled = true
        }
    }

    /** Writes [data] to AE01 in ATT-sized pieces (MTU - 3, at most 512 bytes each). */
    @SuppressLint("MissingPermission")
    suspend fun writeRcsp(data: ByteArray): Result<Unit> {
        if (_state.value != EyevueGattState.CONNECTED) return Result.failure(IOException("Eyevue GATT is not connected"))
        val characteristic = rcspWriteCharacteristic ?: return Result.failure(IOException("The glasses have no JieLi AE01 characteristic"))
        val writeType = if (characteristic.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }
        val piece = JieliRcsp.attWriteSize(mtu)
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + piece, data.size)
            val result = operationMutex.withLock { writeLocked(characteristic, data.copyOfRange(offset, end), writeType) }
            if (result.isFailure) return result
            offset = end
        }
        return Result.success(Unit)
    }

    @SuppressLint("MissingPermission")
    private suspend fun writeLocked(
        characteristic: BluetoothGattCharacteristic,
        packet: ByteArray,
        writeType: Int,
    ): Result<Unit> {
        run {
            val currentGatt = gatt ?: return Result.failure(IOException("Eyevue GATT is closed"))
            try {
                characteristic.value = packet
                characteristic.writeType = writeType
                val result = CompletableDeferred<Boolean>()
                pendingWrite = result
                if (!currentGatt.writeCharacteristic(characteristic)) {
                    pendingWrite = null
                    return Result.failure(IOException("Eyevue writeCharacteristic returned false"))
                }
                return if (withTimeout(OPERATION_TIMEOUT_MS) { result.await() }) {
                    Result.success(Unit)
                } else {
                    Result.failure(IOException("Eyevue characteristic write failed"))
                }
            } catch (timeout: TimeoutCancellationException) {
                pendingWrite = null
                return Result.failure(IOException("Eyevue characteristic write timed out", timeout))
            } catch (error: Throwable) {
                pendingWrite = null
                return Result.failure(error)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun disconnect() {
        pendingWrite?.complete(false)
        pendingWrite = null
        closeGatt()
        decoder.reset()
        photoAssembler.reset()
        _state.value = EyevueGattState.DISCONNECTED
    }

    fun isConnected(): Boolean = _state.value == EyevueGattState.CONNECTED

    @SuppressLint("MissingPermission")
    private fun closeGatt() {
        photoAssembler.reset()
        val currentGatt = gatt
        gatt = null
        writeCharacteristic = null
        notifyCharacteristic = null
        photoNotifyCharacteristic = null
        rcspWriteCharacteristic = null
        rcspNotifyCharacteristic = null
        rcspNotificationsEnabled = false
        rcspAuthenticated = false
        mtu = 23
        try {
            currentGatt?.disconnect()
            currentGatt?.close()
        } catch (_: Throwable) {
            // Permission loss during lifecycle cleanup should not escape.
        }
    }

    /**
     * Vendor connection settings: MTU 512, 2M PHY and HIGH connection priority right after
     * service discovery. Each request is best effort (older firmware or a busy controller may
     * refuse one without failing the connection).
     */
    @SuppressLint("MissingPermission")
    private fun requestLinkQuality(currentGatt: BluetoothGatt) {
        val mtuRequested = runCatching { currentGatt.requestMtu(512) }.getOrDefault(false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                currentGatt.setPreferredPhy(
                    BluetoothDevice.PHY_LE_2M_MASK,
                    BluetoothDevice.PHY_LE_2M_MASK,
                    BluetoothDevice.PHY_OPTION_NO_PREFERRED,
                )
            }.onFailure { Log.w(TAG, "Eyevue 2M PHY request failed: ${it.message}") }
        }
        runCatching { currentGatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
            .onFailure { Log.w(TAG, "Eyevue connection priority request failed: ${it.message}") }
        Log.i(TAG, "Eyevue link quality requested: mtu512=$mtuRequested 2M PHY, priority HIGH")
    }

    private fun resolveCharacteristics(currentGatt: BluetoothGatt) {
        val rcsp = currentGatt.getService(RCSP_SERVICE_UUID)
        rcspWriteCharacteristic = rcsp?.getCharacteristic(RCSP_WRITE_UUID)
        rcspNotifyCharacteristic = rcsp?.getCharacteristic(RCSP_NOTIFY_UUID)
        val service = currentGatt.getService(SERVICE_UUID)
        if (service == null) {
            writeCharacteristic = null
            notifyCharacteristic = null
            photoNotifyCharacteristic = null
        } else {
            writeCharacteristic = service.getCharacteristic(COMMAND_WRITE_UUID)
            notifyCharacteristic = service.getCharacteristic(COMMAND_NOTIFY_UUID)
            photoNotifyCharacteristic = service.getCharacteristic(PHOTO_NOTIFY_UUID)
        }
        recordGattInventory(currentGatt)
    }

    /**
     * Records every service/characteristic the glasses expose - the ground truth for the photo
     * path, because the AA12/AA14/AA15 layout is what the vendor app assumes rather than what every
     * M89-S firmware offers. The compact line goes into the failure text, the full list to logcat.
     */
    private fun recordGattInventory(currentGatt: BluetoothGatt) {
        val full = StringBuilder()
        synchronized(channelLock) {
            channels.clear()
            serviceChannels.clear()
            currentGatt.services.forEach { service ->
                val serviceLabel = label(service.uuid)
                val members = mutableListOf<String>()
                service.characteristics.forEach { characteristic ->
                    channels[characteristic.uuid.toString()] =
                        GattChannelRecord(characteristic.uuid, characteristic.properties)
                    members += label(characteristic.uuid) + propertyLetters(characteristic.properties)
                    full.append("\n  service ").append(service.uuid).append(" (").append(serviceLabel).append(')').append(" | characteristic ").append(characteristic.uuid)
                        .append(" (").append(label(characteristic.uuid)).append(") props=")
                        .append(propertyNames(characteristic.properties))
                }
                serviceChannels[serviceLabel] = members
            }
            channelInventory = serviceChannels.entries.joinToString(" ") { (name, members) ->
                "$name[${members.joinToString(",")}]"
            }
        }
        Log.i(TAG, "Eyevue GATT inventory services=${currentGatt.services.size} $channelInventory$full")
    }

    private fun propertyLetters(properties: Int): String = buildString {
        if (properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) append('r')
        if (properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) append('w')
        if (properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) append('W')
        if (properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) append('N')
        if (properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) append('I')
    }

    private fun propertyNames(properties: Int): String {
        val names = mutableListOf<String>()
        if (properties and BluetoothGattCharacteristic.PROPERTY_READ != 0) names += "READ"
        if (properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) names += "WRITE_NO_RESPONSE"
        if (properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) names += "WRITE"
        if (properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) names += "NOTIFY"
        if (properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) names += "INDICATE"
        if (properties and BluetoothGattCharacteristic.PROPERTY_SIGNED_WRITE != 0) names += "SIGNED_WRITE"
        if (properties and BluetoothGattCharacteristic.PROPERTY_BROADCAST != 0) names += "BROADCAST"
        if (properties and BluetoothGattCharacteristic.PROPERTY_EXTENDED_PROPS != 0) names += "EXTENDED"
        return names.ifEmpty { mutableListOf("NONE") }.joinToString("|")
    }

    /**
     * Subscribes every notifiable characteristic that AA12/AA15 and the RCSP channel do not already
     * cover. Best effort: a refused CCCD is recorded, never fatal. AE02 stays with [enableRcsp], which
     * runs the JieLi authentication handshake. This is what reveals the M89-S photo channel when it is
     * not AA15.
     */
    @SuppressLint("MissingPermission")
    private suspend fun enableDiagnosticChannels(currentGatt: BluetoothGatt) {
        val candidates = currentGatt.services.flatMap { it.characteristics }.filter { characteristic ->
            val notifiable = characteristic.properties and
                (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
            notifiable && characteristic.uuid != COMMAND_NOTIFY_UUID &&
                characteristic.uuid != PHOTO_NOTIFY_UUID && characteristic.uuid != RCSP_NOTIFY_UUID
        }
        if (candidates.isEmpty()) {
            Log.i(TAG, "Eyevue diagnostic channels: no other notifiable characteristic on this link")
            return
        }
        candidates.forEach { characteristic ->
            val channelLabel = label(characteristic.uuid)
            val descriptor = characteristic.getDescriptor(CCCD_UUID)
            val result = if (descriptor == null) {
                Result.failure(IOException("no CCCD"))
            } else {
                runCatching {
                    val indication = characteristic.properties and
                        BluetoothGattCharacteristic.PROPERTY_NOTIFY == 0
                    enableNotifications(
                        currentGatt,
                        characteristic,
                        channelLabel,
                        if (indication) ENABLE_INDICATION_VALUE else ENABLE_NOTIFICATION_VALUE,
                        // A stranger channel that never answers must not hold up the connection.
                        timeoutMs = EXTRA_CHANNEL_TIMEOUT_MS,
                    )
                }
            }
            val outcome = result.fold(onSuccess = { "ok" }, onFailure = { "fail(${it.message})" })
            synchronized(channelLock) {
                channels[characteristic.uuid.toString()]?.subscription = outcome
            }
            Log.i(TAG, "Eyevue diagnostic channel $channelLabel (${characteristic.uuid}) subscribe=$outcome")
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun enableNotifications(
        currentGatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        label: String,
        enableValue: ByteArray = ENABLE_NOTIFICATION_VALUE,
        timeoutMs: Long = OPERATION_TIMEOUT_MS,
    ) {
        val cccd = characteristic.getDescriptor(CCCD_UUID)
            ?: throw IOException("Eyevue $label CCCD was not found")
        withTimeout(timeoutMs) {
            suspendCancellableCoroutine<Unit> { continuation ->
                descriptorContinuation = continuation
                continuation.invokeOnCancellation {
                    descriptorContinuation = null
                    closeGatt()
                }
                currentGatt.setCharacteristicNotification(characteristic, true)
                cccd.value = enableValue
                if (!currentGatt.writeDescriptor(cccd)) {
                    descriptorContinuation = null
                    continuation.resumeWithException(IOException("Eyevue $label descriptor write returned false"))
                }
            }
        }
    }

    private fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED
}
