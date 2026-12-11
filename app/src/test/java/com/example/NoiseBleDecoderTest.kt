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

    @Test
    fun decodeReferenceRawAdvertisementFrame_parsesExactBatteryValues() {
        val raw = NoiseBleDecoder.hexStringToByteArray(NoiseBleDecoder.SAMPLE_RAW_ADV_HEX)
        val decoded = NoiseBleDecoder.decodeRawAdvertisement(raw)

        assertNotNull(decoded)
        decoded!!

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

        assertNull(decoded.chargingCase)
    }

    @Test
    fun decodeServiceData_rejectsInvalidHeaderOrShortPayload() {
        val wrongHeader = NoiseBleDecoder.hexStringToByteArray(
            "02 01 00 06 02 00 03 DF FF 11 33 13 56 14 2B"
        )
        assertNull(NoiseBleDecoder.decodeServiceData(wrongHeader))

        val tooShort = NoiseBleDecoder.hexStringToByteArray("01 01 00 06 02")
        assertNull(NoiseBleDecoder.decodeServiceData(tooShort))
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
