package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.ble.BatteryMonitorService
import com.example.ble.BleScanState
import com.example.ble.DiscoveredNoiseDevice
import com.example.ble.NoiseBleDecoder
import com.example.ble.NoiseBleScannerManager
import com.example.data.BatteryRepository
import com.example.data.PersistedBudsState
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
    val hasBlePermissions: Boolean = false,
    val isBluetoothEnabled: Boolean = false,
    val nowMillis: Long = System.currentTimeMillis(),
    val diagnosticSamplePacket: NoiseBleDecoder.DecodedBatteryPacket? = null
) {
    val isScanning: Boolean
        get() = scanState is BleScanState.Scanning

    val isRecentlySynced: Boolean
        get() = persisted.lastSyncedAt > 0L && (nowMillis - persisted.lastSyncedAt) < 5 * 60 * 1000L
}

class NoiseBudsViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val repository = BatteryRepository.getInstance(appContext)
    private val scannerManager = NoiseBleScannerManager.getInstance(appContext)

    private val _hasBlePermissions = MutableStateFlow(scannerManager.hasBleScanPermissions())
    private val _isBluetoothEnabled = MutableStateFlow(scannerManager.isBluetoothEnabled())
    private val _clockMillis = MutableStateFlow(System.currentTimeMillis())
    private val _diagnosticSamplePacket =
        MutableStateFlow<NoiseBleDecoder.DecodedBatteryPacket?>(null)

    private val systemStatusFlow = combine(
        _hasBlePermissions,
        _isBluetoothEnabled,
        _clockMillis,
        _diagnosticSamplePacket
    ) { perms, btOn, now, sample ->
        SystemFlags(perms, btOn, now, sample)
    }

    val uiState: StateFlow<NoiseBudsUiState> = combine(
        repository.stateFlow,
        scannerManager.scanState,
        scannerManager.discoveredDevices,
        systemStatusFlow
    ) { persisted, scan, discovered, sys ->
        NoiseBudsUiState(
            persisted = persisted,
            scanState = scan,
            discoveredDevices = discovered,
            hasBlePermissions = sys.hasPermissions,
            isBluetoothEnabled = sys.btEnabled,
            nowMillis = sys.nowMillis,
            diagnosticSamplePacket = sys.samplePacket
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
        // Tick clock every 30s so relative "Last updated X mins ago" labels remain live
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

    fun startScanBurst(durationSeconds: Int? = null) {
        refreshSystemStatus()
        scannerManager.startScanBurst(durationSeconds)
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
        }
    }

    fun updateTargetMacAddress(mac: String): Boolean {
        val cleaned = mac.trim().uppercase()
        if (!NoiseBleDecoder.isValidMacAddress(cleaned)) return false
        viewModelScope.launch {
            repository.setTargetMacAddress(cleaned)
        }
        return true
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
            repository.clearCachedTelemetry()
            _diagnosticSamplePacket.value = null
            WidgetUpdater.refreshAll(appContext)
        }
    }

    /**
     * Runs the real NoiseBleDecoder against the reference 0x4351 advertising frame purely inside
     * the BLE Inspector diagnostic panel without overwriting live cached device telemetry.
     */
    fun toggleDiagnosticSampleVerification() {
        if (_diagnosticSamplePacket.value != null) {
            _diagnosticSamplePacket.value = null
        } else {
            val rawBytes = NoiseBleDecoder.hexStringToByteArray(NoiseBleDecoder.SAMPLE_RAW_ADV_HEX)
            _diagnosticSamplePacket.value = NoiseBleDecoder.decodeRawAdvertisement(rawBytes)
        }
    }

    override fun onCleared() {
        scannerManager.stopScan()
        super.onCleared()
    }

    private data class SystemFlags(
        val hasPermissions: Boolean,
        val btEnabled: Boolean,
        val nowMillis: Long,
        val samplePacket: NoiseBleDecoder.DecodedBatteryPacket?
    )
}
