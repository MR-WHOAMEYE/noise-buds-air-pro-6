package com.example

import com.example.ble.BleDiagnosticsTracker
import com.example.ble.BlePipelineLogger
import com.example.ble.BleScanState
import com.example.ble.NoiseBleDecoder
import com.example.ble.NoiseBleDecoder.ChargingState
import com.example.ble.NoiseBleDecoder.DecodeStatus
import com.example.ble.PipelineStage
import com.example.ble.StageStatus
import com.example.data.BatteryRepository
import com.example.data.PersistedBudsState
import com.example.data.ReadingFreshness
import com.example.data.RefreshOutcomeStatus
import com.example.data.TelemetryPreferencesStore
import com.example.ui.NoiseBudsUiState
import com.example.ui.components.formatComponentStatusLabel
import com.example.ui.components.formatFreshnessTimestamp
import com.example.widget.BudsBatteryWidget
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end JVM pipeline verification covering:
 * - Zero mock percentages in default production state.
 * - Protocol-specific earbud & case battery decoding and charging-state isolation.
 * - First packet, subsequent updates, partial packets, unknown left byte, invalid case byte.
 * - Cold-restart cached STALE distinction and partial refresh after cold restart.
 * - Atomic DataStore + live-session marker commit (no transient STALE flicker on emission).
 * - ViewModel evaluation-clock synchronization (no negative-age false STALE in Stage 10).
 * - 3-minute freshness expiration.
 * - Unknown TLV diagnostic tracking without corrupting cached readings or timestamps.
 * - Non-inference of charging-case charging state across percentage increases/decreases/steady values.
 */
class BlePipelineVerificationTest {

    private class InMemoryTelemetryStore(
        initial: PersistedBudsState = PersistedBudsState(),
        private val writeDelayMs: Long = 0L
    ) : TelemetryPreferencesStore {
        private val flow = MutableStateFlow(initial)
        override val stateFlow: Flow<PersistedBudsState> = flow
        override suspend fun update(transform: (PersistedBudsState) -> PersistedBudsState) {
            if (writeDelayMs > 0L) delay(writeDelayMs)
            flow.value = transform(flow.value)
        }
    }

    @After
    fun tearDown() {
        BlePipelineLogger.customSink = null
    }

    @Test
    fun defaultProductionState_containsNoMockPercentagesAndShowsUnavailable() {
        val defaultPersisted = PersistedBudsState()
        val defaultUi = NoiseBudsUiState(nowMillis = 1_700_000_000_000L)

        assertNull(defaultPersisted.leftPercent)
        assertNull(defaultPersisted.rightPercent)
        assertNull(defaultPersisted.casePercent)
        assertEquals(ChargingState.UNKNOWN, defaultPersisted.leftChargingState)
        assertEquals(ChargingState.UNKNOWN, defaultPersisted.rightChargingState)
        assertEquals(ChargingState.UNKNOWN, defaultPersisted.caseChargingState)
        assertFalse(defaultPersisted.hasAnyBatteryData)
        assertFalse(defaultPersisted.hasMacMismatch)
        assertEquals("", defaultPersisted.detectedMacAddress)
        assertEquals(ReadingFreshness.UNAVAILABLE, defaultUi.overallFreshness)
        assertEquals(ReadingFreshness.UNAVAILABLE, defaultUi.leftFreshness)
        assertEquals(ReadingFreshness.UNAVAILABLE, defaultUi.rightFreshness)
        assertEquals(ReadingFreshness.UNAVAILABLE, defaultUi.caseFreshness)

        // Dashboard & Widget unavailable formatting
        assertEquals("--", BudsBatteryWidget.formatPercent(defaultPersisted.leftPercent, ChargingState.UNKNOWN))
        assertEquals("Unavailable", BudsBatteryWidget.formatWidgetStatus(defaultPersisted, 1_700_000_000_000L, compact = false))
        assertEquals("--", BudsBatteryWidget.formatWidgetStatus(defaultPersisted, 1_700_000_000_000L, compact = true))
        assertEquals("Unavailable", formatFreshnessTimestamp(0L, 1_700_000_000_000L, ReadingFreshness.UNAVAILABLE))
    }

    @Test
    fun firstValidPacketAndSubsequentUpdate_propagateChargingStatesAndStayLive() = runBlocking {
        val store = InMemoryTelemetryStore()
        val repo = BatteryRepository(store)
        val t0 = 1_700_000_000_000L

        // 1. First valid packet in fresh session: supplied capture 11 FD 13 64 14 5B
        val firstPacket = NoiseBleDecoder.decodeServiceData(
            NoiseBleDecoder.hexStringToByteArray(NoiseBleDecoderTest.CAPTURED_CHARGING_SERVICE_HEX)
        )!!
        assertTrue(
            repo.saveDecodedPacket(
                packet = firstPacket,
                macAddress = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
                deviceName = NoiseBleDecoder.DEFAULT_DEVICE_NAME,
                rssi = -54,
                timestampMillis = t0
            )
        )

        val state1 = repo.getCurrentState()
        assertEquals(100, state1.leftPercent)
        assertEquals(ChargingState.CHARGING, state1.leftChargingState)
        assertEquals(100, state1.rightPercent)
        assertEquals(ChargingState.NOT_CHARGING, state1.rightChargingState)
        assertEquals(91, state1.casePercent)
        assertEquals(ChargingState.UNKNOWN, state1.caseChargingState)

        assertEquals(ReadingFreshness.LIVE, state1.overallFreshness(t0, requireLiveSession = true))
        assertEquals(ReadingFreshness.LIVE, state1.leftFreshness(t0, requireLiveSession = true))
        assertEquals(ReadingFreshness.LIVE, state1.rightFreshness(t0, requireLiveSession = true))
        assertEquals(ReadingFreshness.LIVE, state1.caseFreshness(t0, requireLiveSession = true))

        // Notification & widget reflect earbud charging only (never case)
        assertEquals("L: 100%+ | R: 100% | Case: 91%", state1.formatNotificationSummary())
        assertEquals("100%+", BudsBatteryWidget.formatPercent(state1.leftPercent, state1.leftChargingState))
        assertEquals("100%", BudsBatteryWidget.formatPercent(state1.rightPercent, state1.rightChargingState))
        assertEquals("91%", BudsBatteryWidget.formatPercent(state1.casePercent, state1.caseChargingState))

        // 2. Subsequent packet in same session: Left stops charging (0x64=100%), Right starts charging (0x72=96%), Case=0x58 (88%)
        val t1 = t0 + 30_000L
        val secondPacket = NoiseBleDecoder.decodeServiceData(
            NoiseBleDecoder.hexStringToByteArray("01 01 00 06 02 00 03 DF FF 11 64 13 72 14 58")
        )!!
        assertTrue(
            repo.saveDecodedPacket(
                packet = secondPacket,
                macAddress = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
                deviceName = NoiseBleDecoder.DEFAULT_DEVICE_NAME,
                rssi = -52,
                timestampMillis = t1
            )
        )

        val state2 = repo.getCurrentState()
        assertEquals(100, state2.leftPercent)
        assertEquals(ChargingState.NOT_CHARGING, state2.leftChargingState)
        assertEquals(96, state2.rightPercent)
        assertEquals(ChargingState.CHARGING, state2.rightChargingState)
        assertEquals(88, state2.casePercent)
        assertEquals(ChargingState.UNKNOWN, state2.caseChargingState)
        assertEquals("L: 100% | R: 96%+ | Case: 88%", state2.formatNotificationSummary())
        assertEquals(ReadingFreshness.LIVE, state2.overallFreshness(t1 + 1_000L, requireLiveSession = true))
    }

    @Test
    fun unknownLeftByte_preservesPreviousLeftValueChargingAndTimestampWhileUpdatingRightAndCase() = runBlocking {
        val store = InMemoryTelemetryStore()
        val repo = BatteryRepository(store)
        val t0 = 1_700_000_000_000L

        // Initial valid packet: Left=100% CHARGING, Right=100% NOT_CHARGING, Case=91% UNKNOWN
        val initial = NoiseBleDecoder.decodeServiceData(
            NoiseBleDecoder.hexStringToByteArray(NoiseBleDecoderTest.CAPTURED_CHARGING_SERVICE_HEX)
        )!!
        assertTrue(repo.saveDecodedPacket(initial, NoiseBleDecoder.DEFAULT_MAC_ADDRESS, null, -58, t0))

        // 4 minutes later, Left sends unknown 0x77 while Right=0x74 (98% charging) and Case=0x5A (90%)
        val t1 = t0 + 4 * 60 * 1000L
        val partialUnknownLeft = NoiseBleDecoder.decodeServiceData(
            NoiseBleDecoder.hexStringToByteArray("01 01 00 06 02 00 03 DF FF 11 77 13 74 14 5A")
        )!!
        assertNull(partialUnknownLeft.left)
        assertEquals(DecodeStatus.UNKNOWN_VALUE, partialUnknownLeft.leftStatus)

        assertTrue(repo.saveDecodedPacket(partialUnknownLeft, NoiseBleDecoder.DEFAULT_MAC_ADDRESS, null, -56, t1))
        val state = repo.getCurrentState()

        // Left preserves old valid 100%, CHARGING, and old timestamp t0 -> STALE after 4 mins
        assertEquals(100, state.leftPercent)
        assertEquals(ChargingState.CHARGING, state.leftChargingState)
        assertEquals(t0, state.leftUpdatedAt)
        assertEquals(ReadingFreshness.STALE, state.leftFreshness(t1 + 1_000L, requireLiveSession = true))

        // Right, Case, and overall packet update to t1 -> LIVE
        assertEquals(98, state.rightPercent)
        assertEquals(ChargingState.CHARGING, state.rightChargingState)
        assertEquals(t1, state.rightUpdatedAt)
        assertEquals(ReadingFreshness.LIVE, state.rightFreshness(t1 + 1_000L, requireLiveSession = true))

        assertEquals(90, state.casePercent)
        assertEquals(ChargingState.UNKNOWN, state.caseChargingState)
        assertEquals(t1, state.caseUpdatedAt)
        assertEquals(ReadingFreshness.LIVE, state.caseFreshness(t1 + 1_000L, requireLiveSession = true))

        assertEquals(t1, state.lastSyncedAt)
        assertEquals(ReadingFreshness.LIVE, state.overallFreshness(t1 + 1_000L, requireLiveSession = true))
    }

    @Test
    fun invalidCaseByte_preservesPreviousCaseValueAndTimestampWhileUpdatingEarbuds() = runBlocking {
        val store = InMemoryTelemetryStore()
        val repo = BatteryRepository(store)
        val t0 = 1_700_000_000_000L

        val initial = NoiseBleDecoder.decodeServiceData(
            NoiseBleDecoder.hexStringToByteArray(NoiseBleDecoderTest.CAPTURED_CHARGING_SERVICE_HEX)
        )!!
        assertTrue(repo.saveDecodedPacket(initial, NoiseBleDecoder.DEFAULT_MAC_ADDRESS, null, -60, t0))

        // 5 minutes later, Case sends 0x70 (earbud charging range, invalid for case) while buds update
        val t1 = t0 + 5 * 60 * 1000L
        val invalidCasePacket = NoiseBleDecoder.decodeServiceData(
            NoiseBleDecoder.hexStringToByteArray("00 01 00 06 02 00 03 DF FF 11 31 13 54 14 70")
        )!!
        assertNull(invalidCasePacket.chargingCase)
        assertEquals(DecodeStatus.UNKNOWN_VALUE, invalidCasePacket.caseStatus)

        assertTrue(repo.saveDecodedPacket(invalidCasePacket, NoiseBleDecoder.DEFAULT_MAC_ADDRESS, null, -55, t1))
        val state = repo.getCurrentState()

        assertEquals(49, state.leftPercent)
        assertEquals(ChargingState.NOT_CHARGING, state.leftChargingState)
        assertEquals(84, state.rightPercent)
        assertEquals(ChargingState.NOT_CHARGING, state.rightChargingState)
        assertEquals(t1, state.leftUpdatedAt)
        assertEquals(t1, state.rightUpdatedAt)

        // Case keeps 91% and old timestamp t0 -> STALE while buds and overall are LIVE
        assertEquals(91, state.casePercent)
        assertEquals(ChargingState.UNKNOWN, state.caseChargingState)
        assertEquals(t0, state.caseUpdatedAt)
        assertEquals(ReadingFreshness.LIVE, state.leftFreshness(t1 + 5_000L, requireLiveSession = true))
        assertEquals(ReadingFreshness.LIVE, state.rightFreshness(t1 + 5_000L, requireLiveSession = true))
        assertEquals(ReadingFreshness.STALE, state.caseFreshness(t1 + 5_000L, requireLiveSession = true))
        assertEquals(ReadingFreshness.LIVE, state.overallFreshness(t1 + 5_000L, requireLiveSession = true))
    }

    @Test
    fun coldRestartCachedReadingsStayStaleAndPartialRefreshOnlyFlipsUpdatedComponentsToLive() = runBlocking {
        val store = InMemoryTelemetryStore()
        val repo1 = BatteryRepository(store)
        val t0 = 1_700_000_000_000L

        val initial = NoiseBleDecoder.decodeServiceData(
            NoiseBleDecoder.hexStringToByteArray(NoiseBleDecoderTest.CAPTURED_CHARGING_SERVICE_HEX)
        )!!
        assertTrue(repo1.saveDecodedPacket(initial, NoiseBleDecoder.DEFAULT_MAC_ADDRESS, null, -58, t0))

        // Simulate cold app restart (new BatteryRepository instance sharing persisted DataStore)
        val restartedRepo = BatteryRepository(store)
        val cachedState = restartedRepo.getCurrentState()
        assertEquals(100, cachedState.leftPercent)
        assertEquals(100, cachedState.rightPercent)
        assertEquals(91, cachedState.casePercent)
        assertEquals(0L, cachedState.liveSessionSyncedAt)

        // Immediately after cold restart, even within 3 minutes, cached readings are STALE for live dashboard
        assertEquals(ReadingFreshness.STALE, cachedState.overallFreshness(t0 + 10_000L, requireLiveSession = true))
        assertEquals(ReadingFreshness.STALE, cachedState.leftFreshness(t0 + 10_000L, requireLiveSession = true))
        assertEquals(ReadingFreshness.STALE, cachedState.rightFreshness(t0 + 10_000L, requireLiveSession = true))
        assertEquals(ReadingFreshness.STALE, cachedState.caseFreshness(t0 + 10_000L, requireLiveSession = true))

        // Partial live packet arrives after cold restart: only Left (0x11=0x60=96%) is valid; Right=0xFF, Case absent
        val t1 = t0 + 15_000L
        val partialLive = NoiseBleDecoder.decodeServiceData(
            NoiseBleDecoder.hexStringToByteArray("01 01 00 06 02 00 03 DF FF 11 60 13 FF")
        )!!
        assertTrue(restartedRepo.saveDecodedPacket(partialLive, NoiseBleDecoder.DEFAULT_MAC_ADDRESS, null, -57, t1))

        val afterPartial = restartedRepo.getCurrentState()
        assertEquals(96, afterPartial.leftPercent)
        assertEquals(100, afterPartial.rightPercent) // cached
        assertEquals(91, afterPartial.casePercent)   // cached

        // Overall and Left are LIVE, while unrefreshed cached Right & Case remain STALE!
        assertEquals(ReadingFreshness.LIVE, afterPartial.overallFreshness(t1 + 1_000L, requireLiveSession = true))
        assertEquals(ReadingFreshness.LIVE, afterPartial.leftFreshness(t1 + 1_000L, requireLiveSession = true))
        assertEquals(ReadingFreshness.STALE, afterPartial.rightFreshness(t1 + 1_000L, requireLiveSession = true))
        assertEquals(ReadingFreshness.STALE, afterPartial.caseFreshness(t1 + 1_000L, requireLiveSession = true))
    }

    @Test
    fun repositoryCommitIsAtomic_zeroIntermediateStaleEmissionsDuringDataStoreWrite() = runBlocking {
        // Delayed DataStore store simulates real async persistence
        val store = InMemoryTelemetryStore(writeDelayMs = 20L)
        val repo = BatteryRepository(store)
        val t0 = 1_700_000_000_000L
        val emittedStates = mutableListOf<PersistedBudsState>()

        val collectorJob = launch {
            repo.stateFlow.collect { state ->
                emittedStates.add(state)
            }
        }
        delay(10L)

        val packet = NoiseBleDecoder.decodeServiceData(
            NoiseBleDecoder.hexStringToByteArray(NoiseBleDecoderTest.CAPTURED_CHARGING_SERVICE_HEX)
        )!!
        assertTrue(repo.saveDecodedPacket(packet, NoiseBleDecoder.DEFAULT_MAC_ADDRESS, null, -54, t0))
        delay(20L)
        collectorJob.cancel()

        // No emitted state may ever have lastSyncedAt == t0 while liveSessionSyncedAt == 0L (which would flicker STALE)
        assertFalse(
            "Observed contradictory transient STALE emission where lastSyncedAt updated before liveSessionSyncedAt",
            emittedStates.any { it.lastSyncedAt == t0 && it.liveSessionSyncedAt != t0 }
        )
        val committed = emittedStates.lastOrNull { it.lastSyncedAt == t0 }
        assertNotNull(committed)
        assertEquals(t0, committed!!.liveSessionSyncedAt)
        assertEquals(ReadingFreshness.LIVE, committed.overallFreshness(t0, requireLiveSession = true))
    }

    @Test
    fun viewModelEvaluationClockSync_preventsNegativeAgeFalseStaleAndExpiresAfter3Minutes() = runBlocking {
        val store = InMemoryTelemetryStore()
        val repo = BatteryRepository(store)
        val t0 = 1_700_000_000_000L

        val packet = NoiseBleDecoder.decodeServiceData(
            NoiseBleDecoder.hexStringToByteArray(NoiseBleDecoderTest.CAPTURED_CHARGING_SERVICE_HEX)
        )!!
        assertTrue(repo.saveDecodedPacket(packet, NoiseBleDecoder.DEFAULT_MAC_ADDRESS, null, -54, t0))
        val liveState = repo.getCurrentState()

        // Simulate periodic ViewModel _clockMillis lagging 20 seconds behind live BLE commit t0
        val laggedClock = t0 - 20_000L
        val wallNow = t0 + 12L
        val evaluationNow = NoiseBudsUiState.resolveEvaluationTimeMillis(
            clockMillis = laggedClock,
            currentWallTimeMillis = wallNow,
            liveSessionSyncedAt = liveState.liveSessionSyncedAt
        )
        assertTrue(evaluationNow >= t0)

        val (stage10Freshness, stage10Detail) = NoiseBudsUiState.formatStage10UiSummary(
            persisted = liveState,
            nowMillis = evaluationNow
        )
        assertEquals(ReadingFreshness.LIVE, stage10Freshness)
        assertTrue(stage10Detail.contains("Overall=LIVE"))
        assertTrue(stage10Detail.contains("L=100%+(LIVE)"))
        assertTrue(stage10Detail.contains("R=100%(LIVE)"))
        assertTrue(stage10Detail.contains("Case=91%(LIVE)"))

        val uiLive = NoiseBudsUiState(persisted = liveState, nowMillis = evaluationNow)
        assertEquals(ReadingFreshness.LIVE, uiLive.overallFreshness)
        assertTrue(uiLive.isRecentlySynced)

        // Freshness expires strictly after 3-minute FRESHNESS_WINDOW_MS
        val expiredNow = t0 + BatteryRepository.FRESHNESS_WINDOW_MS + 1_000L
        val uiExpired = NoiseBudsUiState(persisted = liveState, nowMillis = expiredNow)
        assertEquals(ReadingFreshness.STALE, uiExpired.overallFreshness)
        assertEquals(ReadingFreshness.STALE, uiExpired.leftFreshness)
        assertEquals(ReadingFreshness.STALE, uiExpired.rightFreshness)
        assertEquals(ReadingFreshness.STALE, uiExpired.caseFreshness)
        assertFalse(uiExpired.isRecentlySynced)
    }

    @Test
    fun swapLeftRight_preservesRawValuesAndSwapsPresentationAndFreshnessIndependently() = runBlocking {
        val store = InMemoryTelemetryStore()
        val repo = BatteryRepository(store)
        val t0 = 1_700_000_000_000L

        // Initial: raw Left=100% CHARGING, raw Right=50% NOT_CHARGING
        val initial = NoiseBleDecoder.decodeServiceData(
            NoiseBleDecoder.hexStringToByteArray("01 01 00 06 02 00 03 DF FF 11 FD 13 32 14 5B")
        )!!
        assertTrue(repo.saveDecodedPacket(initial, NoiseBleDecoder.DEFAULT_MAC_ADDRESS, null, -58, t0))
        repo.setSwapLeftRight(true)

        // 4 minutes later: only raw Left updates to 95% CHARGING (0x71)
        val t1 = t0 + 4 * 60 * 1000L
        val partial = NoiseBleDecoder.decodeServiceData(
            NoiseBleDecoder.hexStringToByteArray("01 01 00 06 02 00 03 DF FF 11 71")
        )!!
        assertTrue(repo.saveDecodedPacket(partial, NoiseBleDecoder.DEFAULT_MAC_ADDRESS, null, -58, t1))

        val state = repo.getCurrentState()
        // Raw values remain unswapped
        assertEquals(95, state.rawLeftPercent)
        assertEquals(50, state.rawRightPercent)
        // Swapped presentation: effective Right gets fresh raw Left (95%, CHARGING, LIVE); effective Left gets old raw Right (50%, NOT_CHARGING, STALE)
        assertEquals(50, state.leftPercent)
        assertEquals(ChargingState.NOT_CHARGING, state.leftChargingState)
        assertEquals(ReadingFreshness.STALE, state.leftFreshness(t1 + 1_000L, requireLiveSession = true))

        assertEquals(95, state.rightPercent)
        assertEquals(ChargingState.CHARGING, state.rightChargingState)
        assertEquals(ReadingFreshness.LIVE, state.rightFreshness(t1 + 1_000L, requireLiveSession = true))
    }

    @Test
    fun chargingCasePercentageChanges_neverInferChargingStateAcrossIncreaseDecreaseOrSteady() = runBlocking {
        val store = InMemoryTelemetryStore()
        val repo = BatteryRepository(store)
        val t0 = 1_700_000_000_000L

        // Sequence: Case 50% (0x32) -> 75% (0x4B, increase!) -> 60% (0x3C, decrease) -> 60% (0x3C, steady)
        val caseBytes = listOf(0x32 to 50, 0x4B to 75, 0x3C to 60, 0x3C to 60)
        caseBytes.forEachIndexed { idx, (rawCase, expectedPct) ->
            val hex = "01 01 00 06 02 00 03 DF FF 11 64 13 64 14 %02X".format(rawCase)
            val packet = NoiseBleDecoder.decodeServiceData(NoiseBleDecoder.hexStringToByteArray(hex))!!
            assertTrue(
                repo.saveDecodedPacket(
                    packet = packet,
                    macAddress = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
                    deviceName = NoiseBleDecoder.DEFAULT_DEVICE_NAME,
                    rssi = -55,
                    timestampMillis = t0 + idx * 10_000L
                )
            )
            val state = repo.getCurrentState()
            assertEquals(expectedPct, state.casePercent)
            assertEquals(ChargingState.UNKNOWN, state.caseChargingState)
            assertFalse(state.caseCharging)
            assertEquals("$expectedPct%", BudsBatteryWidget.formatPercent(state.casePercent, state.caseChargingState))
            assertEquals("L: 100% | R: 100% | Case: $expectedPct%", state.formatNotificationSummary())
            assertEquals(
                "Charging state unknown",
                formatComponentStatusLabel(
                    percentage = state.casePercent,
                    chargingState = state.caseChargingState,
                    freshness = ReadingFreshness.LIVE,
                    chargingText = "Charging",
                    notChargingText = "Not Charging",
                    chargingUnknownText = "Charging state unknown",
                    unavailableText = "Unavailable"
                )
            )
        }
    }

    @Test
    fun diagnosticsTracker_recordsUnknownTlvValuesForAcceptedAndRejectedPacketsAndTraces10Stages() {
        val tracker = BleDiagnosticsTracker()
        val t0 = 1_700_000_000_000L

        // 1. Partially valid packet with unknown left byte (0x77) and invalid case byte (0xFD)
        tracker.beginScanSession("Dashboard (TELEMETRY)", "Service UUID 0x4351", t0)
        val partialPayload = NoiseBleDecoder.hexStringToByteArray(
            "01 01 00 06 02 00 03 DF FF 11 77 13 64 14 FD"
        )
        val partialDecode = NoiseBleDecoder.decodeServiceDataWithResult(
            serviceData = partialPayload,
            parsedDeviceName = NoiseBleDecoder.DEFAULT_DEVICE_NAME
        ) as NoiseBleDecoder.DecodeResult.Accepted
        val identity = NoiseBleDecoder.validateDeviceIdentity(
            configuredMac = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
            advertisedMac = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
            advertisedName = NoiseBleDecoder.DEFAULT_DEVICE_NAME
        )

        tracker.recordAdvertisementStages(
            macAddress = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
            rssi = -55,
            hasServiceUuid0x4351 = true,
            rawServiceDataHex = partialDecode.packet.servicePayloadHex,
            headerResult = partialDecode.headerResult,
            decodeResult = partialDecode,
            identityResult = identity,
            timestampMillis = t0 + 100L
        )
        tracker.recordRepositoryPersistence(true, "Saved R=100% (NOT_CHARGING)", t0 + 150L)
        tracker.recordUiStateUpdated("L=--(UNAVAILABLE), R=100%(LIVE), Case=--(UNAVAILABLE) · Overall=LIVE", t0 + 200L)

        val snap1 = tracker.snapshot.value
        assertEquals(10, snap1.stages.size)
        assertTrue(snap1.stages.all { it.status == StageStatus.PASSED })
        assertEquals(2, snap1.unknownReadings.size)
        assertTrue(snap1.unknownReadings.any { it.tagHex == "0x11" && it.valueHex == "0x77" && it.status == DecodeStatus.UNKNOWN_VALUE && it.packetTimestampMillis == t0 + 100L })
        assertTrue(snap1.unknownReadings.any { it.tagHex == "0x14" && it.valueHex == "0xFD" && it.status == DecodeStatus.UNKNOWN_VALUE && it.packetTimestampMillis == t0 + 100L })

        // 2. All-unknown rejected packet still captures raw unknown bytes in diagnostics
        val allUnknownPayload = NoiseBleDecoder.hexStringToByteArray(
            "01 01 00 06 02 00 03 DF FF 11 FF 13 7F 14 FF"
        )
        val allUnknownDecode = NoiseBleDecoder.decodeServiceDataWithResult(allUnknownPayload) as NoiseBleDecoder.DecodeResult.Rejected
        tracker.recordAdvertisementStages(
            macAddress = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
            rssi = -59,
            hasServiceUuid0x4351 = true,
            rawServiceDataHex = allUnknownDecode.servicePayloadHex,
            headerResult = allUnknownDecode.headerResult,
            decodeResult = allUnknownDecode,
            identityResult = null,
            timestampMillis = t0 + 500L
        )
        val snap2 = tracker.snapshot.value
        assertEquals(StageStatus.FAILED, snap2.stages.first { it.stage == PipelineStage.TLV_DECODING }.status)
        assertTrue(snap2.unknownReadings.any { it.tagHex == "0x13" && it.valueHex == "0x7F" && it.packetTimestampMillis == t0 + 500L })
    }

    @Test
    fun repository_rejectsUnrelatedMacAndAcceptsRotatingMacViaDeviceNameAndAdopt() = runBlocking {
        val store = InMemoryTelemetryStore()
        val repo = BatteryRepository(store)
        val t0 = 1_700_000_000_000L

        val packet = NoiseBleDecoder.decodeServiceData(
            serviceData = NoiseBleDecoder.hexStringToByteArray(NoiseBleDecoderTest.CAPTURED_FLAG_00_SERVICE_HEX),
            parsedDeviceName = NoiseBleDecoder.DEFAULT_DEVICE_NAME
        )!!

        // Unrelated MAC + wrong name -> rejected
        assertFalse(repo.saveDecodedPacket(packet, "AA:BB:CC:DD:EE:FF", "Other Earbuds", -52, t0))
        assertNull(repo.getCurrentState().leftPercent)

        // Rotating MAC + exact Noise Air Buds Pro 6 name -> accepted
        val rotatingMac = "4A:19:7C:88:11:02"
        assertTrue(repo.saveDecodedPacket(packet, rotatingMac, NoiseBleDecoder.DEFAULT_DEVICE_NAME, -54, t0))
        val state = repo.getCurrentState()
        assertEquals(62, state.leftPercent)
        assertEquals(92, state.rightPercent)
        assertEquals(88, state.casePercent)
        assertEquals(rotatingMac, state.detectedMacAddress)
        assertTrue(state.hasMacMismatch)

        assertTrue(repo.adoptDetectedMacAsTarget())
        val adopted = repo.getCurrentState()
        assertEquals(rotatingMac, adopted.targetMacAddress)
        assertFalse(adopted.hasMacMismatch)
        assertEquals(62, adopted.leftPercent)
    }

    @Test
    fun widgetAndDashboardState_reportNoFreshBleAndSwitchingTargetMacClearsTelemetry() = runBlocking {
        val store = InMemoryTelemetryStore()
        val repo = BatteryRepository(store)
        val t0 = 1_700_000_000_000L

        repo.recordRefreshOutcome(
            status = RefreshOutcomeStatus.NO_FRESH_DATA,
            message = "No valid 0x4351 packet received",
            timestampMillis = t0
        )

        val stateNoData = repo.getCurrentState()
        assertEquals("No fresh BLE", BudsBatteryWidget.formatWidgetStatus(stateNoData, t0 + 2_000L, compact = false))
        assertEquals("No BLE", BudsBatteryWidget.formatWidgetStatus(stateNoData, t0 + 2_000L, compact = true))

        val uiNoPacket = NoiseBudsUiState(
            persisted = stateNoData,
            scanState = BleScanState.NoValidPacket(
                message = "No valid 0x4351 packet received",
                rejectionReason = "Unsupported protocol header flag byte 0x02",
                completedAtMillis = t0
            ),
            nowMillis = t0 + 2_000L
        )
        assertFalse(uiNoPacket.isScanning)
        assertEquals(ReadingFreshness.UNAVAILABLE, uiNoPacket.overallFreshness)

        // Save valid packet then switch MAC -> clears old device telemetry
        val packet = NoiseBleDecoder.decodeRawAdvertisement(
            NoiseBleDecoder.hexStringToByteArray(NoiseBleDecoderTest.CAPTURED_RAW_ADV_HEX)
        )!!
        assertTrue(repo.saveDecodedPacket(packet, NoiseBleDecoder.DEFAULT_MAC_ADDRESS, null, -61, t0 + 5_000L))
        assertEquals(51, repo.getCurrentState().leftPercent)

        repo.setTargetMacAddress("11:22:33:44:55:66")
        val cleared = repo.getCurrentState()
        assertEquals("11:22:33:44:55:66", cleared.targetMacAddress)
        assertNull(cleared.leftPercent)
        assertNull(cleared.rightPercent)
        assertNull(cleared.casePercent)
        assertEquals(ChargingState.UNKNOWN, cleared.leftChargingState)
        assertEquals(ChargingState.UNKNOWN, cleared.rightChargingState)
        assertEquals(ChargingState.UNKNOWN, cleared.caseChargingState)
        assertEquals(0L, cleared.lastSyncedAt)
        assertEquals(ReadingFreshness.UNAVAILABLE, cleared.overallFreshness(t0 + 6_000L))
    }
}
