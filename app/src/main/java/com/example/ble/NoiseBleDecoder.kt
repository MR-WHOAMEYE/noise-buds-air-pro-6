package com.example.ble

/**
 * Pure-Kotlin, unit-testable BLE protocol decoder for Noise Air Buds Pro 6 (Service UUID 0x4351).
 *
 * Confirmed Protocol Specification:
 * - 16-bit Service Data UUID: 0x4351 (00004351-0000-1000-8000-00805F9B34FB)
 * - 15-byte Service Data payload:
 *   - Byte 0     : Variable firmware/advertising state flag byte; confirmed values: 0x00 or 0x01
 *   - Bytes 1..8 : Fixed Noise protocol signature: 01 00 06 02 00 03 DF FF
 *   - Bytes 9..14: Repeating 2-byte [Tag, Value] TLV pairs:
 *     - 0x11          -> Left Earbud
 *     - 0x12 or 0x13  -> Right Earbud
 *     - 0x14          -> Charging Case
 * - Value decoding rules (strictly unchanged):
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

    /**
     * Byte 0 of the 0x4351 service-data payload is a confirmed state/flag byte (0x00 or 0x01).
     * Bytes 1..8 (01 00 06 02 00 03 DF FF) are fixed across confirmed captures.
     */
    val ALLOWED_HEADER_FLAG_BYTES: Set<Int> = setOf(0x00, 0x01)
    val INVARIANT_HEADER_SUFFIX: ByteArray = byteArrayOf(
        0x01, 0x00, 0x06, 0x02, 0x00, 0x03, 0xDF.toByte(), 0xFF.toByte()
    )
    const val HEADER_LENGTH: Int = 9
    private const val TLV_START_OFFSET: Int = HEADER_LENGTH

    enum class IdentityMatchType {
        CONFIGURED_MAC,
        DEVICE_NAME_FALLBACK
    }

    sealed interface IdentityValidationResult {
        data class Accepted(
            val matchType: IdentityMatchType,
            val normalizedMac: String,
            val macMismatchWithConfigured: Boolean,
            val explanation: String
        ) : IdentityValidationResult

        data class Rejected(
            val reason: String,
            val normalizedMac: String
        ) : IdentityValidationResult
    }

    data class HeaderValidationResult(
        val isValid: Boolean,
        val flagByte: Int? = null,
        val headerHex: String = "",
        val reason: String = ""
    )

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
        val parsedDeviceName: String? = null,
        val headerFlagByte: Int = 0x01,
        val headerHex: String = ""
    ) {
        val hasAnyReading: Boolean
            get() = left != null || right != null || chargingCase != null
    }

    data class ExtractedRawAdvertisement(
        val deviceName: String?,
        val servicePayload0x4351: ByteArray?,
        val rawAdvertisementHex: String
    ) {
        val hasServiceUuid0x4351: Boolean
            get() = servicePayload0x4351 != null
    }

    sealed interface DecodeResult {
        data class Accepted(
            val packet: DecodedBatteryPacket,
            val headerResult: HeaderValidationResult
        ) : DecodeResult

        data class Rejected(
            val reason: String,
            val stageHint: String = "DECODE",
            val servicePayloadHex: String = "",
            val rawAdvertisementHex: String = "",
            val headerResult: HeaderValidationResult? = null
        ) : DecodeResult
    }

    /**
     * Validates that the 9-byte protocol header matches one of the confirmed Noise 0x4351
     * header variants:
     * - Byte 0 in {0x00, 0x01}
     * - Bytes 1..8 equal [01 00 06 02 00 03 DF FF]
     */
    fun validateHeader(serviceData: ByteArray): HeaderValidationResult {
        if (serviceData.size < HEADER_LENGTH) {
            return HeaderValidationResult(
                isValid = false,
                headerHex = serviceData.toHexString(),
                reason = "Header too short (${serviceData.size} bytes, expected at least $HEADER_LENGTH)"
            )
        }

        val flagByte = serviceData[0].toInt() and 0xFF
        val headerHex = serviceData.copyOfRange(0, HEADER_LENGTH).toHexString()

        if (flagByte !in ALLOWED_HEADER_FLAG_BYTES) {
            return HeaderValidationResult(
                isValid = false,
                flagByte = flagByte,
                headerHex = headerHex,
                reason = "Unsupported protocol header flag byte 0x%02X (confirmed: 0x00 or 0x01)".format(flagByte)
            )
        }

        for (i in INVARIANT_HEADER_SUFFIX.indices) {
            val actual = serviceData[i + 1]
            val expected = INVARIANT_HEADER_SUFFIX[i]
            if (actual != expected) {
                return HeaderValidationResult(
                    isValid = false,
                    flagByte = flagByte,
                    headerHex = headerHex,
                    reason = "Header signature mismatch at byte ${i + 1} (got 0x%02X, expected 0x%02X)"
                        .format(actual.toInt() and 0xFF, expected.toInt() and 0xFF)
                )
            }
        }

        return HeaderValidationResult(
            isValid = true,
            flagByte = flagByte,
            headerHex = headerHex,
            reason = "Valid 0x4351 header (flag=0x%02X)".format(flagByte)
        )
    }

    /**
     * Validates device identity in application code instead of relying on hardware MAC filters.
     * Accepts when [advertisedMac] matches [configuredMac] OR [advertisedName] matches
     * [DEFAULT_DEVICE_NAME] ("Noise Air Buds Pro 6"). Never accepts unrelated devices.
     */
    fun validateDeviceIdentity(
        configuredMac: String,
        advertisedMac: String,
        advertisedName: String?
    ): IdentityValidationResult {
        val normAdvMac = advertisedMac.trim().uppercase()
        val normCfgMac = configuredMac.trim().uppercase()
        val trimmedName = advertisedName?.trim().orEmpty()

        val macMatches = isValidMacAddress(normAdvMac) &&
            isValidMacAddress(normCfgMac) &&
            normAdvMac.equals(normCfgMac, ignoreCase = true)

        if (macMatches) {
            return IdentityValidationResult.Accepted(
                matchType = IdentityMatchType.CONFIGURED_MAC,
                normalizedMac = normAdvMac,
                macMismatchWithConfigured = false,
                explanation = "Matched configured MAC $normCfgMac"
            )
        }

        val nameMatches = trimmedName.equals(DEFAULT_DEVICE_NAME, ignoreCase = true)
        if (nameMatches && isValidMacAddress(normAdvMac)) {
            return IdentityValidationResult.Accepted(
                matchType = IdentityMatchType.DEVICE_NAME_FALLBACK,
                normalizedMac = normAdvMac,
                macMismatchWithConfigured = true,
                explanation = "Matched '$DEFAULT_DEVICE_NAME' on rotating/alternate MAC $normAdvMac (configured: $normCfgMac)"
            )
        }

        return IdentityValidationResult.Rejected(
            reason = "Identity mismatch: MAC ${normAdvMac.ifBlank { "UNKNOWN" }} != configured $normCfgMac and name '${trimmedName.ifBlank { "NONE" }}' != '$DEFAULT_DEVICE_NAME'",
            normalizedMac = normAdvMac
        )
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
     * [DecodeResult.Accepted] or [DecodeResult.Rejected] with header and TLV diagnostics.
     */
    fun decodeServiceDataWithResult(
        serviceData: ByteArray,
        rawAdvertisementBytes: ByteArray? = null,
        parsedDeviceName: String? = null
    ): DecodeResult {
        val serviceHex = serviceData.toHexString()
        val rawHex = rawAdvertisementBytes?.toHexString() ?: serviceHex

        if (serviceData.size < TLV_START_OFFSET + 2) {
            val headerCheck = validateHeader(serviceData)
            return DecodeResult.Rejected(
                reason = "Service data payload too short (${serviceData.size} bytes, minimum ${TLV_START_OFFSET + 2})",
                stageHint = if (serviceData.size < HEADER_LENGTH) "HEADER" else "TLV",
                servicePayloadHex = serviceHex,
                rawAdvertisementHex = rawHex,
                headerResult = headerCheck
            )
        }

        val headerCheck = validateHeader(serviceData)
        if (!headerCheck.isValid) {
            return DecodeResult.Rejected(
                reason = headerCheck.reason,
                stageHint = "HEADER",
                servicePayloadHex = serviceHex,
                rawAdvertisementHex = rawHex,
                headerResult = headerCheck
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
            parsedDeviceName = parsedDeviceName,
            headerFlagByte = headerCheck.flagByte ?: 0x01,
            headerHex = headerCheck.headerHex
        )

        if (!packet.hasAnyReading) {
            return DecodeResult.Rejected(
                reason = "No valid battery TLV readings (all components 0xFF, missing, or out-of-range)",
                stageHint = "TLV",
                servicePayloadHex = serviceHex,
                rawAdvertisementHex = rawHex,
                headerResult = headerCheck
            )
        }

        return DecodeResult.Accepted(packet = packet, headerResult = headerCheck)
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
     * Extracts Local Name (0x08/0x09) and 16-bit Service Data (0x16) for UUID 0x4351 from raw
     * BLE advertising bytes without requiring Android ScanRecord wrapper APIs.
     */
    fun extractFromRawAdvertisement(rawBytes: ByteArray): ExtractedRawAdvertisement {
        if (rawBytes.isEmpty()) {
            return ExtractedRawAdvertisement(
                deviceName = null,
                servicePayload0x4351 = null,
                rawAdvertisementHex = ""
            )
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

        return ExtractedRawAdvertisement(
            deviceName = deviceName,
            servicePayload0x4351 = servicePayload,
            rawAdvertisementHex = rawHex
        )
    }

    /**
     * Parses a complete raw BLE advertising packet by extracting 0x4351 Service Data and Local Name.
     */
    fun decodeRawAdvertisementWithResult(rawBytes: ByteArray): DecodeResult {
        if (rawBytes.isEmpty()) {
            return DecodeResult.Rejected(reason = "Empty raw BLE advertisement", stageHint = "UUID")
        }

        val extracted = extractFromRawAdvertisement(rawBytes)
        val payload = extracted.servicePayload0x4351 ?: return DecodeResult.Rejected(
            reason = "Service Data UUID 0x4351 not present in advertisement",
            stageHint = "UUID",
            rawAdvertisementHex = extracted.rawAdvertisementHex
        )

        return decodeServiceDataWithResult(
            serviceData = payload,
            rawAdvertisementBytes = rawBytes,
            parsedDeviceName = extracted.deviceName
        )
    }

    /**
     * Convenience wrapper returning [DecodedBatteryPacket] when accepted, or null when rejected.
     */
    fun decodeRawAdvertisement(rawBytes: ByteArray): DecodedBatteryPacket? =
        (decodeRawAdvertisementWithResult(rawBytes) as? DecodeResult.Accepted)?.packet

    fun matchesHeaderPrefix(serviceData: ByteArray): Boolean = validateHeader(serviceData).isValid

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
