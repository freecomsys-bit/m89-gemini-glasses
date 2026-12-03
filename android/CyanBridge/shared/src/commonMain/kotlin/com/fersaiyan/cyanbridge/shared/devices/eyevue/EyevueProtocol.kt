package com.fersaiyan.cyanbridge.shared.devices.eyevue

import com.fersaiyan.cyanbridge.shared.devices.GlassesPhotoLimits
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import com.fersaiyan.cyanbridge.shared.platform.platformUtcOffsetMinutes
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

data class EyevueFrame(val commandId: Int, val payload: ByteArray)

data class EyevueBattery(val percent: Int, val isCharging: Boolean)

data class EyevueCustomer(val project: String, val customer: String)

data class EyevueVoiceAssistantStatus(
    val localOfflineSpeechEnabled: Boolean,
    val aiWakeWordEnabled: Boolean,
)

/**
 * Eyevue smart glasses BLE protocol, as the vendor app uses it.
 *
 * Datagram format: `[SOF_HI, 0x55, len_hi, len_lo, commandId, payload..., crc]` where
 * len = payload.size + 2 (command plus CRC, big-endian) and crc = (commandId + sum(payload)) & 0xFF.
 * GATT UUIDs are lowercase 128-bit strings.
 */
object EyevueProtocol {
    // Outbound (phone -> glasses): 0xAB55. Vendor Datagram calls this SOF_APP_BLE
    // and hardcodes it in convertLeHeaderToBytes.
    const val SOF_HI = 0xAB.toByte()
    const val SOF_LO = 0x55.toByte()
    // Inbound (glasses -> phone): 0xAC55. Vendor Datagram calls this SOF_BLE_APP
    // and only parses inbound frames with this header (recoverBytesToDatagram).
    const val INBOUND_SOF_HI = 0xAC.toByte()

    const val SERVICE_UUID = "0000aa12-0000-1000-8000-00805f9b34fb"
    const val COMMAND_WRITE_UUID = "0000aa13-0000-1000-8000-00805f9b34fb"
    const val COMMAND_NOTIFY_UUID = "0000aa14-0000-1000-8000-00805f9b34fb"
    const val PHOTO_NOTIFY_UUID = "0000aa15-0000-1000-8000-00805f9b34fb"
    const val CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"

    const val CMD_BRIGHTNESS = 1
    const val CMD_RECORD_TIME = 2
    const val CMD_WEAR_DETECT = 4
    const val CMD_GET_CAPACITY = 22
    const val CMD_GET_BATTERY = 23
    const val CMD_TAKE_PHOTO = 34
    const val CMD_RECORD_VIDEO = 35
    const val CMD_STOP_RECORD = 36
    const val CMD_CONTROL_MUSIC = 49
    const val CMD_CONTROL_VOLUME = 50
    const val CMD_RECORD_AUDIO = 52
    const val CMD_GET_WIFI_INFO = 57
    const val CMD_GET_CUSTOMER = 100
    const val CMD_APP_LIVE = 103
    const val CMD_GET_DEVICE_STATUS = 72
    const val CMD_GET_DEVICE_INFO = 85
    const val CMD_GET_VOLUME = 105
    const val CMD_GET_MEDIA_COUNT = 64
    const val CMD_SET_TIME = 89
    const val CMD_FILE_DOWNLOAD_FINISH = 68
    const val CMD_GET_SUPPORT_FUNCTION = 149
    const val CMD_STOP_VOICE_RECOGNITION = 86
    /** Firmware APP2BLE_SET_RETRY_VOICE_TRANSFER: opens the glasses-mic Opus stream (0x46 notifies). */
    const val CMD_START_VOICE_STREAM = 87
    const val CMD_GET_VOICE_ASSISTANT_STATUS = 113
    const val CMD_SET_VOICE_ASSISTANT_STATUS = 114

    const val CMD_RECEIVE_BATTERY = 83
    const val CMD_RECEIVE_WIFI_INFO = 37
    const val CMD_RECEIVE_THUMBNAIL_COUNT = 66
    const val CMD_RECEIVE_CUSTOMER = 100
    const val CMD_RECEIVE_VOICE_DATA = 70
    const val CMD_RECEIVE_VOICE_DATA_START = 151
    const val CMD_RECEIVE_VOICE_DATA_END = 153
    const val CMD_RECEIVE_PHOTO_DATA_START = 151
    const val CMD_RECEIVE_PHOTO_DATA = 152
    const val CMD_RECEIVE_PHOTO_DATA_END = 153

    const val CMD_START_LIVE = CMD_APP_LIVE

    const val PARAM_LIVE_AP = 0x30.toByte()    // '0'
    const val PARAM_LIVE_P2P = 0x31.toByte()   // '1'
    const val PARAM_DOWNLOAD_FINISH = 0x30.toByte()
    // Vendor fileDownloadFinish variants (qfc.stopP2pWifiConnect):
    // (48, 1) = done, keep glasses files; (48, 0) = done, CLEAR glasses files;
    // (49, downloadedCount) = partial transfer.
    const val PARAM_WIFI_FILE_DOWNLOAD_CLEAR = 0x00.toByte()
    const val PARAM_DOWNLOAD_FINISH_NUN = 0x31.toByte()
    // Vendor manual shutter = 48 ('0'): saves to glasses storage, flashes LED.
    // Vendor AI shutter = 49 ('1'): streams image back over Bluetooth.
    const val PARAM_PHOTO_THUMBNAIL = 0x30
    const val PARAM_PHOTO_HIGH_QUALITY = 0x31
    // Vendor startRecord/stopRecord both send value 0 (RECORD_VIDEO); the command
    // id (35 vs 36) distinguishes start from stop. Do not use 1 here.
    const val PARAM_RECORD_START = 0x00
    const val PARAM_RECORD_STOP = 0x00
    const val PARAM_AUDIO_START = 0x01
    const val PARAM_AUDIO_STOP = 0x00
    const val PARAM_WIFI_AP = 0x30
    const val PARAM_WIFI_P2P = 0x31

    fun buildDatagram(commandId: Int, payload: ByteArray = byteArrayOf()): ByteArray {
        require(commandId in 0..0xFF) { "Eyevue command must fit in one byte" }
        require(payload.size <= 0xFFFD) { "Eyevue payload is too large" }
        val length = payload.size + 2
        val packet = ByteArray(5 + payload.size + 1)
        packet[0] = SOF_HI
        packet[1] = SOF_LO
        packet[2] = ((length shr 8) and 0xFF).toByte()
        packet[3] = (length and 0xFF).toByte()
        packet[4] = (commandId and 0xFF).toByte()
        payload.copyInto(packet, 5)
        packet[packet.size - 1] = crc(commandId, payload).toByte()
        return packet
    }

    /** Accepts both the outbound AB55 and the inbound AC55 header. */
    fun parseDatagram(packet: ByteArray): EyevueFrame {
        require(packet.size >= 6) { "Eyevue packet is too short" }
        require(isFrameStart(packet[0], packet[1])) { "Invalid Eyevue packet header" }
        val declaredLength = u16(packet[2], packet[3])
        require(declaredLength >= 2) { "Invalid Eyevue packet length: $declaredLength" }
        require(packet.size == declaredLength + 4) {
            "Eyevue packet length mismatch: declared=$declaredLength actual=${packet.size - 4}"
        }
        val commandId = packet[4].toInt() and 0xFF
        val payload = packet.copyOfRange(5, packet.size - 1)
        val expectedCrc = crc(commandId, payload)
        val actualCrc = packet.last().toInt() and 0xFF
        require(actualCrc == expectedCrc) { "Eyevue CRC mismatch: expected=$expectedCrc actual=$actualCrc" }
        return EyevueFrame(commandId, payload)
    }

    internal fun isFrameStart(first: Byte, second: Byte): Boolean =
        (first == SOF_HI || first == INBOUND_SOF_HI) && second == SOF_LO

    fun crc(commandId: Int, payload: ByteArray): Int {
        var result = commandId and 0xFF
        payload.forEach { result += it.toInt() and 0xFF }
        return result and 0xFF
    }

    fun valuePacket(commandId: Int, value: Int): ByteArray =
        buildDatagram(commandId, byteArrayOf((value and 0xFF).toByte()))

    fun twoValuePacket(commandId: Int, first: Int, second: Int): ByteArray =
        buildDatagram(commandId, byteArrayOf((first and 0xFF).toByte(), (second and 0xFF).toByte()))

    fun buildGetCustomerPacket(): ByteArray = buildDatagram(CMD_GET_CUSTOMER)
    fun buildGetBatteryPacket(): ByteArray = valuePacket(CMD_GET_BATTERY, 0)
    fun buildGetCapacityPacket(): ByteArray = valuePacket(CMD_GET_CAPACITY, 0)
    fun buildGetDeviceStatusPacket(): ByteArray = valuePacket(CMD_GET_DEVICE_STATUS, 0)
    fun buildGetDeviceInfoPacket(): ByteArray = valuePacket(CMD_GET_DEVICE_INFO, 0)
    fun buildGetMediaCountPacket(): ByteArray = valuePacket(CMD_GET_MEDIA_COUNT, 0)
    fun buildGetVolumePacket(): ByteArray = valuePacket(CMD_GET_VOLUME, 0)

    fun buildGetWifiInfoPacket(p2p: Boolean = false): ByteArray =
        valuePacket(CMD_GET_WIFI_INFO, if (p2p) PARAM_WIFI_P2P else PARAM_WIFI_AP)

    fun buildPhotoPacket(highQuality: Boolean): ByteArray =
        valuePacket(CMD_TAKE_PHOTO, if (highQuality) PARAM_PHOTO_HIGH_QUALITY else PARAM_PHOTO_THUMBNAIL)

    fun buildStartVideoPacket(): ByteArray = valuePacket(CMD_RECORD_VIDEO, PARAM_RECORD_START)
    fun buildStopVideoPacket(): ByteArray = valuePacket(CMD_STOP_RECORD, PARAM_RECORD_STOP)

    fun buildAudioPacket(start: Boolean): ByteArray =
        valuePacket(CMD_RECORD_AUDIO, if (start) PARAM_AUDIO_START else PARAM_AUDIO_STOP)

    fun buildFinishTransferPacket(): ByteArray =
        buildDatagram(CMD_FILE_DOWNLOAD_FINISH, byteArrayOf(PARAM_DOWNLOAD_FINISH, 0x01))

    /**
     * Successful sync: tell the glasses to delete the transferred files,
     * mirroring vendor stopP2pWifiConnect when downloaded == total.
     * Without this the glasses keep everything and the count never drops.
     */
    fun buildFinishTransferAndClearPacket(): ByteArray =
        buildDatagram(CMD_FILE_DOWNLOAD_FINISH, byteArrayOf(PARAM_DOWNLOAD_FINISH, PARAM_WIFI_FILE_DOWNLOAD_CLEAR))

    /** Partial sync: report how many files arrived, glasses keep the rest. */
    fun buildFinishTransferPartialPacket(downloaded: Int): ByteArray =
        buildDatagram(CMD_FILE_DOWNLOAD_FINISH, byteArrayOf(PARAM_DOWNLOAD_FINISH_NUN, (downloaded and 0xFF).toByte()))

    fun buildWearDetectionPacket(enabled: Boolean): ByteArray =
        valuePacket(CMD_WEAR_DETECT, if (enabled) 0x31 else 0x30)

    fun buildStopVoiceRecognitionPacket(): ByteArray = valuePacket(CMD_STOP_VOICE_RECOGNITION, 0)

    /** `AB 55 00 03 57 00 57`: the glasses stream their microphone as 40-byte Opus packets. */
    fun buildStartVoiceStreamPacket(): ByteArray = valuePacket(CMD_START_VOICE_STREAM, 0)

    fun buildGetVoiceAssistantStatusPacket(): ByteArray = valuePacket(CMD_GET_VOICE_ASSISTANT_STATUS, 0)

    fun buildSetVoiceAssistantStatusPacket(
        localOfflineSpeechEnabled: Boolean,
        aiWakeWordEnabled: Boolean,
    ): ByteArray {
        var value = if (localOfflineSpeechEnabled) 0 else 1
        if (!aiWakeWordEnabled) value = value or 2
        return valuePacket(CMD_SET_VOICE_ASSISTANT_STATUS, value)
    }

    fun buildRecordDurationPacket(seconds: Int): ByteArray =
        twoValuePacket(CMD_RECORD_TIME, seconds shr 8, seconds)

    /** Sets the glasses clock to the device's local wall time at [epochMillis]. */
    fun buildSetTimePacket(
        epochMillis: Long = platformCurrentTimeMillis(),
        utcOffsetMinutes: Int = platformUtcOffsetMinutes(epochMillis),
    ): ByteArray {
        val local = epochMillis + utcOffsetMinutes * 60_000L
        val days = local.floorDiv(86_400_000L)
        val secondOfDay = (local.mod(86_400_000L) / 1000L).toInt()
        // Proleptic Gregorian date from days since 1970-01-01 (H. Hinnant, civil_from_days).
        val z = days + 719_468L
        val era = z.floorDiv(146_097L)
        val dayOfEra = z - era * 146_097L
        val yearOfEra = (dayOfEra - dayOfEra / 1_460L + dayOfEra / 36_524L - dayOfEra / 146_096L) / 365L
        val dayOfYear = dayOfEra - (365L * yearOfEra + yearOfEra / 4L - yearOfEra / 100L)
        val shiftedMonth = (5L * dayOfYear + 2L) / 153L
        val day = (dayOfYear - (153L * shiftedMonth + 2L) / 5L + 1L).toInt()
        val month = (if (shiftedMonth < 10L) shiftedMonth + 3L else shiftedMonth - 9L).toInt()
        val year = (yearOfEra + era * 400L + if (month <= 2) 1L else 0L).toInt()
        return buildSetTimePacket(year, month, day, secondOfDay / 3600, secondOfDay / 60 % 60, secondOfDay % 60)
    }

    /** Local calendar fields (month 1-12). */
    fun buildSetTimePacket(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int): ByteArray =
        buildDatagram(
            CMD_SET_TIME,
            byteArrayOf((year - 2000).toByte(), month.toByte(), day.toByte(), hour.toByte(), minute.toByte(), second.toByte()),
        )

    fun parseBattery(frame: EyevueFrame): EyevueBattery? = when (frame.commandId) {
        CMD_GET_BATTERY -> if (frame.payload.size < 2) null else EyevueBattery(
            percent = (frame.payload[0].toInt() and 0x0F) * 10 + (frame.payload[1].toInt() and 0x0F),
            isCharging = frame.payload.getOrNull(2)?.toInt() == 1,
        )
        CMD_RECEIVE_BATTERY -> if (frame.payload.size < 2) null else EyevueBattery(
            percent = frame.payload[1].toInt() and 0xFF,
            isCharging = frame.payload[0].toInt() == 1,
        )
        else -> null
    }

    fun parseWifiSsid(frame: EyevueFrame): String? {
        if (frame.commandId != CMD_RECEIVE_WIFI_INFO || frame.payload.isEmpty()) return null
        return frame.payload.decodeToString().trim { it <= ' ' || it == '\u0000' }.takeIf { it.isNotBlank() }
    }

    fun parseCustomer(frame: EyevueFrame): EyevueCustomer? {
        if (frame.commandId != CMD_RECEIVE_CUSTOMER || frame.payload.size < 8) return null
        fun readPart(offset: Int): String =
            frame.payload.copyOfRange(offset, offset + 4).filter { it.toInt() != 0 }.toByteArray().decodeToString()
        return EyevueCustomer(project = readPart(0), customer = readPart(4))
    }

    fun parseVoiceAssistantStatus(frame: EyevueFrame): EyevueVoiceAssistantStatus? {
        if (frame.commandId != CMD_GET_VOICE_ASSISTANT_STATUS || frame.payload.isEmpty()) return null
        val value = frame.payload[0].toInt() and 0xFF
        return EyevueVoiceAssistantStatus(
            localOfflineSpeechEnabled = value and 1 == 0,
            aiWakeWordEnabled = value and 2 == 0,
        )
    }

    /** Start Live streaming over AP mode. */
    fun buildStartLiveApPacket(): ByteArray = buildDatagram(CMD_APP_LIVE, byteArrayOf(PARAM_LIVE_AP))

    /** Start Live streaming over P2P mode. */
    fun buildStartLiveP2pPacket(): ByteArray = buildDatagram(CMD_APP_LIVE, byteArrayOf(PARAM_LIVE_P2P))

    /** Stop live stream / complete file transfer. */
    fun buildExitLivePacket(): ByteArray = buildFinishTransferPacket()

    /** Homescreen/manual shutter `AB 55 00 03 22 30 52`: saves to glasses storage and flashes the LED. */
    fun buildManualPhotoPacket(): ByteArray = buildPhotoPacket(highQuality = false)

    /** AI shutter `AB 55 00 03 22 31 53`: streams the image back over Bluetooth instead of saving. */
    fun buildAiPhotoPacket(): ByteArray = buildPhotoPacket(highQuality = true)

    /** Homescreen photo snapshot (manual shutter). */
    fun buildTakePhotoPacket(): ByteArray = buildManualPhotoPacket()

    /** Start video recording. */
    fun buildRecordVideoPacket(): ByteArray = buildStartVideoPacket()

    /** Stop video recording. */
    fun buildStopRecordPacket(): ByteArray = buildStopVideoPacket()

    /** Primary HTTP index URL (SK series P2P XML index). */
    fun mediaIndexUrl(deviceIp: String) = "http://$deviceIp/?custom=1&cmd=3001&par=1"

    /** Filenames from the glasses' XML index (NAME/FPATH tags) or a plain list. */
    fun parseMediaList(content: String): List<String> {
        val tagged = Regex("<(?:NAME|FPATH)>([^<]+)</(?:NAME|FPATH)>", RegexOption.IGNORE_CASE)
            .findAll(content)
            .map { it.groupValues[1].trim() }
            .toList()
        val candidates = tagged.ifEmpty { content.lines().map(String::trim) }
        return candidates
            .filter { name -> MEDIA_EXTENSIONS.any { name.endsWith(it, ignoreCase = true) } }
            .map { it.substringAfterLast('\\').substringAfterLast('/') }
            .distinct()
    }

    private val MEDIA_EXTENSIONS = listOf(".jpg", ".jpeg", ".mp4", ".opus")

    private fun u16(high: Byte, low: Byte) = ((high.toInt() and 0xFF) shl 8) or (low.toInt() and 0xFF)
}

/** Buffers BLE notifications so frames split across ATT packets decode safely. */
class EyevueFrameDecoder {
    private var buffer = ByteArray(0)

    fun append(chunk: ByteArray): List<EyevueFrame> {
        if (chunk.isEmpty()) return emptyList()
        val bytes = buffer + chunk
        val frames = mutableListOf<EyevueFrame>()
        var cursor = 0
        while (true) {
            while (cursor + 1 < bytes.size && !EyevueProtocol.isFrameStart(bytes[cursor], bytes[cursor + 1])) {
                cursor++
            }
            if (bytes.size - cursor < 4) break
            val length = ((bytes[cursor + 2].toInt() and 0xFF) shl 8) or (bytes[cursor + 3].toInt() and 0xFF)
            if (length < 2) {
                cursor++
                continue
            }
            val frameSize = length + 4
            if (bytes.size - cursor < frameSize) break
            runCatching { EyevueProtocol.parseDatagram(bytes.copyOfRange(cursor, cursor + frameSize)) }
                .onSuccess(frames::add)
            cursor += frameSize
        }
        buffer = bytes.copyOfRange(cursor, bytes.size)
        return frames
    }

    fun reset() {
        buffer = ByteArray(0)
    }
}

/**
 * One AA15 file-channel frame as the M89-S sends it.
 *
 * `52 58 lenH lenL cmd payload.. crc8 crc16H crc16L`, `len = payload.size + 2` (`len` therefore
 * covers command + payload + crc8) and the frame is `len + 6` bytes, so the payload starts at 5.
 * The vendor parses every notify this way (`v05.recoverBytesToDatagram`: cmd at index 4, payload
 * `5 .. size-4`, three trailing CRC bytes) and only ever needs one frame per notify.
 */
data class EyevueRxFrame(
    val commandId: Int,
    val payload: ByteArray,
    /** False when the notify came without the `52 58` header (legacy raw 0x97/0x98/0x99 stream). */
    val framed: Boolean,
    /** `crc8 == (cmd + sum(payload)) & 0xFF`, the same checksum the glasses use outbound. */
    val crcOk: Boolean,
    val raw: ByteArray,
)

/**
 * Splits the AA15 photo channel into the vendor's `RX` (`52 58`) frames.
 *
 * A notify usually carries exactly one frame, but the decoder also joins a frame split across
 * notifies and separates several frames packed into one notify, so a chunk boundary can never
 * leak header bytes into the image. A notify with no `52 58` anywhere is treated as one legacy
 * frame, which keeps the older raw `0x97/0x98/0x99` Eyevue firmware working.
 */
class EyevueRxFrameDecoder(private val maxFrameBytes: Int = 0xFFFF) {
    private var buffer = ByteArray(0)

    fun append(chunk: ByteArray): List<EyevueRxFrame> {
        if (chunk.isEmpty()) return emptyList()
        buffer += chunk
        val frames = mutableListOf<EyevueRxFrame>()
        var cursor = 0
        while (true) {
            if (buffer.size - cursor < 6) break
            if (!isMagic(cursor)) {
                // Not an RX stream: the vendor and older firmware send a bare frame per notify
                // (cmd at index 4, payload to size-4). Never scan ahead for a header inside image
                // bytes, a 0x52 0x58 pair can occur there by chance.
                frames += legacyFrame(buffer.copyOfRange(cursor, buffer.size))
                cursor = buffer.size
                break
            }
            val length = ((buffer[cursor + 2].toInt() and 0xFF) shl 8) or (buffer[cursor + 3].toInt() and 0xFF)
            val frameSize = length + RX_FRAME_OVERHEAD
            if (length < 2 || frameSize > maxFrameBytes) {
                cursor += 2
                continue
            }
            if (buffer.size - cursor < frameSize) break
            val frame = parseFramed(buffer.copyOfRange(cursor, cursor + frameSize))
            if (!frame.crcOk) {
                // A 52 58 that is not a real header (image bytes can contain it): treat the whole
                // notify the way the vendor does, one bare frame.
                frames += legacyFrame(buffer.copyOfRange(cursor, buffer.size))
                cursor = buffer.size
                break
            }
            frames += frame
            cursor += frameSize
        }
        buffer = buffer.copyOfRange(cursor, buffer.size)
        if (buffer.size > MAX_BUFFER_BYTES) buffer = buffer.copyOfRange(buffer.size - MAX_BUFFER_BYTES, buffer.size)
        return frames
    }

    fun reset() {
        buffer = ByteArray(0)
    }

    private fun isMagic(at: Int): Boolean =
        buffer[at] == RX_MAGIC_HI.toByte() && buffer[at + 1] == RX_MAGIC_LO.toByte()

    private fun parseFramed(raw: ByteArray): EyevueRxFrame {
        val commandId = raw[4].toInt() and 0xFF
        val payload = raw.copyOfRange(RX_HEADER_BYTES, raw.size - RX_TRAILER_BYTES)
        var sum = commandId
        payload.forEach { sum += it.toInt() and 0xFF }
        val crcOk = (sum and 0xFF) == (raw[raw.size - RX_TRAILER_BYTES].toInt() and 0xFF)
        return EyevueRxFrame(commandId, payload, framed = true, crcOk = crcOk, raw = raw)
    }

    private fun legacyFrame(raw: ByteArray): EyevueRxFrame {
        if (raw.size < 8) return EyevueRxFrame(-1, ByteArray(0), framed = false, crcOk = false, raw = raw)
        val commandId = raw[4].toInt() and 0xFF
        val payload = raw.copyOfRange(RX_HEADER_BYTES, raw.size - RX_TRAILER_BYTES)
        return EyevueRxFrame(commandId, payload, framed = false, crcOk = false, raw = raw)
    }

    private companion object {
        const val RX_MAGIC_HI = 0x52
        const val RX_MAGIC_LO = 0x58
        /** header (2 magic + 2 length + 1 command) */
        const val RX_HEADER_BYTES = 5
        /** crc8 + crc16 */
        const val RX_TRAILER_BYTES = 3
        /** frame size = len + 6: the 4 header bytes before the length field and the 2 crc16 bytes after it. */
        const val RX_FRAME_OVERHEAD = 6
        const val MAX_BUFFER_BYTES = 64 * 1024
    }
}

/**
 * Reassembles the AA15 photo stream used by the vendor's AI-photo path.
 *
 * The vendor app takes the whole notify as one frame, drops three trailing CRC bytes and, for a
 * chunk, the four-byte chunk address after the command. The image it writes is exactly this
 * concatenation, so the container has to be found there. Two things are added here:
 * real frame framing (see [EyevueRxFrameDecoder]) and a container probe: the four-byte chunk
 * address is what the vendor assumes, but a firmware that streams the image without it, or with
 * a different prefix, is recovered by trying the plausible prefix sizes and keeping the assembly
 * that actually starts with a JPEG/PNG signature and ends with its terminator.
 */
class EyevuePhotoAssembler(private val maxImageBytes: Int = GlassesPhotoLimits.MAX_IMAGE_BYTES) {
    private val lock = SynchronizedObject()
    private val decoder = EyevueRxFrameDecoder()
    private val chunks = mutableListOf<ByteArray>()
    private var size = 0
    private var receiving = false
    private var announcedBytes = 0
    private var frameCount = 0
    private var crcGood = 0
    private var starts = 0
    private var firstFrameHex: String? = null
    private var verdict: String = "none"
    private var chosenPrefix = PHOTO_CHUNK_PREFIX_BYTES
    private var container: String = "none"
    private var imageSize = 0
    private var imageHead: String = "none"
    private var imageTail: String = "none"

    /** One-line account of the stream so far, appended to capture diagnostics. */
    val diagnostics: String get() = synchronized(lock) {
        buildString {
            append("rx[frames=").append(frameCount)
            append(" crc=").append(crcGood).append('/').append(frameCount)
            append(" starts=").append(starts)
            append(" chunks=").append(chunks.size)
            append(" payloadBytes=").append(chunks.sumOf { it.size })
            append(" declared=").append(announcedBytes)
            append(" prefix=").append(chosenPrefix)
            append(" size=").append(imageSize)
            append(" container=").append(container)
            append(" ").append(verdict)
            append(" head=").append(imageHead)
            append(" tail=").append(imageTail)
            append(" unwrappedFirst=").append(firstFrameHex ?: "none")
            append(']')
        }
    }

    fun append(packet: ByteArray): ByteArray? {
        return synchronized(lock) {
            var finished: ByteArray? = null
            decoder.append(packet).forEach { frame ->
                if (frame.commandId < 0) return@forEach
                frameCount++
                if (frame.crcOk) crcGood++
                if (firstFrameHex == null) firstFrameHex = hexPreview(frame.raw, 16)
                when (frame.commandId) {
                    EyevueProtocol.CMD_RECEIVE_PHOTO_DATA_START -> {
                        clear()
                        receiving = true
                        starts++
                        announcedBytes = bigEndian32(frame.payload, 0)
                    }
                    EyevueProtocol.CMD_RECEIVE_PHOTO_DATA -> {
                        if (!receiving) return@forEach
                        val payload = frame.payload
                        val dataBytes = (payload.size - PHOTO_CHUNK_PREFIX_BYTES).coerceAtLeast(0)
                        if (size + dataBytes > maxImageBytes) {
                            // A runaway or corrupt stream must not grow the buffer.
                            clear()
                            receiving = false
                            verdict = "overflow"
                            imageSize = 0
                            imageHead = "none"
                            imageTail = "none"
                            return@forEach
                        }
                        chunks += payload
                        size += dataBytes
                    }
                    EyevueProtocol.CMD_RECEIVE_PHOTO_DATA_END -> {
                        if (!receiving) return@forEach
                        receiving = false
                        finished = finish()
                    }
                    else -> Unit // e.g. 0x9B status frames between chunks
                }
            }
            finished
        }
    }

    /** A new capture starts clean: buffer, counters and the last report all belong to one photo. */
    fun reset() {
        synchronized(lock) {
            receiving = false
            clear()
            // Only a fresh capture drops the decoder buffer; a mid-stream 0x97 must keep a frame
            // that was split across notifications.
            decoder.reset()
            frameCount = 0
            crcGood = 0
            starts = 0
            announcedBytes = 0
            firstFrameHex = null
            verdict = "none"
            chosenPrefix = PHOTO_CHUNK_PREFIX_BYTES
            container = "none"
            imageSize = 0
            imageHead = "none"
            imageTail = "none"
        }
    }

    private fun clear() {
        chunks.clear()
        size = 0
    }

    private fun finish(): ByteArray? {
        val payloads = chunks.toList()
        var best: ByteArray? = null
        var bestScore = 0
        var bestPrefix = PHOTO_CHUNK_PREFIX_BYTES
        var bestContainer = "none"
        for (prefix in PHOTO_CHUNK_PREFIXES) {
            val joined = join(payloads, prefix) ?: continue
            if (joined.isEmpty() || joined.size > maxImageBytes) continue
            val slice = containerSlice(joined)
            if (slice.score > bestScore) {
                bestScore = slice.score
                best = slice.bytes
                bestPrefix = prefix
                bestContainer = slice.container
            }
            if (bestScore >= 5) break // complete container starting at byte 0
        }
        if (best == null) {
            // No container signature anywhere: hand the vendor-exact assembly over anyway so the
            // bitmap decoder gets its own chance, and say so in the diagnostics.
            best = join(payloads, PHOTO_CHUNK_PREFIX_BYTES)?.takeIf { it.isNotEmpty() }
            bestPrefix = PHOTO_CHUNK_PREFIX_BYTES
        }
        verdict = when {
            bestScore >= 5 -> "ok"
            bestScore > 0 -> "partial"
            best == null -> "empty"
            else -> "no-magic"
        }
        chosenPrefix = bestPrefix
        container = bestContainer
        imageSize = best?.size ?: 0
        imageHead = best?.let { hexPreview(it, 12) } ?: "none"
        imageTail = best?.let { hexPreviewTail(it, 8) } ?: "none"
        return best
    }

    private fun join(payloads: List<ByteArray>, prefix: Int): ByteArray? {
        if (payloads.any { it.size < prefix }) return null
        val joined = ByteArray(payloads.sumOf { it.size - prefix })
        var offset = 0
        payloads.forEach { payload ->
            val length = payload.size - prefix
            payload.copyInto(joined, offset, prefix, payload.size)
            offset += length
        }
        return joined
    }

    private fun bigEndian32(payload: ByteArray, offset: Int): Int {
        if (payload.size < offset + 4) return 0
        return ((payload[offset].toInt() and 0xFF) shl 24) or
            ((payload[offset + 1].toInt() and 0xFF) shl 16) or
            ((payload[offset + 2].toInt() and 0xFF) shl 8) or
            (payload[offset + 3].toInt() and 0xFF)
    }

    private class Slice(val bytes: ByteArray, val container: String, val score: Int)

    /** Trims leading noise up to the container signature and trailing noise after its terminator. */
    private fun containerSlice(bytes: ByteArray): Slice {
        val jpegStart = jpegStart(bytes)
        if (jpegStart >= 0) {
            val end = jpegEnd(bytes, jpegStart)
            val slice = bytes.copyOfRange(jpegStart, if (end > 0) end else bytes.size)
            var score = 2
            if (jpegStart == 0) score += 2
            if (end > 0) score += 1
            return Slice(slice, "jpeg", score)
        }
        val pngStart = pngStart(bytes)
        if (pngStart >= 0) {
            val end = pngEnd(bytes, pngStart)
            val slice = bytes.copyOfRange(pngStart, if (end > 0) end else bytes.size)
            var score = 2
            if (pngStart == 0) score += 2
            if (end > 0) score += 1
            return Slice(slice, "png", score)
        }
        return Slice(bytes, "none", 0)
    }

    private fun jpegStart(bytes: ByteArray): Int {
        val limit = (bytes.size - 3).coerceAtMost(CONTAINER_SEARCH_BYTES)
        var i = 0
        while (i <= limit) {
            if (bytes[i] == 0xFF.toByte() && bytes[i + 1] == 0xD8.toByte() && bytes[i + 2] == 0xFF.toByte()) return i
            i++
        }
        return -1
    }

    private fun jpegEnd(bytes: ByteArray, from: Int): Int {
        var i = bytes.size - 2
        while (i > from) {
            if (bytes[i] == 0xFF.toByte() && bytes[i + 1] == 0xD9.toByte()) return i + 2
            i--
        }
        return -1
    }

    private fun pngStart(bytes: ByteArray): Int {
        val signature = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val limit = (bytes.size - signature.size).coerceAtMost(CONTAINER_SEARCH_BYTES)
        var i = 0
        while (i <= limit) {
            if (signature.indices.all { bytes[i + it] == signature[it] }) return i
            i++
        }
        return -1
    }

    private fun pngEnd(bytes: ByteArray, from: Int): Int {
        val iend = byteArrayOf(0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte())
        var i = bytes.size - iend.size
        while (i > from) {
            if (iend.indices.all { bytes[i + it] == iend[it] }) return i + iend.size
            i--
        }
        return -1
    }

    private companion object {
        /** The vendor skips this four-byte chunk address after the command of a 0x98 frame. */
        const val PHOTO_CHUNK_PREFIX_BYTES = 4
        /** Tried in order until an assembly shows an image container. */
        val PHOTO_CHUNK_PREFIXES = intArrayOf(4, 0, 2, 8, 1)
        /** How far into the assembly a container signature may hide. */
        const val CONTAINER_SEARCH_BYTES = 512
    }
}


/** Uppercase hex of the first [count] bytes, platform independent (commonMain has no String.format). */
private fun hexPreview(bytes: ByteArray, count: Int): String {
    val size = minOf(count, bytes.size)
    val out = StringBuilder(size * 2)
    for (i in 0 until size) out.appendHexByte(bytes[i])
    return out.toString()
}

private fun hexPreviewTail(bytes: ByteArray, count: Int): String {
    val size = minOf(count, bytes.size)
    val out = StringBuilder(size * 2)
    for (i in bytes.size - size until bytes.size) out.appendHexByte(bytes[i])
    return out.toString()
}

private const val HEX_DIGITS = "0123456789ABCDEF"

private fun StringBuilder.appendHexByte(value: Byte): StringBuilder {
    val v = value.toInt() and 0xFF
    append(HEX_DIGITS[v ushr 4]).append(HEX_DIGITS[v and 0x0F])
    return this
}
