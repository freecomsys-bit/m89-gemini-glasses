package com.parkjunuk.m89assistant.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/** The glasses this app is built for. */
const val DEFAULT_GLASSES_NAME = "m89-s21c5"

/** One M89-S found by a scan. */
data class FoundGlasses(val name: String, val address: String, val rssi: Int)

data class GlassesState(
    val connection: Connection = Connection.DISCONNECTED,
    val deviceName: String = DEFAULT_GLASSES_NAME,
    val address: String? = null,
    val batteryPercent: Int? = null,
    val isCharging: Boolean = false,
    val storageCount: Int? = null,
    val scanning: Boolean = false,
    val found: List<FoundGlasses> = emptyList(),
    val error: String? = null,
    val busy: String? = null,
    val isRecording: Boolean = false,
    /** Last camera action result, shown under the camera buttons. */
    val cameraNotice: String? = null,
) {
    enum class Connection { DISCONNECTED, CONNECTING, CONNECTED, ERROR }
}

/**
 * Owns the M89-S link: scan, connect, battery/storage status and the AI photo capture path.
 *
 * The GATT transport, AA15 frame decoder and photo assembler are the classes verified on the
 * device in 2.5.6-m89g-live; this manager keeps only what that build used.
 */
class GlassesManager private constructor(private val appContext: Context) {
    companion object {
        private const val TAG = "GlassesManager"
        private const val PREF_LAST_ADDRESS = "glasses_last_address"
        private const val AI_SESSION_SETTLE_MS = 500L
        private const val AI_PHOTO_RETRY_WAIT_MS = 4_000L
        private const val AI_PHOTO_RETRIES = 2
        private const val AI_PHOTO_TOTAL_TIMEOUT_MS = 30_000L
        private const val AI_PHOTO_CHUNK_GAP_MS = 6_000L
        private const val AI_PHOTO_POLL_MS = 50L
        private const val SCAN_DURATION_MS = 15_000L
        private const val SERVICE_UUID = "0000aa12-0000-1000-8000-00805f9b34fb"

        @Volatile
        private var instance: GlassesManager? = null

        fun get(context: Context): GlassesManager =
            instance ?: synchronized(this) {
                instance ?: GlassesManager(context.applicationContext).also { instance = it }
            }
    }

    private val client = EyevueGattClient(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = appContext.getSharedPreferences("m89_glasses", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(
        GlassesState(
            deviceName = prefs.getString("glasses_name", null) ?: DEFAULT_GLASSES_NAME,
            address = prefs.getString(PREF_LAST_ADDRESS, null),
        ),
    )
    val state: StateFlow<GlassesState> = _state.asStateFlow()

    private var connectJob: Job? = null
    private var scanJob: Job? = null
    private var scanCallback: ScanCallback? = null
    private var batteryJob: Job? = null

    /** True while this manager opened the glasses AI/audio session for a photo. */
    @Volatile
    private var aiSessionOpen = false

    private val photoTransfer = GlassesPhotoTransfer(
        deviceName = _state.value.deviceName,
        connected = { client.isConnected() },
        trigger = { triggerAiPhoto() },
        resetStream = { client.resetPhotoStream() },
        normalizeImage = GlassesPhotoValidation::toJpegOrNull,
        chunkGapMs = AI_PHOTO_CHUNK_GAP_MS,
        diagnostics = { client.photoDiagnostics() },
    )

    init {
        client.photoPacketListener = { photoTransfer.onPacket() }
        client.photoListener = { image -> photoTransfer.onPhoto(image) }
        scope.launch {
            client.state.collect { gattState ->
                val current = _state.value
                when (gattState) {
                    EyevueGattState.CONNECTED -> _state.value = current.copy(connection = GlassesState.Connection.CONNECTED, error = null)
                    EyevueGattState.CONNECTING -> _state.value = current.copy(connection = GlassesState.Connection.CONNECTING)
                    EyevueGattState.DISCONNECTED -> _state.value = current.copy(
                        connection = GlassesState.Connection.DISCONNECTED,
                        batteryPercent = null,
                        storageCount = null,
                    )
                    EyevueGattState.ERROR -> _state.value = current.copy(
                        connection = GlassesState.Connection.ERROR,
                        error = current.error ?: "안경 연결에 실패했습니다",
                    )
                }
            }
        }
        scope.launch { client.frames.collect(::handleFrame) }
    }

    fun isConnected(): Boolean = client.isConnected()

    // ── scan ─────────────────────────────────────────────────────────────────

    @SuppressLint("MissingPermission")
    fun startScan() {
        runCatching { startScanInternal() }.onFailure { error ->
            Log.w(TAG, "scan failed: ${error.message}")
            _state.update { state -> state.copy(scanning = false, error = "블루투스 검색 실패: ${error.message}") }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startScanInternal() {
        if (!hasScanPermission()) {
            _state.update { it.copy(error = "블루투스 검색 권한이 필요합니다") }
            return
        }
        val adapter = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        val scanner = adapter?.bluetoothLeScanner
        if (adapter == null || !adapter.isEnabled || scanner == null) {
            _state.update { it.copy(error = "블루투스가 꺼져 있습니다") }
            return
        }
        stopScan()
        _state.update { it.copy(scanning = true, found = emptyList(), error = null) }
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val name = runCatching { result.device.name }.getOrNull()
                    ?: result.scanRecord?.deviceName
                    ?: return
                val advertisesService = result.scanRecord?.serviceUuids
                    ?.any { it.uuid == UUID.fromString(SERVICE_UUID) } == true
                val looksLikeM89 = name.lowercase().contains("m89") || advertisesService
                if (!looksLikeM89) return
                val found = FoundGlasses(name, result.device.address, result.rssi)
                _state.update { state ->
                    val merged = (state.found.filterNot { it.address == found.address } + found)
                        .sortedByDescending { it.rssi }
                    state.copy(found = merged)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                Log.w(TAG, "BLE scan failed: $errorCode")
                _state.update { it.copy(scanning = false, error = "블루투스 검색 실패 ($errorCode)") }
            }
        }
        scanCallback = callback
        runCatching {
            scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        }.onFailure {
            _state.update { state -> state.copy(scanning = false, error = "블루투스 검색을 시작하지 못했습니다: ${it.message}") }
            scanCallback = null
            return
        }
        scanJob = scope.launch {
            delay(SCAN_DURATION_MS)
            stopScan()
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan() {
        runCatching { stopScanInternal() }.onFailure { error -> Log.w(TAG, "stopScan failed: ${error.message}") }
    }

    @SuppressLint("MissingPermission")
    private fun stopScanInternal() {
        scanJob?.cancel()
        scanJob = null
        val callback = scanCallback ?: return
        scanCallback = null
        if (hasScanPermission()) {
            val scanner = (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)
                ?.adapter?.bluetoothLeScanner
            runCatching { scanner?.stopScan(callback) }
        }
        _state.update { it.copy(scanning = false) }
    }

    // ── connect ──────────────────────────────────────────────────────────────

    fun connect(address: String? = null, name: String? = null) {
        runCatching { connectInternal(address, name) }.onFailure { error ->
            Log.w(TAG, "connect failed: ${error.message}")
            _state.update { state ->
                state.copy(connection = GlassesState.Connection.ERROR, error = "안경 연결 실패: ${error.message}")
            }
        }
    }

    private fun connectInternal(address: String?, name: String?) {
        val target = (address ?: _state.value.address)?.trim().orEmpty()
        if (target.isBlank()) {
            _state.update { it.copy(error = "연결할 안경을 먼저 검색하세요") }
            return
        }
        val label = name ?: _state.value.found.firstOrNull { it.address == target }?.name ?: _state.value.deviceName
        prefs.edit().putString(PREF_LAST_ADDRESS, target).putString("glasses_name", label).apply()
        connectJob?.cancel()
        _state.update {
            it.copy(
                connection = GlassesState.Connection.CONNECTING,
                deviceName = label,
                address = target,
                error = null,
            )
        }
        connectJob = scope.launch {
            val result = client.connect(target)
            if (result.isFailure) {
                val message = result.exceptionOrNull()?.message ?: "안경 연결 실패"
                _state.update { it.copy(connection = GlassesState.Connection.ERROR, error = message) }
                return@launch
            }
            _state.update { it.copy(connection = GlassesState.Connection.CONNECTED, error = null) }
            // The vendor startup burst (y94): every command is best effort.
            val startup = listOf(
                EyevueProtocol.buildGetCustomerPacket() to "get customer",
                EyevueProtocol.valuePacket(EyevueProtocol.CMD_GET_SUPPORT_FUNCTION, 0) to "get supported functions",
                EyevueProtocol.buildGetDeviceInfoPacket() to "get device info",
                EyevueProtocol.buildSetTimePacket() to "sync time",
                EyevueProtocol.buildGetBatteryPacket() to "get battery",
                EyevueProtocol.buildGetCapacityPacket() to "get capacity",
                EyevueProtocol.buildGetVoiceAssistantStatusPacket() to "get AI wake-word status",
            )
            startup.forEach { (packet, op) -> if (!sendNow(packet, op)) Log.d(TAG, "startup step skipped: $op") }
            startBatteryRefresh()
        }
    }

    fun disconnect() {
        runCatching { disconnectInternal() }.onFailure { error -> Log.w(TAG, "disconnect failed: ${error.message}") }
    }

    private fun disconnectInternal() {
        connectJob?.cancel()
        connectJob = null
        batteryJob?.cancel()
        batteryJob = null
        client.disconnect()
        _state.update {
            it.copy(
                connection = GlassesState.Connection.DISCONNECTED,
                batteryPercent = null,
                storageCount = null,
            )
        }
    }

    /** Reconnects to the last known glasses once permissions are in place. */
    fun autoConnectIfPossible() {
        val address = _state.value.address ?: return
        if (client.isConnected() || _state.value.connection == GlassesState.Connection.CONNECTING) return
        if (!hasConnectPermission()) return
        connect(address, _state.value.deviceName)
    }

    fun refreshStatus() {
        scope.launch {
            sendNow(EyevueProtocol.buildGetBatteryPacket(), "get battery")
            sendNow(EyevueProtocol.buildGetCapacityPacket(), "get capacity")
        }
    }

    private fun startBatteryRefresh() {
        batteryJob?.cancel()
        batteryJob = scope.launch {
            while (client.isConnected()) {
                delay(120_000)
                if (!client.isConnected()) break
                sendNow(EyevueProtocol.buildGetBatteryPacket(), "get battery")
            }
        }
    }

    // ── camera tab ───────────────────────────────────────────────────────────

    /** 📸 일반 사진 찍기: `AB 55 00 03 22 30 52`, saved to the glasses' own storage. */
    fun takeManualPhoto() {
        scope.launch {
            runCatching {
                val sent = sendNow(EyevueProtocol.buildManualPhotoPacket(), "take photo")
                _state.update {
                    it.copy(cameraNotice = if (sent) "안경에 사진을 저장했습니다" else "사진 명령을 보내지 못했습니다")
                }
            }.onFailure { error ->
                Log.w(TAG, "take photo failed: ${error.message}")
                _state.update { state -> state.copy(cameraNotice = "사진 명령을 보내지 못했습니다: ${error.message}") }
            }
        }
    }

    /** 🎥 동영상 녹화 시작/중지: cmd `0x23` / `0x24`, payload 0. */
    fun toggleVideoRecording() {
        scope.launch {
            runCatching {
                val start = !_state.value.isRecording
                val packet = if (start) EyevueProtocol.buildStartVideoPacket() else EyevueProtocol.buildStopVideoPacket()
                if (sendNow(packet, if (start) "start recording" else "stop recording")) {
                    _state.update {
                        it.copy(
                            isRecording = start,
                            cameraNotice = if (start) "녹화를 시작했습니다" else "녹화를 멈췄습니다",
                        )
                    }
                } else {
                    _state.update { it.copy(cameraNotice = "녹화 명령을 보내지 못했습니다") }
                }
            }.onFailure { error ->
                Log.w(TAG, "recording toggle failed: ${error.message}")
                _state.update { state -> state.copy(cameraNotice = "녹화 명령을 보내지 못했습니다: ${error.message}") }
            }
        }
    }

    fun clearCameraNotice() = _state.update { it.copy(cameraNotice = null) }

    // ── photo ────────────────────────────────────────────────────────────────

    /**
     * The vendor AI-photo sequence: open the AI/audio session, wait 500 ms, send the AI shutter
     * `AB 55 00 03 22 31 53`, and resend the shutter only while the AA15 file channel is silent.
     * A plain shutter never returns a photo when the glasses' AI mode was not armed.
     */
    suspend fun capturePhotoForAi(): ByteArray {
        _state.update { it.copy(busy = "사진 촬영 중") }
        try {
            return photoTransfer.capture(AI_PHOTO_TOTAL_TIMEOUT_MS)
        } finally {
            if (aiSessionOpen) {
                aiSessionOpen = false
                withContext(NonCancellable) {
                    runCatching {
                        sendNow(EyevueProtocol.buildStopVoiceRecognitionPacket(), "stop AI photo session")
                    }
                }
            }
            _state.update { it.copy(busy = null) }
        }
    }

    private suspend fun triggerAiPhoto() {
        val sessionOpened = sendNow(EyevueProtocol.buildStartVoiceStreamPacket(), "start AI photo session")
        if (sessionOpened) {
            aiSessionOpen = true
            delay(AI_SESSION_SETTLE_MS)
        }
        if (!sendNow(EyevueProtocol.buildAiPhotoPacket(), "take AI photo")) {
            throw IOException("안경에 사진을 요청하지 못했습니다")
        }
        client.markShutterSent("0x22 0x31")
        repeat(AI_PHOTO_RETRIES) { index ->
            if (awaitPhotoPackets(AI_PHOTO_RETRY_WAIT_MS)) return
            Log.w(TAG, "AA15 silent after the AI shutter (${index + 1}); resending")
            if (!sendNow(EyevueProtocol.buildAiPhotoPacket(), "retry AI photo")) {
                throw IOException("안경에 사진을 다시 요청하지 못했습니다")
            }
            client.markShutterSent("0x22 0x31 retry ${index + 1}")
        }
    }

    private suspend fun awaitPhotoPackets(timeoutMs: Long): Boolean {
        val before = client.photoPacketCount
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (client.photoPacketCount > before) return true
            if (!client.isConnected()) return false
            delay(AI_PHOTO_POLL_MS)
        }
        return client.photoPacketCount > before
    }

    // ── frames ───────────────────────────────────────────────────────────────

    private fun handleFrame(frame: EyevueFrame) {
        EyevueProtocol.parseBattery(frame)?.let { battery ->
            _state.update {
                it.copy(batteryPercent = battery.percent.coerceIn(0, 100), isCharging = battery.isCharging, error = null)
            }
        }
        EyevueProtocol.parseCustomer(frame)?.let { customer ->
            if (customer.customer.isNotBlank()) Log.i(TAG, "glasses customer=${customer.customer} project=${customer.project}")
        }
        EyevueProtocol.parseVoiceAssistantStatus(frame)?.let { status ->
            if (!status.aiWakeWordEnabled) {
                // The AI shutter needs the vendor's AI session armed; keep its wake word on.
                scope.launch {
                    sendNow(
                        EyevueProtocol.buildSetVoiceAssistantStatusPacket(
                            localOfflineSpeechEnabled = status.localOfflineSpeechEnabled,
                            aiWakeWordEnabled = true,
                        ),
                        "enable AI wake word",
                    )
                }
            }
        }
        when (frame.commandId) {
            // 0x45 상태 동기화: [0] 사진, [1] 녹음, [2] 동영상, [3..] 볼륨·재생·착용.
            69 -> {
                if (frame.payload.size >= 3) {
                    _state.update {
                        it.copy(
                            isRecording = frame.payload[2].toInt() == 1,
                        )
                    }
                }
            }
            EyevueProtocol.CMD_GET_MEDIA_COUNT,
            EyevueProtocol.CMD_RECEIVE_THUMBNAIL_COUNT,
            -> {
                if (frame.payload.size >= 2) {
                    val count = ((frame.payload[0].toInt() and 0xFF) shl 8) or (frame.payload[1].toInt() and 0xFF)
                    _state.update { it.copy(storageCount = count) }
                }
            }
        }
    }

    private suspend fun sendNow(packet: ByteArray, operation: String): Boolean {
        val result = client.write(packet)
        if (result.isFailure) {
            val error = result.exceptionOrNull() ?: IOException("알 수 없는 쓰기 오류")
            Log.w(TAG, "$operation failed: ${error.message}")
            if (client.isConnected()) {
                _state.update { it.copy(error = "$operation 실패: ${error.message}") }
            }
            return false
        }
        Log.d(TAG, "command sent: $operation")
        return true
    }

    private fun hasScanPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }

    private fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
}
