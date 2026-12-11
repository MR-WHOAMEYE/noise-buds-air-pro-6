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
        // Test-only captured BLE advertisement fixture (never included in production main source)
        const val CAPTURED_RAW_ADV_HEX: String =
            "02 01 18 15 09 4E 6F 69 73 65 20 41 69 72 20 42 75 64 73 20 50 72 6F 20 36 " +
                "12 16 51 43 01 01 00 06 02 00 03 DF FF 11 33 13 56 14 2B"
    }

    @Test
    fun decodeCapturedRawAdvertisementFrame_parsesExactBatteryValues() {
        val raw = NoiseBleDecoder.hexStringToByteArray(CAPTURED_RAW_ADV_HEX)
        val result = NoiseBleDecoder.decodeRawAdvertisementWithResult(raw)

        assertTrue(result is NoiseBleDecoder.DecodeResult.Accepted)
        val decoded = (result as NoiseBleDecoder.DecodeResult.Accepted).packet

        assertEquals("Noise Air Buds Pro 6", decoded.parsedDeviceName)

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
            "01 01 00 06 02 00 03 DF FF 11 B0 13 C5 14 FE"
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
    fun decodeRawAdvertisement_rejectsFramesWithout0x4351ServiceData() {
        // Valid AD structure with a different 16-bit Service UUID (0x180F Battery Service)
        val unrelatedAdv = NoiseBleDecoder.hexStringToByteArray(
            "02 01 06 05 16 0F 18 01 50"
        )
        val result = NoiseBleDecoder.decodeRawAdvertisementWithResult(unrelatedAdv)
        assertTrue(result is NoiseBleDecoder.DecodeResult.Rejected)
        assertTrue((result as NoiseBleDecoder.DecodeResult.Rejected).reason.contains("0x4351"))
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
