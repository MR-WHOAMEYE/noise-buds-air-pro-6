package com.example.ble

import com.example.ble.NoiseBleDecoder.toHexString
import java.util.UUID

/**
 * Pure-Kotlin protocol specification, SDP UUID filter, and framed stream parser for
 * Noise Air Buds Pro 6 Classic Bluetooth RFCOMM battery telemetry.
 *
 * Configured vendor service UUID : df21fe2c-2515-4fdb-8886-f12c4d67927c
 * Expected SDP channel           : 17 (DLCI 0x23) — resolved via public Android SDP UUID APIs
 * Query command (6 bytes)        : 03 08 00 02 01 24
 * Status frame                   : 03 01 00 03 ... (recognized & skipped; never battery %)
 * Identification frame (10 bytes): 03 02 00 06 [6-byte MAC]
 * Battery response (7 bytes)     : 03 03 00 03 [LEFT] [RIGHT] [CASE] (valid range 0x00..0x64)
 */
object RfcommBatteryProtocol {

    const val SERVICE_UUID_STRING: String = "df21fe2c-2515-4fdb-8886-f12c4d67927c"
    val SERVICE_UUID: UUID = UUID.fromString(SERVICE_UUID_STRING)

    const val EXPECTED_SDP_CHANNEL: Int = 17
    const val EXPECTED_DLCI: Int = 0x23
    const val DEFAULT_TARGET_MAC: String = NoiseBleDecoder.DEFAULT_MAC_ADDRESS

    const val FRAME_HEADER_BYTE: Int = 0x03
    const val FRAME_TYPE_STATUS: Int = 0x01
    const val FRAME_TYPE_IDENTIFICATION: Int = 0x02
    const val FRAME_TYPE_BATTERY: Int = 0x03
    const val FRAME_HEADER_SIZE: Int = 4

    const val IDENTIFICATION_PAYLOAD_LENGTH: Int = 6
    const val BATTERY_PAYLOAD_LENGTH: Int = 3

    const val MIN_VALID_BATTERY_BYTE: Int = 0x00
    const val MAX_VALID_BATTERY_BYTE: Int = 0x64 // 100

    const val MAX_BUFFER_SIZE_BYTES: Int = 1024
    const val MAX_FRAME_PAYLOAD_LENGTH: Int = 256

    /**
     * Exact 6-byte phone-to-earbuds battery query command: 03 08 00 02 01 24
     */
    val QUERY_COMMAND_BYTES: ByteArray = byteArrayOf(
        0x03, 0x08, 0x00, 0x02, 0x01, 0x24
    )
    const val QUERY_COMMAND_HEX: String = "03 08 00 02 01 24"

    /**
     * Validates a single RFCOMM battery byte.
     * Only 0x00..0x64 (0..100) is valid. Out-of-range bytes return null — NEVER clamped to 100
     * or converted to 0.
     */
    fun parseBatteryPercentageByte(rawByte: Int): Int? {
        val value = rawByte and 0xFF
        return if (value in MIN_VALID_BATTERY_BYTE..MAX_VALID_BATTERY_BYTE) value else null
    }

    /**
     * Formats 6 raw MAC address bytes as uppercase colon-delimited hex ("08:12:87:BD:4E:CC").
     */
    fun formatMacBytes(bytes: ByteArray, offset: Int = 0): String? {
        if (offset < 0 || bytes.size - offset < IDENTIFICATION_PAYLOAD_LENGTH) return null
        return buildString(17) {
            for (i in 0 until IDENTIFICATION_PAYLOAD_LENGTH) {
                if (i > 0) append(':')
                append("%02X".format(bytes[offset + i].toInt() and 0xFF))
            }
        }
    }
}

/**
 * Validated RFCOMM battery snapshot fed into [com.example.data.HybridBatteryMerger] and
 * [com.example.data.BatteryRepository].
 *
 * Includes [queryStartedAt] alongside [receivedAt] so a delayed asynchronous RFCOMM response
 * that started BEFORE a newer direct numeric BLE packet can never overwrite the newer BLE value.
 */
data class RfcommBatterySnapshot(
    val targetMacAddress: String,
    val leftPercentage: Int?,
    val rightPercentage: Int?,
    val casePercentage: Int?,
    val receivedAt: Long,
    val identityValidated: Boolean,
    val queryStartedAt: Long = receivedAt
) {
    val hasAnyValidPercentage: Boolean
        get() = leftPercentage != null || rightPercentage != null || casePercentage != null

    val effectiveOrderingTimestamp: Long
        get() = if (queryStartedAt > 0L) queryStartedAt else receivedAt
}

enum class RfcommSdpStatus(val displayLabel: String) {
    NOT_STARTED("Not Started"),
    DISCOVERING("Discovering"),
    FOUND_TARGET_UUID("Vendor UUID Found"),
    CACHED_FALLBACK("Stale/Empty Cache (Direct UUID)"),
    UUID_NOT_FOUND("Vendor UUID Not Found"),
    UNAVAILABLE("Unavailable")
}

enum class RfcommConnectionMethod(val displayLabel: String) {
    NONE("None"),
    SECURE("Secure RFCOMM"),
    INSECURE_FALLBACK("Insecure Fallback")
}

enum class RfcommConnectionStatus(val displayLabel: String) {
    IDLE("Idle"),
    PERMISSION_DENIED("Permission Denied"),
    BLUETOOTH_DISABLED("Bluetooth Disabled"),
    DEVICE_NOT_BONDED("Not Bonded"),
    CONNECTING("Connecting"),
    CONNECTED("Connected"),
    QUERYING("Querying"),
    SUCCESS("Telemetry Received"),
    TIMEOUT("Timeout"),
    FAILED("Failed"),
    UNAVAILABLE("Unavailable"),
    RATE_LIMITED("Cooldown Active")
}

/**
 * Complete RFCOMM & SDP diagnostic snapshot rendered in the BLE Inspector screen.
 * Distinguishes configured UUID, expected channel 17, discovered UUIDs, connection success,
 * and parsed telemetry cleanly without ever conflating UUID discovery with connection or
 * connection with verified channel mapping / battery telemetry.
 */
data class RfcommDiagnosticsSnapshot(
    // Bluetooth Device
    val targetMacAddress: String = "",
    val isBluetoothEnabled: Boolean = false,
    val hasConnectPermission: Boolean = false,
    val isTargetBonded: Boolean = false,
    // SDP
    val sdpStatus: RfcommSdpStatus = RfcommSdpStatus.NOT_STARTED,
    val discoveredUuids: List<String> = emptyList(),
    val expectedVendorUuid: String = RfcommBatteryProtocol.SERVICE_UUID_STRING,
    val expectedUuidFound: Boolean = false,
    val expectedChannel: Int = RfcommBatteryProtocol.EXPECTED_SDP_CHANNEL,
    val channelMappingVerified: Boolean = false,
    val lastDiscoveryTimestamp: Long = 0L,
    // RFCOMM Connection
    val connectionStatus: RfcommConnectionStatus = RfcommConnectionStatus.IDLE,
    val connectionMethod: RfcommConnectionMethod = RfcommConnectionMethod.NONE,
    val configuredServiceUuid: String = RfcommBatteryProtocol.SERVICE_UUID_STRING,
    val lastConnectionAttemptAt: Long = 0L,
    val lastConnectionError: String = "",
    // Query & Raw Frames
    val lastQueryTimestamp: Long = 0L,
    val lastSuccessfulQueryTimestamp: Long = 0L,
    val queryDurationMs: Long = 0L,
    val cooldownUntilTimestamp: Long = 0L,
    val consecutiveFailures: Int = 0,
    val rawQueryFrameHex: String = RfcommBatteryProtocol.QUERY_COMMAND_HEX,
    val rawStatusFrameHex: String = "",
    val rawIdentificationFrameHex: String = "",
    val rawBatteryResponseHex: String = "",
    // Parsed Telemetry
    val lastSnapshot: RfcommBatterySnapshot? = null
) {
    fun cooldownRemainingMs(nowMillis: Long): Long =
        (cooldownUntilTimestamp - nowMillis).coerceAtLeast(0L)
}

/**
 * Classifies and selects the configured Noise telemetry UUID from Bluetooth SDP UUID arrays.
 * Strictly ignores SPP, OTA, BESOTA, A2DP, Hands-Free, Headset, AVRCP, and all unrelated UUIDs —
 * never using any unrelated UUID as a connection fallback.
 */
object RfcommSdpUuidSelector {

    enum class IgnoredUuidCategory {
        SPP,
        OTA,
        BESOTA,
        A2DP,
        HANDS_FREE,
        HEADSET,
        AVRCP,
        OTHER
    }

    data class IgnoredUuidEntry(
        val uuid: String,
        val category: IgnoredUuidCategory
    )

    data class SdpSelectionResult(
        val normalizedDiscoveredUuids: List<String>,
        val expectedUuidFound: Boolean,
        val selectedConnectUuid: String,
        val usedStaleCacheDirectAttempt: Boolean,
        val ignoredEntries: List<IgnoredUuidEntry>
    )

    private val SPP_UUIDS = setOf(
        "00001101-0000-1000-8000-00805f9b34fb"
    )
    private val A2DP_UUIDS = setOf(
        "0000110a-0000-1000-8000-00805f9b34fb",
        "0000110b-0000-1000-8000-00805f9b34fb",
        "0000110d-0000-1000-8000-00805f9b34fb"
    )
    private val HANDS_FREE_UUIDS = setOf(
        "0000111e-0000-1000-8000-00805f9b34fb",
        "0000111f-0000-1000-8000-00805f9b34fb"
    )
    private val HEADSET_UUIDS = setOf(
        "00001108-0000-1000-8000-00805f9b34fb",
        "00001112-0000-1000-8000-00805f9b34fb",
        "00001131-0000-1000-8000-00805f9b34fb"
    )
    private val AVRCP_UUIDS = setOf(
        "0000110c-0000-1000-8000-00805f9b34fb",
        "0000110e-0000-1000-8000-00805f9b34fb",
        "0000110f-0000-1000-8000-00805f9b34fb"
    )
    // Known BES / generic OTA service UUIDs observed on BES chipset earbuds
    private val BESOTA_UUIDS = setOf(
        "66666666-6666-6666-6666-666666666666",
        "02000200-0200-0200-0200-020002000200",
        "0000fe04-0000-1000-8000-00805f9b34fb"
    )
    private val OTA_UUIDS = setOf(
        "0000fe59-0000-1000-8000-00805f9b34fb",
        "8e400001-f315-4f60-9fb8-838830daea50",
        "f000ffc0-0451-4000-b000-000000000000"
    )

    fun classifyIgnoredUuid(normalizedUuid: String): IgnoredUuidCategory = when {
        normalizedUuid in SPP_UUIDS -> IgnoredUuidCategory.SPP
        normalizedUuid in A2DP_UUIDS -> IgnoredUuidCategory.A2DP
        normalizedUuid in HANDS_FREE_UUIDS -> IgnoredUuidCategory.HANDS_FREE
        normalizedUuid in HEADSET_UUIDS -> IgnoredUuidCategory.HEADSET
        normalizedUuid in AVRCP_UUIDS -> IgnoredUuidCategory.AVRCP
        normalizedUuid in BESOTA_UUIDS || normalizedUuid.contains("66666666") -> IgnoredUuidCategory.BESOTA
        normalizedUuid in OTA_UUIDS -> IgnoredUuidCategory.OTA
        else -> IgnoredUuidCategory.OTHER
    }

    /**
     * Deduplicates discovered UUIDs, filters out all non-telemetry services, and selects ONLY
     * [RfcommBatteryProtocol.SERVICE_UUID_STRING]. Even if the local SDP UUID cache is stale or
     * empty, returns the configured telemetry UUID for a direct public UUID connection attempt
     * (never falling back to SPP/OTA/BESOTA/A2DP/Hands-Free/HSP/AVRCP).
     */
    fun selectTelemetryUuid(rawUuids: Collection<String>?): SdpSelectionResult {
        val target = RfcommBatteryProtocol.SERVICE_UUID_STRING.lowercase()
        val seen = LinkedHashSet<String>()
        rawUuids.orEmpty().forEach { candidate ->
            val trimmed = candidate.trim().lowercase()
            if (trimmed.isNotEmpty() && isValidUuidString(trimmed)) {
                seen.add(trimmed)
            }
        }

        val normalizedList = seen.toList()
        val foundExpected = normalizedList.any { it == target }
        val ignored = normalizedList
            .filter { it != target }
            .map { IgnoredUuidEntry(uuid = it, category = classifyIgnoredUuid(it)) }

        return SdpSelectionResult(
            normalizedDiscoveredUuids = normalizedList,
            expectedUuidFound = foundExpected,
            selectedConnectUuid = target,
            usedStaleCacheDirectAttempt = !foundExpected,
            ignoredEntries = ignored
        )
    }

    private fun isValidUuidString(raw: String): Boolean =
        runCatching { UUID.fromString(raw) }.isSuccess
}

/**
 * Framed RFCOMM stream accumulator handling arbitrary chunk boundaries, fragmented frames,
 * back-to-back multi-frame reads (status + identification + battery), unexpected ordering,
 * invalid headers/lengths, unknown frames, and buffer-overflow protection.
 */
class RfcommStreamAccumulator(
    private val expectedTargetMac: String,
    private val maxBufferSizeBytes: Int = RfcommBatteryProtocol.MAX_BUFFER_SIZE_BYTES
) {
    sealed interface ParsedFrame {
        data class Status(val rawHex: String, val payload: ByteArray) : ParsedFrame
        data class Identification(
            val rawHex: String,
            val macAddress: String,
            val matchesTarget: Boolean
        ) : ParsedFrame
        data class Battery(
            val rawHex: String,
            val leftPercent: Int?,
            val rightPercent: Int?,
            val casePercent: Int?
        ) : ParsedFrame
        data class Unknown(val frameType: Int, val rawHex: String) : ParsedFrame
    }

    enum class FeedStatus {
        NEED_MORE_DATA,
        COMPLETE,
        IDENTITY_MISMATCH,
        BUFFER_OVERFLOW,
        PROTOCOL_ERROR
    }

    private val buffer = ByteArray(maxBufferSizeBytes)
    private var bufferedLength: Int = 0

    private val _frames = mutableListOf<ParsedFrame>()
    val frames: List<ParsedFrame> get() = _frames

    private val _errors = mutableListOf<String>()
    val errors: List<String> get() = _errors

    var statusFrameHex: String = ""
        private set
    var identificationFrameHex: String = ""
        private set
    var batteryFrameHex: String = ""
        private set

    var detectedMac: String? = null
        private set
    var identityValidated: Boolean = false
        private set
    var identityMismatchDetected: Boolean = false
        private set

    var parsedBatteryFrame: ParsedFrame.Battery? = null
        private set
    var bufferOverflowed: Boolean = false
        private set

    private val normalizedExpectedMac = expectedTargetMac.trim().uppercase()

    val isComplete: Boolean
        get() = identityValidated && parsedBatteryFrame != null

    val hasUnparsedBytes: Boolean
        get() = bufferedLength > 0

    /**
     * Appends [length] bytes from [chunk] starting at [offset] and loops through ALL complete
     * frames currently buffered using the 2-byte big-endian payload length at bytes [2..3].
     */
    fun feed(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size - offset): FeedStatus {
        if (length <= 0) return currentFeedStatus()
        if (offset < 0 || offset + length > chunk.size) {
            _errors.add("Invalid chunk bounds (offset=$offset, length=$length, size=${chunk.size})")
            return FeedStatus.PROTOCOL_ERROR
        }

        if (bufferedLength + length > maxBufferSizeBytes) {
            bufferOverflowed = true
            bufferedLength = 0
            _errors.add("RFCOMM stream buffer overflow (> $maxBufferSizeBytes bytes)")
            return FeedStatus.BUFFER_OVERFLOW
        }

        System.arraycopy(chunk, offset, buffer, bufferedLength, length)
        bufferedLength += length

        drainCompleteFrames()
        return currentFeedStatus()
    }

    private fun currentFeedStatus(): FeedStatus = when {
        bufferOverflowed -> FeedStatus.BUFFER_OVERFLOW
        identityMismatchDetected -> FeedStatus.IDENTITY_MISMATCH
        isComplete -> FeedStatus.COMPLETE
        _errors.isNotEmpty() && bufferedLength == 0 && _frames.isEmpty() -> FeedStatus.PROTOCOL_ERROR
        else -> FeedStatus.NEED_MORE_DATA
    }

    private fun drainCompleteFrames() {
        var cursor = 0

        while (cursor < bufferedLength) {
            // 1. Validate frame header byte 0x03
            val headerByte = buffer[cursor].toInt() and 0xFF
            if (headerByte != RfcommBatteryProtocol.FRAME_HEADER_BYTE) {
                _errors.add("Invalid RFCOMM frame header byte 0x%02X at offset $cursor".format(headerByte))
                // Advance until next potential 0x03 header byte
                cursor++
                continue
            }

            // Need at least 4 bytes: [0x03][TYPE][LEN_HI][LEN_LO]
            val available = bufferedLength - cursor
            if (available < RfcommBatteryProtocol.FRAME_HEADER_SIZE) {
                break
            }

            val frameType = buffer[cursor + 1].toInt() and 0xFF
            val lenHi = buffer[cursor + 2].toInt() and 0xFF
            val lenLo = buffer[cursor + 3].toInt() and 0xFF
            val payloadLength = (lenHi shl 8) or lenLo

            // Reject impossible payload lengths (must not deadlock waiting for bogus length)
            if (payloadLength > RfcommBatteryProtocol.MAX_FRAME_PAYLOAD_LENGTH ||
                RfcommBatteryProtocol.FRAME_HEADER_SIZE + payloadLength > maxBufferSizeBytes
            ) {
                _errors.add(
                    "Invalid RFCOMM payload length $payloadLength for frame type 0x%02X".format(frameType)
                )
                cursor++
                continue
            }

            val totalFrameLength = RfcommBatteryProtocol.FRAME_HEADER_SIZE + payloadLength
            if (available < totalFrameLength) {
                // Fragmented frame — wait for remaining bytes
                break
            }

            val frameBytes = buffer.copyOfRange(cursor, cursor + totalFrameLength)
            val payload = buffer.copyOfRange(
                cursor + RfcommBatteryProtocol.FRAME_HEADER_SIZE,
                cursor + totalFrameLength
            )
            val frameHex = frameBytes.toHexString()

            processCompleteFrame(frameType, payload, frameHex)
            cursor += totalFrameLength
        }

        // Compact remaining partial frame bytes to front of buffer
        if (cursor > 0) {
            val remaining = bufferedLength - cursor
            if (remaining > 0) {
                System.arraycopy(buffer, cursor, buffer, 0, remaining)
            }
            bufferedLength = remaining
        }
    }

    private fun processCompleteFrame(frameType: Int, payload: ByteArray, frameHex: String) {
        when (frameType) {
            RfcommBatteryProtocol.FRAME_TYPE_STATUS -> {
                statusFrameHex = frameHex
                _frames.add(ParsedFrame.Status(rawHex = frameHex, payload = payload))
            }

            RfcommBatteryProtocol.FRAME_TYPE_IDENTIFICATION -> {
                if (payload.size != RfcommBatteryProtocol.IDENTIFICATION_PAYLOAD_LENGTH) {
                    _errors.add(
                        "Invalid identification frame length ${payload.size} (expected ${RfcommBatteryProtocol.IDENTIFICATION_PAYLOAD_LENGTH})"
                    )
                    return
                }
                val mac = RfcommBatteryProtocol.formatMacBytes(payload) ?: return
                identificationFrameHex = frameHex
                detectedMac = mac
                val matches = NoiseBleDecoder.isValidMacAddress(normalizedExpectedMac) &&
                    mac.equals(normalizedExpectedMac, ignoreCase = true)
                if (matches) {
                    identityValidated = true
                } else {
                    identityValidated = false
                    identityMismatchDetected = true
                    _errors.add("RFCOMM device MAC mismatch: got $mac, expected $normalizedExpectedMac")
                }
                _frames.add(
                    ParsedFrame.Identification(
                        rawHex = frameHex,
                        macAddress = mac,
                        matchesTarget = matches
                    )
                )
            }

            RfcommBatteryProtocol.FRAME_TYPE_BATTERY -> {
                if (payload.size != RfcommBatteryProtocol.BATTERY_PAYLOAD_LENGTH) {
                    _errors.add(
                        "Invalid battery frame length ${payload.size} (expected ${RfcommBatteryProtocol.BATTERY_PAYLOAD_LENGTH})"
                    )
                    return
                }
                val left = RfcommBatteryProtocol.parseBatteryPercentageByte(payload[0].toInt() and 0xFF)
                val right = RfcommBatteryProtocol.parseBatteryPercentageByte(payload[1].toInt() and 0xFF)
                val casePct = RfcommBatteryProtocol.parseBatteryPercentageByte(payload[2].toInt() and 0xFF)
                batteryFrameHex = frameHex
                val batteryFrame = ParsedFrame.Battery(
                    rawHex = frameHex,
                    leftPercent = left,
                    rightPercent = right,
                    casePercent = casePct
                )
                parsedBatteryFrame = batteryFrame
                _frames.add(batteryFrame)
            }

            else -> {
                _frames.add(ParsedFrame.Unknown(frameType = frameType, rawHex = frameHex))
            }
        }
    }

    /**
     * Produces a validated [RfcommBatterySnapshot] ONLY if identity validation succeeded for
     * the configured target MAC AND a valid battery frame with at least one in-range percentage
     * was received.
     */
    fun buildValidatedSnapshot(
        queryStartedAt: Long,
        receivedAt: Long
    ): RfcommBatterySnapshot? {
        if (!identityValidated || identityMismatchDetected) return null
        val battery = parsedBatteryFrame ?: return null
        val mac = detectedMac ?: return null
        if (battery.leftPercent == null && battery.rightPercent == null && battery.casePercent == null) {
            return null
        }
        return RfcommBatterySnapshot(
            targetMacAddress = mac,
            leftPercentage = battery.leftPercent,
            rightPercentage = battery.rightPercent,
            casePercentage = battery.casePercent,
            receivedAt = receivedAt,
            identityValidated = true,
            queryStartedAt = queryStartedAt
        )
    }
}
