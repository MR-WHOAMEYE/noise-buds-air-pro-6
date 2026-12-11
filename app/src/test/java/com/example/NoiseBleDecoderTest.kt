package com.example

import com.example.ble.NoiseBleDecoder
import com.example.ble.NoiseBleDecoder.ChargingState
import com.example.ble.NoiseBleDecoder.ComponentType
import com.example.ble.NoiseBleDecoder.DecodeStatus
import com.example.data.PersistedBudsState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoiseBleDecoderTest {

    companion object {
        // Test-only captured BLE advertisement fixtures (never included in production main source)
        const val CAPTURED_RAW_ADV_HEX: String =
            "02 01 18 15 09 4E 6F 69 73 65 20 41 69 72 20 42 75 64 73 20 50 72 6F 20 36 " +
                "12 16 51 43 01 01 00 06 02 00 03 DF FF 11 33 13 56 14 2B"

        const val CAPTURED_FLAG_00_SERVICE_HEX: String =
            "00 01 00 06 02 00 03 DF FF 11 3E 12 5C 14 58"

        // Supplied live 15-byte capture: Left=0xFD (100% charging), Right=0x64 (100% not charging), Case=0x5B (91% unknown charging)
        const val CAPTURED_CHARGING_SERVICE_HEX: String =
            "01 01 00 06 02 00 03 DF FF 11 FD 13 64 14 5B"
    }

    // -------------------------------------------------------------------------
    // A. Earbud battery decoder tests
    // -------------------------------------------------------------------------

    @Test
    fun decodeEarbudBatteryByte_decodesDirectNonChargingRange0x00To0x64() {
        val zero = NoiseBleDecoder.decodeEarbudBatteryByte(0x00)
        assertEquals(0, zero.percentage)
        assertEquals(ChargingState.NOT_CHARGING, zero.chargingState)
        assertEquals(DecodeStatus.VALID_READING, zero.status)

        val mid = NoiseBleDecoder.decodeEarbudBatteryByte(0x33)
        assertEquals(51, mid.percentage)
        assertEquals(ChargingState.NOT_CHARGING, mid.chargingState)
        assertEquals(DecodeStatus.VALID_READING, mid.status)

        val full = NoiseBleDecoder.decodeEarbudBatteryByte(0x64)
        assertEquals(100, full.percentage)
        assertEquals(ChargingState.NOT_CHARGING, full.chargingState)
        assertEquals(DecodeStatus.VALID_READING, full.status)
    }

    @Test
    fun decodeEarbudBatteryByte_decodesObservedChargingRange0x70To0x76() {
        val expectedMap = mapOf(
            0x70 to 94,
            0x71 to 95,
            0x72 to 96,
            0x73 to 97,
            0x74 to 98,
            0x75 to 99,
            0x76 to 100
        )

        expectedMap.forEach { (raw, expectedPct) ->
            val decoded = NoiseBleDecoder.decodeEarbudBatteryByte(raw)
            assertEquals("Raw 0x%02X percentage".format(raw), expectedPct, decoded.percentage)
            assertEquals("Raw 0x%02X charging".format(raw), ChargingState.CHARGING, decoded.chargingState)
            assertEquals("Raw 0x%02X status".format(raw), DecodeStatus.VALID_READING, decoded.status)
        }
    }

    @Test
    fun decodeEarbudBatteryByte_decodes0xFDAsFullCharging() {
        val fullCharging = NoiseBleDecoder.decodeEarbudBatteryByte(0xFD)
        assertEquals(100, fullCharging.percentage)
        assertEquals(ChargingState.CHARGING, fullCharging.chargingState)
        assertEquals(DecodeStatus.VALID_READING, fullCharging.status)
    }

    @Test
    fun decodeEarbudBatteryByte_treats0x77To0x7FAnd0xFFAndUnverifiedBytesAsUnknown() {
        // Must NEVER apply 0x70-0x76 formula to 0x77-0x7F or clamp 0xFF to 100%
        val unverifiedBytes = listOf(0x65, 0x6F, 0x77, 0x78, 0x7F, 0xA4, 0xFC, 0xFE, 0xFF)
        unverifiedBytes.forEach { raw ->
            val decoded = NoiseBleDecoder.decodeEarbudBatteryByte(raw)
            assertNull("Raw 0x%02X must not produce a percentage".format(raw), decoded.percentage)
            assertEquals("Raw 0x%02X charging state".format(raw), ChargingState.UNKNOWN, decoded.chargingState)
            assertEquals("Raw 0x%02X status".format(raw), DecodeStatus.UNKNOWN_VALUE, decoded.status)
        }
    }

    // -------------------------------------------------------------------------
    // B. Charging-case battery decoder tests
    // -------------------------------------------------------------------------

    @Test
    fun decodeCaseBatteryByte_acceptsOnly0x00To0x64WithUnknownChargingState() {
        listOf(0x00 to 0, 0x33 to 51, 0x5B to 91, 0x64 to 100).forEach { (raw, expectedPct) ->
            val decoded = NoiseBleDecoder.decodeCaseBatteryByte(raw)
            assertEquals("Case 0x%02X percentage".format(raw), expectedPct, decoded.percentage)
            assertEquals("Case 0x%02X charging must remain UNKNOWN".format(raw), ChargingState.UNKNOWN, decoded.chargingState)
            assertEquals("Case 0x%02X status".format(raw), DecodeStatus.VALID_READING, decoded.status)
        }
    }

    @Test
    fun decodeCaseBatteryByte_rejectsEarbudChargingBytesAndOutOfRangeAsUnknown() {
        // Earbud charging encodings (0x70..0x76, 0xFD) and 0xFF MUST NEVER decode as valid case percentages
        val rejectedCaseBytes = listOf(0x65, 0x70, 0x71, 0x76, 0x77, 0xFD, 0xFE, 0xFF)
        rejectedCaseBytes.forEach { raw ->
            val decoded = NoiseBleDecoder.decodeCaseBatteryByte(raw)
            assertNull("Case 0x%02X must return null percentage".format(raw), decoded.percentage)
            assertEquals("Case 0x%02X charging state".format(raw), ChargingState.UNKNOWN, decoded.chargingState)
            assertEquals("Case 0x%02X status".format(raw), DecodeStatus.UNKNOWN_VALUE, decoded.status)
        }
    }

    // -------------------------------------------------------------------------
    // C. Packet decoder tests
    // -------------------------------------------------------------------------

    @Test
    fun decodeServiceData_suppliedPacketDecodesLeft100ChargingRight100NotChargingCase91Unknown() {
        val payload = NoiseBleDecoder.hexStringToByteArray(CAPTURED_CHARGING_SERVICE_HEX)
        val result = NoiseBleDecoder.decodeServiceDataWithResult(
            serviceData = payload,
            parsedDeviceName = NoiseBleDecoder.DEFAULT_DEVICE_NAME
        )

        assertTrue(result is NoiseBleDecoder.DecodeResult.Accepted)
        val packet = (result as NoiseBleDecoder.DecodeResult.Accepted).packet

        assertEquals(0x01, packet.headerFlagByte)
        assertEquals(DecodeStatus.VALID_READING, packet.leftStatus)
        assertEquals(DecodeStatus.VALID_READING, packet.rightStatus)
        assertEquals(DecodeStatus.VALID_READING, packet.caseStatus)

        // Left: 0x11 0xFD -> 100%, Charging
        val left = packet.left
        assertNotNull(left)
        assertEquals(100, left?.percentage)
        assertEquals(ChargingState.CHARGING, left?.chargingState)
        assertTrue(left?.isCharging == true)
        assertEquals(0x11, left?.rawTag)

        // Right: 0x13 0x64 -> 100%, Not Charging
        val right = packet.right
        assertNotNull(right)
        assertEquals(100, right?.percentage)
        assertEquals(ChargingState.NOT_CHARGING, right?.chargingState)
        assertFalse(right?.isCharging == true)
        assertEquals(0x13, right?.rawTag)

        // Case: 0x14 0x5B -> 91%, Charging state unknown
        val chargingCase = packet.chargingCase
        assertNotNull(chargingCase)
        assertEquals(91, chargingCase?.percentage)
        assertEquals(ChargingState.UNKNOWN, chargingCase?.chargingState)
        assertFalse(chargingCase?.isCharging == true)
        assertEquals(0x14, chargingCase?.rawTag)

        assertEquals(
            listOf(ComponentType.LEFT_EARBUD, ComponentType.RIGHT_EARBUD, ComponentType.CHARGING_CASE),
            packet.tlvEntries.map { it.componentType }
        )
        assertTrue(packet.unknownTlvEntries.isEmpty())
    }

    @Test
    fun decodeCapturedRawAdvertisementFrame_parsesExactBatteryValuesAndUnknownCaseCharging() {
        val raw = NoiseBleDecoder.hexStringToByteArray(CAPTURED_RAW_ADV_HEX)
        val result = NoiseBleDecoder.decodeRawAdvertisementWithResult(raw)

        assertTrue(result is NoiseBleDecoder.DecodeResult.Accepted)
        val decoded = (result as NoiseBleDecoder.DecodeResult.Accepted).packet

        assertEquals("Noise Air Buds Pro 6", decoded.parsedDeviceName)
        assertEquals(0x01, decoded.headerFlagByte)

        // 0x11 -> 0x33 = 51%, not charging
        assertEquals(51, decoded.left?.percentage)
        assertEquals(ChargingState.NOT_CHARGING, decoded.left?.chargingState)

        // 0x13 -> 0x56 = 86%, not charging
        assertEquals(86, decoded.right?.percentage)
        assertEquals(ChargingState.NOT_CHARGING, decoded.right?.chargingState)

        // 0x14 -> 0x2B = 43%, charging state unknown
        assertEquals(43, decoded.chargingCase?.percentage)
        assertEquals(ChargingState.UNKNOWN, decoded.chargingCase?.chargingState)
    }

    @Test
    fun decodeServiceData_acceptsConfirmedFlag0x00VariantAndAlternateRightTag0x12() {
        val payload = NoiseBleDecoder.hexStringToByteArray(CAPTURED_FLAG_00_SERVICE_HEX)
        assertTrue(NoiseBleDecoder.matchesHeaderPrefix(payload))

        val result = NoiseBleDecoder.decodeServiceDataWithResult(
            serviceData = payload,
            parsedDeviceName = NoiseBleDecoder.DEFAULT_DEVICE_NAME
        )
        assertTrue(result is NoiseBleDecoder.DecodeResult.Accepted)

        val accepted = result as NoiseBleDecoder.DecodeResult.Accepted
        assertEquals(0x00, accepted.headerResult.flagByte)
        assertEquals(0x00, accepted.packet.headerFlagByte)

        // 0x11 -> 0x3E = 62%, not charging
        assertEquals(62, accepted.packet.left?.percentage)
        assertEquals(ChargingState.NOT_CHARGING, accepted.packet.left?.chargingState)

        // 0x12 -> 0x5C = 92%, not charging
        assertEquals(92, accepted.packet.right?.percentage)
        assertEquals(ChargingState.NOT_CHARGING, accepted.packet.right?.chargingState)

        // 0x14 -> 0x58 = 88%, charging state unknown
        assertEquals(88, accepted.packet.chargingCase?.percentage)
        assertEquals(ChargingState.UNKNOWN, accepted.packet.chargingCase?.chargingState)
    }

    @Test
    fun decodeServiceData_supportsBothRightTags0x12And0x13WithObservedChargingRange() {
        // 0x11=0x70 (94% charging), 0x12=0x76 (100% charging), 0x14=0x5B (91% unknown)
        val payload0x12 = NoiseBleDecoder.hexStringToByteArray(
            "01 01 00 06 02 00 03 DF FF 11 70 12 76 14 5B"
        )
        val decoded0x12 = NoiseBleDecoder.decodeServiceData(payload0x12)
        assertNotNull(decoded0x12)
        assertEquals(94, decoded0x12!!.left?.percentage)
        assertEquals(ChargingState.CHARGING, decoded0x12.left?.chargingState)
        assertEquals(100, decoded0x12.right?.percentage)
        assertEquals(ChargingState.CHARGING, decoded0x12.right?.chargingState)
        assertEquals(91, decoded0x12.chargingCase?.percentage)
        assertEquals(ChargingState.UNKNOWN, decoded0x12.chargingCase?.chargingState)

        // 0x11=0x73 (97% charging), 0x13=0x75 (99% charging), 0x14=0xFF (unknown)
        val payload0x13 = NoiseBleDecoder.hexStringToByteArray(
            "00 01 00 06 02 00 03 DF FF 11 73 13 75 14 FF"
        )
        val decoded0x13 = NoiseBleDecoder.decodeServiceData(payload0x13)
        assertNotNull(decoded0x13)
        assertEquals(97, decoded0x13!!.left?.percentage)
        assertEquals(ChargingState.CHARGING, decoded0x13.left?.chargingState)
        assertEquals(99, decoded0x13.right?.percentage)
        assertEquals(ChargingState.CHARGING, decoded0x13.right?.chargingState)
        assertNull(decoded0x13.chargingCase)
        assertEquals(DecodeStatus.UNKNOWN_VALUE, decoded0x13.caseStatus)
        assertEquals(1, decoded0x13.unknownTlvEntries.size)
        assertEquals(0x14, decoded0x13.unknownTlvEntries.first().tag)
        assertEquals(0xFF, decoded0x13.unknownTlvEntries.first().rawValue)
    }

    @Test
    fun decodeServiceData_handlesUnknownComponentAndInvalidCaseValuesWithoutCorruptingValidReadings() {
        // Left=0x77 (unknown), Right=0x71 (95% charging), Case=0x70 (invalid for case -> unknown)
        val payload = NoiseBleDecoder.hexStringToByteArray(
            "01 01 00 06 02 00 03 DF FF 11 77 13 71 14 70"
        )
        val decoded = NoiseBleDecoder.decodeServiceData(payload)
        assertNotNull(decoded)
        decoded!!

        assertNull(decoded.left)
        assertEquals(DecodeStatus.UNKNOWN_VALUE, decoded.leftStatus)

        assertEquals(95, decoded.right?.percentage)
        assertEquals(ChargingState.CHARGING, decoded.right?.chargingState)
        assertEquals(DecodeStatus.VALID_READING, decoded.rightStatus)

        assertNull(decoded.chargingCase)
        assertEquals(DecodeStatus.UNKNOWN_VALUE, decoded.caseStatus)

        assertEquals(2, decoded.unknownTlvEntries.size)
        assertTrue(decoded.unknownTlvEntries.any { it.tag == 0x11 && it.rawValue == 0x77 })
        assertTrue(decoded.unknownTlvEntries.any { it.tag == 0x14 && it.rawValue == 0x70 })
    }

    @Test
    fun decodeServiceData_rejectsAllUnknownOrInvalidTlvPacketsWhileExposingDiagnosticsEntries() {
        val allUnknown = NoiseBleDecoder.hexStringToByteArray(
            "01 01 00 06 02 00 03 DF FF 11 FF 13 77 14 FD"
        )
        val unknownResult = NoiseBleDecoder.decodeServiceDataWithResult(allUnknown)
        assertTrue(unknownResult is NoiseBleDecoder.DecodeResult.Rejected)
        val rejected = unknownResult as NoiseBleDecoder.DecodeResult.Rejected
        assertEquals(3, rejected.tlvEntries.size)
        assertTrue(rejected.tlvEntries.all { it.status == DecodeStatus.UNKNOWN_VALUE })
        assertNull(NoiseBleDecoder.decodeServiceData(allUnknown))
    }

    @Test
    fun decodeServiceData_partialTlvMarksMissingComponentsAbsentAndNeverZero() {
        // Only Left earbud (0x11 = 0x40 = 64%) present; Right and Case omitted
        val partialPayload = NoiseBleDecoder.hexStringToByteArray(
            "01 01 00 06 02 00 03 DF FF 11 40"
        )
        val decoded = NoiseBleDecoder.decodeServiceData(partialPayload)
        assertNotNull(decoded)
        decoded!!

        assertEquals(64, decoded.left?.percentage)
        assertEquals(ChargingState.NOT_CHARGING, decoded.left?.chargingState)
        assertEquals(DecodeStatus.VALID_READING, decoded.leftStatus)

        assertNull(decoded.right)
        assertEquals(DecodeStatus.ABSENT, decoded.rightStatus)

        assertNull(decoded.chargingCase)
        assertEquals(DecodeStatus.ABSENT, decoded.caseStatus)
    }

    @Test
    fun decodeServiceData_handlesUnknownTagsAndDuplicateTagPriority() {
        // Duplicate 0x11 (valid 0x50 followed by unknown 0xFF) plus unknown tag 0x15=0x22
        val payload = NoiseBleDecoder.hexStringToByteArray(
            "01 01 00 06 02 00 03 DF FF 11 50 11 FF 15 22"
        )
        val decoded = NoiseBleDecoder.decodeServiceData(payload)
        assertNotNull(decoded)
        decoded!!

        // Valid 0x50 (80%) must NOT be clobbered by subsequent 0xFF
        assertEquals(80, decoded.left?.percentage)
        assertEquals(DecodeStatus.VALID_READING, decoded.leftStatus)
        // Unknown tag 0x15 and unknown byte 0xFF are surfaced in unknownTlvEntries
        assertTrue(decoded.unknownTlvEntries.any { it.tag == 0x15 && it.rawValue == 0x22 })
        assertTrue(decoded.unknownTlvEntries.any { it.tag == 0x11 && it.rawValue == 0xFF })
    }

    @Test
    fun validateHeader_rejectsUnsupportedFlagBytesMutatedSignatureAndMalformedLengths() {
        val unsupportedFlag02 = NoiseBleDecoder.hexStringToByteArray(
            "02 01 00 06 02 00 03 DF FF 11 3E 12 5C 14 58"
        )
        val flag02Check = NoiseBleDecoder.validateHeader(unsupportedFlag02)
        assertFalse(flag02Check.isValid)
        assertTrue(flag02Check.reason.contains("flag byte 0x02", ignoreCase = true))

        val unsupportedFlagFF = NoiseBleDecoder.hexStringToByteArray(
            "FF 01 00 06 02 00 03 DF FF 11 3E 12 5C 14 58"
        )
        assertFalse(NoiseBleDecoder.validateHeader(unsupportedFlagFF).isValid)

        val mutatedSignatureByte1 = NoiseBleDecoder.hexStringToByteArray(
            "00 02 00 06 02 00 03 DF FF 11 3E 12 5C 14 58"
        )
        val sig1Check = NoiseBleDecoder.validateHeader(mutatedSignatureByte1)
        assertFalse(sig1Check.isValid)
        assertTrue(sig1Check.reason.contains("byte 1", ignoreCase = true))

        val mutatedSignatureByte8 = NoiseBleDecoder.hexStringToByteArray(
            "01 01 00 06 02 00 03 DF FE 11 3E 12 5C 14 58"
        )
        val sig8Check = NoiseBleDecoder.validateHeader(mutatedSignatureByte8)
        assertFalse(sig8Check.isValid)
        assertTrue(sig8Check.reason.contains("byte 8", ignoreCase = true))

        // Too short (< 9 header bytes)
        val tooShort = NoiseBleDecoder.hexStringToByteArray("01 01 00 06 02")
        val shortResult = NoiseBleDecoder.decodeServiceDataWithResult(tooShort)
        assertTrue(shortResult is NoiseBleDecoder.DecodeResult.Rejected)
        assertTrue((shortResult as NoiseBleDecoder.DecodeResult.Rejected).reason.contains("short", ignoreCase = true))

        // Header only (9 bytes, 0 TLV bytes) -> rejected
        val headerOnly = NoiseBleDecoder.hexStringToByteArray("01 01 00 06 02 00 03 DF FF")
        val headerOnlyResult = NoiseBleDecoder.decodeServiceDataWithResult(headerOnly)
        assertTrue(headerOnlyResult is NoiseBleDecoder.DecodeResult.Rejected)

        // Header + 1 truncated TLV byte (10 bytes total) -> rejected
        val truncatedTlv = NoiseBleDecoder.hexStringToByteArray("01 01 00 06 02 00 03 DF FF 11")
        val truncatedResult = NoiseBleDecoder.decodeServiceDataWithResult(truncatedTlv)
        assertTrue(truncatedResult is NoiseBleDecoder.DecodeResult.Rejected)
    }

    @Test
    fun extractFromRawAdvertisement_extracts0x4351ServiceDataAndRejectsMissingUuid() {
        val raw = NoiseBleDecoder.hexStringToByteArray(CAPTURED_RAW_ADV_HEX)
        val extracted = NoiseBleDecoder.extractFromRawAdvertisement(raw)
        assertTrue(extracted.hasServiceUuid0x4351)
        assertEquals("Noise Air Buds Pro 6", extracted.deviceName)
        assertEquals(15, extracted.servicePayload0x4351?.size)

        val unrelatedAdv = NoiseBleDecoder.hexStringToByteArray("02 01 06 05 16 0F 18 01 50")
        val result = NoiseBleDecoder.decodeRawAdvertisementWithResult(unrelatedAdv)
        assertTrue(result is NoiseBleDecoder.DecodeResult.Rejected)
        assertTrue((result as NoiseBleDecoder.DecodeResult.Rejected).reason.contains("0x4351"))
    }

    @Test
    fun validateDeviceIdentity_handlesConfiguredMacNameFallbackAndUnrelatedRejection() {
        val configuredMatch = NoiseBleDecoder.validateDeviceIdentity(
            configuredMac = "08:12:87:BD:4E:CC",
            advertisedMac = "08:12:87:bd:4e:cc",
            advertisedName = null
        )
        assertTrue(configuredMatch is NoiseBleDecoder.IdentityValidationResult.Accepted)
        configuredMatch as NoiseBleDecoder.IdentityValidationResult.Accepted
        assertEquals(NoiseBleDecoder.IdentityMatchType.CONFIGURED_MAC, configuredMatch.matchType)
        assertFalse(configuredMatch.macMismatchWithConfigured)

        val rotatingMacMatch = NoiseBleDecoder.validateDeviceIdentity(
            configuredMac = "08:12:87:BD:4E:CC",
            advertisedMac = "4A:19:7C:88:11:02",
            advertisedName = "Noise Air Buds Pro 6"
        )
        assertTrue(rotatingMacMatch is NoiseBleDecoder.IdentityValidationResult.Accepted)
        rotatingMacMatch as NoiseBleDecoder.IdentityValidationResult.Accepted
        assertEquals(NoiseBleDecoder.IdentityMatchType.DEVICE_NAME_FALLBACK, rotatingMacMatch.matchType)
        assertTrue(rotatingMacMatch.macMismatchWithConfigured)

        val unrelatedWrongName = NoiseBleDecoder.validateDeviceIdentity(
            configuredMac = "08:12:87:BD:4E:CC",
            advertisedMac = "AA:BB:CC:DD:EE:FF",
            advertisedName = "Some Other Earbuds"
        )
        assertTrue(unrelatedWrongName is NoiseBleDecoder.IdentityValidationResult.Rejected)

        val unrelatedBlankName = NoiseBleDecoder.validateDeviceIdentity(
            configuredMac = "08:12:87:BD:4E:CC",
            advertisedMac = "AA:BB:CC:DD:EE:FF",
            advertisedName = null
        )
        assertTrue(unrelatedBlankName is NoiseBleDecoder.IdentityValidationResult.Rejected)
    }

    @Test
    fun persistedState_swapLeftRightInvertsEffectiveChannelsOnlyAndFormatsSummary() {
        val state = PersistedBudsState(
            rawLeftPercent = 100,
            rawLeftChargingState = ChargingState.CHARGING,
            rawRightPercent = 86,
            rawRightChargingState = ChargingState.NOT_CHARGING,
            casePercent = 91,
            caseChargingState = ChargingState.UNKNOWN,
            swapLeftRight = true
        )

        assertEquals(86, state.leftPercent)
        assertEquals(ChargingState.NOT_CHARGING, state.leftChargingState)
        assertFalse(state.leftCharging)

        assertEquals(100, state.rightPercent)
        assertEquals(ChargingState.CHARGING, state.rightChargingState)
        assertTrue(state.rightCharging)

        assertEquals(91, state.casePercent)
        assertEquals(ChargingState.UNKNOWN, state.caseChargingState)
        assertFalse(state.caseCharging)
        assertEquals("L: 86% | R: 100%+ | Case: 91%", state.formatNotificationSummary())
    }

    @Test
    fun macAddressValidation_acceptsValidAndRejectsInvalid() {
        assertTrue(NoiseBleDecoder.isValidMacAddress("08:12:87:BD:4E:CC"))
        assertTrue(NoiseBleDecoder.isValidMacAddress("aa:bb:cc:dd:ee:ff"))
        assertFalse(NoiseBleDecoder.isValidMacAddress("08-12-87-BD-4E-CC"))
        assertFalse(NoiseBleDecoder.isValidMacAddress("not-a-mac"))
    }
}
