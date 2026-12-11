package com.example

import com.example.ble.BleDiagnosticsTracker
import com.example.ble.BlePipelineLogger
import com.example.ble.BleScanState
import com.example.ble.NoiseBleDecoder
import com.example.ble.PipelineStage
import com.example.ble.StageStatus
import com.example.data.BatteryRepository
import com.example.data.PersistedBudsState
import com.example.data.ReadingFreshness
import com.example.data.RefreshOutcomeStatus
import com.example.data.TelemetryPreferencesStore
import com.example.ui.NoiseBudsUiState
import com.example.ui.components.formatFreshnessTimestamp
import com.example.widget.BudsBatteryWidget
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end JVM pipeline verification proving:
 * 1. Zero mock/sample battery percentages can ever appear in default production state.
 * 2. Both confirmed 0x4351 header variants (0x00 and 0x01) update BatteryRepository when identity
 *    matches configured MAC OR exact "Noise Air Buds Pro 6" name, while unrelated devices are rejected.
 * 3. Missing/0xFF/corrupt components never turn into 0% and never overwrite valid cached values.
 * 4. 10-stage diagnostics trace accurately records acceptance, exact rejection reasons, and
 *    sanitized payloads, and propagates cleanly to UI/Widget state.
 */
class BlePipelineVerificationTest {

    private class InMemoryTelemetryStore(
        initial: PersistedBudsState = PersistedBudsState()
    ) : TelemetryPreferencesStore {
        private val flow = MutableStateFlow(initial)
        override val stateFlow: Flow<PersistedBudsState> = flow
        override suspend fun update(transform: (PersistedBudsState) -> PersistedBudsState) {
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
        assertFalse(defaultPersisted.hasAnyBatteryData)
        assertFalse(defaultPersisted.hasMacMismatch)
        assertEquals("", defaultPersisted.detectedMacAddress)
        assertEquals(ReadingFreshness.UNAVAILABLE, defaultUi.overallFreshness)
        assertEquals(ReadingFreshness.UNAVAILABLE, defaultUi.leftFreshness)
        assertEquals(ReadingFreshness.UNAVAILABLE, defaultUi.rightFreshness)
        assertEquals(ReadingFreshness.UNAVAILABLE, defaultUi.caseFreshness)

        // Dashboard & Widget unavailable formatting
        assertEquals("--", BudsBatteryWidget.formatPercent(defaultPersisted.leftPercent, false))
        assertEquals("Unavailable", BudsBatteryWidget.formatWidgetStatus(defaultPersisted, 1_700_000_000_000L, compact = false))
        assertEquals("--", BudsBatteryWidget.formatWidgetStatus(defaultPersisted, 1_700_000_000_000L, compact = true))
        assertEquals("Unavailable", formatFreshnessTimestamp(0L, 1_700_000_000_000L, ReadingFreshness.UNAVAILABLE))
    }

    @Test
    fun repository_rejectsValidPacketFromUnrelatedMacAndWrongName() = runBlocking {
        val store = InMemoryTelemetryStore()
        val repo = BatteryRepository(store)
        val raw = NoiseBleDecoder.hexStringToByteArray(NoiseBleDecoderTest.CAPTURED_RAW_ADV_HEX)
        val packet = NoiseBleDecoder.decodeRawAdvertisement(raw)
        assertNotNull(packet)

        val saved = repo.saveDecodedPacket(
            packet = packet!!,
            macAddress = "AA:BB:CC:DD:EE:FF", // Different from configured 08:12:87:BD:4E:CC
            deviceName = "Other Earbuds",
            rssi = -52,
            timestampMillis = 1_700_000_000_000L
        )

        assertFalse(saved)
        val state = repo.getCurrentState()
        assertNull(state.leftPercent)
        assertNull(state.rightPercent)
        assertNull(state.casePercent)
        assertEquals(0L, state.lastSyncedAt)
        assertEquals("", state.detectedMacAddress)
    }

    @Test
    fun repository_acceptsRotatingMacViaDeviceNameAndCanAdoptDetectedMac() = runBlocking {
        val store = InMemoryTelemetryStore()
        val repo = BatteryRepository(store)
        val t0 = 1_700_000_000_000L

        val serviceBytes = NoiseBleDecoder.hexStringToByteArray(NoiseBleDecoderTest.CAPTURED_FLAG_00_SERVICE_HEX)
        val packet = NoiseBleDecoder.decodeServiceData(
            serviceData = serviceBytes,
            parsedDeviceName = NoiseBleDecoder.DEFAULT_DEVICE_NAME
        )!!

        val rotatingMac = "4A:19:7C:88:11:02"
        val saved = repo.saveDecodedPacket(
            packet = packet,
            macAddress = rotatingMac,
            deviceName = NoiseBleDecoder.DEFAULT_DEVICE_NAME,
            rssi = -54,
            timestampMillis = t0
        )

        assertTrue(saved)
        val state = repo.getCurrentState()
        assertEquals(62, state.leftPercent)
        assertEquals(92, state.rightPercent)
        assertEquals(88, state.casePercent)
        assertEquals(rotatingMac, state.detectedMacAddress)
        assertEquals(NoiseBleDecoder.DEFAULT_MAC_ADDRESS, state.targetMacAddress)
        assertEquals(NoiseBleDecoder.IdentityMatchType.DEVICE_NAME_FALLBACK.name, state.identityMatchType)
        assertTrue(state.hasMacMismatch)

        // Adopting the detected MAC updates targetMacAddress without wiping valid telemetry
        assertTrue(repo.adoptDetectedMacAsTarget())
        val adopted = repo.getCurrentState()
        assertEquals(rotatingMac, adopted.targetMacAddress)
        assertFalse(adopted.hasMacMismatch)
        assertEquals(62, adopted.leftPercent)
        assertEquals(92, adopted.rightPercent)
        assertEquals(88, adopted.casePercent)
    }

    @Test
    fun repository_acceptsConfiguredMacAndTracksLiveToStaleAndColdRestartCache() = runBlocking {
        val store = InMemoryTelemetryStore()
        val repo = BatteryRepository(store)
        val capturedLogs = mutableListOf<String>()
        BlePipelineLogger.customSink = { _, msg -> capturedLogs.add(msg) }

        val t0 = 1_700_000_000_000L
        val raw = NoiseBleDecoder.hexStringToByteArray(NoiseBleDecoderTest.CAPTURED_RAW_ADV_HEX)
        val packet = NoiseBleDecoder.decodeRawAdvertisement(raw)!!

        val saved = repo.saveDecodedPacket(
            packet = packet,
            macAddress = NoiseBleDecoder.DEFAULT_MAC_ADDRESS.lowercase(),
            deviceName = "Noise Air Buds Pro 6",
            rssi = -58,
            timestampMillis = t0
        )

        assertTrue(saved)
        assertTrue(capturedLogs.any { it.contains("stage=9_REPOSITORY_PERSISTENCE") && it.contains("repoUpdatedAt=$t0") })

        val liveState = repo.getCurrentState()
        assertEquals(51, liveState.leftPercent)
        assertEquals(86, liveState.rightPercent)
        assertEquals(43, liveState.casePercent)
        assertEquals(NoiseBleDecoder.DEFAULT_MAC_ADDRESS, liveState.detectedMacAddress)
        assertFalse(liveState.hasMacMismatch)
        assertEquals(ReadingFreshness.LIVE, liveState.overallFreshness(nowMillis = t0 + 10_000L, requireLiveSession = true))
        assertEquals("Live · Just now", BudsBatteryWidget.formatWidgetStatus(liveState, nowMillis = t0 + 10_000L, compact = false))

        // After freshness window expires -> transitions to STALE while preserving last known values
        val staleNow = t0 + BatteryRepository.FRESHNESS_WINDOW_MS + 60_000L
        assertEquals(ReadingFreshness.STALE, liveState.overallFreshness(nowMillis = staleNow, requireLiveSession = true))
        assertEquals(ReadingFreshness.STALE, liveState.overallFreshness(nowMillis = staleNow, requireLiveSession = false))
        assertTrue(
            formatFreshnessTimestamp(liveState.leftUpdatedAt, staleNow, ReadingFreshness.STALE)
                .startsWith("Stale ·")
        )
        assertTrue(
            BudsBatteryWidget.formatWidgetStatus(liveState, nowMillis = staleNow, compact = false)
                .startsWith("Stale ·")
        )

        // Simulate cold app restart: new BatteryRepository sharing same persisted DataStore
        val restartedRepo = BatteryRepository(store)
        val restartedState = restartedRepo.getCurrentState()
        assertEquals(51, restartedState.leftPercent)
        assertEquals(0L, restartedState.liveSessionSyncedAt)
        // Dashboard requires live session -> clearly marked STALE (cached) until fresh BLE packet arrives
        assertEquals(
            ReadingFreshness.STALE,
            restartedState.overallFreshness(nowMillis = t0 + 15_000L, requireLiveSession = true)
        )
    }

    @Test
    fun repository_partialUpdatePreservesMissingComponentWithoutInventingZero() = runBlocking {
        val store = InMemoryTelemetryStore()
        val repo = BatteryRepository(store)

        val t0 = 1_700_000_000_000L
        val fullPacket = NoiseBleDecoder.decodeRawAdvertisement(
            NoiseBleDecoder.hexStringToByteArray(NoiseBleDecoderTest.CAPTURED_RAW_ADV_HEX)
        )!!
        assertTrue(repo.saveDecodedPacket(fullPacket, NoiseBleDecoder.DEFAULT_MAC_ADDRESS, null, -60, t0))

        // 5 minutes later, lid is closed so case reports 0xFF while earbuds report 49% and 84%
        val t1 = t0 + 5 * 60 * 1000L
        val lidClosedPayload = NoiseBleDecoder.hexStringToByteArray(
            "00 01 00 06 02 00 03 DF FF 11 31 13 54 14 FF"
        )
        val partialPacket = NoiseBleDecoder.decodeServiceData(lidClosedPayload)!!
        assertNull(partialPacket.chargingCase)
        assertTrue(repo.saveDecodedPacket(partialPacket, NoiseBleDecoder.DEFAULT_MAC_ADDRESS, null, -55, t1))

        val state = repo.getCurrentState()
        assertEquals(49, state.leftPercent)
        assertEquals(84, state.rightPercent)
        // Case keeps its last valid 43% (NOT 0%) with its original t0 timestamp -> case is STALE while buds are LIVE!
        assertEquals(43, state.casePercent)
        assertEquals(t1, state.leftUpdatedAt)
        assertEquals(t0, state.caseUpdatedAt)
        assertEquals(ReadingFreshness.LIVE, state.leftFreshness(nowMillis = t1 + 5_000L, requireLiveSession = true))
        assertEquals(ReadingFreshness.STALE, state.caseFreshness(nowMillis = t1 + 5_000L, requireLiveSession = true))
    }

    @Test
    fun diagnosticsTracker_tracesAll10StagesOnSuccessAndSkipsRemainingOnRejection() {
        val tracker = BleDiagnosticsTracker()
        val t0 = 1_700_000_000_000L

        // 1. Successful 10-stage trace using 0x00 flag variant and rotating MAC name fallback
        tracker.beginScanSession(modeLabel = "Dashboard (TELEMETRY)", filterSummary = "Service UUID 0x4351", timestampMillis = t0)
        val payload = NoiseBleDecoder.hexStringToByteArray(NoiseBleDecoderTest.CAPTURED_FLAG_00_SERVICE_HEX)
        val decodeAccepted = NoiseBleDecoder.decodeServiceDataWithResult(
            serviceData = payload,
            parsedDeviceName = NoiseBleDecoder.DEFAULT_DEVICE_NAME
        ) as NoiseBleDecoder.DecodeResult.Accepted

        val identityAccepted = NoiseBleDecoder.validateDeviceIdentity(
            configuredMac = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
            advertisedMac = "4A:19:7C:88:11:02",
            advertisedName = NoiseBleDecoder.DEFAULT_DEVICE_NAME
        )

        tracker.recordAdvertisementStages(
            macAddress = "4A:19:7C:88:11:02",
            rssi = -55,
            hasServiceUuid0x4351 = true,
            rawServiceDataHex = decodeAccepted.packet.servicePayloadHex,
            headerResult = decodeAccepted.headerResult,
            decodeResult = decodeAccepted,
            identityResult = identityAccepted,
            timestampMillis = t0 + 100L
        )
        tracker.recordRepositoryPersistence(committed = true, detail = "Saved L=62%, R=92%, Case=88%", timestampMillis = t0 + 150L)
        tracker.recordUiStateUpdated(detail = "L=62%, R=92%, Case=88% (LIVE)", timestampMillis = t0 + 200L)

        val passedSnapshot = tracker.snapshot.value
        assertEquals(10, passedSnapshot.stages.size)
        assertTrue(passedSnapshot.stages.all { it.status == StageStatus.PASSED })
        assertTrue(passedSnapshot.macMismatchDetected)
        assertEquals("", passedSnapshot.lastRejectionReason)
        assertTrue(passedSnapshot.recentLogs.isNotEmpty())

        // 2. Rejected header stops at Stage 6 and marks Stages 7..10 SKIPPED
        tracker.beginScanSession(modeLabel = "BLE Inspector (TELEMETRY)", filterSummary = "Service UUID 0x4351", timestampMillis = t0 + 1_000L)
        val badBytes = NoiseBleDecoder.hexStringToByteArray("02 01 00 06 02 00 03 DF FF 11 3E 12 5C 14 58")
        val badDecode = NoiseBleDecoder.decodeServiceDataWithResult(badBytes) as NoiseBleDecoder.DecodeResult.Rejected
        tracker.recordAdvertisementStages(
            macAddress = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
            rssi = -62,
            hasServiceUuid0x4351 = true,
            rawServiceDataHex = badDecode.servicePayloadHex,
            headerResult = badDecode.headerResult,
            decodeResult = badDecode,
            identityResult = null,
            timestampMillis = t0 + 1_100L
        )

        val rejectedHeaderSnap = tracker.snapshot.value
        assertEquals(StageStatus.FAILED, rejectedHeaderSnap.stages.first { it.stage == PipelineStage.HEADER_VALIDATION }.status)
        assertEquals(StageStatus.SKIPPED, rejectedHeaderSnap.stages.first { it.stage == PipelineStage.TLV_DECODING }.status)
        assertEquals(StageStatus.SKIPPED, rejectedHeaderSnap.stages.first { it.stage == PipelineStage.UI_STATE_UPDATED }.status)
        assertTrue(rejectedHeaderSnap.lastRejectionReason.contains("flag byte 0x02", ignoreCase = true))

        // 3. Unrelated device lacking 0x4351 omits payload and fails cleanly at Stage 4
        tracker.recordAdvertisementStages(
            macAddress = "DE:AD:BE:EF:00:01",
            rssi = -70,
            hasServiceUuid0x4351 = false,
            rawServiceDataHex = "",
            headerResult = null,
            decodeResult = NoiseBleDecoder.DecodeResult.Rejected("Missing"),
            identityResult = null,
            timestampMillis = t0 + 2_000L
        )
        val missingUuidSnap = tracker.snapshot.value
        assertEquals(StageStatus.FAILED, missingUuidSnap.stages.first { it.stage == PipelineStage.SERVICE_UUID_0X4351 }.status)
        assertEquals(StageStatus.SKIPPED, missingUuidSnap.stages.first { it.stage == PipelineStage.RAW_SERVICE_DATA }.status)
        assertTrue(missingUuidSnap.lastRejectionReason.contains("unrelated advertisement omitted"))
    }

    @Test
    fun widgetAndDashboardState_reportNoFreshBleWhenScanFindsNoValidPacket() = runBlocking {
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

        val uiWithNoValidPacket = NoiseBudsUiState(
            persisted = stateNoData,
            scanState = BleScanState.NoValidPacket(
                message = "No valid 0x4351 packet received",
                rejectionReason = "Unsupported protocol header flag byte 0x02",
                completedAtMillis = t0
            ),
            nowMillis = t0 + 2_000L
        )
        assertFalse(uiWithNoValidPacket.isScanning)
        assertEquals(ReadingFreshness.UNAVAILABLE, uiWithNoValidPacket.overallFreshness)
    }

    @Test
    fun switchingTargetMacClearsPreviousDeviceTelemetry() = runBlocking {
        val store = InMemoryTelemetryStore()
        val repo = BatteryRepository(store)
        val t0 = 1_700_000_000_000L

        val packet = NoiseBleDecoder.decodeRawAdvertisement(
            NoiseBleDecoder.hexStringToByteArray(NoiseBleDecoderTest.CAPTURED_RAW_ADV_HEX)
        )!!
        assertTrue(repo.saveDecodedPacket(packet, NoiseBleDecoder.DEFAULT_MAC_ADDRESS, null, -61, t0))
        assertEquals(51, repo.getCurrentState().leftPercent)

        // Switching to a new earbuds MAC must not keep showing old device battery percentages
        repo.setTargetMacAddress("11:22:33:44:55:66")
        val cleared = repo.getCurrentState()
        assertEquals("11:22:33:44:55:66", cleared.targetMacAddress)
        assertNull(cleared.leftPercent)
        assertNull(cleared.rightPercent)
        assertNull(cleared.casePercent)
        assertEquals(0L, cleared.lastSyncedAt)
        assertEquals(ReadingFreshness.UNAVAILABLE, cleared.overallFreshness(t0 + 1_000L))
    }
}
