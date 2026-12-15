package com.example

import com.example.ble.NoiseBleDecoder
import com.example.ble.NoiseBleDecoder.ChargingState
import com.example.ble.NoiseBleDecoder.DecodeStatus
import com.example.ble.RfcommBatteryProtocol
import com.example.ble.RfcommBatterySnapshot
import com.example.ble.RfcommConnectionMethod
import com.example.ble.RfcommConnectionStatus
import com.example.ble.RfcommEnvironment
import com.example.ble.RfcommQueryOutcome
import com.example.ble.RfcommSdpStatus
import com.example.ble.RfcommSdpUuidSelector
import com.example.ble.RfcommSocketConnection
import com.example.ble.RfcommStreamAccumulator
import com.example.ble.RfcommTransportEngine
import com.example.ble.SdpDiscoveryOutcome
import com.example.data.BatteryRepository
import com.example.data.BatterySource
import com.example.data.ComponentBatteryState
import com.example.data.ComponentPresence
import com.example.data.HybridBatteryMerger
import com.example.data.PersistedBudsState
import com.example.data.ReadingFreshness
import com.example.data.TelemetryPreferencesStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class HybridBatteryMonitoringTest {

    private val targetMac = "08:12:87:BD:4E:CC"

    private class InMemoryTelemetryStore(
        initial: PersistedBudsState = PersistedBudsState(
            onboardingCompleted = true,
            targetMacAddress = "08:12:87:BD:4E:CC"
        )
    ) : TelemetryPreferencesStore {
        private val backing = MutableStateFlow(initial)
        override val stateFlow: Flow<PersistedBudsState> = backing

        override suspend fun update(transform: (PersistedBudsState) -> PersistedBudsState) {
            backing.value = transform(backing.value)
        }

        fun snapshot(): PersistedBudsState = backing.value
    }

    private fun hex(str: String): ByteArray = NoiseBleDecoder.hexStringToByteArray(str)

    private fun decodePacket(hexPayload: String): NoiseBleDecoder.DecodedBatteryPacket {
        val packet = NoiseBleDecoder.decodeServiceData(hex(hexPayload))
        assertNotNull("Expected valid BLE 0x4351 packet for $hexPayload", packet)
        return packet!!
    }

    // =========================================================================
    // 1. BLE 0x4351 DECODER REGRESSION TESTS
    // =========================================================================

    @Test
    fun bleDecoder_regressionVerifiedPayloadsAndHeadersRemainIntact() {
        // Header 01 variant: Left=0xFD (charging-only), Right(0x13)=0x64 (100%), Case=0x5B (91%)
        val p1 = decodePacket("01 01 00 06 02 00 03 DF FF 11 FD 13 64 14 5B")
        assertEquals(DecodeStatus.CHARGING_STATUS_ONLY, p1.left?.status)
        assertNull(p1.left?.percentage)
        assertEquals(ChargingState.CHARGING, p1.left?.chargingState)
        assertEquals(DecodeStatus.VALID_READING, p1.right?.status)
        assertEquals(100, p1.right?.percentage)
        assertEquals(ChargingState.NOT_CHARGING, p1.right?.chargingState)
        assertEquals(DecodeStatus.VALID_READING, p1.chargingCase?.status)
        assertEquals(91, p1.chargingCase?.percentage)

        // Header 00 variant: Left=0x71 (charging-only), Right(0x12)=0xFF (absent), Case=0x32 (50%)
        val p2 = decodePacket("00 01 00 06 02 00 03 DF FF 11 71 12 FF 14 32")
        assertEquals(DecodeStatus.CHARGING_STATUS_ONLY, p2.left?.status)
        assertNull(p2.left?.percentage)
        assertEquals(DecodeStatus.ABSENT_COMPONENT, p2.right?.status)
        assertNull(p2.right?.percentage)
        assertEquals(ComponentPresence.ABSENT, p2.right?.presence)
        assertEquals(50, p2.chargingCase?.percentage)

        // Omitted tag vs 0xFF and unknown byte (0x90)
        val p3 = decodePacket("01 01 00 06 02 00 03 DF FF 11 90 14 40")
        assertEquals(DecodeStatus.UNKNOWN_VALUE, p3.left?.status)
        assertNull(p3.right) // Omitted tag
        assertEquals(DecodeStatus.ABSENT, p3.rightStatus)
        assertEquals(64, p3.chargingCase?.percentage)
    }

    // =========================================================================
    // 2. SDP UUID DISCOVERY & FILTERING TESTS
    // =========================================================================

    @Test
    fun sdpUuidSelector_findsExpectedVendorUuidAndIgnoresUnrelatedServices() {
        val result = RfcommSdpUuidSelector.selectTelemetryUuid(
            listOf(
                "00001101-0000-1000-8000-00805f9b34fb", // SPP
                "0000fe59-0000-1000-8000-00805f9b34fb", // OTA
                "66666666-6666-6666-6666-666666666666", // BESOTA
                "0000110b-0000-1000-8000-00805f9b34fb", // A2DP
                "0000111e-0000-1000-8000-00805f9b34fb", // Hands-Free
                "00001108-0000-1000-8000-00805f9b34fb", // Headset
                "0000110e-0000-1000-8000-00805f9b34fb", // AVRCP
                "  DF21FE2C-2515-4FDB-8886-F12C4D67927C  ", // Expected vendor UUID (mixed case + whitespace)
                "df21fe2c-2515-4fdb-8886-f12c4d67927c"  // Duplicate
            )
        )

        assertTrue(result.expectedUuidFound)
        assertFalse(result.usedStaleCacheDirectAttempt)
        assertEquals(RfcommBatteryProtocol.SERVICE_UUID_STRING, result.selectedConnectUuid)
        // Deduplicated count: 7 ignored + 1 vendor = 8
        assertEquals(8, result.normalizedDiscoveredUuids.size)
        val categories = result.ignoredEntries.map { it.category }.toSet()
        assertTrue(RfcommSdpUuidSelector.IgnoredUuidCategory.SPP in categories)
        assertTrue(RfcommSdpUuidSelector.IgnoredUuidCategory.OTA in categories)
        assertTrue(RfcommSdpUuidSelector.IgnoredUuidCategory.BESOTA in categories)
        assertTrue(RfcommSdpUuidSelector.IgnoredUuidCategory.A2DP in categories)
        assertTrue(RfcommSdpUuidSelector.IgnoredUuidCategory.HANDS_FREE in categories)
        assertTrue(RfcommSdpUuidSelector.IgnoredUuidCategory.HEADSET in categories)
        assertTrue(RfcommSdpUuidSelector.IgnoredUuidCategory.AVRCP in categories)
    }

    @Test
    fun sdpUuidSelector_emptyNullOrOnlyUnrelatedUuidsNeverFallsBackToSppOrOta() {
        val fromNull = RfcommSdpUuidSelector.selectTelemetryUuid(null)
        assertFalse(fromNull.expectedUuidFound)
        assertTrue(fromNull.usedStaleCacheDirectAttempt)
        assertEquals(RfcommBatteryProtocol.SERVICE_UUID_STRING, fromNull.selectedConnectUuid)
        assertTrue(fromNull.normalizedDiscoveredUuids.isEmpty())

        val fromEmpty = RfcommSdpUuidSelector.selectTelemetryUuid(emptyList())
        assertFalse(fromEmpty.expectedUuidFound)
        assertTrue(fromEmpty.usedStaleCacheDirectAttempt)
        assertEquals(RfcommBatteryProtocol.SERVICE_UUID_STRING, fromEmpty.selectedConnectUuid)

        val fromOnlyUnrelated = RfcommSdpUuidSelector.selectTelemetryUuid(
            listOf(
                "00001101-0000-1000-8000-00805f9b34fb",
                "66666666-6666-6666-6666-666666666666",
                "not-a-valid-uuid"
            )
        )
        assertFalse(fromOnlyUnrelated.expectedUuidFound)
        assertTrue(fromOnlyUnrelated.usedStaleCacheDirectAttempt)
        // Still selects ONLY the configured vendor UUID — never SPP or BESOTA
        assertEquals(RfcommBatteryProtocol.SERVICE_UUID_STRING, fromOnlyUnrelated.selectedConnectUuid)
        assertEquals(2, fromOnlyUnrelated.normalizedDiscoveredUuids.size)
    }

    // =========================================================================
    // 3. RFCOMM PROTOCOL PARSER & PERCENTAGE VALIDATION TESTS
    // =========================================================================

    @Test
    fun rfcommPercentageValidation_accepts0To100AndRejectsInvalidWithoutClamping() {
        assertEquals(0, RfcommBatteryProtocol.parseBatteryPercentageByte(0x00))
        assertEquals(1, RfcommBatteryProtocol.parseBatteryPercentageByte(0x01))
        assertEquals(97, RfcommBatteryProtocol.parseBatteryPercentageByte(0x61))
        assertEquals(100, RfcommBatteryProtocol.parseBatteryPercentageByte(0x64))

        // Invalid values MUST return null — never clamped to 100 or converted to 0
        assertNull(RfcommBatteryProtocol.parseBatteryPercentageByte(0x65))
        assertNull(RfcommBatteryProtocol.parseBatteryPercentageByte(0x70))
        assertNull(RfcommBatteryProtocol.parseBatteryPercentageByte(0xFD))
        assertNull(RfcommBatteryProtocol.parseBatteryPercentageByte(0xFF))
    }

    @Test
    fun rfcommParser_backToBackStatusIdentificationAndBatteryInSingleRead() {
        val acc = RfcommStreamAccumulator(expectedTargetMac = targetMac)
        val combined = hex(
            "03 01 00 03 01 02 03 " +
                "03 02 00 06 08 12 87 BD 4E CC " +
                "03 03 00 03 61 64 60"
        )

        val status = acc.feed(combined)
        assertEquals(RfcommStreamAccumulator.FeedStatus.COMPLETE, status)
        assertTrue(acc.identityValidated)
        assertEquals("03 01 00 03 01 02 03", acc.statusFrameHex)
        assertEquals("03 02 00 06 08 12 87 BD 4E CC", acc.identificationFrameHex)
        assertEquals("03 03 00 03 61 64 60", acc.batteryFrameHex)

        val snapshot = acc.buildValidatedSnapshot(queryStartedAt = 1_000L, receivedAt = 1_200L)
        assertNotNull(snapshot)
        assertEquals(targetMac, snapshot!!.targetMacAddress)
        assertEquals(97, snapshot.leftPercentage)
        assertEquals(100, snapshot.rightPercentage)
        assertEquals(96, snapshot.casePercentage)
        assertTrue(snapshot.identityValidated)
    }

    @Test
    fun rfcommParser_fragmentedByteByByteStreamReassemblesCorrectly() {
        val acc = RfcommStreamAccumulator(expectedTargetMac = targetMac)
        val stream = hex(
            "03 01 00 03 00 00 01 " +
                "03 02 00 06 08 12 87 BD 4E CC " +
                "03 03 00 03 61 64 60"
        )

        var lastStatus = RfcommStreamAccumulator.FeedStatus.NEED_MORE_DATA
        for (i in stream.indices) {
            lastStatus = acc.feed(byteArrayOf(stream[i]))
            if (i < stream.lastIndex) {
                assertEquals(RfcommStreamAccumulator.FeedStatus.NEED_MORE_DATA, lastStatus)
            }
        }
        assertEquals(RfcommStreamAccumulator.FeedStatus.COMPLETE, lastStatus)
        val snap = acc.buildValidatedSnapshot(queryStartedAt = 100L, receivedAt = 200L)
        assertNotNull(snap)
        assertEquals(97, snap!!.leftPercentage)
        assertEquals(100, snap.rightPercentage)
        assertEquals(96, snap.casePercentage)
    }

    @Test
    fun rfcommParser_unexpectedFrameOrderingBatteryBeforeIdentityStillValidates() {
        val acc = RfcommStreamAccumulator(expectedTargetMac = targetMac)

        // Battery arrives first -> not complete until identity frame validates MAC
        val s1 = acc.feed(hex("03 03 00 03 50 55 46"))
        assertEquals(RfcommStreamAccumulator.FeedStatus.NEED_MORE_DATA, s1)
        assertNull(acc.buildValidatedSnapshot(queryStartedAt = 100L, receivedAt = 150L))

        // Identification arrives second -> now validated & complete
        val s2 = acc.feed(hex("03 02 00 06 08 12 87 BD 4E CC"))
        assertEquals(RfcommStreamAccumulator.FeedStatus.COMPLETE, s2)
        val snap = acc.buildValidatedSnapshot(queryStartedAt = 100L, receivedAt = 200L)
        assertNotNull(snap)
        assertEquals(80, snap!!.leftPercentage)
        assertEquals(85, snap.rightPercentage)
        assertEquals(70, snap.casePercentage)
    }

    @Test
    fun rfcommParser_incorrectMacAddressRejected() {
        val acc = RfcommStreamAccumulator(expectedTargetMac = targetMac)
        val status = acc.feed(
            hex("03 02 00 06 AA BB CC DD EE FF 03 03 00 03 61 64 60")
        )
        assertEquals(RfcommStreamAccumulator.FeedStatus.IDENTITY_MISMATCH, status)
        assertFalse(acc.identityValidated)
        assertTrue(acc.identityMismatchDetected)
        assertNull(acc.buildValidatedSnapshot(queryStartedAt = 100L, receivedAt = 200L))
    }

    @Test
    fun rfcommParser_statusFrameAloneNeverTreatedAsBatteryPercentage() {
        val acc = RfcommStreamAccumulator(expectedTargetMac = targetMac)
        val status = acc.feed(hex("03 01 00 03 55 55 55 03 02 00 06 08 12 87 BD 4E CC"))
        assertEquals(RfcommStreamAccumulator.FeedStatus.NEED_MORE_DATA, status)
        assertNull(acc.parsedBatteryFrame)
        assertNull(acc.buildValidatedSnapshot(queryStartedAt = 100L, receivedAt = 200L))
    }

    @Test
    fun rfcommParser_unknownFrameAndInvalidHeaderAndInvalidLengthAndIncompleteAndOverflow() {
        // 1. Invalid header bytes + unknown frame type + valid frames
        val acc = RfcommStreamAccumulator(expectedTargetMac = targetMac)
        val noisy = hex(
            "AA BB " +
                "03 09 00 02 12 34 " + // Unknown frame type 0x09 (skipped)
                "03 02 00 06 08 12 87 BD 4E CC " +
                "03 03 00 03 61 FF 60" // Partial invalid right byte (0xFF -> null)
        )
        assertEquals(RfcommStreamAccumulator.FeedStatus.COMPLETE, acc.feed(noisy))
        val snap = acc.buildValidatedSnapshot(queryStartedAt = 100L, receivedAt = 200L)
        assertNotNull(snap)
        assertEquals(97, snap!!.leftPercentage)
        assertNull(snap.rightPercentage)
        assertEquals(96, snap.casePercentage)

        // 2. Invalid payload length (0xFFFF) does not hang or produce false data
        val badLenAcc = RfcommStreamAccumulator(expectedTargetMac = targetMac)
        val badLenStatus = badLenAcc.feed(hex("03 03 FF FF 01 02"))
        assertTrue(badLenAcc.errors.isNotEmpty())
        assertNull(badLenAcc.buildValidatedSnapshot(100L, 200L))
        assertTrue(
            badLenStatus == RfcommStreamAccumulator.FeedStatus.PROTOCOL_ERROR ||
                badLenStatus == RfcommStreamAccumulator.FeedStatus.NEED_MORE_DATA
        )

        // 3. Incomplete frame waits for more data and returns null snapshot
        val incompleteAcc = RfcommStreamAccumulator(expectedTargetMac = targetMac)
        assertEquals(
            RfcommStreamAccumulator.FeedStatus.NEED_MORE_DATA,
            incompleteAcc.feed(hex("03 02 00 06 08 12 87"))
        )
        assertTrue(incompleteAcc.hasUnparsedBytes)
        assertNull(incompleteAcc.buildValidatedSnapshot(100L, 200L))

        // 4. All-invalid battery bytes produce null snapshot
        val invalidPctAcc = RfcommStreamAccumulator(expectedTargetMac = targetMac)
        invalidPctAcc.feed(hex("03 02 00 06 08 12 87 BD 4E CC 03 03 00 03 65 70 FD"))
        assertNull(invalidPctAcc.buildValidatedSnapshot(100L, 200L))

        // 5. Buffer overflow protection
        val smallAcc = RfcommStreamAccumulator(expectedTargetMac = targetMac, maxBufferSizeBytes = 16)
        assertEquals(
            RfcommStreamAccumulator.FeedStatus.BUFFER_OVERFLOW,
            smallAcc.feed(ByteArray(20) { 0x03 })
        )
        assertTrue(smallAcc.bufferOverflowed)
        assertNull(smallAcc.buildValidatedSnapshot(100L, 200L))
    }

    // =========================================================================
    // 4. HYBRID MERGE & REPOSITORY FRESHNESS TESTS
    // =========================================================================

    @Test
    fun hybridMerge_bleNumericOverridesOlderRfcommAndStaysAuthoritative() {
        val t1 = 10_000L
        val t2 = 15_000L
        val rfcommSnap = RfcommBatterySnapshot(
            targetMacAddress = targetMac,
            leftPercentage = 88,
            rightPercentage = 90,
            casePercentage = 72,
            receivedAt = t1,
            identityValidated = true,
            queryStartedAt = t1 - 100L
        )

        val afterRfcomm = HybridBatteryMerger.mergeRfcommSnapshot(
            currentLeft = ComponentBatteryState(),
            currentRight = ComponentBatteryState(),
            currentCase = ComponentBatteryState(),
            snapshot = rfcommSnap
        )
        assertEquals(88, afterRfcomm.rawLeft.percentage)
        assertEquals(BatterySource.RFCOMM, afterRfcomm.rawLeft.percentageSource)
        assertNull(afterRfcomm.rawLeft.charging) // RFCOMM never fabricates charging
        assertNull(afterRfcomm.chargingCase.charging) // Case charging NEVER fabricated

        // Newer BLE numeric reading overrides RFCOMM and sets charging = false
        val blePacket = decodePacket("01 01 00 06 02 00 03 DF FF 11 5F 13 64 14 5B") // L=95, R=100, C=91
        val afterBle = HybridBatteryMerger.mergeBlePacket(
            currentLeft = afterRfcomm.rawLeft,
            currentRight = afterRfcomm.rawRight,
            currentCase = afterRfcomm.chargingCase,
            packet = blePacket,
            rfcommSnapshot = rfcommSnap,
            timestampMillis = t2
        )
        assertEquals(95, afterBle.rawLeft.percentage)
        assertEquals(BatterySource.BLE, afterBle.rawLeft.percentageSource)
        assertEquals(false, afterBle.rawLeft.charging)
        assertEquals(100, afterBle.rawRight.percentage)
        assertEquals(91, afterBle.chargingCase.percentage)
        assertEquals(BatterySource.BLE, afterBle.chargingCase.percentageSource)
    }

    @Test
    fun hybridMerge_ble0x71And0xFdCombineWithRfcommWithoutFabricatingCaseCharging() {
        val tBle = 20_000L
        val tRfcomm = 22_000L

        // BLE reports Left=0x71 (charging), Right=0x64 (100% not charging), Case=0xFD (charging)
        val blePacket = decodePacket("01 01 00 06 02 00 03 DF FF 11 71 13 64 14 FD")
        val afterBle = HybridBatteryMerger.mergeBlePacket(
            currentLeft = ComponentBatteryState(),
            currentRight = ComponentBatteryState(),
            currentCase = ComponentBatteryState(),
            packet = blePacket,
            rfcommSnapshot = null,
            timestampMillis = tBle
        )
        assertNull(afterBle.rawLeft.percentage)
        assertEquals(true, afterBle.rawLeft.charging)
        assertEquals(BatterySource.BLE, afterBle.rawLeft.chargingSource)
        assertEquals(100, afterBle.rawRight.percentage)
        assertEquals(false, afterBle.rawRight.charging)
        assertNull(afterBle.chargingCase.percentage)
        assertEquals(true, afterBle.chargingCase.charging)

        // RFCOMM returns Left=97%, Right=92%, Case=96%
        val rfcommSnap = RfcommBatterySnapshot(
            targetMacAddress = targetMac,
            leftPercentage = 97,
            rightPercentage = 92,
            casePercentage = 96,
            receivedAt = tRfcomm,
            identityValidated = true,
            queryStartedAt = tBle + 500L
        )
        val merged = HybridBatteryMerger.mergeRfcommSnapshot(
            currentLeft = afterBle.rawLeft,
            currentRight = afterBle.rawRight,
            currentCase = afterBle.chargingCase,
            snapshot = rfcommSnap
        )

        // Left: 97% Charging (pct from RFCOMM, charging from BLE, independent timestamps)
        assertEquals(97, merged.rawLeft.percentage)
        assertEquals(true, merged.rawLeft.charging)
        assertEquals(BatterySource.RFCOMM, merged.rawLeft.percentageSource)
        assertEquals(BatterySource.BLE, merged.rawLeft.chargingSource)
        assertEquals(tRfcomm, merged.rawLeft.percentageUpdatedAt)
        assertEquals(tBle, merged.rawLeft.chargingUpdatedAt)

        // Right: Direct numeric BLE 100% stays authoritative over RFCOMM 92%!
        assertEquals(100, merged.rawRight.percentage)
        assertEquals(false, merged.rawRight.charging)
        assertEquals(BatterySource.BLE, merged.rawRight.percentageSource)
        assertEquals(tBle, merged.rawRight.percentageUpdatedAt)

        // Case: 96% Charging (pct from RFCOMM, charging from BLE)
        assertEquals(96, merged.chargingCase.percentage)
        assertEquals(true, merged.chargingCase.charging)
        assertEquals(BatterySource.RFCOMM, merged.chargingCase.percentageSource)
        assertEquals(BatterySource.BLE, merged.chargingCase.chargingSource)
        assertEquals(tRfcomm, merged.chargingCase.percentageUpdatedAt)
        assertEquals(tBle, merged.chargingCase.chargingUpdatedAt)
    }

    @Test
    fun hybridMerge_rfcommFailurePreservesCachedPercentageWithoutRefreshingTimestamp() {
        val tNumeric = 10_000L
        val tCharging = 50_000L

        val initialBle = decodePacket("01 01 00 06 02 00 03 DF FF 11 50 13 60 14 40") // L=80, R=96, C=64
        val s1 = HybridBatteryMerger.mergeBlePacket(
            currentLeft = ComponentBatteryState(),
            currentRight = ComponentBatteryState(),
            currentCase = ComponentBatteryState(),
            packet = initialBle,
            timestampMillis = tNumeric
        )

        // BLE charging-only arrives while RFCOMM is unavailable (null)
        val chargingBle = decodePacket("01 01 00 06 02 00 03 DF FF 11 FD 13 71 14 FD")
        val s2 = HybridBatteryMerger.mergeBlePacket(
            currentLeft = s1.rawLeft,
            currentRight = s1.rawRight,
            currentCase = s1.chargingCase,
            packet = chargingBle,
            rfcommSnapshot = null,
            timestampMillis = tCharging
        )

        // Cached % preserved, percentageUpdatedAt NOT refreshed, chargingUpdatedAt IS refreshed
        assertEquals(80, s2.rawLeft.percentage)
        assertEquals(tNumeric, s2.rawLeft.percentageUpdatedAt)
        assertEquals(true, s2.rawLeft.charging)
        assertEquals(tCharging, s2.rawLeft.chargingUpdatedAt)
        assertFalse(s2.leftPercentageUpdated)
        assertTrue(s2.leftChargingUpdated)
    }

    @Test
    fun hybridMerge_staleRfcommCannotOverwriteNewerBleOrRestoreAbsentComponent() {
        // Scenario: BLE Left=95% (t=1000) -> RFCOMM starts (t=1100) -> BLE Left=98% (t=1200) -> RFCOMM returns 97% (t=1500)
        val ble1 = decodePacket("01 01 00 06 02 00 03 DF FF 11 5F 13 FF 14 5B") // L=95, R=ABSENT(0xFF), C=91
        val s1 = HybridBatteryMerger.mergeBlePacket(
            currentLeft = ComponentBatteryState(),
            currentRight = ComponentBatteryState(),
            currentCase = ComponentBatteryState(),
            packet = ble1,
            timestampMillis = 1_000L
        )
        assertEquals(ComponentPresence.ABSENT, s1.rawRight.presence)
        assertNull(s1.rawRight.percentage)

        val ble2 = decodePacket("01 01 00 06 02 00 03 DF FF 11 62 13 FF 14 5B") // L=98, R=ABSENT, C=91
        val s2 = HybridBatteryMerger.mergeBlePacket(
            currentLeft = s1.rawLeft,
            currentRight = s1.rawRight,
            currentCase = s1.chargingCase,
            packet = ble2,
            timestampMillis = 1_200L
        )
        assertEquals(98, s2.rawLeft.percentage)

        val delayedRfcomm = RfcommBatterySnapshot(
            targetMacAddress = targetMac,
            leftPercentage = 97,
            rightPercentage = 94,
            casePercentage = 80,
            receivedAt = 1_500L,
            identityValidated = true,
            queryStartedAt = 1_100L // Started BEFORE BLE Left=98% at t=1200!
        )
        val s3 = HybridBatteryMerger.mergeRfcommSnapshot(
            currentLeft = s2.rawLeft,
            currentRight = s2.rawRight,
            currentCase = s2.chargingCase,
            snapshot = delayedRfcomm
        )

        // Left stays 98% from BLE
        assertEquals(98, s3.rawLeft.percentage)
        assertEquals(BatterySource.BLE, s3.rawLeft.percentageSource)
        assertFalse(s3.leftPercentageUpdated)

        // Right stays ABSENT (null) — RFCOMM NEVER restores BLE 0xFF ABSENT component
        assertEquals(ComponentPresence.ABSENT, s3.rawRight.presence)
        assertNull(s3.rawRight.percentage)
        assertFalse(s3.rightPercentageUpdated)
    }

    @Test
    fun repository_coldRestartFreshnessAndMetadataPersistenceWorkCorrectly() = runBlocking {
        val store = InMemoryTelemetryStore()
        val repo1 = BatteryRepository(store)
        val t1 = 100_000L

        // BLE charging-only for Left + numeric for Right/Case
        val savedBle = repo1.saveDecodedPacket(
            packet = decodePacket("01 01 00 06 02 00 03 DF FF 11 FD 13 64 14 5B"),
            macAddress = targetMac,
            deviceName = "Noise Air Buds Pro 6",
            rssi = -55,
            timestampMillis = t1
        )
        assertTrue(savedBle)

        // RFCOMM enriches Left=97%
        val mergedRfcomm = repo1.mergeRfcommTelemetry(
            snapshot = RfcommBatterySnapshot(
                targetMacAddress = targetMac,
                leftPercentage = 97,
                rightPercentage = 90,
                casePercentage = 85,
                receivedAt = t1 + 1_000L,
                identityValidated = true,
                queryStartedAt = t1 + 500L
            ),
            timestampMillis = t1 + 1_000L
        )
        assertTrue(mergedRfcomm)
        repo1.recordRfcommQueryMetadata(
            queriedAt = t1 + 500L,
            succeededAt = t1 + 1_000L,
            statusLabel = RfcommConnectionStatus.SUCCESS.displayLabel
        )

        val liveState = repo1.getCurrentState()
        assertEquals(97, liveState.leftPercent)
        assertEquals(true, liveState.leftCharging)
        assertEquals(BatterySource.RFCOMM, liveState.leftComponent.percentageSource)
        assertEquals(BatterySource.BLE, liveState.leftComponent.chargingSource)
        assertEquals(ReadingFreshness.LIVE, liveState.leftFreshness(t1 + 2_000L, requireLiveSession = true))
        assertEquals(100, liveState.rightPercent)
        assertEquals(ReadingFreshness.LIVE, liveState.rightFreshness(t1 + 2_000L, requireLiveSession = true))
        assertEquals(t1 + 1_000L, liveState.lastRfcommSuccessAt)

        // Simulate cold restart with fresh BatteryRepository backed by the same persisted store
        val repoAfterRestart = BatteryRepository(store)
        val coldState = repoAfterRestart.getCurrentState()
        assertEquals(97, coldState.leftPercent)
        assertEquals(ReadingFreshness.STALE, coldState.leftFreshness(t1 + 2_000L, requireLiveSession = true))
        assertEquals(ReadingFreshness.STALE, coldState.overallFreshness(t1 + 2_000L, requireLiveSession = true))

        // Unvalidated or wrong-MAC RFCOMM snapshots are strictly rejected
        assertFalse(
            repoAfterRestart.mergeRfcommTelemetry(
                RfcommBatterySnapshot(
                    targetMacAddress = targetMac,
                    leftPercentage = 50,
                    rightPercentage = 50,
                    casePercentage = 50,
                    receivedAt = t1 + 5_000L,
                    identityValidated = false
                )
            )
        )
        assertFalse(
            repoAfterRestart.mergeRfcommTelemetry(
                RfcommBatterySnapshot(
                    targetMacAddress = "AA:BB:CC:DD:EE:FF",
                    leftPercentage = 50,
                    rightPercentage = 50,
                    casePercentage = 50,
                    receivedAt = t1 + 5_000L,
                    identityValidated = true
                )
            )
        )
    }

    // =========================================================================
    // 5. RFCOMM TRANSPORT FAILURE, FALLBACK, TIMEOUT, CANCELLATION & LIFECYCLE TESTS
    // =========================================================================

    private class FakeRfcommSocket(
        private val connectBehavior: () -> Unit = {},
        private val chunks: List<ByteArray> = emptyList(),
        private val blockForeverOnRead: Boolean = false,
        private val blockForeverOnConnect: Boolean = false,
        private val onEnteredRead: (() -> Unit)? = null
    ) : RfcommSocketConnection {
        val writtenBytes = mutableListOf<Byte>()
        val closed = AtomicBoolean(false)
        val closeCount = AtomicInteger(0)
        private val closeLatch = CountDownLatch(1)
        private var chunkIndex = 0

        override fun connect() {
            if (blockForeverOnConnect) {
                closeLatch.await(5, TimeUnit.SECONDS)
                throw IOException("Socket closed while connecting")
            }
            connectBehavior()
        }

        override fun write(bytes: ByteArray) {
            if (closed.get()) throw IOException("Socket already closed")
            bytes.forEach { writtenBytes.add(it) }
        }

        override fun read(buffer: ByteArray): Int {
            onEnteredRead?.invoke()
            if (blockForeverOnRead) {
                closeLatch.await(5, TimeUnit.SECONDS)
                throw IOException("Socket closed while reading")
            }
            if (closed.get()) throw IOException("Socket closed")
            if (chunkIndex >= chunks.size) return -1
            val chunk = chunks[chunkIndex++]
            val len = minOf(chunk.size, buffer.size)
            System.arraycopy(chunk, 0, buffer, 0, len)
            return len
        }

        override fun close() {
            closeCount.incrementAndGet()
            if (closed.compareAndSet(false, true)) {
                closeLatch.countDown()
            }
        }
    }

    private class FakeRfcommEnvironment(
        var btEnabled: Boolean = true,
        var hasPerm: Boolean = true,
        var bonded: Boolean = true,
        var sdpOutcome: SdpDiscoveryOutcome = SdpDiscoveryOutcome(
            uuids = listOf(RfcommBatteryProtocol.SERVICE_UUID_STRING),
            status = RfcommSdpStatus.FOUND_TARGET_UUID
        ),
        val clockMs: AtomicLong = AtomicLong(100_000L),
        var secureSocketFactory: (String, UUID) -> RfcommSocketConnection = { _, _ ->
            FakeRfcommSocket(
                chunks = listOf(
                    NoiseBleDecoder.hexStringToByteArray(
                        "03 01 00 03 00 00 00 03 02 00 06 08 12 87 BD 4E CC 03 03 00 03 61 64 60"
                    )
                )
            )
        },
        var insecureSocketFactory: (String, UUID) -> RfcommSocketConnection = { _, _ ->
            throw IOException("Insecure disabled in test")
        }
    ) : RfcommEnvironment {
        val secureAttemptCount = AtomicInteger(0)
        val insecureAttemptCount = AtomicInteger(0)

        override fun isBluetoothEnabled(): Boolean = btEnabled
        override fun hasConnectPermission(): Boolean = hasPerm
        override fun isTargetDeviceBonded(targetMac: String): Boolean = bonded
        override suspend fun discoverSdpUuids(targetMac: String, timeoutMs: Long): SdpDiscoveryOutcome = sdpOutcome
        override fun createSecureSocket(targetMac: String, serviceUuid: UUID): RfcommSocketConnection {
            secureAttemptCount.incrementAndGet()
            return secureSocketFactory(targetMac, serviceUuid)
        }
        override fun createInsecureSocket(targetMac: String, serviceUuid: UUID): RfcommSocketConnection {
            insecureAttemptCount.incrementAndGet()
            return insecureSocketFactory(targetMac, serviceUuid)
        }
        override fun nowMillis(): Long = clockMs.get()
    }

    @Test
    fun transportEngine_bluetoothDisabledPermissionDeniedNotBondedFailCleanlyWithoutSockets() = runBlocking {
        // Bluetooth disabled
        val envBtOff = FakeRfcommEnvironment(btEnabled = false)
        val engineBtOff = RfcommTransportEngine(envBtOff, ioDispatcher = Dispatchers.IO)
        val r1 = engineBtOff.executeQuery(targetMac, isManual = true)
        assertTrue(r1 is RfcommQueryOutcome.Failed)
        assertEquals(RfcommConnectionStatus.BLUETOOTH_DISABLED, (r1 as RfcommQueryOutcome.Failed).diagnostics.connectionStatus)
        assertEquals(0, envBtOff.secureAttemptCount.get())

        // Permission denied
        val envNoPerm = FakeRfcommEnvironment(hasPerm = false)
        val engineNoPerm = RfcommTransportEngine(envNoPerm, ioDispatcher = Dispatchers.IO)
        val r2 = engineNoPerm.executeQuery(targetMac, isManual = true)
        assertTrue(r2 is RfcommQueryOutcome.Failed)
        assertEquals(RfcommConnectionStatus.PERMISSION_DENIED, (r2 as RfcommQueryOutcome.Failed).diagnostics.connectionStatus)
        assertEquals(0, envNoPerm.secureAttemptCount.get())

        // Device not bonded
        val envUnbonded = FakeRfcommEnvironment(bonded = false)
        val engineUnbonded = RfcommTransportEngine(envUnbonded, ioDispatcher = Dispatchers.IO)
        val r3 = engineUnbonded.executeQuery(targetMac, isManual = true)
        assertTrue(r3 is RfcommQueryOutcome.Failed)
        assertEquals(RfcommConnectionStatus.DEVICE_NOT_BONDED, (r3 as RfcommQueryOutcome.Failed).diagnostics.connectionStatus)
        assertEquals(0, envUnbonded.secureAttemptCount.get())
    }

    @Test
    fun transportEngine_secureFailureFallsBackToInsecureUuidSocketAndCleansUp() = runBlocking {
        val secureSocket = FakeRfcommSocket(connectBehavior = { throw IOException("Secure RFCOMM rejected") })
        val insecureSocket = FakeRfcommSocket(
            chunks = listOf(
                hex("03 01 00 03 01 00 00"),
                hex("03 02 00 06 08 12 87 BD 4E CC"),
                hex("03 03 00 03 61 64 60")
            )
        )
        val env = FakeRfcommEnvironment(
            sdpOutcome = SdpDiscoveryOutcome(
                uuids = emptyList(),
                status = RfcommSdpStatus.UNAVAILABLE,
                error = "SDP cache empty"
            ),
            secureSocketFactory = { _, uuid ->
                assertEquals(RfcommBatteryProtocol.SERVICE_UUID, uuid)
                secureSocket
            },
            insecureSocketFactory = { _, uuid ->
                assertEquals(RfcommBatteryProtocol.SERVICE_UUID, uuid)
                insecureSocket
            }
        )

        val engine = RfcommTransportEngine(env, ioDispatcher = Dispatchers.IO)
        val outcome = engine.executeQuery(targetMac, isManual = true)

        assertTrue(outcome is RfcommQueryOutcome.Success)
        val success = outcome as RfcommQueryOutcome.Success
        assertEquals(97, success.snapshot.leftPercentage)
        assertEquals(100, success.snapshot.rightPercentage)
        assertEquals(96, success.snapshot.casePercentage)
        assertEquals(RfcommConnectionMethod.INSECURE_FALLBACK, success.diagnostics.connectionMethod)
        assertFalse(success.diagnostics.channelMappingVerified) // Public SDK never falsely claims channel 17 verified
        assertEquals(RfcommBatteryProtocol.QUERY_COMMAND_BYTES.toList(), insecureSocket.writtenBytes)
        assertTrue(secureSocket.closed.get())
        assertTrue(insecureSocket.closed.get())
    }

    @Test
    fun transportEngine_bothSecureAndInsecureFailCleanlyWithSocketCleanup() = runBlocking {
        val secureSocket = FakeRfcommSocket(connectBehavior = { throw IOException("Secure fail") })
        val insecureSocket = FakeRfcommSocket(connectBehavior = { throw IOException("Insecure fail") })
        val env = FakeRfcommEnvironment(
            secureSocketFactory = { _, _ -> secureSocket },
            insecureSocketFactory = { _, _ -> insecureSocket }
        )

        val engine = RfcommTransportEngine(env, ioDispatcher = Dispatchers.IO)
        val outcome = engine.executeQuery(targetMac, isManual = true)

        assertTrue(outcome is RfcommQueryOutcome.Failed)
        val failed = outcome as RfcommQueryOutcome.Failed
        assertEquals(RfcommConnectionStatus.UNAVAILABLE, failed.diagnostics.connectionStatus)
        assertTrue(secureSocket.closed.get())
        assertTrue(insecureSocket.closed.get())
    }

    @Test
    fun transportEngine_readTimeoutAndConnectTimeoutForceCloseSocketCleanly() = runBlocking {
        // 1. Response read timeout
        val hangingReadSocket = FakeRfcommSocket(blockForeverOnRead = true)
        val envReadTimeout = FakeRfcommEnvironment(
            secureSocketFactory = { _, _ -> hangingReadSocket }
        )
        val readTimeoutEngine = RfcommTransportEngine(
            environment = envReadTimeout,
            ioDispatcher = Dispatchers.IO,
            connectTimeoutMs = 150L,
            responseTimeoutMs = 120L
        )
        val readOutcome = readTimeoutEngine.executeQuery(targetMac, isManual = true)
        assertTrue(readOutcome is RfcommQueryOutcome.Failed)
        assertEquals(RfcommConnectionStatus.TIMEOUT, (readOutcome as RfcommQueryOutcome.Failed).diagnostics.connectionStatus)
        assertTrue("Watchdog must close hanging read socket", hangingReadSocket.closed.get())

        // 2. Connect timeout on both secure & insecure
        val hangingSecure = FakeRfcommSocket(blockForeverOnConnect = true)
        val hangingInsecure = FakeRfcommSocket(blockForeverOnConnect = true)
        val envConnectTimeout = FakeRfcommEnvironment(
            secureSocketFactory = { _, _ -> hangingSecure },
            insecureSocketFactory = { _, _ -> hangingInsecure }
        )
        val connectTimeoutEngine = RfcommTransportEngine(
            environment = envConnectTimeout,
            ioDispatcher = Dispatchers.IO,
            connectTimeoutMs = 100L,
            responseTimeoutMs = 150L
        )
        val connectOutcome = connectTimeoutEngine.executeQuery(targetMac, isManual = true)
        assertTrue(connectOutcome is RfcommQueryOutcome.Failed)
        assertEquals(RfcommConnectionStatus.TIMEOUT, (connectOutcome as RfcommQueryOutcome.Failed).diagnostics.connectionStatus)
        assertTrue(hangingSecure.closed.get())
        assertTrue(hangingInsecure.closed.get())
    }

    @Test
    fun transportEngine_coroutineCancellationClosesActiveSocketImmediately() = runBlocking {
        val enteredRead = CompletableDeferred<Unit>()
        val blockingSocket = FakeRfcommSocket(
            blockForeverOnRead = true,
            onEnteredRead = { enteredRead.complete(Unit) }
        )
        val env = FakeRfcommEnvironment(
            secureSocketFactory = { _, _ -> blockingSocket }
        )
        val engine = RfcommTransportEngine(
            environment = env,
            ioDispatcher = Dispatchers.IO,
            connectTimeoutMs = 2_000L,
            responseTimeoutMs = 5_000L
        )

        val job = launch(Dispatchers.IO) {
            engine.executeQuery(targetMac, isManual = true)
        }
        enteredRead.await()
        job.cancelAndJoin()

        assertTrue("Active RFCOMM socket must be closed on coroutine cancellation", blockingSocket.closed.get())
        assertFalse("Mutex must be unlocked after cancellation", engine.isQueryInProgress())
    }

    @Test
    fun transportEngine_duplicateSimultaneousQueryBlockedEvenForManualTrigger() = runBlocking {
        val enteredRead = CompletableDeferred<Unit>()
        val blockingSocket = FakeRfcommSocket(
            blockForeverOnRead = true,
            onEnteredRead = { enteredRead.complete(Unit) }
        )
        val env = FakeRfcommEnvironment(
            secureSocketFactory = { _, _ -> blockingSocket }
        )
        val engine = RfcommTransportEngine(
            environment = env,
            ioDispatcher = Dispatchers.IO,
            responseTimeoutMs = 1_500L
        )

        val firstJob = async(Dispatchers.IO) {
            engine.executeQuery(targetMac, isManual = true)
        }
        enteredRead.await()

        // Second concurrent manual request MUST be skipped immediately
        val secondOutcome = engine.executeQuery(targetMac, isManual = true)
        assertTrue(secondOutcome is RfcommQueryOutcome.Skipped)
        assertEquals(1, env.secureAttemptCount.get())

        firstJob.cancelAndJoin()
        assertTrue(blockingSocket.closed.get())
    }

    @Test
    fun transportEngine_rateLimitingBackoffAndResetOnSuccess() = runBlocking {
        val clock = AtomicLong(1_000_000L)
        var shouldSucceed = true
        val env = FakeRfcommEnvironment(
            clockMs = clock,
            secureSocketFactory = { _, _ ->
                if (shouldSucceed) {
                    FakeRfcommSocket(
                        chunks = listOf(
                            hex("03 02 00 06 08 12 87 BD 4E CC 03 03 00 03 61 64 60")
                        )
                    )
                } else {
                    FakeRfcommSocket(connectBehavior = { throw IOException("Refused") })
                }
            },
            insecureSocketFactory = { _, _ ->
                FakeRfcommSocket(connectBehavior = { throw IOException("Refused") })
            }
        )
        val engine = RfcommTransportEngine(
            environment = env,
            ioDispatcher = Dispatchers.IO,
            autoMinIntervalMs = 15_000L,
            maxBackoffMs = 300_000L
        )

        // 1. Initial automatic query succeeds
        val q1 = engine.executeQuery(targetMac, isManual = false)
        assertTrue(q1 is RfcommQueryOutcome.Success)

        // 2. Automatic query 5s later is rate-limited (15s minimum interval)
        clock.addAndGet(5_000L)
        val q2 = engine.executeQuery(targetMac, isManual = false)
        assertTrue(q2 is RfcommQueryOutcome.Skipped)
        assertEquals(RfcommConnectionStatus.RATE_LIMITED, (q2 as RfcommQueryOutcome.Skipped).diagnostics.connectionStatus)

        // 3. Manual query bypasses automatic cooldown
        val q3 = engine.executeQuery(targetMac, isManual = true)
        assertTrue(q3 is RfcommQueryOutcome.Success)

        // 4. After 15s, automatic query runs again; simulate 2 consecutive failures -> backoff grows 15s -> 30s
        shouldSucceed = false
        clock.addAndGet(15_000L)
        val f1 = engine.executeQuery(targetMac, isManual = false)
        assertTrue(f1 is RfcommQueryOutcome.Failed)
        assertEquals(1, (f1 as RfcommQueryOutcome.Failed).diagnostics.consecutiveFailures)
        assertEquals(15_000L, RfcommTransportEngine.computeBackoffMs(1))
        assertEquals(30_000L, RfcommTransportEngine.computeBackoffMs(2))
        assertEquals(60_000L, RfcommTransportEngine.computeBackoffMs(3))
        assertEquals(120_000L, RfcommTransportEngine.computeBackoffMs(4))
        assertEquals(240_000L, RfcommTransportEngine.computeBackoffMs(5))
        assertEquals(300_000L, RfcommTransportEngine.computeBackoffMs(6))

        clock.addAndGet(15_000L)
        val f2 = engine.executeQuery(targetMac, isManual = false)
        assertTrue(f2 is RfcommQueryOutcome.Failed)
        assertEquals(2, (f2 as RfcommQueryOutcome.Failed).diagnostics.consecutiveFailures)

        // 20s later is still inside 30s exponential backoff window
        clock.addAndGet(20_000L)
        val blockedByBackoff = engine.executeQuery(targetMac, isManual = false)
        assertTrue(blockedByBackoff is RfcommQueryOutcome.Skipped)

        // 5. Succeeding after backoff resets consecutiveFailures back to 0
        shouldSucceed = true
        clock.addAndGet(15_000L) // total 35s >= 30s
        val recovered = engine.executeQuery(targetMac, isManual = false)
        assertTrue(recovered is RfcommQueryOutcome.Success)
        assertEquals(0, (recovered as RfcommQueryOutcome.Success).diagnostics.consecutiveFailures)
    }
}
