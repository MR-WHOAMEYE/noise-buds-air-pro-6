package com.example

import com.example.ble.BleScanCoordinator
import com.example.ble.BleScanMode
import com.example.ble.BleScanState
import com.example.ble.DiscoveredNoiseDevice
import com.example.ble.NoiseBleDecoder
import com.example.ble.PlatformScanHandle
import com.example.ble.ScanCaller
import com.example.ble.ScanFailureCategory
import com.example.data.BatteryRepository
import com.example.data.PersistedBudsState
import com.example.data.ReadingFreshness
import com.example.data.TelemetryPreferencesStore
import com.example.ui.DashboardTelemetryStatus
import com.example.ui.DeviceDiscoveryController
import com.example.ui.DiscoveryScannerGateway
import com.example.ui.DiscoveryUiState
import com.example.ui.NoiseBudsUiState
import com.example.ui.NoiseBudsViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-JVM verification suite for real-time Bluetooth Device Discovery, strict selection rules,
 * lifecycle cleanup, Rescan de-duplication, and persistence-before-navigation.
 */
class DeviceDiscoveryFlowTest {

    private class FakeTelemetryStore(
        initial: PersistedBudsState = PersistedBudsState(),
        private val onBeforeCommit: (suspend () -> Unit)? = null,
        private val failWrites: Boolean = false
    ) : TelemetryPreferencesStore {
        private val flow = MutableStateFlow(initial)
        override val stateFlow: Flow<PersistedBudsState> = flow
        val committed = AtomicBoolean(false)

        override suspend fun update(transform: (PersistedBudsState) -> PersistedBudsState) {
            onBeforeCommit?.invoke()
            if (failWrites) {
                throw IllegalStateException("Simulated DataStore write failure")
            }
            flow.value = transform(flow.value)
            committed.set(true)
        }
    }

    /**
     * Test double backed by the real [BleScanCoordinator] so start/stop/rescan concurrency and
     * single-active-session guarantees are verified directly.
     */
    private class CoordinatorBackedDiscoveryGateway : DiscoveryScannerGateway {
        val coordinator = BleScanCoordinator()
        private val _scanState = MutableStateFlow<BleScanState>(BleScanState.Idle)
        override val scanState: StateFlow<BleScanState> = _scanState.asStateFlow()

        private val _discoveredDevices = MutableStateFlow<List<DiscoveredNoiseDevice>>(emptyList())
        override val discoveredDevices: StateFlow<List<DiscoveredNoiseDevice>> = _discoveredDevices.asStateFlow()

        val activeScans = AtomicInteger(0)
        val maxConcurrentScans = AtomicInteger(0)
        val totalStarts = AtomicInteger(0)
        val totalStops = AtomicInteger(0)
        var activeDiscoverySessionId: Long = 0L

        override fun startDiscoverySession(clearPrevious: Boolean, forceRestart: Boolean) {
            runBlocking {
                if (activeDiscoverySessionId > 0L && coordinator.isSessionActive(activeDiscoverySessionId) && !forceRestart) {
                    return@runBlocking
                }
                if (clearPrevious) {
                    _discoveredDevices.value = emptyList()
                }
                val result = coordinator.beginSession(
                    caller = ScanCaller.DISCOVERY,
                    mode = BleScanMode.DISCOVERY,
                    replaceExisting = true
                ) { sessionId ->
                    totalStarts.incrementAndGet()
                    val nowActive = activeScans.incrementAndGet()
                    maxConcurrentScans.updateAndGet { prev -> maxOf(prev, nowActive) }
                    PlatformScanHandle {
                        activeScans.decrementAndGet()
                        totalStops.incrementAndGet()
                    }
                }
                if (result is BleScanCoordinator.BeginResult.Started) {
                    activeDiscoverySessionId = result.sessionId
                    _scanState.value = BleScanState.Scanning(remainingSeconds = 25, mode = BleScanMode.DISCOVERY)
                }
            }
        }

        override fun stopDiscoverySession() {
            runBlocking {
                val stopped = coordinator.stopActiveSession("Discovery stopped") { it == ScanCaller.DISCOVERY }
                if (stopped) {
                    activeDiscoverySessionId = 0L
                }
                if ((_scanState.value as? BleScanState.Scanning)?.mode == BleScanMode.DISCOVERY) {
                    _scanState.value = BleScanState.Idle
                }
            }
        }

        override fun clearDiscoveredDevices() {
            _discoveredDevices.value = emptyList()
        }

        fun emitDevice(device: DiscoveredNoiseDevice) {
            val current = _discoveredDevices.value.toMutableList()
            val idx = current.indexOfFirst { it.macAddress.equals(device.macAddress, ignoreCase = true) }
            if (idx >= 0) {
                current[idx] = device
            } else {
                current.add(device)
            }
            _discoveredDevices.value = current
        }

        fun emitScanError(message: String) {
            _scanState.value = BleScanState.Error(message)
        }

        fun emitScanState(state: BleScanState) {
            _scanState.value = state
        }
    }

    private fun sampleDevice(
        name: String = "Noise Air Buds Pro 6",
        mac: String = "14:A3:2F:91:08:BC",
        rssi: Int = -54,
        lastSeenMillis: Long = 1_700_000_000_000L
    ): DiscoveredNoiseDevice = DiscoveredNoiseDevice(
        name = name,
        macAddress = mac,
        rssi = rssi,
        lastSeenMillis = lastSeenMillis,
        decodedPacket = null
    )

    @Test
    fun emptyDiscoveryResults_showSearchingStateAndDisableConnectDevice() {
        val gateway = CoordinatorBackedDiscoveryGateway()
        val repo = BatteryRepository(FakeTelemetryStore())
        val controller = DeviceDiscoveryController(gateway, repo)

        controller.enterDiscovery(hasBlePermissions = true, isBluetoothEnabled = true)

        val state = DiscoveryUiState.resolve(
            hasBlePermissions = true,
            isBluetoothEnabled = true,
            permissionDeniedOnce = false,
            scanState = gateway.scanState.value,
            discoveredDevices = gateway.discoveredDevices.value,
            selectedDiscoveryMac = controller.selectedDiscoveryMac.value,
            isConnecting = controller.isConnecting.value,
            connectErrorMessage = controller.connectError.value
        )

        assertTrue(state is DiscoveryUiState.Searching)
        state as DiscoveryUiState.Searching
        assertTrue(state.isScanning)
        assertEquals("Searching for nearby devices…", state.statusMessage)
        assertFalse(state.canSubmitConnect)
        assertTrue(gateway.discoveredDevices.value.isEmpty())
        assertEquals(1, gateway.activeScans.get())
    }

    @Test
    fun detectedCompatibleDevice_appearsInListAndUpdatesRssiAndLastSeen() {
        val gateway = CoordinatorBackedDiscoveryGateway()
        val repo = BatteryRepository(FakeTelemetryStore())
        val controller = DeviceDiscoveryController(gateway, repo)
        controller.enterDiscovery(hasBlePermissions = true, isBluetoothEnabled = true)

        val firstSeen = sampleDevice(name = "Noise Air Buds Pro 6", mac = "14:A3:2F:91:08:BC", rssi = -68, lastSeenMillis = 1000L)
        gateway.emitDevice(firstSeen)

        val stateBeforeSelection = DiscoveryUiState.resolve(
            hasBlePermissions = true,
            isBluetoothEnabled = true,
            permissionDeniedOnce = false,
            scanState = gateway.scanState.value,
            discoveredDevices = gateway.discoveredDevices.value,
            selectedDiscoveryMac = controller.selectedDiscoveryMac.value,
            isConnecting = false,
            connectErrorMessage = null
        )
        assertTrue(stateBeforeSelection is DiscoveryUiState.DevicesFound)
        stateBeforeSelection as DiscoveryUiState.DevicesFound
        assertEquals(1, stateBeforeSelection.devices.size)
        assertEquals("Noise Air Buds Pro 6", stateBeforeSelection.devices.first().name)
        assertEquals("14:A3:2F:91:08:BC", stateBeforeSelection.devices.first().macAddress)
        assertEquals(-68, stateBeforeSelection.devices.first().rssi)
        // Connect Device remains disabled until the user explicitly selects a detected device
        assertNull(stateBeforeSelection.selectedMac)
        assertFalse(stateBeforeSelection.canConnect)
        assertFalse(stateBeforeSelection.canSubmitConnect)

        // New advertisement updates RSSI and last-seen in place
        gateway.emitDevice(firstSeen.copy(rssi = -51, lastSeenMillis = 4000L))
        assertEquals(1, gateway.discoveredDevices.value.size)
        assertEquals(-51, gateway.discoveredDevices.value.first().rssi)
        assertEquals(4000L, gateway.discoveredDevices.value.first().lastSeenMillis)
    }

    @Test
    fun multipleDevices_canBeDisplayedAndSelectedIndependently() {
        val gateway = CoordinatorBackedDiscoveryGateway()
        val repo = BatteryRepository(FakeTelemetryStore())
        val controller = DeviceDiscoveryController(gateway, repo)
        controller.enterDiscovery(hasBlePermissions = true, isBluetoothEnabled = true)

        val dev1 = sampleDevice(name = "Noise Air Buds Pro 6", mac = "11:22:33:44:55:66", rssi = -52)
        val dev2 = sampleDevice(name = "Noise Air Buds Pro 6", mac = "AA:BB:CC:DD:EE:FF", rssi = -64)
        gateway.emitDevice(dev1)
        gateway.emitDevice(dev2)

        assertTrue(controller.selectDevice(dev1.macAddress))
        val selectedFirst = DiscoveryUiState.resolve(
            hasBlePermissions = true,
            isBluetoothEnabled = true,
            permissionDeniedOnce = false,
            scanState = gateway.scanState.value,
            discoveredDevices = gateway.discoveredDevices.value,
            selectedDiscoveryMac = controller.selectedDiscoveryMac.value,
            isConnecting = false,
            connectErrorMessage = null
        ) as DiscoveryUiState.DevicesFound
        assertEquals(2, selectedFirst.devices.size)
        assertEquals(dev1.macAddress, selectedFirst.selectedMac)
        assertTrue(selectedFirst.canConnect)

        // Switch selection to second device
        assertTrue(controller.selectDevice(dev2.macAddress.lowercase()))
        val selectedSecond = DiscoveryUiState.resolve(
            hasBlePermissions = true,
            isBluetoothEnabled = true,
            permissionDeniedOnce = false,
            scanState = gateway.scanState.value,
            discoveredDevices = gateway.discoveredDevices.value,
            selectedDiscoveryMac = controller.selectedDiscoveryMac.value,
            isConnecting = false,
            connectErrorMessage = null
        ) as DiscoveryUiState.DevicesFound
        assertEquals(dev2.macAddress, selectedSecond.selectedMac)
        assertTrue(selectedSecond.canConnect)
    }

    @Test
    fun stalePersistedMac_cannotBeSelectedOrConnectedAsLiveDiscoveryResult() = runBlocking {
        val staleSavedMac = NoiseBleDecoder.DEFAULT_MAC_ADDRESS // 08:12:87:BD:4E:CC
        val store = FakeTelemetryStore(
            initial = PersistedBudsState(
                onboardingCompleted = false,
                targetMacAddress = staleSavedMac
            )
        )
        val gateway = CoordinatorBackedDiscoveryGateway()
        val repo = BatteryRepository(store)
        val controller = DeviceDiscoveryController(gateway, repo)
        controller.enterDiscovery(hasBlePermissions = true, isBluetoothEnabled = true)

        // Attempt to select the saved MAC when discovery results are empty -> rejected
        assertFalse(controller.selectDevice(staleSavedMac))
        assertNull(controller.selectedDiscoveryMac.value)

        // Even when a different real device is detected, selecting the stale saved MAC is rejected
        gateway.emitDevice(sampleDevice(mac = "22:33:44:55:66:77"))
        assertFalse(controller.selectDevice(staleSavedMac))
        assertNull(controller.selectedDiscoveryMac.value)

        // Even if DiscoveryUiState.resolve is passed the stale MAC directly, it strips it & disables Connect
        val resolved = DiscoveryUiState.resolve(
            hasBlePermissions = true,
            isBluetoothEnabled = true,
            permissionDeniedOnce = false,
            scanState = gateway.scanState.value,
            discoveredDevices = gateway.discoveredDevices.value,
            selectedDiscoveryMac = staleSavedMac,
            isConnecting = false,
            connectErrorMessage = null
        ) as DiscoveryUiState.DevicesFound
        assertNull(resolved.selectedMac)
        assertFalse(resolved.canConnect)

        var navigated = false
        val connected = controller.connectSelectedDevice { navigated = true }
        assertFalse(connected)
        assertFalse(navigated)
        assertFalse(repo.getCurrentState().onboardingCompleted)
    }

    @Test
    fun selectingDetectedDevice_persistsCorrectMacCompletesOnboardingAndRefreshesWidgets() = runBlocking {
        val store = FakeTelemetryStore(
            initial = PersistedBudsState(
                onboardingCompleted = false,
                targetMacAddress = NoiseBleDecoder.DEFAULT_MAC_ADDRESS
            )
        )
        val gateway = CoordinatorBackedDiscoveryGateway()
        val repo = BatteryRepository(store)
        val widgetRefreshCount = AtomicInteger(0)
        val controller = DeviceDiscoveryController(
            scanner = gateway,
            repository = repo,
            onRefreshWidgets = { widgetRefreshCount.incrementAndGet() }
        )

        controller.enterDiscovery(hasBlePermissions = true, isBluetoothEnabled = true)
        val detectedMac = "4A:19:7C:88:11:02"
        gateway.emitDevice(sampleDevice(name = "Noise Air Buds Pro 6", mac = detectedMac, rssi = -49))
        assertTrue(controller.selectDevice(detectedMac))

        var navigated = false
        val result = controller.connectSelectedDevice { navigated = true }

        assertTrue(result)
        assertTrue(navigated)
        assertEquals(1, widgetRefreshCount.get())
        assertEquals(0, gateway.activeScans.get()) // Discovery stopped before navigating

        val persisted = repo.getCurrentState()
        assertEquals(detectedMac, persisted.targetMacAddress)
        assertTrue(persisted.onboardingCompleted)
        assertEquals("Noise Air Buds Pro 6", persisted.deviceName)
    }

    @Test
    fun navigationHappensOnlyAfterPersistenceSucceedsAndBlocksDuplicateSubmits() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val store = FakeTelemetryStore(
            initial = PersistedBudsState(onboardingCompleted = false),
            onBeforeCommit = { gate.await() }
        )
        val gateway = CoordinatorBackedDiscoveryGateway()
        val repo = BatteryRepository(store)
        val controller = DeviceDiscoveryController(gateway, repo)

        controller.enterDiscovery(hasBlePermissions = true, isBluetoothEnabled = true)
        val detectedMac = "55:66:77:88:99:AA"
        gateway.emitDevice(sampleDevice(mac = detectedMac))
        assertTrue(controller.selectDevice(detectedMac))

        val navigationCount = AtomicInteger(0)
        val firstJob = async {
            controller.connectSelectedDevice { navigationCount.incrementAndGet() }
        }
        delay(20L)

        // While DataStore persistence is in-flight: must NOT have navigated yet & duplicate tap is blocked
        assertTrue(controller.isConnecting.value)
        assertFalse(store.committed.get())
        assertEquals(0, navigationCount.get())

        val duplicateResult = controller.connectSelectedDevice { navigationCount.incrementAndGet() }
        assertFalse(duplicateResult)
        assertEquals(0, navigationCount.get())

        // Release persistence gate -> commit completes first, THEN navigation fires once
        gate.complete(Unit)
        assertTrue(firstJob.await())
        assertTrue(store.committed.get())
        assertEquals(1, navigationCount.get())
        assertFalse(controller.isConnecting.value)

        // Verify persistence failure NEVER triggers navigation
        val failingStore = FakeTelemetryStore(failWrites = true)
        val failingController = DeviceDiscoveryController(gateway, BatteryRepository(failingStore))
        failingController.enterDiscovery(hasBlePermissions = true, isBluetoothEnabled = true)
        gateway.emitDevice(sampleDevice(mac = detectedMac))
        assertTrue(failingController.selectDevice(detectedMac))

        var failedNavigated = false
        val failedResult = failingController.connectSelectedDevice { failedNavigated = true }
        assertFalse(failedResult)
        assertFalse(failedNavigated)
        assertTrue(!failingController.connectError.value.isNullOrBlank())
    }

    @Test
    fun leavingDiscovery_stopsDiscoveryScannerWithoutDisruptingBackgroundMonitor() = runBlocking {
        val gateway = CoordinatorBackedDiscoveryGateway()
        val repo = BatteryRepository(FakeTelemetryStore())
        val controller = DeviceDiscoveryController(gateway, repo)

        controller.enterDiscovery(hasBlePermissions = true, isBluetoothEnabled = true)
        assertEquals(1, gateway.activeScans.get())
        gateway.emitDevice(sampleDevice(mac = "33:44:55:66:77:88"))
        assertTrue(controller.selectDevice("33:44:55:66:77:88"))

        // Exiting discovery stops the discovery scan session and clears transient selection
        controller.exitDiscovery()
        assertEquals(0, gateway.activeScans.get())
        assertNull(controller.selectedDiscoveryMac.value)
        assertEquals(BleScanState.Idle, gateway.scanState.value)

        // Starting a background monitor scan, then calling exitDiscovery(), must NOT stop background monitor
        var bgStopped = false
        gateway.coordinator.beginSession(
            caller = ScanCaller.FOREGROUND_SERVICE,
            mode = BleScanMode.TELEMETRY,
            replaceExisting = true
        ) {
            PlatformScanHandle { bgStopped = true }
        }
        controller.exitDiscovery()
        assertFalse(bgStopped)
    }

    @Test
    fun rescanAndRepeatedSync_neverCreateDuplicateScanningSessions() = runBlocking {
        val gateway = CoordinatorBackedDiscoveryGateway()
        val repo = BatteryRepository(FakeTelemetryStore())
        val controller = DeviceDiscoveryController(gateway, repo)

        controller.enterDiscovery(hasBlePermissions = true, isBluetoothEnabled = true)
        assertEquals(1, gateway.totalStarts.get())
        assertEquals(1, gateway.activeScans.get())

        // Repeated syncSystemConditions while already scanning is a safe no-op (no duplicate callbacks)
        controller.syncSystemConditions(hasBlePermissions = true, isBluetoothEnabled = true)
        controller.syncSystemConditions(hasBlePermissions = true, isBluetoothEnabled = true)
        assertEquals(1, gateway.totalStarts.get())
        assertEquals(1, gateway.activeScans.get())

        // Seed a device and select it, then trigger multiple manual rescans
        gateway.emitDevice(sampleDevice(mac = "12:34:56:78:9A:BC"))
        assertTrue(controller.selectDevice("12:34:56:78:9A:BC"))

        val rescans = (1..5).map {
            launch {
                controller.rescan(hasBlePermissions = true, isBluetoothEnabled = true)
            }
        }
        rescans.forEach { it.join() }

        // Coordinator guaranteed at most 1 active scan at any instant, stale devices & selection cleared
        assertEquals(1, gateway.maxConcurrentScans.get())
        assertEquals(1, gateway.activeScans.get())
        assertTrue(gateway.discoveredDevices.value.isEmpty())
        assertNull(controller.selectedDiscoveryMac.value)

        controller.exitDiscovery()
        assertEquals(0, gateway.activeScans.get())
    }

    @Test
    fun bluetoothDisabledPermissionDeniedAndScanErrorStates_areDistinctAndDisableConnect() {
        val gateway = CoordinatorBackedDiscoveryGateway()
        val repo = BatteryRepository(FakeTelemetryStore())
        val controller = DeviceDiscoveryController(gateway, repo)

        // 1. Permission missing (initial vs denied once)
        controller.enterDiscovery(hasBlePermissions = false, isBluetoothEnabled = true)
        assertEquals(0, gateway.activeScans.get())
        val permInitial = DiscoveryUiState.resolve(
            hasBlePermissions = false,
            isBluetoothEnabled = true,
            permissionDeniedOnce = false,
            scanState = BleScanState.PermissionMissing,
            discoveredDevices = emptyList(),
            selectedDiscoveryMac = null,
            isConnecting = false,
            connectErrorMessage = null
        )
        assertTrue(permInitial is DiscoveryUiState.PermissionDenied && !permInitial.deniedOnce)
        assertFalse(permInitial.canSubmitConnect)

        val permDenied = DiscoveryUiState.resolve(
            hasBlePermissions = false,
            isBluetoothEnabled = true,
            permissionDeniedOnce = true,
            scanState = BleScanState.PermissionMissing,
            discoveredDevices = emptyList(),
            selectedDiscoveryMac = null,
            isConnecting = false,
            connectErrorMessage = null
        )
        assertTrue(permDenied is DiscoveryUiState.PermissionDenied && permDenied.deniedOnce)
        assertFalse(permDenied.canSubmitConnect)

        // 2. Bluetooth disabled
        controller.enterDiscovery(hasBlePermissions = true, isBluetoothEnabled = false)
        assertEquals(0, gateway.activeScans.get())
        val btOff = DiscoveryUiState.resolve(
            hasBlePermissions = true,
            isBluetoothEnabled = false,
            permissionDeniedOnce = false,
            scanState = BleScanState.BluetoothDisabled,
            discoveredDevices = emptyList(),
            selectedDiscoveryMac = null,
            isConnecting = false,
            connectErrorMessage = null
        )
        assertEquals(DiscoveryUiState.BluetoothDisabled, btOff)
        assertFalse(btOff.canSubmitConnect)

        // 3. Scanner error when no devices detected
        gateway.emitScanError("BLE scanner registration failed (code 2)")
        val scanErr = DiscoveryUiState.resolve(
            hasBlePermissions = true,
            isBluetoothEnabled = true,
            permissionDeniedOnce = false,
            scanState = gateway.scanState.value,
            discoveredDevices = emptyList(),
            selectedDiscoveryMac = null,
            isConnecting = false,
            connectErrorMessage = null
        )
        assertTrue(scanErr is DiscoveryUiState.ScanError)
        assertEquals("BLE scanner registration failed (code 2)", (scanErr as DiscoveryUiState.ScanError).message)
        assertFalse(scanErr.canSubmitConnect)
    }

    @Test
    fun skipFindDevice_isDebugOnly_doesNotPersistFakeMacOrBatteryData_andBlocksReleaseBuilds() = runBlocking {
        val store = FakeTelemetryStore(
            initial = PersistedBudsState(
                onboardingCompleted = false,
                targetMacAddress = "",
                deviceName = ""
            )
        )
        val gateway = CoordinatorBackedDiscoveryGateway()
        val repo = BatteryRepository(store)
        val controller = DeviceDiscoveryController(gateway, repo)
        controller.enterDiscovery(hasBlePermissions = true, isBluetoothEnabled = true)
        assertEquals(1, gateway.activeScans.get())

        // 1. Release / non-debug build MUST reject skipDiscoveryForTesting
        var releaseNavigated = false
        val releaseSkipped = controller.skipDiscoveryForTesting(isDebugBuild = false) {
            releaseNavigated = true
        }
        assertFalse(releaseSkipped)
        assertFalse(releaseNavigated)
        assertFalse(controller.isDiscoverySkipped.value)
        assertEquals(1, gateway.activeScans.get())

        // 2. Debug build allows skip, stops discovery scan, navigates to Dashboard WITHOUT fake state
        var debugNavigated = false
        val debugSkipped = controller.skipDiscoveryForTesting(isDebugBuild = true) {
            debugNavigated = true
        }
        assertTrue(debugSkipped)
        assertTrue(debugNavigated)
        assertTrue(controller.isDiscoverySkipped.value)
        assertEquals(0, gateway.activeScans.get())
        assertFalse(store.committed.get())

        val persisted = repo.getCurrentState()
        assertFalse(persisted.onboardingCompleted)
        assertFalse(persisted.hasConfiguredDevice)
        assertEquals("", persisted.targetMacAddress)
        assertEquals("", persisted.deviceName)
        assertNull(persisted.leftPercent)
        assertNull(persisted.rightPercent)
        assertNull(persisted.casePercent)
        assertEquals(NoiseBleDecoder.ChargingState.UNKNOWN, persisted.leftChargingState)
        assertEquals(NoiseBleDecoder.ChargingState.UNKNOWN, persisted.rightChargingState)
        assertEquals(NoiseBleDecoder.ChargingState.UNKNOWN, persisted.caseChargingState)

        val skippedUi = NoiseBudsUiState(
            persisted = persisted,
            isDiscoverySkipped = controller.isDiscoverySkipped.value,
            hasBlePermissions = true,
            isBluetoothEnabled = true,
            nowMillis = 1_700_000_000_000L
        )
        assertFalse(skippedUi.hasConfiguredDevice)
        assertEquals(ReadingFreshness.UNAVAILABLE, skippedUi.overallFreshness)
        assertEquals(DashboardTelemetryStatus.UNAVAILABLE, skippedUi.dashboardStatus)

        // Skipping must NEVER trigger automatic Dashboard telemetry initialization as if paired
        assertFalse(
            NoiseBudsViewModel.shouldInitializeDashboardTelemetry(
                isDiscoverySkipped = true,
                persisted = persisted,
                hasBlePermissions = true,
                isBluetoothEnabled = true
            )
        )
    }

    @Test
    fun dashboardTelemetryInitializationAndStatusTransitions_workAfterRealOnboarding() = runBlocking {
        val store = FakeTelemetryStore(
            initial = PersistedBudsState(
                onboardingCompleted = false,
                targetMacAddress = "",
                deviceName = ""
            )
        )
        val gateway = CoordinatorBackedDiscoveryGateway()
        val repo = BatteryRepository(store)
        val controller = DeviceDiscoveryController(gateway, repo)

        controller.enterDiscovery(hasBlePermissions = true, isBluetoothEnabled = true)
        val realMac = "14:A3:2F:91:08:BC"
        gateway.emitDevice(sampleDevice(name = "Noise Air Buds Pro 6", mac = realMac))
        assertTrue(controller.selectDevice(realMac))
        assertTrue(controller.connectSelectedDevice { })

        val onboarded = repo.getCurrentState()
        assertTrue(onboarded.hasConfiguredDevice)
        assertTrue(
            NoiseBudsViewModel.shouldInitializeDashboardTelemetry(
                isDiscoverySkipped = controller.isDiscoverySkipped.value,
                persisted = onboarded,
                hasBlePermissions = true,
                isBluetoothEnabled = true
            )
        )
        // Missing permissions or disabled Bluetooth prevents scan initialization cleanly
        assertFalse(
            NoiseBudsViewModel.shouldInitializeDashboardTelemetry(
                isDiscoverySkipped = false,
                persisted = onboarded,
                hasBlePermissions = false,
                isBluetoothEnabled = true
            )
        )
        assertFalse(
            NoiseBudsViewModel.shouldInitializeDashboardTelemetry(
                isDiscoverySkipped = false,
                persisted = onboarded,
                hasBlePermissions = true,
                isBluetoothEnabled = false
            )
        )

        val t0 = 1_700_000_000_000L
        // 1. Waiting / scanning state before first packet arrives
        val searchingUi = NoiseBudsUiState(
            persisted = onboarded,
            scanState = BleScanState.Scanning(remainingSeconds = 15, mode = BleScanMode.TELEMETRY),
            hasBlePermissions = true,
            isBluetoothEnabled = true,
            nowMillis = t0
        )
        assertEquals(DashboardTelemetryStatus.SEARCHING, searchingUi.dashboardStatus)
        assertEquals(ReadingFreshness.UNAVAILABLE, searchingUi.overallFreshness)

        // 2. Real 0x4351 packet arrives -> LIVE
        val packet = NoiseBleDecoder.decodeServiceData(
            NoiseBleDecoder.hexStringToByteArray(NoiseBleDecoderTest.CAPTURED_CHARGING_SERVICE_HEX)
        )!!
        assertTrue(repo.saveDecodedPacket(packet, realMac, "Noise Air Buds Pro 6", -55, t0))
        val livePersisted = repo.getCurrentState()
        val liveUi = NoiseBudsUiState(
            persisted = livePersisted,
            scanState = BleScanState.Completed(true, "Fresh telemetry received", t0),
            hasBlePermissions = true,
            isBluetoothEnabled = true,
            nowMillis = t0 + 1_000L
        )
        assertEquals(DashboardTelemetryStatus.LIVE, liveUi.dashboardStatus)
        assertEquals(ReadingFreshness.LIVE, liveUi.overallFreshness)

        // 3. After 3-minute window expires -> STALE (never LIVE)
        val staleUi = liveUi.copy(nowMillis = t0 + BatteryRepository.FRESHNESS_WINDOW_MS + 1_000L)
        assertEquals(DashboardTelemetryStatus.STALE, staleUi.dashboardStatus)
        assertEquals(ReadingFreshness.STALE, staleUi.overallFreshness)

        // 4. Cleared cache when idle -> UNAVAILABLE
        repo.clearCachedTelemetry()
        val unavailableUi = NoiseBudsUiState(
            persisted = repo.getCurrentState(),
            scanState = BleScanState.Idle,
            hasBlePermissions = true,
            isBluetoothEnabled = true,
            nowMillis = t0 + 5_000L
        )
        assertEquals(DashboardTelemetryStatus.UNAVAILABLE, unavailableUi.dashboardStatus)
        assertEquals(ReadingFreshness.UNAVAILABLE, unavailableUi.overallFreshness)
    }

    @Test
    fun startingAndRecoveringStates_disableRescanAndBlockRapidRescanSpam() {
        val gateway = CoordinatorBackedDiscoveryGateway()
        val repo = BatteryRepository(FakeTelemetryStore())
        val controller = DeviceDiscoveryController(gateway, repo)

        // Simulate scanner STARTING / recovering
        gateway.emitScanState(
            BleScanState.Starting(
                mode = BleScanMode.DISCOVERY,
                isRecovering = true,
                attemptNumber = 2,
                message = "Recovering BLE scanner registration…"
            )
        )

        val startingUi = DiscoveryUiState.resolve(
            hasBlePermissions = true,
            isBluetoothEnabled = true,
            permissionDeniedOnce = false,
            scanState = gateway.scanState.value,
            discoveredDevices = emptyList(),
            selectedDiscoveryMac = null,
            isConnecting = false,
            connectErrorMessage = null
        )
        assertTrue(startingUi is DiscoveryUiState.Starting)
        startingUi as DiscoveryUiState.Starting
        assertTrue(startingUi.isRecovering)
        assertEquals(2, startingUi.attemptNumber)
        assertFalse(startingUi.canRescan)
        assertFalse(startingUi.canSubmitConnect)

        // Rapid Rescan calls while Starting MUST be ignored (zero extra starts)
        val startsBefore = gateway.totalStarts.get()
        controller.rescan(hasBlePermissions = true, isBluetoothEnabled = true)
        controller.rescan(hasBlePermissions = true, isBluetoothEnabled = true)
        assertEquals(startsBefore, gateway.totalStarts.get())

        // Unsupported BLE error (code 4) disables Retry/Rescan
        gateway.emitScanState(
            BleScanState.Error(
                message = "BLE scanning unsupported (code 4)",
                errorCode = 4,
                category = ScanFailureCategory.FEATURE_UNSUPPORTED,
                title = "BLE scanning unsupported (code 4)",
                canRetry = false
            )
        )
        val unsupportedUi = DiscoveryUiState.resolve(
            hasBlePermissions = true,
            isBluetoothEnabled = true,
            permissionDeniedOnce = false,
            scanState = gateway.scanState.value,
            discoveredDevices = emptyList(),
            selectedDiscoveryMac = null,
            isConnecting = false,
            connectErrorMessage = null
        ) as DiscoveryUiState.ScanError
        assertEquals(ScanFailureCategory.FEATURE_UNSUPPORTED, unsupportedUi.category)
        assertFalse(unsupportedUi.canRetry)
        assertFalse(unsupportedUi.canRescan)

        // Rate-limited (code 6) with active cooldown disables Rescan until cooldown expires
        gateway.emitScanState(
            BleScanState.Error(
                message = "Rate limited (code 6)",
                errorCode = 6,
                category = ScanFailureCategory.SCANNING_TOO_FREQUENTLY,
                title = "Scanning temporarily throttled (code 6)",
                canRetry = true,
                cooldownRemainingMs = 8_000L
            )
        )
        val rateLimitedUi = DiscoveryUiState.resolve(
            hasBlePermissions = true,
            isBluetoothEnabled = true,
            permissionDeniedOnce = false,
            scanState = gateway.scanState.value,
            discoveredDevices = emptyList(),
            selectedDiscoveryMac = null,
            isConnecting = false,
            connectErrorMessage = null
        ) as DiscoveryUiState.ScanError
        assertFalse(rateLimitedUi.canRescan)
    }
}
