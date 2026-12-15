package com.example

import com.example.ble.NoiseBleDecoder
import com.example.ble.NoiseBleDecoder.ChargingState
import com.example.ble.NoiseBleDecoder.ComponentType
import com.example.ble.NoiseBleDecoder.DecodeStatus
import com.example.data.BatterySource
import com.example.data.ComponentBatteryState
import com.example.data.ComponentPresence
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

        // Supplied live 15-byte capture:
        // Left=0xFD (charging/seated status only, percentage=null),
        // Right=0x64 (100%, not charging, present),
        // Case=0x5B (91%, not charging, present)
        const val CAPTURED_CHARGING_SERVICE_HEX: String =
            "01 01 00 06 02 00 03 DF FF 11 FD 13 64 14 5B"
    }

    // -------------------------------------------------------------------------
    // A. Verified component battery byte decoder tests
    // -------------------------------------------------------------------------

    @Test
    fun decodeComponentBatteryByte_decodesDirectNonChargingRange0x00To0x64() {
        val zero = NoiseBleDecoder.decodeComponentBatteryByte(0x00)
        assertEquals(0, zero.percentage)
        assertEquals(ChargingState.NOT_CHARGING, zero.chargingState)
        assertEquals(ComponentPresence.PRESENT, zero.presence)
        assertEquals(DecodeStatus.VALID_READING, zero.status)

        val mid = NoiseBleDecoder.decodeComponentBatteryByte(0x33)
        assertEquals(51, mid.percentage)
        assertEquals(ChargingState.NOT_CHARGING, mid.chargingState)
        assertEquals(ComponentPresence.PRESENT, mid.presence)
        assertEquals(DecodeStatus.VALID_READING, mid.status)

        val full = NoiseBleDecoder.decodeComponentBatteryByte(0x64)
        assertEquals(100, full.percentage)
        assertEquals(ChargingState.NOT_CHARGING, full.chargingState)
        assertEquals(ComponentPresence.PRESENT, full.presence)
        assertEquals(DecodeStatus.VALID_READING, full.status)
    }

    @Test
    fun decodeComponentBatteryByte_decodes0x70To0x7FAnd0xFDAsChargingStatusOnlyWithoutFabricatingPercentage() {
        val chargingBytes = (0x70..0x7F).toList() + listOf(0xFD)
        chargingBytes.forEach { raw ->
            val decoded = NoiseBleDecoder.decodeComponentBatteryByte(raw)
            assertNull("Raw 0x%02X must not fabricate a percentage".format(raw), decoded.percentage)
            assertEquals("Raw 0x%02X charging".format(raw), ChargingState.CHARGING, decoded.chargingState)
            assertEquals("Raw 0x%02X presence".format(raw), ComponentPresence.PRESENT, decoded.presence)
            assertEquals("Raw 0x%02X status".format(raw), DecodeStatus.CHARGING_STATUS_ONLY, decoded.status)
        }
    }

    @Test
    fun decodeComponentBatteryByte_decodes0xFFAsAbsentComponent() {
        val absent = NoiseBleDecoder.decodeComponentBatteryByte(0xFF)
        assertNull(absent.percentage)
        assertEquals(ChargingState.NOT_CHARGING, absent.chargingState)
        assertEquals(ComponentPresence.ABSENT, absent.presence)
        assertEquals(DecodeStatus.ABSENT_COMPONENT, absent.status)
    }

    @Test
    fun decodeComponentBatteryByte_treatsOtherUnrecognizedBytesAsUnknown() {
        val unverifiedBytes = listOf(0x65, 0x6F, 0x80, 0x88, 0xA4, 0xFC, 0xFE)
        unverifiedBytes.forEach { raw ->
            val decoded = NoiseBleDecoder.decodeComponentBatteryByte(raw)
            assertNull("Raw 0x%02X must not produce a percentage".format(raw), decoded.percentage)
            assertEquals("Raw 0x%02X charging state".format(raw), ChargingState.UNKNOWN, decoded.chargingState)
            assertEquals("Raw 0x%02X presence".format(raw), ComponentPresence.UNKNOWN, decoded.presence)
            assertEquals("Raw 0x%02X status".format(raw), DecodeStatus.UNKNOWN_VALUE, decoded.status)
        }
    }

    // -------------------------------------------------------------------------
    // B. Packet decoder tests
    // -------------------------------------------------------------------------

    @Test
    fun decodeServiceData_suppliedPacketDecodesLeftChargingOnlyRight100NotChargingCase91NotCharging() {
        val payload = NoiseBleDecoder.hexStringToByteArray(CAPTURED_CHARGING_SERVICE_HEX)
        val result = NoiseBleDecoder.decodeServiceDataWithResult(
            serviceData = payload,
            parsedDeviceName = NoiseBleDecoder.DEFAULT_DEVICE_NAME
        )

        assertTrue(result is NoiseBleDecoder.DecodeResult.Accepted)
        val packet = (result as NoiseBleDecoder.DecodeResult.Accepted).packet

        assertEquals(0x01, packet.headerFlagByte)
        assertEquals(DecodeStatus.CHARGING_STATUS_ONLY, packet.leftStatus)
        assertEquals(DecodeStatus.VALID_READING, packet.rightStatus)
        assertEquals(DecodeStatus.VALID_READING, packet.caseStatus)

        // Left: 0x11 0xFD -> charging status only (percentage=null, charging=true, PRESENT)
        val left = packet.left
        assertNotNull(left)
        assertNull(left?.percentage)
        assertEquals(ChargingState.CHARGING, left?.chargingState)
        assertEquals(ComponentPresence.PRESENT, left?.presence)
        assertTrue(left?.isCharging == true)
        assertEquals(0x11, left?.rawTag)

        // Right: 0x13 0x64 -> 100%, Not Charging, PRESENT
        val right = packet.right
        assertNotNull(right)
        assertEquals(100, right?.percentage)
        assertEquals(ChargingState.NOT_CHARGING, right?.chargingState)
        assertEquals(ComponentPresence.PRESENT, right?.presence)
        assertFalse(right?.isCharging == true)
        assertEquals(0x13, right?.rawTag)

        // Case: 0x14 0x5B -> 91%, Not Charging, PRESENT
        val chargingCase = packet.chargingCase
        assertNotNull(chargingCase)
        assertEquals(91, chargingCase?.percentage)
        assertEquals(ChargingState.NOT_CHARGING, chargingCase?.chargingState)
        assertEquals(ComponentPresence.PRESENT, chargingCase?.presence)
        assertFalse(chargingCase?.isCharging == true)
        assertEquals(0x14, chargingCase?.rawTag)

        assertEquals(
            listOf(ComponentType.LEFT_EARBUD, ComponentType.RIGHT_EARBUD, ComponentType.CHARGING_CASE),
            packet.tlvEntries.map { it.componentType }
        )
        assertTrue(packet.unknownTlvEntries.isEmpty())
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
        assertEquals(51, decoded.left?.percentage)
        assertEquals(ChargingState.NOT_CHARGING, decoded.left?.chargingState)
        assertEquals(ComponentPresence.PRESENT, decoded.left?.presence)

        // 0x13 -> 0x56 = 86%, not charging
        assertEquals(86, decoded.right?.percentage)
        assertEquals(ChargingState.NOT_CHARGING, decoded.right?.chargingState)
        assertEquals(ComponentPresence.PRESENT, decoded.right?.presence)

        // 0x14 -> 0x2B = 43%, not charging
        assertEquals(43, decoded.chargingCase?.percentage)
        assertEquals(ChargingState.NOT_CHARGING, decoded.chargingCase?.chargingState)
        assertEquals(ComponentPresence.PRESENT, decoded.chargingCase?.presence)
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

        // 0x14 -> 0x58 = 88%, not charging
        assertEquals(88, accepted.packet.chargingCase?.percentage)
        assertEquals(ChargingState.NOT_CHARGING, accepted.packet.chargingCase?.chargingState)
    }

    @Test
    fun decodeServiceData_supportsBothRightTags0x12And0x13WithChargingStatusAndAbsentSentinel() {
        // 0x11=0x70 (charging only), 0x12=0x76 (charging only), 0x14=0x5B (91%)
        val payload0x12 = NoiseBleDecoder.hexStringToByteArray(
            "01 01 00 06 02 00 03 DF FF 11 70 12 76 14 5B"
        )
        val decoded0x12 = NoiseBleDecoder.decodeServiceData(payload0x12)
        assertNotNull(decoded0x12)
        assertNull(decoded0x12!!.left?.percentage)
        assertEquals(ChargingState.CHARGING, decoded0x12.left?.chargingState)
        assertEquals(DecodeStatus.CHARGING_STATUS_ONLY, decoded0x12.leftStatus)
        assertNull(decoded0x12.right?.percentage)
        assertEquals(ChargingState.CHARGING, decoded0x12.right?.chargingState)
        assertEquals(DecodeStatus.CHARGING_STATUS_ONLY, decoded0x12.rightStatus)
        assertEquals(91, decoded0x12.chargingCase?.percentage)
        assertEquals(ChargingState.NOT_CHARGING, decoded0x12.chargingCase?.chargingState)

        // 0x11=0x73 (charging only), 0x13=0x7F (charging only), 0x14=0xFF (ABSENT)
        val payload0x13 = NoiseBleDecoder.hexStringToByteArray(
            "00 01 00 06 02 00 03 DF FF 11 73 13 7F 14 FF"
        )
        val decoded0x13 = NoiseBleDecoder.decodeServiceData(payload0x13)
        assertNotNull(decoded0x13)
        assertEquals(DecodeStatus.CHARGING_STATUS_ONLY, decoded0x13!!.leftStatus)
        assertEquals(DecodeStatus.CHARGING_STATUS_ONLY, decoded0x13.rightStatus)
        assertEquals(DecodeStatus.ABSENT_COMPONENT, decoded0x13.caseStatus)
        assertNull(decoded0x13.chargingCase?.percentage)
        assertEquals(ComponentPresence.ABSENT, decoded0x13.chargingCase?.presence)
        assertEquals(ChargingState.NOT_CHARGING, decoded0x13.chargingCase?.chargingState)
    }

    @Test
    fun decodeServiceData_handlesUnknownBytesWithoutCorruptingValidReadings() {
        // Left=0x88 (unknown), Right=0x71 (charging status only), Case=0xFE (unknown)
        val payload = NoiseBleDecoder.hexStringToByteArray(
            "01 01 00 06 02 00 03 DF FF 11 88 13 71 14 FE"
        )
        val decoded = NoiseBleDecoder.decodeServiceData(payload)
        assertNotNull(decoded)
        decoded!!

        assertEquals(DecodeStatus.UNKNOWN_VALUE, decoded.leftStatus)
        assertNull(decoded.left?.percentage)

        assertEquals(DecodeStatus.CHARGING_STATUS_ONLY, decoded.rightStatus)
        assertNull(decoded.right?.percentage)
        assertEquals(ChargingState.CHARGING, decoded.right?.chargingState)

        assertEquals(DecodeStatus.UNKNOWN_VALUE, decoded.caseStatus)
        assertNull(decoded.chargingCase?.percentage)

        assertEquals(2, decoded.unknownTlvEntries.size)
        assertTrue(decoded.unknownTlvEntries.any { it.tag == 0x11 && it.rawValue == 0x88 })
        assertTrue(decoded.unknownTlvEntries.any { it.tag == 0x14 && it.rawValue == 0xFE })
    }

    @Test
    fun decodeServiceData_rejectsAllUnknownTlvPacketsWhileExposingDiagnosticsEntries() {
        val allUnknown = NoiseBleDecoder.hexStringToByteArray(
            "01 01 00 06 02 00 03 DF FF 11 88 13 99 14 FE"
        )
        val unknownResult = NoiseBleDecoder.decodeServiceDataWithResult(allUnknown)
        assertTrue(unknownResult is NoiseBleDecoder.DecodeResult.Rejected)
        val rejected = unknownResult as NoiseBleDecoder.DecodeResult.Rejected
        assertEquals(3, rejected.tlvEntries.size)
        assertTrue(rejected.tlvEntries.all { it.status == DecodeStatus.UNKNOWN_VALUE })
        assertNull(NoiseBleDecoder.decodeServiceData(allUnknown))
    }

    @Test
    fun decodeServiceData_partialTlvMarksOmittedComponentsAbsentAndNeverZero() {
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
        // Duplicate 0x11 (valid 0x50 followed by unknown 0xFE) plus unknown tag 0x15=0x22
        val payload = NoiseBleDecoder.hexStringToByteArray(
            "01 01 00 06 02 00 03 DF FF 11 50 11 FE 15 22"
        )
        val decoded = NoiseBleDecoder.decodeServiceData(payload)
        assertNotNull(decoded)
        decoded!!

        // Valid 0x50 (80%) must NOT be clobbered by subsequent 0xFE
        assertEquals(80, decoded.left?.percentage)
        assertEquals(DecodeStatus.VALID_READING, decoded.leftStatus)
        assertTrue(decoded.unknownTlvEntries.any { it.tag == 0x15 && it.rawValue == 0x22 })
        assertTrue(decoded.unknownTlvEntries.any { it.tag == 0x11 && it.rawValue == 0xFE })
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

        val tooShort = NoiseBleDecoder.hexStringToByteArray("01 01 00 06 02")
        val shortResult = NoiseBleDecoder.decodeServiceDataWithResult(tooShort)
        assertTrue(shortResult is NoiseBleDecoder.DecodeResult.Rejected)
        assertTrue((shortResult as NoiseBleDecoder.DecodeResult.Rejected).reason.contains("short", ignoreCase = true))

        val headerOnly = NoiseBleDecoder.hexStringToByteArray("01 01 00 06 02 00 03 DF FF")
        val headerOnlyResult = NoiseBleDecoder.decodeServiceDataWithResult(headerOnly)
        assertTrue(headerOnlyResult is NoiseBleDecoder.DecodeResult.Rejected)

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
            rawLeft = ComponentBatteryState(
                percentage = 92,
                charging = true,
                presence = ComponentPresence.PRESENT,
                percentageSource = BatterySource.BLE,
                chargingSource = BatterySource.BLE
            ),
            rawRight = ComponentBatteryState(
                percentage = 86,
                charging = false,
                presence = ComponentPresence.PRESENT,
                percentageSource = BatterySource.BLE,
                chargingSource = BatterySource.BLE
            ),
            chargingCase = ComponentBatteryState(
                percentage = 91,
                charging = false,
                presence = ComponentPresence.PRESENT,
                percentageSource = BatterySource.BLE,
                chargingSource = BatterySource.BLE
            ),
            swapLeftRight = true
        )

        assertEquals(86, state.leftPercent)
        assertEquals(ChargingState.NOT_CHARGING, state.leftChargingState)
        assertFalse(state.leftCharging)

        assertEquals(92, state.rightPercent)
        assertEquals(ChargingState.CHARGING, state.rightChargingState)
        assertTrue(state.rightCharging)

        assertEquals(91, state.casePercent)
        assertEquals(ChargingState.NOT_CHARGING, state.caseChargingState)
        assertFalse(state.caseCharging)
        assertEquals("L: 86% | R: 92%+ | Case: 91%", state.formatNotificationSummary())
    }

    @Test
    fun macAddressValidation_acceptsValidAndRejectsInvalid() {
        assertTrue(NoiseBleDecoder.isValidMacAddress("08:12:87:BD:4E:CC"))
        assertTrue(NoiseBleDecoder.isValidMacAddress("aa:bb:cc:dd:ee:ff"))
        assertFalse(NoiseBleDecoder.isValidMacAddress("08-12-87-BD-4E-CC"))
        assertFalse(NoiseBleDecoder.isValidMacAddress("not-a-mac"))
    }
}
