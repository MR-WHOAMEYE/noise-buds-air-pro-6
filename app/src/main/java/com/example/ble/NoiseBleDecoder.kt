package com.example.ble

import com.example.data.ComponentPresence

/**
 * Pure-Kotlin, unit-testable BLE protocol decoder for Noise Air Buds Pro 6 (Service UUID 0x4351).
 *
 * Verified Protocol Specification (based on real device captures):
 * - 16-bit Service Data UUID: 0x4351 (00004351-0000-1000-8000-00805F9B34FB)
 * - 15-byte Service Data payload:
 *   - Byte 0     : Confirmed header flag byte (0x00 or 0x01). Does not independently prove lid state.
 *   - Bytes 1..8 : Fixed Noise protocol signature: 01 00 06 02 00 03 DF FF
 *   - Bytes 9..14: Repeating 2-byte [Tag, Value] TLV pairs:
 *     - 0x11          -> Left Earbud
 *     - 0x12 or 0x13  -> Right Earbud
 *     - 0x14          -> Charging Case
 *
 * Verified per-component battery byte decoding rules (applied independently to 0x11, 0x12/0x13, 0x14):
 *   - 0x00..0x64 (0..100)   -> Direct numeric percentage, charging = false (NOT_CHARGING), PRESENT
 *   - 0x70..0x7F (112..127) -> Charging/seated status only: percentage = null (preserve previous),
 *                              charging = true (CHARGING), PRESENT
 *   - 0xFD (253)            -> Charging/seated status only: percentage = null (preserve previous),
 *                              charging = true (CHARGING), PRESENT (never interpreted as 100%)
 *   - 0xFF (255)            -> Component absent/disconnected: percentage = null, charging = false,
 *                              ABSENT
 *   - All other bytes       -> Unknown value: percentage = null, charging = UNKNOWN (unchanged),
 *                              presence = UNKNOWN (unchanged)
 *
 * Never applies left/right swapping inside the BLE decoder.
 */
object NoiseBleDecoder {

    const val DEFAULT_DEVICE_NAME: String = "Noise Air Buds Pro 6"
    const val DEFAULT_MAC_ADDRESS: String = "08:12:87:BD:4E:CC"
    const val SERVICE_UUID_SHORT_HEX: String = "0x4351"
    const val SERVICE_UUID_16BIT: Int = 0x4351
    const val SERVICE_UUID_STRING: String = "00004351-0000-1000-8000-00805F9B34FB"

    const val TAG_LEFT: Int = 0x11
    const val TAG_RIGHT_SECONDARY: Int = 0x12
    const val TAG_RIGHT_PRIMARY: Int = 0x13
    const val TAG_CASE: Int = 0x14

    const val MAX_DIRECT_PERCENT_BYTE: Int = 0x64 // 100
    const val CHARGING_STATUS_RANGE_START: Int = 0x70 // 112 -> charging/seated status only
    const val CHARGING_STATUS_RANGE_END: Int = 0x7F // 127 -> charging/seated status only
    const val CHARGING_SPECIAL_BYTE: Int = 0xFD // 253 -> charging/seated status only (NOT 100%)
    const val ABSENT_SENTINEL_BYTE: Int = 0xFF // 255 -> component absent/disconnected

    /**
     * Byte 0 of the 0x4351 service-data payload is a confirmed header flag byte (0x00 or 0x01).
     * Bytes 1..8 (01 00 06 02 00 03 DF FF) are fixed across confirmed captures.
     */
    val ALLOWED_HEADER_FLAG_BYTES: Set<Int> = setOf(0x00, 0x01)
    val INVARIANT_HEADER_SUFFIX: ByteArray = byteArrayOf(
        0x01, 0x00, 0x06, 0x02, 0x00, 0x03, 0xDF.toByte(), 0xFF.toByte()
    )
    const val HEADER_LENGTH: Int = 9
    private const val TLV_START_OFFSET: Int = HEADER_LENGTH

    enum class ChargingState {
        CHARGING,
        NOT_CHARGING,
        UNKNOWN
    }

    enum class DecodeStatus {
        /** Direct numeric percentage (0x00..0x64), not charging, present. */
        VALID_READING,
        /** Charging/seated status only (0x70..0x7F or 0xFD), preserves previous valid percentage. */
        CHARGING_STATUS_ONLY,
        /** Explicit component absent/disconnected sentinel (0xFF). */
        ABSENT_COMPONENT,
        /** Unrecognized raw byte; must not overwrite cached state or refresh timestamps. */
        UNKNOWN_VALUE,
        /** Component TLV tag omitted from this packet; no update to that component. */
        ABSENT
    }

    enum class ComponentType(val displayName: String) {
        LEFT_EARBUD("Left"),
        RIGHT_EARBUD("Right"),
        CHARGING_CASE("Case"),
        UNKNOWN("Unknown")
    }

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

    data class DecodedByteResult(
        val rawValue: Int,
        val percentage: Int?,
        val chargingState: ChargingState,
        val presence: ComponentPresence,
        val status: DecodeStatus,
        val note: String = ""
    ) {
        val isValidNumeric: Boolean
            get() = status == DecodeStatus.VALID_READING && percentage != null

        val isActionable: Boolean
            get() = status == DecodeStatus.VALID_READING ||
                status == DecodeStatus.CHARGING_STATUS_ONLY ||
                status == DecodeStatus.ABSENT_COMPONENT
    }

    data class ComponentReading(
        val percentage: Int?,
        val chargingState: ChargingState,
        val presence: ComponentPresence,
        val status: DecodeStatus,
        val rawTag: Int,
        val rawValue: Int
    ) {
        val isCharging: Boolean
            get() = chargingState == ChargingState.CHARGING

        val hasNumericPercentage: Boolean
            get() = status == DecodeStatus.VALID_READING && percentage != null

        val isChargingStatusOnly: Boolean
            get() = status == DecodeStatus.CHARGING_STATUS_ONLY

        val isAbsentComponent: Boolean
            get() = status == DecodeStatus.ABSENT_COMPONENT

        val isActionable: Boolean
            get() = hasNumericPercentage || isChargingStatusOnly || isAbsentComponent

        fun toLogSummary(): String {
            val hex = "0x%02X".format(rawValue)
            return when (status) {
                DecodeStatus.VALID_READING -> "${percentage ?: "--"}% Not Charging ($hex)"
                DecodeStatus.CHARGING_STATUS_ONLY -> "Charging status only ($hex)"
                DecodeStatus.ABSENT_COMPONENT -> "Absent ($hex)"
                DecodeStatus.UNKNOWN_VALUE -> "Unknown ($hex)"
                DecodeStatus.ABSENT -> "Tag omitted"
            }
        }
    }

    data class DecodedTlvEntry(
        val tag: Int,
        val rawValue: Int,
        val componentType: ComponentType,
        val componentName: String,
        val percentage: Int?,
        val chargingState: ChargingState,
        val presence: ComponentPresence,
        val status: DecodeStatus,
        val note: String = ""
    ) {
        val isCharging: Boolean
            get() = chargingState == ChargingState.CHARGING
    }

    data class UnknownTlvDiagnostic(
        val componentType: ComponentType,
        val componentName: String,
        val rawTag: Int,
        val rawValue: Int,
        val status: DecodeStatus,
        val packetTimestampMillis: Long,
        val note: String
    ) {
        val tagHex: String get() = "0x%02X".format(rawTag)
        val valueHex: String get() = "0x%02X".format(rawValue)
    }

    data class DecodedBatteryPacket(
        val left: ComponentReading?,
        val right: ComponentReading?,
        val chargingCase: ComponentReading?,
        val leftStatus: DecodeStatus = left?.status ?: DecodeStatus.ABSENT,
        val rightStatus: DecodeStatus = right?.status ?: DecodeStatus.ABSENT,
        val caseStatus: DecodeStatus = chargingCase?.status ?: DecodeStatus.ABSENT,
        val servicePayloadHex: String,
        val rawAdvertisementHex: String,
        val tlvEntries: List<DecodedTlvEntry>,
        val parsedDeviceName: String? = null,
        val headerFlagByte: Int = 0x01,
        val headerHex: String = ""
    ) {
        val hasAnyReading: Boolean
            get() = (left?.isActionable == true) ||
                (right?.isActionable == true) ||
                (chargingCase?.isActionable == true)

        val unknownTlvEntries: List<DecodedTlvEntry>
            get() = tlvEntries.filter { it.status == DecodeStatus.UNKNOWN_VALUE }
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
            val headerResult: HeaderValidationResult? = null,
            val tlvEntries: List<DecodedTlvEntry> = emptyList()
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
     * Verified component battery byte decoder applied independently to Left (0x11),
     * Right (0x12 / 0x13), and Charging Case (0x14).
     *
     * Rules:
     * - 0x00..0x64 : Direct numeric percentage (0..100), charging = false, PRESENT
     * - 0x70..0x7F : Charging/seated status only (percentage = null, preserve previous), charging = true, PRESENT
     * - 0xFD       : Charging/seated status only (percentage = null, preserve previous), charging = true, PRESENT
     * - 0xFF       : Component absent/disconnected (percentage = null, charging = false, ABSENT)
     * - Other      : Unknown byte (percentage = null, charging = UNKNOWN, presence = UNKNOWN)
     */
    fun decodeComponentBatteryByte(rawByte: Int): DecodedByteResult {
        val value = rawByte and 0xFF
        return when {
            value in 0..MAX_DIRECT_PERCENT_BYTE -> DecodedByteResult(
                rawValue = value,
                percentage = value,
                chargingState = ChargingState.NOT_CHARGING,
                presence = ComponentPresence.PRESENT,
                status = DecodeStatus.VALID_READING,
                note = "Direct numeric battery ($value%, not charging)"
            )
            value in CHARGING_STATUS_RANGE_START..CHARGING_STATUS_RANGE_END -> DecodedByteResult(
                rawValue = value,
                percentage = null,
                chargingState = ChargingState.CHARGING,
                presence = ComponentPresence.PRESENT,
                status = DecodeStatus.CHARGING_STATUS_ONLY,
                note = "Charging/seated status byte 0x%02X (preserves previous percentage)".format(value)
            )
            value == CHARGING_SPECIAL_BYTE -> DecodedByteResult(
                rawValue = value,
                percentage = null,
                chargingState = ChargingState.CHARGING,
                presence = ComponentPresence.PRESENT,
                status = DecodeStatus.CHARGING_STATUS_ONLY,
                note = "Charging/seated status byte 0xFD (preserves previous percentage)"
            )
            value == ABSENT_SENTINEL_BYTE -> DecodedByteResult(
                rawValue = value,
                percentage = null,
                chargingState = ChargingState.NOT_CHARGING,
                presence = ComponentPresence.ABSENT,
                status = DecodeStatus.ABSENT_COMPONENT,
                note = "Component absent/disconnected (0xFF)"
            )
            else -> DecodedByteResult(
                rawValue = value,
                percentage = null,
                chargingState = ChargingState.UNKNOWN,
                presence = ComponentPresence.UNKNOWN,
                status = DecodeStatus.UNKNOWN_VALUE,
                note = "Unrecognized BLE byte 0x%02X (ignored)".format(value)
            )
        }
    }

    /**
     * Earbud-scoped alias for [decodeComponentBatteryByte].
     */
    fun decodeEarbudBatteryByte(rawByte: Int): DecodedByteResult = decodeComponentBatteryByte(rawByte)

    /**
     * Charging-case-scoped alias for [decodeComponentBatteryByte].
     */
    fun decodeCaseBatteryByte(rawByte: Int): DecodedByteResult = decodeComponentBatteryByte(rawByte)

    /**
     * Decodes the Service Data payload associated with 16-bit UUID 0x4351, parsing each component
     * tag-value pair independently without rejecting packets where a component tag is omitted.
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
        var leftStatus = DecodeStatus.ABSENT
        var rightStatus = DecodeStatus.ABSENT
        var caseStatus = DecodeStatus.ABSENT
        val tlvList = mutableListOf<DecodedTlvEntry>()

        var index = TLV_START_OFFSET
        while (index + 1 < serviceData.size) {
            val tag = serviceData[index].toInt() and 0xFF
            val rawVal = serviceData[index + 1].toInt() and 0xFF

            val componentType = when (tag) {
                TAG_LEFT -> ComponentType.LEFT_EARBUD
                TAG_RIGHT_SECONDARY, TAG_RIGHT_PRIMARY -> ComponentType.RIGHT_EARBUD
                TAG_CASE -> ComponentType.CHARGING_CASE
                else -> ComponentType.UNKNOWN
            }

            val label = when (componentType) {
                ComponentType.LEFT_EARBUD -> "Left"
                ComponentType.RIGHT_EARBUD -> "Right"
                ComponentType.CHARGING_CASE -> "Case"
                ComponentType.UNKNOWN -> "Tag 0x%02X".format(tag)
            }

            val decoded = when (componentType) {
                ComponentType.LEFT_EARBUD,
                ComponentType.RIGHT_EARBUD,
                ComponentType.CHARGING_CASE -> decodeComponentBatteryByte(rawVal)
                ComponentType.UNKNOWN -> DecodedByteResult(
                    rawValue = rawVal,
                    percentage = null,
                    chargingState = ChargingState.UNKNOWN,
                    presence = ComponentPresence.UNKNOWN,
                    status = DecodeStatus.UNKNOWN_VALUE,
                    note = "Unrecognized TLV tag 0x%02X".format(tag)
                )
            }

            tlvList.add(
                DecodedTlvEntry(
                    tag = tag,
                    rawValue = rawVal,
                    componentType = componentType,
                    componentName = label,
                    percentage = decoded.percentage,
                    chargingState = decoded.chargingState,
                    presence = decoded.presence,
                    status = decoded.status,
                    note = decoded.note
                )
            )

            val candidate = ComponentReading(
                percentage = decoded.percentage,
                chargingState = decoded.chargingState,
                presence = decoded.presence,
                status = decoded.status,
                rawTag = tag,
                rawValue = rawVal
            )

            // Strictly isolate channels; on duplicate tags within one packet, never let an
            // unknown/weaker value clobber an already-decoded numeric/actionable reading.
            when (componentType) {
                ComponentType.LEFT_EARBUD -> {
                    val chosen = selectStrongerObservation(left, candidate)
                    left = chosen
                    leftStatus = chosen.status
                }
                ComponentType.RIGHT_EARBUD -> {
                    val chosen = selectStrongerObservation(right, candidate)
                    right = chosen
                    rightStatus = chosen.status
                }
                ComponentType.CHARGING_CASE -> {
                    val chosen = selectStrongerObservation(chargingCase, candidate)
                    chargingCase = chosen
                    caseStatus = chosen.status
                }
                ComponentType.UNKNOWN -> Unit
            }

            index += 2
        }

        val packet = DecodedBatteryPacket(
            left = left,
            right = right,
            chargingCase = chargingCase,
            leftStatus = leftStatus,
            rightStatus = rightStatus,
            caseStatus = caseStatus,
            servicePayloadHex = serviceHex,
            rawAdvertisementHex = rawHex,
            tlvEntries = tlvList,
            parsedDeviceName = parsedDeviceName,
            headerFlagByte = headerCheck.flagByte ?: 0x01,
            headerHex = headerCheck.headerHex
        )

        if (!packet.hasAnyReading) {
            return DecodeResult.Rejected(
                reason = "No actionable battery TLV readings (all components unknown or omitted)",
                stageHint = "TLV",
                servicePayloadHex = serviceHex,
                rawAdvertisementHex = rawHex,
                headerResult = headerCheck,
                tlvEntries = tlvList
            )
        }

        return DecodeResult.Accepted(packet = packet, headerResult = headerCheck)
    }

    private fun selectStrongerObservation(
        existing: ComponentReading?,
        candidate: ComponentReading
    ): ComponentReading {
        if (existing == null) return candidate
        return if (observationPriority(candidate.status) > observationPriority(existing.status)) {
            candidate
        } else {
            existing
        }
    }

    private fun observationPriority(status: DecodeStatus): Int = when (status) {
        DecodeStatus.VALID_READING -> 4
        DecodeStatus.CHARGING_STATUS_ONLY -> 3
        DecodeStatus.ABSENT_COMPONENT -> 2
        DecodeStatus.UNKNOWN_VALUE -> 1
        DecodeStatus.ABSENT -> 0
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
