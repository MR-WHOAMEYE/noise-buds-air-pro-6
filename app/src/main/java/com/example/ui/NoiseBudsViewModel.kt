package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ble.BatteryMonitorService
import com.example.ble.BleDiagnosticsSnapshot
import com.example.ble.BleDiagnosticsTracker
import com.example.ble.BlePipelineLogger
import com.example.ble.BleScanState
import com.example.ble.DiscoveredNoiseDevice
import com.example.ble.NoiseBleDecoder
import com.example.ble.NoiseBleScannerManager
import com.example.ble.ScanCaller
import com.example.data.BatteryRepository
import com.example.data.PersistedBudsState
import com.example.data.ReadingFreshness
import com.example.widget.WidgetUpdater
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class DashboardTelemetryStatus {
    PERMISSION_NEEDED,
    BLUETOOTH_OFF,
    SEARCHING,
    LIVE,
    STALE,
    UNAVAILABLE
}

data class NoiseBudsUiState(
    val persisted: PersistedBudsState = PersistedBudsState(),
    val scanState: BleScanState = BleScanState.Idle,
    val discoveredDevices: List<DiscoveredNoiseDevice> = emptyList(),
    val selectedDiscoveryMac: String? = null,
    val isConnectingDevice: Boolean = false,
    val connectErrorMessage: String? = null,
    val isDiscoverySkipped: Boolean = false,
    val diagnostics: BleDiagnosticsSnapshot = BleDiagnosticsSnapshot(),
    val hasBlePermissions: Boolean = false,
    val isBluetoothEnabled: Boolean = false,
    val nowMillis: Long = System.currentTimeMillis()
) {
    val isScanning: Boolean
        get() = scanState is BleScanState.Scanning

    val hasConfiguredDevice: Boolean
        get() = !isDiscoverySkipped && persisted.hasConfiguredDevice

    val overallFreshness: ReadingFreshness
        get() = persisted.overallFreshness(nowMillis = nowMillis, requireLiveSession = true)

    val leftFreshness: ReadingFreshness
        get() = persisted.leftFreshness(nowMillis = nowMillis, requireLiveSession = true)

    val rightFreshness: ReadingFreshness
        get() = persisted.rightFreshness(nowMillis = nowMillis, requireLiveSession = true)

    val caseFreshness: ReadingFreshness
        get() = persisted.caseFreshness(nowMillis = nowMillis, requireLiveSession = true)

    val dashboardStatus: DashboardTelemetryStatus
        get() = resolveDashboardStatus(
            hasBlePermissions = hasBlePermissions,
            isBluetoothEnabled = isBluetoothEnabled,
            isScanning = isScanning,
            overallFreshness = overallFreshness
        )

    val isRecentlySynced: Boolean
        get() = overallFreshness == ReadingFreshness.LIVE

    companion object {
        fun resolveDashboardStatus(
            hasBlePermissions: Boolean,
            isBluetoothEnabled: Boolean,
            isScanning: Boolean,
            overallFreshness: ReadingFreshness
        ): DashboardTelemetryStatus = when {
            !hasBlePermissions -> DashboardTelemetryStatus.PERMISSION_NEEDED
            !isBluetoothEnabled -> DashboardTelemetryStatus.BLUETOOTH_OFF
            isScanning && overallFreshness != ReadingFreshness.LIVE -> DashboardTelemetryStatus.SEARCHING
            overallFreshness == ReadingFreshness.LIVE -> DashboardTelemetryStatus.LIVE
            overallFreshness == ReadingFreshness.STALE -> DashboardTelemetryStatus.STALE
            else -> DashboardTelemetryStatus.UNAVAILABLE
        }
        /**
         * Resolves the wall-clock instant used to evaluate freshness during reactive emissions.
         * Ensures a live BLE packet committed between periodic clock ticks is never compared
         * against an older cached ticker timestamp (which would yield a negative age and a false
         * STALE status), while still advancing monotonically for 3-minute expiration checks.
         */
        internal fun resolveEvaluationTimeMillis(
            clockMillis: Long,
            currentWallTimeMillis: Long,
            liveSessionSyncedAt: Long
        ): Long {
            val sessionFloor = if (liveSessionSyncedAt > 0L) liveSessionSyncedAt else 0L
            return maxOf(clockMillis, currentWallTimeMillis, sessionFloor)
        }

        internal fun formatStage10UiSummary(
            persisted: PersistedBudsState,
            nowMillis: Long
        ): Pair<ReadingFreshness, String> {
            val overall = persisted.overallFreshness(nowMillis, requireLiveSession = true)
            val leftFreshness = persisted.leftFreshness(nowMillis, requireLiveSession = true)
            val rightFreshness = persisted.rightFreshness(nowMillis, requireLiveSession = true)
            val caseFreshness = persisted.caseFreshness(nowMillis, requireLiveSession = true)

            fun formatComponent(
                percent: Int?,
                chargingState: NoiseBleDecoder.ChargingState,
                freshness: ReadingFreshness
            ): String {
                val pct = percent?.let { "$it%" } ?: "--"
                val chargeTag = when (chargingState) {
                    NoiseBleDecoder.ChargingState.CHARGING -> "+"
                    NoiseBleDecoder.ChargingState.NOT_CHARGING -> ""
                    NoiseBleDecoder.ChargingState.UNKNOWN -> ""
                }
                return "$pct$chargeTag($freshness)"
            }

            val detail = "L=${formatComponent(persisted.leftPercent, persisted.leftChargingState, leftFreshness)}, " +
                "R=${formatComponent(persisted.rightPercent, persisted.rightChargingState, rightFreshness)}, " +
                "Case=${formatComponent(persisted.casePercent, persisted.caseChargingState, caseFreshness)} · " +
                "Overall=$overall"
            return overall to detail
        }
    }
}

class NoiseBudsViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val repository = BatteryRepository.getInstance(appContext)
    private val scannerManager = NoiseBleScannerManager.getInstance(appContext)
    private val diagnosticsTracker = BleDiagnosticsTracker.shared
    private val discoveryController = DeviceDiscoveryController(
        scanner = scannerManager,
        repository = repository,
        onRefreshWidgets = { WidgetUpdater.refreshAll(appContext) }
    )

    private val _hasBlePermissions = MutableStateFlow(scannerManager.hasBleScanPermissions())
    private val _isBluetoothEnabled = MutableStateFlow(scannerManager.isBluetoothEnabled())
    private val _clockMillis = MutableStateFlow(System.currentTimeMillis())

    @Volatile
    private var lastReportedUiSyncTs: Long = 0L

    private val systemStatusFlow = combine(
        _hasBlePermissions,
        _isBluetoothEnabled,
        _clockMillis
    ) { perms, btOn, now ->
        SystemFlags(perms, btOn, now)
    }

    private val discoverySelectionFlow = combine(
        scannerManager.discoveredDevices,
        discoveryController.selectedDiscoveryMac,
        discoveryController.isConnecting,
        discoveryController.connectError,
        discoveryController.isDiscoverySkipped
    ) { devices, selectedMac, isConnecting, connectError, isSkipped ->
        DiscoverySelectionSnapshot(
            devices = devices,
            selectedMac = selectedMac,
            isConnecting = isConnecting,
            connectError = connectError,
            isDiscoverySkipped = isSkipped
        )
    }

    val uiState: StateFlow<NoiseBudsUiState> = combine(
        repository.stateFlow,
        scannerManager.scanState,
        discoverySelectionFlow,
        diagnosticsTracker.snapshot,
        systemStatusFlow
    ) { persisted, scan, discoverySnap, diag, sys ->
        val evaluationNow = NoiseBudsUiState.resolveEvaluationTimeMillis(
            clockMillis = sys.nowMillis,
            currentWallTimeMillis = System.currentTimeMillis(),
            liveSessionSyncedAt = persisted.liveSessionSyncedAt
        )

        if (persisted.liveSessionSyncedAt > 0L && persisted.liveSessionSyncedAt != lastReportedUiSyncTs) {
            lastReportedUiSyncTs = persisted.liveSessionSyncedAt
            val (freshness, uiDetail) = NoiseBudsUiState.formatStage10UiSummary(
                persisted = persisted,
                nowMillis = evaluationNow
            )
            diagnosticsTracker.recordUiStateUpdated(uiDetail, evaluationNow)
            BlePipelineLogger.logUiUpdated(
                leftPercent = persisted.leftPercent,
                rightPercent = persisted.rightPercent,
                casePercent = persisted.casePercent,
                freshness = freshness.name,
                updatedAtMs = evaluationNow
            )
        }

        NoiseBudsUiState(
            persisted = persisted,
            scanState = scan,
            discoveredDevices = discoverySnap.devices,
            selectedDiscoveryMac = discoverySnap.selectedMac,
            isConnectingDevice = discoverySnap.isConnecting,
            connectErrorMessage = discoverySnap.connectError,
            isDiscoverySkipped = discoverySnap.isDiscoverySkipped,
            diagnostics = diag,
            hasBlePermissions = sys.hasPermissions,
            isBluetoothEnabled = sys.btEnabled,
            nowMillis = evaluationNow
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = NoiseBudsUiState(
            hasBlePermissions = scannerManager.hasBleScanPermissions(),
            isBluetoothEnabled = scannerManager.isBluetoothEnabled()
        )
    )

    init {
        // Tick clock every 30s so relative timestamps and Live->Stale transitions remain accurate
        viewModelScope.launch {
            while (isActive) {
                delay(30_000L)
                _clockMillis.value = System.currentTimeMillis()
                refreshSystemStatus()
            }
        }
    }

    fun requiredRuntimePermissions(): Array<String> = scannerManager.requiredRuntimePermissions()

    fun refreshSystemStatus() {
        _hasBlePermissions.value = scannerManager.hasBleScanPermissions()
        _isBluetoothEnabled.value = scannerManager.isBluetoothEnabled()
        _clockMillis.value = System.currentTimeMillis()
    }

    fun startScanBurst(
        durationSeconds: Int? = null,
        caller: ScanCaller = ScanCaller.DASHBOARD
    ) {
        refreshSystemStatus()
        scannerManager.startScanBurst(
            durationSeconds = durationSeconds,
            discoveryMode = false,
            caller = caller,
            replaceExisting = true
        )
    }

    fun enterDiscovery() {
        refreshSystemStatus()
        discoveryController.enterDiscovery(
            hasBlePermissions = _hasBlePermissions.value,
            isBluetoothEnabled = _isBluetoothEnabled.value
        )
    }

    fun syncDiscoveryConditions() {
        refreshSystemStatus()
        discoveryController.syncSystemConditions(
            hasBlePermissions = _hasBlePermissions.value,
            isBluetoothEnabled = _isBluetoothEnabled.value
        )
    }

    fun rescanDiscovery() {
        refreshSystemStatus()
        discoveryController.rescan(
            hasBlePermissions = _hasBlePermissions.value,
            isBluetoothEnabled = _isBluetoothEnabled.value
        )
    }

    fun exitDiscovery() {
        discoveryController.exitDiscovery()
    }

    fun selectDiscoveredDevice(macAddress: String): Boolean =
        discoveryController.selectDevice(macAddress)

    fun connectSelectedDevice(onPersistedNavigate: () -> Unit) {
        viewModelScope.launch {
            discoveryController.connectSelectedDevice(onPersistedNavigate)
        }
    }

    fun skipFindDeviceForTesting(
        isDebugBuild: Boolean,
        onNavigateToDashboard: () -> Unit
    ): Boolean = discoveryController.skipDiscoveryForTesting(
        isDebugBuild = isDebugBuild,
        onNavigateToDashboard = onNavigateToDashboard
    )

    /**
     * Starts passive 0x4351 telemetry monitoring when entering Dashboard after real device
     * onboarding or foreground resume, provided BLE permissions and Bluetooth are active.
     * Skips auto-monitoring if user bypassed discovery via debug-only Skip Find Device.
     */
    fun onDashboardEntered() {
        refreshSystemStatus()
        viewModelScope.launch {
            val persisted = repository.getCurrentState()
            val skipped = discoveryController.isDiscoverySkipped.value
            val shouldMonitor = shouldInitializeDashboardTelemetry(
                isDiscoverySkipped = skipped,
                persisted = persisted,
                hasBlePermissions = _hasBlePermissions.value,
                isBluetoothEnabled = _isBluetoothEnabled.value
            )
            if (shouldMonitor) {
                scannerManager.ensureTelemetryMonitoring(caller = ScanCaller.DASHBOARD)
            }
        }
    }

    fun onDashboardStopped() {
        scannerManager.stopScan(callerFilter = ScanCaller.DASHBOARD)
    }

    fun stopScan() {
        scannerManager.stopScan()
    }

    fun updateTargetMacAddress(mac: String): Boolean {
        val cleaned = mac.trim().uppercase()
        if (!NoiseBleDecoder.isValidMacAddress(cleaned)) return false
        viewModelScope.launch {
            repository.setTargetMacAddress(cleaned)
            WidgetUpdater.refreshAll(appContext)
        }
        return true
    }

    fun adoptDetectedMacAddress() {
        viewModelScope.launch {
            if (repository.adoptDetectedMacAsTarget()) {
                WidgetUpdater.refreshAll(appContext)
            }
        }
    }

    fun setSwapLeftRight(enabled: Boolean) {
        viewModelScope.launch {
            repository.setSwapLeftRight(enabled)
            WidgetUpdater.refreshAll(appContext)
        }
    }

    fun setBackgroundMonitoring(enabled: Boolean) {
        viewModelScope.launch {
            if (enabled && !scannerManager.hasBleScanPermissions()) {
                repository.setBackgroundMonitoringEnabled(false)
                return@launch
            }
            repository.setBackgroundMonitoringEnabled(enabled)
            if (enabled) {
                BatteryMonitorService.start(appContext)
            } else {
                BatteryMonitorService.stop(appContext)
            }
        }
    }

    fun setAutoScanEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repository.setAutoScanEnabled(enabled)
        }
    }

    fun setScanDurationSeconds(seconds: Int) {
        viewModelScope.launch {
            repository.setScanDurationSeconds(seconds)
        }
    }

    fun clearCachedTelemetry() {
        viewModelScope.launch {
            lastReportedUiSyncTs = 0L
            repository.clearCachedTelemetry()
            diagnosticsTracker.clear()
            WidgetUpdater.refreshAll(appContext)
        }
    }

    override fun onCleared() {
        scannerManager.stopUiScans()
        super.onCleared()
    }

    private data class SystemFlags(
        val hasPermissions: Boolean,
        val btEnabled: Boolean,
        val nowMillis: Long
    )

    private data class DiscoverySelectionSnapshot(
        val devices: List<DiscoveredNoiseDevice>,
        val selectedMac: String?,
        val isConnecting: Boolean,
        val connectError: String?,
        val isDiscoverySkipped: Boolean
    )

    companion object {
        internal fun shouldInitializeDashboardTelemetry(
            isDiscoverySkipped: Boolean,
            persisted: PersistedBudsState,
            hasBlePermissions: Boolean,
            isBluetoothEnabled: Boolean
        ): Boolean {
            if (isDiscoverySkipped) return false
            if (!persisted.hasConfiguredDevice) return false
            if (!hasBlePermissions || !isBluetoothEnabled) return false
            return persisted.autoScanEnabled || persisted.lastSyncedAt == 0L
        }
    }
}
