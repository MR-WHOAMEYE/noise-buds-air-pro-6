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

data class NoiseBudsUiState(
    val persisted: PersistedBudsState = PersistedBudsState(),
    val scanState: BleScanState = BleScanState.Idle,
    val discoveredDevices: List<DiscoveredNoiseDevice> = emptyList(),
    val diagnostics: BleDiagnosticsSnapshot = BleDiagnosticsSnapshot(),
    val hasBlePermissions: Boolean = false,
    val isBluetoothEnabled: Boolean = false,
    val nowMillis: Long = System.currentTimeMillis()
) {
    val isScanning: Boolean
        get() = scanState is BleScanState.Scanning

    val overallFreshness: ReadingFreshness
        get() = persisted.overallFreshness(nowMillis = nowMillis, requireLiveSession = true)

    val leftFreshness: ReadingFreshness
        get() = persisted.leftFreshness(nowMillis = nowMillis, requireLiveSession = true)

    val rightFreshness: ReadingFreshness
        get() = persisted.rightFreshness(nowMillis = nowMillis, requireLiveSession = true)

    val caseFreshness: ReadingFreshness
        get() = persisted.caseFreshness(nowMillis = nowMillis, requireLiveSession = true)

    val isRecentlySynced: Boolean
        get() = overallFreshness == ReadingFreshness.LIVE
}

class NoiseBudsViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val repository = BatteryRepository.getInstance(appContext)
    private val scannerManager = NoiseBleScannerManager.getInstance(appContext)
    private val diagnosticsTracker = BleDiagnosticsTracker.shared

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

    val uiState: StateFlow<NoiseBudsUiState> = combine(
        repository.stateFlow,
        scannerManager.scanState,
        scannerManager.discoveredDevices,
        diagnosticsTracker.snapshot,
        systemStatusFlow
    ) { persisted, scan, discovered, diag, sys ->
        if (persisted.liveSessionSyncedAt > 0L && persisted.liveSessionSyncedAt != lastReportedUiSyncTs) {
            lastReportedUiSyncTs = persisted.liveSessionSyncedAt
            val freshness = persisted.overallFreshness(sys.nowMillis, requireLiveSession = true)
            val uiDetail = "L=${persisted.leftPercent ?: "--"}%, " +
                "R=${persisted.rightPercent ?: "--"}%, " +
                "Case=${persisted.casePercent ?: "--"}% ($freshness)"
            diagnosticsTracker.recordUiStateUpdated(uiDetail, sys.nowMillis)
            BlePipelineLogger.logUiUpdated(
                leftPercent = persisted.leftPercent,
                rightPercent = persisted.rightPercent,
                casePercent = persisted.casePercent,
                freshness = freshness.name,
                updatedAtMs = sys.nowMillis
            )
        }

        NoiseBudsUiState(
            persisted = persisted,
            scanState = scan,
            discoveredDevices = discovered,
            diagnostics = diag,
            hasBlePermissions = sys.hasPermissions,
            isBluetoothEnabled = sys.btEnabled,
            nowMillis = sys.nowMillis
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

    fun startDiscoveryScan(durationSeconds: Int? = null) {
        refreshSystemStatus()
        scannerManager.startScanBurst(
            durationSeconds = durationSeconds,
            discoveryMode = true,
            caller = ScanCaller.DISCOVERY,
            replaceExisting = true
        )
    }

    fun stopScan() {
        scannerManager.stopScan()
    }

    fun completeOnboarding(selectedMac: String? = null) {
        viewModelScope.launch {
            if (!selectedMac.isNullOrBlank() && NoiseBleDecoder.isValidMacAddress(selectedMac)) {
                repository.setTargetMacAddress(selectedMac)
            }
            repository.setOnboardingCompleted(true)
            WidgetUpdater.refreshAll(appContext)
        }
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
}
