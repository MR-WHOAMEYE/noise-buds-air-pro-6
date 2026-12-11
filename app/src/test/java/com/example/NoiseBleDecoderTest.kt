package com.example

import com.example.ble.NoiseBleDecoder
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
    }

    @Test
    fun decodeCapturedRawAdvertisementFrame_parsesExactBatteryValues() {
        val raw = NoiseBleDecoder.hexStringToByteArray(CAPTURED_RAW_ADV_HEX)
        val result = NoiseBleDecoder.decodeRawAdvertisementWithResult(raw)

        assertTrue(result is NoiseBleDecoder.DecodeResult.Accepted)
        val decoded = (result as NoiseBleDecoder.DecodeResult.Accepted).packet

        assertEquals("Noise Air Buds Pro 6", decoded.parsedDeviceName)
        assertEquals(0x01, decoded.headerFlagByte)

        // 0x11 -> 0x33 = 51%, not charging
        val left = decoded.left
        assertNotNull(left)
        assertEquals(51, left?.percentage)
        assertFalse(left?.isCharging ?: true)

        // 0x13 -> 0x56 = 86%, not charging
        val right = decoded.right
        assertNotNull(right)
        assertEquals(86, right?.percentage)
        assertFalse(right?.isCharging ?: true)

        // 0x14 -> 0x2B = 43%, not charging
        val caseReading = decoded.chargingCase
        assertNotNull(caseReading)
        assertEquals(43, caseReading?.percentage)
        assertFalse(caseReading?.isCharging ?: true)
    }

    @Test
    fun decodeServiceData_acceptsConfirmedFlag0x00VariantAndDecodesExactPercentages() {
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
        assertFalse(accepted.packet.left?.isCharging ?: true)

        // 0x12 -> 0x5C = 92%, not charging
        assertEquals(92, accepted.packet.right?.percentage)
        assertFalse(accepted.packet.right?.isCharging ?: true)

        // 0x14 -> 0x58 = 88%, not charging
        assertEquals(88, accepted.packet.chargingCase?.percentage)
        assertFalse(accepted.packet.chargingCase?.isCharging ?: true)
    }

    @Test
    fun validateHeader_rejectsUnsupportedFlagBytesAndMutatedSignatureBytes() {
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
    }

    @Test
    fun decodeServiceData_handlesChargingOffsetAndAlternateRightTag0x12() {
        // Header + 0x11=0x70 (112 -> 48% charging), 0x12=0xA4 (164 -> 100% charging), 0x14=0xFF (unknown)
        val payload = NoiseBleDecoder.hexStringToByteArray(
            "01 01 00 06 02 00 03 DF FF 11 70 12 A4 14 FF"
        )
        val decoded = NoiseBleDecoder.decodeServiceData(payload)

        assertNotNull(decoded)
        decoded!!

        val left = decoded.left
        assertNotNull(left)
        assertEquals(48, left?.percentage)
        assertTrue(left?.isCharging ?: false)

        val right = decoded.right
        assertNotNull(right)
        assertEquals(100, right?.percentage)
        assertTrue(right?.isCharging ?: false)

        // Missing/0xFF component stays null, never invented as 0%
        assertNull(decoded.chargingCase)
    }

    @Test
    fun decodeBatteryByte_rejectsOutOfRangeBytesInsteadOfClampingTo100() {
        assertEquals(0 to false, NoiseBleDecoder.decodeBatteryByte(0x00))
        assertEquals(100 to false, NoiseBleDecoder.decodeBatteryByte(100))
        assertEquals(37 to true, NoiseBleDecoder.decodeBatteryByte(101))
        assertEquals(100 to true, NoiseBleDecoder.decodeBatteryByte(164)) // 0xA4
        assertNull(NoiseBleDecoder.decodeBatteryByte(165)) // 0xA5 out of range
        assertNull(NoiseBleDecoder.decodeBatteryByte(0xEE)) // corrupt byte
        assertNull(NoiseBleDecoder.decodeBatteryByte(0xFF)) // disconnected/unknown
    }

    @Test
    fun decodeServiceData_rejectsAllUnknownOrInvalidTlvPackets() {
        val allUnknown = NoiseBleDecoder.hexStringToByteArray(
            "01 01 00 06 02 00 03 DF FF 11 FF 13 FF 14 FF"
        )
        val unknownResult = NoiseBleDecoder.decodeServiceDataWithResult(allUnknown)
        assertTrue(unknownResult is NoiseBleDecoder.DecodeResult.Rejected)
        assertNull(NoiseBleDecoder.decodeServiceData(allUnknown))

        val allOutOfRange = NoiseBleDecoder.hexStringToByteArray(
            "00 01 00 06 02 00 03 DF FF 11 B0 13 C5 14 FE"
        )
        val invalidResult = NoiseBleDecoder.decodeServiceDataWithResult(allOutOfRange)
        assertTrue(invalidResult is NoiseBleDecoder.DecodeResult.Rejected)
        assertNull(NoiseBleDecoder.decodeServiceData(allOutOfRange))
    }

    @Test
    fun decodeServiceData_partialTlvLeavesMissingComponentsNullNeverZero() {
        // Only Left earbud (0x11 = 64%) present; Right and Case omitted
        val partialPayload = NoiseBleDecoder.hexStringToByteArray(
            "01 01 00 06 02 00 03 DF FF 11 40"
        )
        val decoded = NoiseBleDecoder.decodeServiceData(partialPayload)
        assertNotNull(decoded)
        decoded!!

        assertEquals(64, decoded.left?.percentage)
        assertFalse(decoded.left?.isCharging ?: true)
        assertNull(decoded.right)
        assertNull(decoded.chargingCase)
    }

    @Test
    fun decodeServiceData_rejectsInvalidHeaderOrShortPayload() {
        val wrongHeader = NoiseBleDecoder.hexStringToByteArray(
            "02 01 00 06 02 00 03 DF FF 11 33 13 56 14 2B"
        )
        val wrongHeaderResult = NoiseBleDecoder.decodeServiceDataWithResult(wrongHeader)
        assertTrue(wrongHeaderResult is NoiseBleDecoder.DecodeResult.Rejected)
        assertTrue((wrongHeaderResult as NoiseBleDecoder.DecodeResult.Rejected).reason.contains("header", ignoreCase = true))

        val tooShort = NoiseBleDecoder.hexStringToByteArray("01 01 00 06 02")
        val shortResult = NoiseBleDecoder.decodeServiceDataWithResult(tooShort)
        assertTrue(shortResult is NoiseBleDecoder.DecodeResult.Rejected)
        assertTrue((shortResult as NoiseBleDecoder.DecodeResult.Rejected).reason.contains("short", ignoreCase = true))
    }

    @Test
    fun extractFromRawAdvertisement_extracts0x4351ServiceDataAndRejectsMissingUuid() {
        val raw = NoiseBleDecoder.hexStringToByteArray(CAPTURED_RAW_ADV_HEX)
        val extracted = NoiseBleDecoder.extractFromRawAdvertisement(raw)
        assertTrue(extracted.hasServiceUuid0x4351)
        assertEquals("Noise Air Buds Pro 6", extracted.deviceName)
        assertEquals(15, extracted.servicePayload0x4351?.size)

        // Valid AD structure with a different 16-bit Service UUID (0x180F Battery Service)
        val unrelatedAdv = NoiseBleDecoder.hexStringToByteArray(
            "02 01 06 05 16 0F 18 01 50"
        )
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
    fun persistedState_swapLeftRightInvertsEffectiveChannelsOnly() {
        val state = PersistedBudsState(
            rawLeftPercent = 51,
            rawLeftCharging = true,
            rawRightPercent = 86,
            rawRightCharging = false,
            casePercent = 43,
            swapLeftRight = true
        )

        assertEquals(86, state.leftPercent)
        assertFalse(state.leftCharging)
        assertEquals(51, state.rightPercent)
        assertTrue(state.rightCharging)
        assertEquals(43, state.casePercent)
        assertEquals("L: 86% | R: 51%+ | Case: 43%", state.formatNotificationSummary())
    }

    @Test
    fun macAddressValidation_acceptsValidAndRejectsInvalid() {
        assertTrue(NoiseBleDecoder.isValidMacAddress("08:12:87:BD:4E:CC"))
        assertTrue(NoiseBleDecoder.isValidMacAddress("aa:bb:cc:dd:ee:ff"))
        assertFalse(NoiseBleDecoder.isValidMacAddress("08-12-87-BD-4E-CC"))
        assertFalse(NoiseBleDecoder.isValidMacAddress("not-a-mac"))
    }
}
