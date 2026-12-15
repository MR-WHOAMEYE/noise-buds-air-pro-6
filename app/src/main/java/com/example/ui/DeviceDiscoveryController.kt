package com.example.ui

import com.example.ble.BleScanMode
import com.example.ble.BleScanState
import com.example.ble.DiscoveredNoiseDevice
import com.example.ble.NoiseBleDecoder
import com.example.ble.ScanFailureCategory
import com.example.data.BatteryRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Scanner abstraction consumed by [DeviceDiscoveryController] so live BLE discovery lifecycle,
 * selection validation, and persistence-before-navigation can be deterministically verified in
 * pure-JVM unit tests without mocking Android framework classes.
 */
interface DiscoveryScannerGateway {
    val scanState: StateFlow<BleScanState>
    val discoveredDevices: StateFlow<List<DiscoveredNoiseDevice>>

    fun startDiscoverySession(clearPrevious: Boolean = false, forceRestart: Boolean = false)
    fun stopDiscoverySession()
    fun clearDiscoveredDevices()
}

/**
 * Explicit UI state machine for the Bluetooth Device Discovery screen.
 * Separates Starting/Recovering, Searching, DevicesFound, BluetoothDisabled, PermissionDenied,
 * and structured ScanError so Bluetooth-enabled status or startup transitions are never confused
 * with an actual detected device or an active scan.
 */
sealed interface DiscoveryUiState {
    data class PermissionDenied(val deniedOnce: Boolean) : DiscoveryUiState

    data object BluetoothDisabled : DiscoveryUiState

    data class Starting(
        val isRecovering: Boolean,
        val attemptNumber: Int,
        val statusMessage: String
    ) : DiscoveryUiState

    data class ScanError(
        val message: String,
        val title: String = "Unable to scan right now",
        val category: ScanFailureCategory = ScanFailureCategory.GENERIC,
        val errorCode: Int? = null,
        val diagnosticHint: String = "",
        val canRetry: Boolean = true,
        val cooldownRemainingMs: Long = 0L
    ) : DiscoveryUiState

    data class Searching(
        val isScanning: Boolean,
        val remainingSeconds: Int,
        val statusMessage: String
    ) : DiscoveryUiState

    data class DevicesFound(
        val devices: List<DiscoveredNoiseDevice>,
        val selectedMac: String?,
        val isScanning: Boolean,
        val isConnecting: Boolean,
        val canConnect: Boolean,
        override val isScannerBusy: Boolean = false,
        val scanErrorBanner: String? = null,
        val connectErrorMessage: String? = null
    ) : DiscoveryUiState

    val canSubmitConnect: Boolean
        get() = this is DevicesFound && canConnect

    val isScannerBusy: Boolean
        get() = this is Starting

    val canRescan: Boolean
        get() = when (this) {
            is PermissionDenied -> false
            BluetoothDisabled -> false
            is Starting -> false
            is ScanError -> canRetry && cooldownRemainingMs == 0L
            is Searching -> true
            is DevicesFound -> !isConnecting && !isScannerBusy
        }

    companion object {
        fun resolve(
            hasBlePermissions: Boolean,
            isBluetoothEnabled: Boolean,
            permissionDeniedOnce: Boolean,
            scanState: BleScanState,
            discoveredDevices: List<DiscoveredNoiseDevice>,
            selectedDiscoveryMac: String?,
            isConnecting: Boolean,
            connectErrorMessage: String?
        ): DiscoveryUiState {
            if (!hasBlePermissions) {
                return PermissionDenied(deniedOnce = permissionDeniedOnce)
            }
            if (!isBluetoothEnabled) {
                return BluetoothDisabled
            }

            val isDiscoveryScanning = scanState is BleScanState.Scanning &&
                scanState.mode == BleScanMode.DISCOVERY
            val isTransitioning = scanState is BleScanState.Starting ||
                scanState is BleScanState.Stopping
            val scanError = scanState as? BleScanState.Error

            if (discoveredDevices.isNotEmpty()) {
                val normalizedSelected = selectedDiscoveryMac?.trim()?.uppercase()
                val validatedSelected = normalizedSelected?.takeIf { mac ->
                    NoiseBleDecoder.isValidMacAddress(mac) &&
                        discoveredDevices.any { it.macAddress.equals(mac, ignoreCase = true) }
                }
                return DevicesFound(
                    devices = discoveredDevices,
                    selectedMac = validatedSelected,
                    isScanning = isDiscoveryScanning,
                    isConnecting = isConnecting,
                    canConnect = validatedSelected != null && !isConnecting,
                    isScannerBusy = isTransitioning,
                    scanErrorBanner = scanError?.message,
                    connectErrorMessage = connectErrorMessage
                )
            }

            if (scanState is BleScanState.Starting) {
                return Starting(
                    isRecovering = scanState.isRecovering,
                    attemptNumber = scanState.attemptNumber,
                    statusMessage = scanState.message
                )
            }

            if (scanState is BleScanState.Stopping) {
                return Starting(
                    isRecovering = false,
                    attemptNumber = 0,
                    statusMessage = "Stopping previous scanner…"
                )
            }

            if (scanError != null) {
                return ScanError(
                    message = scanError.message,
                    title = scanError.title,
                    category = scanError.category,
                    errorCode = scanError.errorCode,
                    diagnosticHint = scanError.diagnosticHint,
                    canRetry = scanError.canRetry,
                    cooldownRemainingMs = scanError.cooldownRemainingMs
                )
            }

            val remaining = (scanState as? BleScanState.Scanning)
                ?.takeIf { it.mode == BleScanMode.DISCOVERY }
                ?.remainingSeconds
                ?: 0

            val statusMessage = if (isDiscoveryScanning) {
                "Searching for nearby devices…"
            } else {
                "Waiting for nearby 0x4351 advertisements…"
            }

            return Searching(
                isScanning = isDiscoveryScanning,
                remainingSeconds = remaining,
                statusMessage = statusMessage
            )
        }
    }
}

/**
 * Coordinates real-time discovery lifecycle, strict live-device selection validation (blocking stale
 * persisted MACs), duplicate-submit protection, and persistence-before-navigation.
 */
class DeviceDiscoveryController(
    private val scanner: DiscoveryScannerGateway,
    private val repository: BatteryRepository,
    private val onRefreshWidgets: suspend () -> Unit = {}
) {
    private val connectMutex = Mutex()

    private val _selectedDiscoveryMac = MutableStateFlow<String?>(null)
    val selectedDiscoveryMac: StateFlow<String?> = _selectedDiscoveryMac.asStateFlow()

    private val _isConnecting = MutableStateFlow(false)
    val isConnecting: StateFlow<Boolean> = _isConnecting.asStateFlow()

    private val _connectError = MutableStateFlow<String?>(null)
    val connectError: StateFlow<String?> = _connectError.asStateFlow()

    private val _isDiscoverySkipped = MutableStateFlow(false)
    val isDiscoverySkipped: StateFlow<Boolean> = _isDiscoverySkipped.asStateFlow()

    /**
     * Called when the Discovery screen enters composition. Clears stale results and begins a live
     * discovery session if Bluetooth permissions and adapter are available.
     */
    fun enterDiscovery(hasBlePermissions: Boolean, isBluetoothEnabled: Boolean) {
        _isDiscoverySkipped.value = false
        _selectedDiscoveryMac.value = null
        _connectError.value = null
        scanner.clearDiscoveredDevices()
        if (hasBlePermissions && isBluetoothEnabled) {
            scanner.startDiscoverySession(clearPrevious = false, forceRestart = false)
        } else {
            scanner.stopDiscoverySession()
        }
    }

    /**
     * Keeps discovery scanning aligned with runtime permission/Bluetooth changes while the screen
     * remains open. Calling this while discovery is already running is a safe no-op.
     */
    fun syncSystemConditions(hasBlePermissions: Boolean, isBluetoothEnabled: Boolean) {
        if (hasBlePermissions && isBluetoothEnabled) {
            scanner.startDiscoverySession(clearPrevious = false, forceRestart = false)
        } else {
            scanner.stopDiscoverySession()
            _selectedDiscoveryMac.value = null
        }
    }

    /**
     * Explicitly clears current results and restarts a single serialized discovery session.
     * Prevents rapid Rescan spam while the scanner is already starting, stopping, or recovering.
     */
    fun rescan(hasBlePermissions: Boolean, isBluetoothEnabled: Boolean) {
        val currentState = scanner.scanState.value
        if (currentState is BleScanState.Starting || currentState is BleScanState.Stopping) {
            return
        }
        if (currentState is BleScanState.Error && !currentState.canRetry) {
            return
        }
        _selectedDiscoveryMac.value = null
        _connectError.value = null
        if (hasBlePermissions && isBluetoothEnabled) {
            scanner.startDiscoverySession(clearPrevious = true, forceRestart = true)
        } else {
            scanner.stopDiscoverySession()
        }
    }

    /**
     * Stops discovery scanning and clears transient selection state when leaving Discovery or
     * when the host lifecycle stops.
     */
    fun exitDiscovery() {
        scanner.stopDiscoverySession()
        _selectedDiscoveryMac.value = null
        _connectError.value = null
    }

    /**
     * Selects a device ONLY if [macAddress] is a valid MAC belonging to a currently discovered
     * compatible device. A stale persisted MAC cannot be selected.
     */
    fun selectDevice(macAddress: String): Boolean {
        val normalized = macAddress.trim().uppercase()
        if (!NoiseBleDecoder.isValidMacAddress(normalized)) {
            return false
        }
        val existsInLiveDiscovery = scanner.discoveredDevices.value.any {
            it.macAddress.equals(normalized, ignoreCase = true)
        }
        if (!existsInLiveDiscovery) {
            return false
        }
        _selectedDiscoveryMac.value = normalized
        _connectError.value = null
        return true
    }

    /**
     * Validates the selected discovered device, stops scanning, persists the MAC address and
     * onboarding completion atomically, refreshes widgets, and invokes [onPersistedNavigate]
     * strictly AFTER persistence succeeds.
     */
    suspend fun connectSelectedDevice(onPersistedNavigate: () -> Unit): Boolean {
        if (!connectMutex.tryLock()) {
            return false
        }
        try {
            val selectedMac = _selectedDiscoveryMac.value?.trim()?.uppercase()
            if (selectedMac == null || !NoiseBleDecoder.isValidMacAddress(selectedMac)) {
                _connectError.value = "Select a detected Bluetooth device first."
                return false
            }

            val discoveredDevice = scanner.discoveredDevices.value.firstOrNull {
                it.macAddress.equals(selectedMac, ignoreCase = true)
            }
            if (discoveredDevice == null) {
                _selectedDiscoveryMac.value = null
                _connectError.value = "Selected device is not in the live scan results. Please rescan."
                return false
            }

            _isConnecting.value = true
            _connectError.value = null
            scanner.stopDiscoverySession()

            val persisted = try {
                repository.completeOnboardingWithDevice(
                    macAddress = discoveredDevice.macAddress,
                    deviceName = discoveredDevice.name.takeUnless {
                        it.startsWith("Bluetooth Device", ignoreCase = true)
                    }
                )
            } catch (t: Throwable) {
                _connectError.value = t.message ?: "Failed to save device configuration."
                false
            }

            if (!persisted) {
                if (_connectError.value.isNullOrBlank()) {
                    _connectError.value = "Failed to save selected device. Please try again."
                }
                return false
            }

            runCatching { onRefreshWidgets() }
            _isDiscoverySkipped.value = false
            _selectedDiscoveryMac.value = null
            onPersistedNavigate()
            return true
        } finally {
            _isConnecting.value = false
            connectMutex.unlock()
        }
    }

    /**
     * Temporary debug-only bypass allowing emulator UI verification to enter the dashboard
     * directly without fake MAC persistence, fake connection state, or fake battery data.
     * Always rejected when [isDebugBuild] is false.
     */
    fun skipDiscoveryForTesting(
        isDebugBuild: Boolean,
        onNavigateToDashboard: () -> Unit
    ): Boolean {
        if (!isDebugBuild) {
            return false
        }
        scanner.stopDiscoverySession()
        _selectedDiscoveryMac.value = null
        _connectError.value = null
        _isDiscoverySkipped.value = true
        onNavigateToDashboard()
        return true
    }
}
