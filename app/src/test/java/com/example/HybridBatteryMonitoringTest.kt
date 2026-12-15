package com.example

import com.example.ble.HfpApiAccessStatus
import com.example.ble.HfpDeviceTelemetryAdapter
import com.example.ble.HfpPrimaryEarbud
import com.example.ble.HfpStatus
import com.example.ble.HfpTelemetryParser
import com.example.ble.HfpTelemetrySnapshot
import com.example.ble.NoiseBleDecoder
import com.example.ble.NoiseBleDecoder.ChargingState
import com.example.ble.NoiseBleDecoder.DecodeStatus
import com.example.data.BatteryRepository
import com.example.data.BatterySource
import com.example.data.ComponentBatteryState
import com.example.data.ComponentPresence
import com.example.data.HybridBatteryMerger
import com.example.data.PersistedBudsState
import com.example.data.ReadingFreshness
import com.example.data.TelemetryPreferencesStore
import com.example.ui.components.formatComponentStatusLabel
import com.example.widget.BudsBatteryWidget
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

/**
 * Comprehensive Phase 11 verification suite for Hybrid BLE 0x4351 + Classic Bluetooth HFP
 * battery monitoring:
 * - Section A: BLE decoder rules (0x00, 0x32, 0x64, 0x71, 0x7F, 0xFD, 0xFF, unknown, missing, bad header).
 * - Section B: Charging preservation & independent percentage/charging timestamps (incl. cold restart).
 * - Section C: Classic Bluetooth HFP & untethered metadata parsing, invalid/malformed inputs,
 *   unsupported/restricted APIs, permission denial, and public vendor AT events.
 * - Section D: Hybrid BLE + HFP merging priority, absent protection, primary-earbud-only fallback,
 *   no-case overall fallback, timestamp dominance, and end-to-end BatteryRepository integration.
 */
class HybridBatteryMonitoringTest {

    private class InMemoryStore(
        initial: PersistedBudsState = PersistedBudsState()
    ) : TelemetryPreferencesStore {
        private val flow = MutableStateFlow(initial)
        override val stateFlow: Flow<PersistedBudsState> = flow
        override suspend fun update(transform: (PersistedBudsState) -> PersistedBudsState) {
            flow.value = transform(flow.value)
        }
    }

    private fun decodePacket(tlvHex: String, headerPrefix: String = "01 01 00 06 02 00 03 DF FF"): NoiseBleDecoder.DecodedBatteryPacket {
        val bytes = NoiseBleDecoder.hexStringToByteArray("$headerPrefix $tlvHex")
        return NoiseBleDecoder.decodeServiceData(bytes)
            ?: error("Expected packet to decode: $headerPrefix $tlvHex")
    }

    // =========================================================================
    // A. BLE Decoder Tests (1-10)
    // =========================================================================

    @Test
    fun sectionA_bleDecoder_verifiedByteMappingsAndHeaderRejection() {
        // 1. 0x00 -> 0%, not charging, present
        val r00 = NoiseBleDecoder.decodeComponentBatteryByte(0x00)
        assertEquals(0, r00.percentage)
        assertEquals(ChargingState.NOT_CHARGING, r00.chargingState)
        assertEquals(ComponentPresence.PRESENT, r00.presence)
        assertEquals(DecodeStatus.VALID_READING, r00.status)

        // 2. 0x32 -> 50%, not charging, present
        val r32 = NoiseBleDecoder.decodeComponentBatteryByte(0x32)
        assertEquals(50, r32.percentage)
        assertEquals(ChargingState.NOT_CHARGING, r32.chargingState)
        assertEquals(ComponentPresence.PRESENT, r32.presence)
        assertEquals(DecodeStatus.VALID_READING, r32.status)

        // 3. 0x64 -> 100%, not charging, present
        val r64 = NoiseBleDecoder.decodeComponentBatteryByte(0x64)
        assertEquals(100, r64.percentage)
        assertEquals(ChargingState.NOT_CHARGING, r64.chargingState)
        assertEquals(ComponentPresence.PRESENT, r64.presence)
        assertEquals(DecodeStatus.VALID_READING, r64.status)

        // 4. 0x71 -> charging status only (percentage null, never 95%)
        val r71 = NoiseBleDecoder.decodeComponentBatteryByte(0x71)
        assertNull(r71.percentage)
        assertEquals(ChargingState.CHARGING, r71.chargingState)
        assertEquals(ComponentPresence.PRESENT, r71.presence)
        assertEquals(DecodeStatus.CHARGING_STATUS_ONLY, r71.status)

        // 5. 0x7F -> charging status only
        val r7F = NoiseBleDecoder.decodeComponentBatteryByte(0x7F)
        assertNull(r7F.percentage)
        assertEquals(ChargingState.CHARGING, r7F.chargingState)
        assertEquals(ComponentPresence.PRESENT, r7F.presence)
        assertEquals(DecodeStatus.CHARGING_STATUS_ONLY, r7F.status)

        // 6. 0xFD -> charging status only (NEVER interpreted as 100%)
        val rFD = NoiseBleDecoder.decodeComponentBatteryByte(0xFD)
        assertNull(rFD.percentage)
        assertEquals(ChargingState.CHARGING, rFD.chargingState)
        assertEquals(ComponentPresence.PRESENT, rFD.presence)
        assertEquals(DecodeStatus.CHARGING_STATUS_ONLY, rFD.status)

        // 7. 0xFF -> null percentage, not charging, ABSENT
        val rFF = NoiseBleDecoder.decodeComponentBatteryByte(0xFF)
        assertNull(rFF.percentage)
        assertEquals(ChargingState.NOT_CHARGING, rFF.chargingState)
        assertEquals(ComponentPresence.ABSENT, rFF.presence)
        assertEquals(DecodeStatus.ABSENT_COMPONENT, rFF.status)

        // 8. Unknown byte (0x88, 0xFE) -> UNKNOWN_VALUE
        listOf(0x65, 0x88, 0xA0, 0xFE).forEach { raw ->
            val rUnknown = NoiseBleDecoder.decodeComponentBatteryByte(raw)
            assertNull(rUnknown.percentage)
            assertEquals(ChargingState.UNKNOWN, rUnknown.chargingState)
            assertEquals(ComponentPresence.UNKNOWN, rUnknown.presence)
            assertEquals(DecodeStatus.UNKNOWN_VALUE, rUnknown.status)
        }

        // 9. Missing component tag -> no update to missing component
        val missingRightAndCase = decodePacket("11 32")
        assertEquals(50, missingRightAndCase.left?.percentage)
        assertNull(missingRightAndCase.right)
        assertEquals(DecodeStatus.ABSENT, missingRightAndCase.rightStatus)
        assertNull(missingRightAndCase.chargingCase)
        assertEquals(DecodeStatus.ABSENT, missingRightAndCase.caseStatus)

        // 10. Invalid header -> rejected
        val invalidHeader = NoiseBleDecoder.hexStringToByteArray(
            "02 01 00 06 02 00 03 DF FF 11 32 13 64 14 5B"
        )
        assertTrue(NoiseBleDecoder.decodeServiceDataWithResult(invalidHeader) is NoiseBleDecoder.DecodeResult.Rejected)
        assertNull(NoiseBleDecoder.decodeServiceData(invalidHeader))
    }

    // =========================================================================
    // B. Charging Preservation & Timestamp Independence Tests
    // =========================================================================

    @Test
    fun sectionB_chargingStatusPreservesPreviousPercentageWithoutRefreshingPercentageTimestamp() = runBlocking {
        val store = InMemoryStore()
        val repo = BatteryRepository(store)
        val t0 = 1_700_000_000_000L

        // Step 1: Left = 92% (0x5C), Right = 80% (0x50), Case = 70% (0x46) at t0
        assertTrue(
            repo.saveDecodedPacket(
                packet = decodePacket("11 5C 13 50 14 46"),
                macAddress = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
                deviceName = NoiseBleDecoder.DEFAULT_DEVICE_NAME,
                rssi = -55,
                timestampMillis = t0
            )
        )

        // Step 2: 1 minute later (t1), Left sends charging status 0x71 (no HFP available)
        val t1 = t0 + 60_000L
        assertTrue(
            repo.saveDecodedPacket(
                packet = decodePacket("11 71 13 50 14 46"),
                macAddress = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
                deviceName = NoiseBleDecoder.DEFAULT_DEVICE_NAME,
                rssi = -54,
                timestampMillis = t1
            )
        )

        val state = repo.getCurrentState()
        assertEquals(92, state.leftPercent)
        assertEquals(ChargingState.CHARGING, state.leftChargingState)
        assertEquals(ComponentPresence.PRESENT, state.leftPresence)
        assertEquals(BatterySource.BLE, state.leftComponent.percentageSource)
        assertEquals(BatterySource.BLE, state.leftComponent.chargingSource)
        // Percentage timestamp MUST remain t0 (unchanged!), charging timestamp MUST update to t1
        assertEquals(t0, state.leftComponent.percentageUpdatedAt)
        assertEquals(t1, state.leftComponent.chargingUpdatedAt)

        // Step 3: Cold restart -> cached 92% must remain STALE even when a live 0x71 arrives!
        val restartedRepo = BatteryRepository(store)
        val t2 = t1 + 10_000L
        assertTrue(
            restartedRepo.saveDecodedPacket(
                packet = decodePacket("11 71"),
                macAddress = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
                deviceName = NoiseBleDecoder.DEFAULT_DEVICE_NAME,
                rssi = -53,
                timestampMillis = t2
            )
        )
        val afterRestart = restartedRepo.getCurrentState()
        assertEquals(92, afterRestart.leftPercent)
        assertEquals(ChargingState.CHARGING, afterRestart.leftChargingState)
        assertEquals(t0, afterRestart.leftComponent.percentageUpdatedAt)
        assertEquals(t2, afterRestart.leftComponent.chargingUpdatedAt)
        assertEquals(ReadingFreshness.STALE, afterRestart.leftFreshness(t2 + 1_000L, requireLiveSession = true))
        assertEquals(ReadingFreshness.LIVE, afterRestart.leftChargingFreshness(t2 + 1_000L, requireLiveSession = true))
    }

    @Test
    fun sectionB_chargingStatusWithNoPreviousPercentageDisplaysChargingAndPlaceholderNeverZeroOr100() = runBlocking {
        val repo = BatteryRepository(InMemoryStore())
        val t0 = 1_700_000_000_000L

        assertTrue(
            repo.saveDecodedPacket(
                packet = decodePacket("11 FD 13 64 14 5B"),
                macAddress = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
                deviceName = NoiseBleDecoder.DEFAULT_DEVICE_NAME,
                rssi = -56,
                timestampMillis = t0
            )
        )

        val state = repo.getCurrentState()
        assertNull(state.leftPercent)
        assertEquals(ChargingState.CHARGING, state.leftChargingState)
        assertEquals(ComponentPresence.PRESENT, state.leftPresence)
        assertNull(state.leftComponent.percentageUpdatedAt)
        assertEquals(t0, state.leftComponent.chargingUpdatedAt)

        // UI & widget formatting never fabricate 0% or 100%
        assertEquals("--%+", BudsBatteryWidget.formatPercent(state.leftPercent, state.leftChargingState, state.leftPresence))
        assertEquals(
            "Charging",
            formatComponentStatusLabel(
                percentage = state.leftPercent,
                chargingState = state.leftChargingState,
                freshness = state.leftFreshness(t0, requireLiveSession = true),
                chargingText = "Charging",
                notChargingText = "Not Charging",
                chargingUnknownText = "Charging state unknown",
                unavailableText = "Unavailable",
                presence = state.leftPresence
            )
        )
    }

    // =========================================================================
    // C. Classic Bluetooth HFP Parsing Tests (1-9 + Vendor AT Events)
    // =========================================================================

    @Test
    fun sectionC_hfpParsing_overallAndComponentMetadataValidation() {
        // 1. Valid overall HFP battery (0..100)
        assertEquals(0, HfpTelemetryParser.parseOverallBatteryPercent(0))
        assertEquals(65, HfpTelemetryParser.parseOverallBatteryPercent(65))
        assertEquals(100, HfpTelemetryParser.parseOverallBatteryPercent(100))

        // 2. Invalid overall HFP battery (-1, 101, 255, null -> null, NEVER 0%)
        assertNull(HfpTelemetryParser.parseOverallBatteryPercent(-1))
        assertNull(HfpTelemetryParser.parseOverallBatteryPercent(101))
        assertNull(HfpTelemetryParser.parseOverallBatteryPercent(255))
        assertNull(HfpTelemetryParser.parseOverallBatteryPercent(null))

        // 3. Valid component metadata percentage strings
        assertEquals(0, HfpTelemetryParser.parseBatteryMetadata("0".toByteArray(StandardCharsets.UTF_8)))
        assertEquals(87, HfpTelemetryParser.parseBatteryMetadata(" 87 ".toByteArray(StandardCharsets.UTF_8)))
        assertEquals(100, HfpTelemetryParser.parseBatteryMetadata("100".toByteArray(StandardCharsets.UTF_8)))

        // 4. Invalid component metadata strings & malformed UTF-8 bytes
        assertNull(HfpTelemetryParser.parseBatteryMetadata("-1".toByteArray(StandardCharsets.UTF_8)))
        assertNull(HfpTelemetryParser.parseBatteryMetadata("105".toByteArray(StandardCharsets.UTF_8)))
        assertNull(HfpTelemetryParser.parseBatteryMetadata("abc".toByteArray(StandardCharsets.UTF_8)))
        assertNull(HfpTelemetryParser.parseBatteryMetadata("".toByteArray(StandardCharsets.UTF_8)))
        assertNull(HfpTelemetryParser.parseBatteryMetadata(byteArrayOf(0xFF.toByte(), 0xFE.toByte())))

        // 5. Valid charging metadata ("true", "false", "1", "0")
        assertEquals(true, HfpTelemetryParser.parseChargingMetadata("true".toByteArray(StandardCharsets.UTF_8)))
        assertEquals(true, HfpTelemetryParser.parseChargingMetadata("TRUE".toByteArray(StandardCharsets.UTF_8)))
        assertEquals(true, HfpTelemetryParser.parseChargingMetadata("1".toByteArray(StandardCharsets.UTF_8)))
        assertEquals(false, HfpTelemetryParser.parseChargingMetadata("false".toByteArray(StandardCharsets.UTF_8)))
        assertEquals(false, HfpTelemetryParser.parseChargingMetadata("0".toByteArray(StandardCharsets.UTF_8)))

        // 6. Malformed charging metadata -> null (NEVER false)
        assertNull(HfpTelemetryParser.parseChargingMetadata("yes".toByteArray(StandardCharsets.UTF_8)))
        assertNull(HfpTelemetryParser.parseChargingMetadata("2".toByteArray(StandardCharsets.UTF_8)))
        assertNull(HfpTelemetryParser.parseChargingMetadata("invalid".toByteArray(StandardCharsets.UTF_8)))
        assertNull(HfpTelemetryParser.parseChargingMetadata(byteArrayOf(0x80.toByte(), 0xFF.toByte())))

        // 7. Null metadata
        assertNull(HfpTelemetryParser.parseBatteryMetadata(null))
        assertNull(HfpTelemetryParser.parseChargingMetadata(null))

        // Public Android AT+IPHONEACCEV and AT+XEVENT vendor events
        assertEquals(80, HfpTelemetryParser.parseVendorHeadsetBattery("+IPHONEACCEV", arrayOf(1, 1, 7)))
        assertEquals(100, HfpTelemetryParser.parseVendorHeadsetBattery("+IPHONEACCEV", arrayOf(2, 2, 0, 1, 9)))
        assertNull(HfpTelemetryParser.parseVendorHeadsetBattery("+IPHONEACCEV", arrayOf(1, 1, 12)))
        assertEquals(70, HfpTelemetryParser.parseVendorHeadsetBattery("+XEVENT", arrayOf<Any>("BATTERY", 6, 10)))
    }

    @Test
    fun sectionC_hfpAdapter_handlesRestrictedUnsupportedAndPermissionDeniedGracefully() {
        val t0 = 1_700_000_000_000L

        // 8. Restricted API (public SDK does not expose @hide getBatteryLevel / @SystemApi getMetadata)
        val restrictedAdapter = object : HfpDeviceTelemetryAdapter {
            override val supportsOverallBatteryApi: Boolean = false
            override val supportsMetadataApi: Boolean = false
            override fun readOverallBatteryLevel(): Int? = null
            override fun readMetadata(key: Int): ByteArray? = null
        }
        val restrictedSnap = HfpTelemetryParser.readFromAdapter(
            targetMacAddress = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
            isBluetoothEnabled = true,
            hasConnectPermission = true,
            isTargetBonded = true,
            isTargetConnected = true,
            adapter = restrictedAdapter,
            timestampMillis = t0
        )
        assertEquals(HfpStatus.API_RESTRICTED, restrictedSnap.status)
        assertEquals(HfpApiAccessStatus.API_RESTRICTED, restrictedSnap.getBatteryLevelAccess)
        assertEquals(HfpApiAccessStatus.API_RESTRICTED, restrictedSnap.metadataApiAccess)
        assertNull(restrictedSnap.overallBatteryPercent)

        // Unsupported / throwing NoSuchMethodError or SecurityException never crashes
        val throwingAdapter = object : HfpDeviceTelemetryAdapter {
            override val supportsOverallBatteryApi: Boolean = true
            override val supportsMetadataApi: Boolean = true
            override fun readOverallBatteryLevel(): Int? = throw NoSuchMethodError("getBatteryLevel")
            override fun readMetadata(key: Int): ByteArray? = throw SecurityException("BLUETOOTH_PRIVILEGED required")
        }
        val throwingSnap = HfpTelemetryParser.readFromAdapter(
            targetMacAddress = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
            isBluetoothEnabled = true,
            hasConnectPermission = true,
            isTargetBonded = true,
            isTargetConnected = true,
            adapter = throwingAdapter,
            timestampMillis = t0
        )
        assertEquals(HfpApiAccessStatus.UNSUPPORTED, throwingSnap.getBatteryLevelAccess)
        assertEquals(HfpApiAccessStatus.API_RESTRICTED, throwingSnap.metadataApiAccess)
        assertTrue(throwingSnap.lastError.contains("unsupported", ignoreCase = true))

        // 9. Permission denied
        val deniedSnap = HfpTelemetryParser.readFromAdapter(
            targetMacAddress = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
            isBluetoothEnabled = true,
            hasConnectPermission = false,
            isTargetBonded = true,
            isTargetConnected = true,
            adapter = restrictedAdapter,
            timestampMillis = t0
        )
        assertEquals(HfpStatus.PERMISSION_DENIED, deniedSnap.status)
        assertEquals(HfpApiAccessStatus.PERMISSION_DENIED, deniedSnap.getBatteryLevelAccess)
        assertEquals(HfpApiAccessStatus.PERMISSION_DENIED, deniedSnap.metadataApiAccess)

        // Valid adapter returning untethered metadata keys 10..15
        val fullMetadataAdapter = object : HfpDeviceTelemetryAdapter {
            override val supportsOverallBatteryApi: Boolean = true
            override val supportsMetadataApi: Boolean = true
            override fun readOverallBatteryLevel(): Int = 85
            override fun readMetadata(key: Int): ByteArray? = when (key) {
                HfpTelemetryParser.METADATA_UNTETHERED_LEFT_BATTERY -> "88".toByteArray()
                HfpTelemetryParser.METADATA_UNTETHERED_RIGHT_BATTERY -> "82".toByteArray()
                HfpTelemetryParser.METADATA_UNTETHERED_CASE_BATTERY -> "60".toByteArray()
                HfpTelemetryParser.METADATA_UNTETHERED_LEFT_CHARGING -> "true".toByteArray()
                HfpTelemetryParser.METADATA_UNTETHERED_RIGHT_CHARGING -> "false".toByteArray()
                HfpTelemetryParser.METADATA_UNTETHERED_CASE_CHARGING -> "0".toByteArray()
                else -> null
            }
        }
        val availableSnap = HfpTelemetryParser.readFromAdapter(
            targetMacAddress = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
            isBluetoothEnabled = true,
            hasConnectPermission = true,
            isTargetBonded = true,
            isTargetConnected = true,
            adapter = fullMetadataAdapter,
            timestampMillis = t0
        )
        assertEquals(HfpStatus.AVAILABLE, availableSnap.status)
        assertEquals(85, availableSnap.overallBatteryPercent)
        assertEquals(88, availableSnap.leftBatteryPercent)
        assertEquals(82, availableSnap.rightBatteryPercent)
        assertEquals(60, availableSnap.caseBatteryPercent)
        assertEquals(true, availableSnap.leftCharging)
        assertEquals(false, availableSnap.rightCharging)
        assertEquals(false, availableSnap.caseCharging)
    }

    // =========================================================================
    // D. Hybrid Merging Tests (1-11)
    // =========================================================================

    @Test
    fun sectionD_1_bleDirectNumericOverridesOlderHfpPercentage() {
        val t0 = 1_700_000_000_000L
        val t1 = t0 + 10_000L

        val initialFromHfp = ComponentBatteryState(
            percentage = 75,
            charging = true,
            presence = ComponentPresence.PRESENT,
            percentageSource = BatterySource.HFP_COMPONENT,
            chargingSource = BatterySource.HFP_COMPONENT,
            percentageUpdatedAt = t0,
            chargingUpdatedAt = t0,
            presenceUpdatedAt = t0
        )

        val packet = decodePacket("11 55") // Left = 85%, not charging
        val merged = HybridBatteryMerger.mergeBlePacket(
            currentLeft = initialFromHfp,
            currentRight = ComponentBatteryState(),
            currentCase = ComponentBatteryState(),
            packet = packet,
            timestampMillis = t1
        )

        assertEquals(85, merged.rawLeft.percentage)
        assertEquals(false, merged.rawLeft.charging)
        assertEquals(BatterySource.BLE, merged.rawLeft.percentageSource)
        assertEquals(BatterySource.BLE, merged.rawLeft.chargingSource)
        assertEquals(t1, merged.rawLeft.percentageUpdatedAt)
        assertEquals(t1, merged.rawLeft.chargingUpdatedAt)
    }

    @Test
    fun sectionD_2_bleChargingStatusUsesValidNewerHfpComponentPercentage() {
        val t0 = 1_700_000_000_000L
        val t1 = t0 + 15_000L
        val t2 = t0 + 20_000L

        val prevLeft = ComponentBatteryState(
            percentage = 80,
            charging = false,
            presence = ComponentPresence.PRESENT,
            percentageSource = BatterySource.BLE,
            chargingSource = BatterySource.BLE,
            percentageUpdatedAt = t0,
            chargingUpdatedAt = t0,
            presenceUpdatedAt = t0
        )
        val hfp = HfpTelemetrySnapshot(
            status = HfpStatus.AVAILABLE,
            isTargetConnected = true,
            leftBatteryPercent = 84,
            metadataUpdatedAt = t1
        )

        // Incoming BLE charging-status byte 0x71 at t2 -> adopts newer valid HFP component % (84%)
        val merged = HybridBatteryMerger.mergeBlePacket(
            currentLeft = prevLeft,
            currentRight = ComponentBatteryState(),
            currentCase = ComponentBatteryState(),
            packet = decodePacket("11 71"),
            hfpSnapshot = hfp,
            timestampMillis = t2
        )

        assertEquals(84, merged.rawLeft.percentage)
        assertEquals(true, merged.rawLeft.charging)
        assertEquals(BatterySource.HFP_COMPONENT, merged.rawLeft.percentageSource)
        assertEquals(BatterySource.BLE, merged.rawLeft.chargingSource)
        assertEquals(t1, merged.rawLeft.percentageUpdatedAt)
        assertEquals(t2, merged.rawLeft.chargingUpdatedAt)
    }

    @Test
    fun sectionD_3_and_4_bleChargingStatusPreservesCachedBleOrDisplaysNullWhenNoneExists() {
        val t0 = 1_700_000_000_000L
        val t1 = t0 + 30_000L

        // 3. Previous valid BLE 92%, HFP unavailable -> preserves 92% with original t0
        val prevLeft = ComponentBatteryState(
            percentage = 92,
            charging = false,
            presence = ComponentPresence.PRESENT,
            percentageSource = BatterySource.BLE,
            chargingSource = BatterySource.BLE,
            percentageUpdatedAt = t0,
            chargingUpdatedAt = t0,
            presenceUpdatedAt = t0
        )
        val mergedPreserved = HybridBatteryMerger.mergeBlePacket(
            currentLeft = prevLeft,
            currentRight = ComponentBatteryState(),
            currentCase = ComponentBatteryState(),
            packet = decodePacket("11 71 13 FD"),
            hfpSnapshot = HfpTelemetrySnapshot(status = HfpStatus.API_RESTRICTED),
            timestampMillis = t1
        )
        assertEquals(92, mergedPreserved.rawLeft.percentage)
        assertEquals(true, mergedPreserved.rawLeft.charging)
        assertEquals(t0, mergedPreserved.rawLeft.percentageUpdatedAt)
        assertEquals(t1, mergedPreserved.rawLeft.chargingUpdatedAt)
        assertFalse(mergedPreserved.leftPercentageUpdated)
        assertTrue(mergedPreserved.leftChargingUpdated)

        // 4. Right had no prior percentage and received 0xFD -> percentage stays null, charging = true
        assertNull(mergedPreserved.rawRight.percentage)
        assertEquals(true, mergedPreserved.rawRight.charging)
        assertEquals(ComponentPresence.PRESENT, mergedPreserved.rawRight.presence)
        assertNull(mergedPreserved.rawRight.percentageUpdatedAt)
        assertEquals(t1, mergedPreserved.rawRight.chargingUpdatedAt)
    }

    @Test
    fun sectionD_5_and_6_overallHfpFallbackNeverPopulatesCaseAndNeverCopiesToBothEarbuds() {
        val t0 = 1_700_000_000_000L

        // Overall HFP = 76% with NO verified primary earbud -> neither earbud nor case receives it
        val unverifiedPrimaryHfp = HfpTelemetrySnapshot(
            status = HfpStatus.AVAILABLE,
            isTargetConnected = true,
            overallBatteryPercent = 76,
            overallBatteryUpdatedAt = t0,
            primaryEarbud = null
        )
        val mergedNoPrimary = HybridBatteryMerger.mergeHfpSnapshot(
            currentLeft = ComponentBatteryState(),
            currentRight = ComponentBatteryState(),
            currentCase = ComponentBatteryState(),
            snapshot = unverifiedPrimaryHfp
        )
        assertNull(mergedNoPrimary.rawLeft.percentage)
        assertNull(mergedNoPrimary.rawRight.percentage)
        assertNull(mergedNoPrimary.chargingCase.percentage)

        // Overall HFP = 76% with verified primaryEarbud = LEFT -> ONLY Left receives it, NEVER Right or Case
        val verifiedLeftPrimaryHfp = unverifiedPrimaryHfp.copy(primaryEarbud = HfpPrimaryEarbud.LEFT)
        val mergedLeftPrimary = HybridBatteryMerger.mergeHfpSnapshot(
            currentLeft = ComponentBatteryState(),
            currentRight = ComponentBatteryState(),
            currentCase = ComponentBatteryState(),
            snapshot = verifiedLeftPrimaryHfp
        )
        assertEquals(76, mergedLeftPrimary.rawLeft.percentage)
        assertEquals(BatterySource.HFP_PRIMARY_FALLBACK, mergedLeftPrimary.rawLeft.percentageSource)
        assertNull(mergedLeftPrimary.rawRight.percentage)
        assertNull(mergedLeftPrimary.chargingCase.percentage)
    }

    @Test
    fun sectionD_7_olderHfpDataCannotOverwriteNewerBleData() {
        val tBle = 1_700_000_100_000L
        val tOlderHfp = tBle - 30_000L

        val bleLeft = ComponentBatteryState(
            percentage = 88,
            charging = false,
            presence = ComponentPresence.PRESENT,
            percentageSource = BatterySource.BLE,
            chargingSource = BatterySource.BLE,
            percentageUpdatedAt = tBle,
            chargingUpdatedAt = tBle,
            presenceUpdatedAt = tBle
        )

        val olderHfp = HfpTelemetrySnapshot(
            status = HfpStatus.AVAILABLE,
            isTargetConnected = true,
            leftBatteryPercent = 70,
            leftCharging = true,
            metadataUpdatedAt = tOlderHfp
        )

        val merged = HybridBatteryMerger.mergeHfpSnapshot(
            currentLeft = bleLeft,
            currentRight = ComponentBatteryState(),
            currentCase = ComponentBatteryState(),
            snapshot = olderHfp
        )

        assertEquals(88, merged.rawLeft.percentage)
        assertEquals(false, merged.rawLeft.charging)
        assertEquals(BatterySource.BLE, merged.rawLeft.percentageSource)
        assertEquals(BatterySource.BLE, merged.rawLeft.chargingSource)
        assertEquals(tBle, merged.rawLeft.percentageUpdatedAt)
        assertEquals(tBle, merged.rawLeft.chargingUpdatedAt)
        assertFalse(merged.leftPercentageUpdated)
        assertFalse(merged.leftChargingUpdated)
    }

    @Test
    fun sectionD_8_bleNumericWorksCleanlyWhenHfpDisconnectedOrUnavailable() = runBlocking {
        val repo = BatteryRepository(InMemoryStore())
        val t0 = 1_700_000_000_000L

        val disconnectedHfp = HfpTelemetrySnapshot(
            status = HfpStatus.DEVICE_DISCONNECTED,
            isTargetBonded = true,
            isTargetConnected = false,
            leftBatteryPercent = 10, // must be ignored when disconnected
            metadataUpdatedAt = t0 + 1_000L
        )

        assertTrue(
            repo.saveDecodedPacket(
                packet = decodePacket("11 46 13 50 14 5A"),
                macAddress = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
                deviceName = NoiseBleDecoder.DEFAULT_DEVICE_NAME,
                rssi = -52,
                timestampMillis = t0,
                hfpSnapshot = disconnectedHfp
            )
        )
        assertFalse(repo.mergeHfpTelemetry(disconnectedHfp, t0 + 2_000L))

        val state = repo.getCurrentState()
        assertEquals(70, state.leftPercent)
        assertEquals(80, state.rightPercent)
        assertEquals(90, state.casePercent)
        assertEquals(BatterySource.BLE, state.leftComponent.percentageSource)
        assertEquals(ReadingFreshness.LIVE, state.overallFreshness(t0 + 2_000L, requireLiveSession = true))
    }

    @Test
    fun sectionD_9_bleAbsentSentinel0xFFIsNotSilentlyOverriddenByHfp() = runBlocking {
        val repo = BatteryRepository(InMemoryStore())
        val t0 = 1_700_000_000_000L
        val t1 = t0 + 10_000L

        // BLE reports Left = 0xFF (ABSENT), Right = 80%, Case = 90%
        assertTrue(
            repo.saveDecodedPacket(
                packet = decodePacket("11 FF 13 50 14 5A"),
                macAddress = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
                deviceName = NoiseBleDecoder.DEFAULT_DEVICE_NAME,
                rssi = -55,
                timestampMillis = t0
            )
        )

        val stateAfterBle = repo.getCurrentState()
        assertNull(stateAfterBle.leftPercent)
        assertEquals(ComponentPresence.ABSENT, stateAfterBle.leftPresence)
        assertEquals(ChargingState.NOT_CHARGING, stateAfterBle.leftChargingState)

        // Newer HFP metadata reports Left = 77% -> MUST NOT silently override BLE ABSENT
        val hfp = HfpTelemetrySnapshot(
            status = HfpStatus.AVAILABLE,
            targetMacAddress = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
            isTargetConnected = true,
            leftBatteryPercent = 77,
            leftCharging = true,
            metadataUpdatedAt = t1
        )
        assertFalse(repo.mergeHfpTelemetry(hfp, t1))

        val stateAfterHfp = repo.getCurrentState()
        assertNull(stateAfterHfp.leftPercent)
        assertEquals(ComponentPresence.ABSENT, stateAfterHfp.leftPresence)
        assertEquals(ChargingState.NOT_CHARGING, stateAfterHfp.leftChargingState)
        assertEquals(ReadingFreshness.UNAVAILABLE, stateAfterHfp.leftFreshness(t1, requireLiveSession = true))
    }

    @Test
    fun sectionD_10_and_11_unknownBlePreservesStateAndTimestampsRemainStrictlyIndependent() = runBlocking {
        val repo = BatteryRepository(InMemoryStore())
        val t0 = 1_700_000_000_000L
        val t1 = t0 + 30_000L
        val t2 = t0 + 60_000L

        // Initial numeric BLE at t0: Left=65%, Right=75%, Case=85%
        assertTrue(
            repo.saveDecodedPacket(
                packet = decodePacket("11 41 13 4B 14 55"),
                macAddress = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
                deviceName = NoiseBleDecoder.DEFAULT_DEVICE_NAME,
                rssi = -57,
                timestampMillis = t0
            )
        )

        // Unknown Left byte (0x88) at t1 -> Left keeps 65%, NOT_CHARGING, t0 untouched; Right becomes charging (0x72)
        assertTrue(
            repo.saveDecodedPacket(
                packet = decodePacket("11 88 13 72 14 55"),
                macAddress = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
                deviceName = NoiseBleDecoder.DEFAULT_DEVICE_NAME,
                rssi = -56,
                timestampMillis = t1
            )
        )
        val afterT1 = repo.getCurrentState()
        assertEquals(65, afterT1.leftPercent)
        assertEquals(ChargingState.NOT_CHARGING, afterT1.leftChargingState)
        assertEquals(t0, afterT1.leftComponent.percentageUpdatedAt)
        assertEquals(t0, afterT1.leftComponent.chargingUpdatedAt)

        // Right: percentage preserved at 75% with timestamp t0, charging updated to true at t1
        assertEquals(75, afterT1.rightPercent)
        assertEquals(ChargingState.CHARGING, afterT1.rightChargingState)
        assertEquals(t0, afterT1.rightComponent.percentageUpdatedAt)
        assertEquals(t1, afterT1.rightComponent.chargingUpdatedAt)

        // HFP component percentage update for charging Right at t2 -> updates Right percentage to 79% (t2)
        // while BLE charging timestamp stays t1 (strictly independent!)
        val hfpRightUpdate = HfpTelemetrySnapshot(
            status = HfpStatus.AVAILABLE,
            targetMacAddress = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
            isTargetConnected = true,
            rightBatteryPercent = 79,
            metadataUpdatedAt = t2
        )
        assertTrue(repo.mergeHfpTelemetry(hfpRightUpdate, t2))
        val afterT2 = repo.getCurrentState()
        assertEquals(79, afterT2.rightPercent)
        assertEquals(BatterySource.HFP_COMPONENT, afterT2.rightComponent.percentageSource)
        assertEquals(t2, afterT2.rightComponent.percentageUpdatedAt)
        assertEquals(ChargingState.CHARGING, afterT2.rightChargingState)
        assertEquals(BatterySource.BLE, afterT2.rightComponent.chargingSource)
        assertEquals(t1, afterT2.rightComponent.chargingUpdatedAt)
    }
}
