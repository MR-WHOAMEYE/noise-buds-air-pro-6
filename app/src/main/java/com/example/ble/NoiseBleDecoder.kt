package com.example.ble

/**
 * Pure-Kotlin, unit-testable BLE protocol decoder for Noise Air Buds Pro 6 (Service UUID 0x4351).
 *
 * Protocol specification:
 * - 16-bit Service Data UUID: 0x4351 (00004351-0000-1000-8000-00805F9B34FB)
 * - 15-byte payload:
 *   - Bytes 0..8 : Protocol header (01 01 00 06 02 00 03 DF FF)
 *   - Bytes 9..14: Repeating 2-byte [Tag, Value] TLV pairs:
 *     - 0x11          -> Left Earbud
 *     - 0x12 or 0x13  -> Right Earbud
 *     - 0x14          -> Charging Case
 * - Value decoding rules:
 *   - 0xFF              -> Disconnected / unknown (null)
 *   - 0..100            -> Not charging: isCharging = false, percentage = v
 *   - 101..164 (0x65..0xA4) -> Charging / in-case (+0x40 offset): isCharging = true, percentage = v - 0x40
 *   - 165..254 (0xA5..0xFE) -> Invalid / out-of-range (rejected as null, never clamped to 100%)
 */
object NoiseBleDecoder {

    const val DEFAULT_DEVICE_NAME: String = "Noise Air Buds Pro 6"
    const val DEFAULT_MAC_ADDRESS: String = "08:12:87:BD:4E:CC"
    const val SERVICE_UUID_SHORT_HEX: String = "0x4351"
    const val SERVICE_UUID_16BIT: Int = 0x4351
    const val SERVICE_UUID_STRING: String = "00004351-0000-1000-8000-00805F9B34FB"

    const val TAG_LEFT: Int = 0x11
    const val TAG_RIGHT_PRIMARY: Int = 0x13
    const val TAG_RIGHT_SECONDARY: Int = 0x12
    const val TAG_CASE: Int = 0x14

    const val CHARGING_OFFSET: Int = 0x40
    const val MAX_CHARGING_RAW_VALUE: Int = 100 + CHARGING_OFFSET // 164 (0xA4)
    const val UNKNOWN_VALUE: Int = 0xFF

    val HEADER_PREFIX: ByteArray = byteArrayOf(0x01, 0x01, 0x00, 0x06)
    private const val TLV_START_OFFSET = 9

    data class ComponentReading(
        val percentage: Int,
        val isCharging: Boolean,
        val rawTag: Int,
        val rawValue: Int
    ) {
        fun toLogSummary(): String {
            val hex = "0x%02X".format(rawValue)
            return if (isCharging) "$percentage%+ ($hex)" else "$percentage% ($hex)"
        }
    }

    data class DecodedTlvEntry(
        val tag: Int,
        val rawValue: Int,
        val componentName: String,
        val percentage: Int?,
        val isCharging: Boolean,
        val isInvalidByte: Boolean = false
    )

    data class DecodedBatteryPacket(
        val left: ComponentReading?,
        val right: ComponentReading?,
        val chargingCase: ComponentReading?,
        val servicePayloadHex: String,
        val rawAdvertisementHex: String,
        val tlvEntries: List<DecodedTlvEntry>,
        val parsedDeviceName: String? = null
    ) {
        val hasAnyReading: Boolean
            get() = left != null || right != null || chargingCase != null
    }

    sealed interface DecodeResult {
        data class Accepted(val packet: DecodedBatteryPacket) : DecodeResult
        data class Rejected(
            val reason: String,
            val servicePayloadHex: String = "",
            val rawAdvertisementHex: String = ""
        ) : DecodeResult
    }

    /**
     * Decodes a single unsigned battery byte according to Noise Air Buds Pro 6 firmware rules.
     * Returns null when the byte represents disconnected/unknown (0xFF) or is out of valid range
     * (165..254). Never invents values or clamps invalid bytes to 100%.
     */
    fun decodeBatteryByte(rawByte: Int): Pair<Int, Boolean>? {
        val value = rawByte and 0xFF
        return when {
            value == UNKNOWN_VALUE -> null
            value in 0..100 -> value to false
            value in 101..MAX_CHARGING_RAW_VALUE -> (value - CHARGING_OFFSET) to true
            else -> null
        }
    }

    /**
     * Decodes the Service Data payload associated with 16-bit UUID 0x4351, returning an explicit
     * [DecodeResult.Accepted] or [DecodeResult.Rejected] with the rejection reason.
     */
    fun decodeServiceDataWithResult(
        serviceData: ByteArray,
        rawAdvertisementBytes: ByteArray? = null,
        parsedDeviceName: String? = null
    ): DecodeResult {
        val serviceHex = serviceData.toHexString()
        val rawHex = rawAdvertisementBytes?.toHexString() ?: serviceHex

        if (serviceData.size < TLV_START_OFFSET + 2) {
            return DecodeResult.Rejected(
                reason = "Service data payload too short (${serviceData.size} bytes, minimum ${TLV_START_OFFSET + 2})",
                servicePayloadHex = serviceHex,
                rawAdvertisementHex = rawHex
            )
        }
        if (!matchesHeaderPrefix(serviceData)) {
            return DecodeResult.Rejected(
                reason = "Protocol header prefix mismatch (expected 01 01 00 06)",
                servicePayloadHex = serviceHex,
                rawAdvertisementHex = rawHex
            )
        }

        var left: ComponentReading? = null
        var right: ComponentReading? = null
        var chargingCase: ComponentReading? = null
        val tlvList = mutableListOf<DecodedTlvEntry>()

        var index = TLV_START_OFFSET
        while (index + 1 < serviceData.size) {
            val tag = serviceData[index].toInt() and 0xFF
            val rawVal = serviceData[index + 1].toInt() and 0xFF
            val decoded = decodeBatteryByte(rawVal)
            val isInvalidByte = rawVal != UNKNOWN_VALUE && decoded == null

            val label = when (tag) {
                TAG_LEFT -> "Left"
                TAG_RIGHT_SECONDARY, TAG_RIGHT_PRIMARY -> "Right"
                TAG_CASE -> "Case"
                else -> "Tag 0x%02X".format(tag)
            }

            tlvList.add(
                DecodedTlvEntry(
                    tag = tag,
                    rawValue = rawVal,
                    componentName = label,
                    percentage = decoded?.first,
                    isCharging = decoded?.second ?: false,
                    isInvalidByte = isInvalidByte
                )
            )

            if (decoded != null) {
                val reading = ComponentReading(
                    percentage = decoded.first,
                    isCharging = decoded.second,
                    rawTag = tag,
                    rawValue = rawVal
                )
                when (tag) {
                    TAG_LEFT -> left = reading
                    TAG_RIGHT_SECONDARY, TAG_RIGHT_PRIMARY -> right = reading
                    TAG_CASE -> chargingCase = reading
                }
            }
            index += 2
        }

        val packet = DecodedBatteryPacket(
            left = left,
            right = right,
            chargingCase = chargingCase,
            servicePayloadHex = serviceHex,
            rawAdvertisementHex = rawHex,
            tlvEntries = tlvList,
            parsedDeviceName = parsedDeviceName
        )

        if (!packet.hasAnyReading) {
            return DecodeResult.Rejected(
                reason = "No valid battery TLV readings (all components 0xFF, missing, or out-of-range)",
                servicePayloadHex = serviceHex,
                rawAdvertisementHex = rawHex
            )
        }

        return DecodeResult.Accepted(packet)
    }

    /**
     * Convenience wrapper returning [DecodedBatteryPacket] when accepted, or null when rejected.
     */
    fun decodeServiceData(
        serviceData: ByteArray,
        rawAdvertisementBytes: ByteArray? = null,
        parsedDeviceName: String? = null
    ): DecodedBatteryPacket? =
        (decodeServiceDataWithResult(serviceData, rawAdvertisementBytes, parsedDeviceName) as? DecodeResult.Accepted)
            ?.packet

    /**
     * Parses a complete raw BLE advertising packet by walking AD structures to extract
     * Local Name (0x08/0x09) and 16-bit Service Data (0x16) for UUID 0x4351 (little-endian 51 43).
     */
    fun decodeRawAdvertisementWithResult(rawBytes: ByteArray): DecodeResult {
        if (rawBytes.isEmpty()) {
            return DecodeResult.Rejected(reason = "Empty raw BLE advertisement")
        }

        val rawHex = rawBytes.toHexString()
        var index = 0
        var deviceName: String? = null
        var servicePayload: ByteArray? = null

        while (index < rawBytes.size) {
            val length = rawBytes[index].toInt() and 0xFF
            if (length == 0) break
            val dataStart = index + 1
            val end = dataStart + length
            if (end > rawBytes.size) break

            val adType = rawBytes[dataStart].toInt() and 0xFF
            when (adType) {
                0x08, 0x09 -> {
                    if (length > 1) {
                        deviceName = rawBytes.copyOfRange(dataStart + 1, end)
                            .decodeToString()
                            .trimEnd('\u0000')
                    }
                }
                0x16 -> {
                    // 16-bit Service Data UUID in little-endian: 0x4351 -> 0x51, 0x43
                    if (length >= 3) {
                        val uuidLo = rawBytes[dataStart + 1].toInt() and 0xFF
                        val uuidHi = rawBytes[dataStart + 2].toInt() and 0xFF
                        val uuid16 = (uuidHi shl 8) or uuidLo
                        if (uuid16 == SERVICE_UUID_16BIT) {
                            servicePayload = rawBytes.copyOfRange(dataStart + 3, end)
                        }
                    }
                }
            }
            index = end
        }

        val payload = servicePayload ?: return DecodeResult.Rejected(
            reason = "Service Data UUID 0x4351 not present in advertisement",
            rawAdvertisementHex = rawHex
        )

        return decodeServiceDataWithResult(
            serviceData = payload,
            rawAdvertisementBytes = rawBytes,
            parsedDeviceName = deviceName
        )
    }

    /**
     * Convenience wrapper returning [DecodedBatteryPacket] when accepted, or null when rejected.
     */
    fun decodeRawAdvertisement(rawBytes: ByteArray): DecodedBatteryPacket? =
        (decodeRawAdvertisementWithResult(rawBytes) as? DecodeResult.Accepted)?.packet

    fun matchesHeaderPrefix(serviceData: ByteArray): Boolean {
        if (serviceData.size < HEADER_PREFIX.size) return false
        for (i in HEADER_PREFIX.indices) {
            if (serviceData[i] != HEADER_PREFIX[i]) return false
        }
        return true
    }

    fun hexStringToByteArray(hex: String): ByteArray {
        val cleaned = hex.replace(Regex("[^0-9A-Fa-f]"), "")
        if (cleaned.length % 2 != 0) return ByteArray(0)
        return ByteArray(cleaned.length / 2) { i ->
            cleaned.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun ByteArray.toHexString(): String =
        joinToString(" ") { byte -> "%02X".format(byte.toInt() and 0xFF) }

    fun isValidMacAddress(mac: String): Boolean =
        Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$").matches(mac.trim())
}
