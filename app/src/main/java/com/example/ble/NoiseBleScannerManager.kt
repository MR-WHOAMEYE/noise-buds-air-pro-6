package com.example.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.data.BatteryRepository
import com.example.widget.WidgetUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class DiscoveredNoiseDevice(
    val name: String,
    val macAddress: String,
    val rssi: Int,
    val lastSeenMillis: Long,
    val decodedPacket: NoiseBleDecoder.DecodedBatteryPacket?
)

sealed interface BleScanState {
    data object Idle : BleScanState
    data class Scanning(val remainingSeconds: Int) : BleScanState
    data object PermissionMissing : BleScanState
    data object BluetoothDisabled : BleScanState
    data class Error(val message: String) : BleScanState
}

/**
 * Passive BLE scanner for Noise Air Buds Pro 6.
 *
 * Filters on Service Data UUID 0x4351 (header prefix 01 01 00 06) and optionally the user's saved
 * MAC address so telemetry is captured with zero active GATT connection and minimal battery drain.
 */
class NoiseBleScannerManager private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val repository = BatteryRepository.getInstance(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _scanState = MutableStateFlow<BleScanState>(BleScanState.Idle)
    val scanState: StateFlow<BleScanState> = _scanState.asStateFlow()

    private val _discoveredDevices = MutableStateFlow<List<DiscoveredNoiseDevice>>(emptyList())
    val discoveredDevices: StateFlow<List<DiscoveredNoiseDevice>> = _discoveredDevices.asStateFlow()

    private var activeCallback: ScanCallback? = null
    private var activeScanner: BluetoothLeScanner? = null
    private var timeoutJob: Job? = null

    fun hasBleScanPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.BLUETOOTH_CONNECT
                ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun isBluetoothEnabled(): Boolean {
        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return manager?.adapter?.isEnabled == true
    }

    fun requiredRuntimePermissions(): Array<String> {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.POST_NOTIFICATIONS
            )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
            else -> arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        }
    }

    /**
     * Starts a bounded passive BLE scan burst. Automatically stops after [durationSeconds].
     */
    @SuppressLint("MissingPermission")
    fun startScanBurst(durationSeconds: Int? = null) {
        if (!hasBleScanPermissions()) {
            _scanState.value = BleScanState.PermissionMissing
            return
        }

        val bluetoothManager =
            appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter? = bluetoothManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            _scanState.value = BleScanState.BluetoothDisabled
            return
        }

        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            _scanState.value = BleScanState.Error("BLE scanner unavailable on this device.")
            return
        }

        stopScan()

        scope.launch {
            val prefs = repository.getCurrentState()
            val burstSeconds = (durationSeconds ?: prefs.scanDurationSeconds).coerceIn(5, 60)
            val savedMac = prefs.targetMacAddress.trim().uppercase()

            val filters = buildScanFilters(savedMac)
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setReportDelay(0L)
                .build()

            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    handleScanResult(result, savedMac)
                }

                override fun onBatchScanResults(results: MutableList<ScanResult>) {
                    results.forEach { handleScanResult(it, savedMac) }
                }

                override fun onScanFailed(errorCode: Int) {
                    Log.w(TAG, "BLE scan failed with code: $errorCode")
                    _scanState.value = BleScanState.Error("BLE scan failed (code $errorCode)")
                    stopScan(preserveError = true)
                }
            }

            activeScanner = scanner
            activeCallback = callback
            _scanState.value = BleScanState.Scanning(remainingSeconds = burstSeconds)

            try {
                scanner.startScan(filters, settings, callback)
            } catch (e: SecurityException) {
                Log.e(TAG, "Missing Bluetooth scan permission", e)
                _scanState.value = BleScanState.PermissionMissing
                return@launch
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start BLE scan", e)
                _scanState.value = BleScanState.Error(e.message ?: "Unable to start BLE scan")
                return@launch
            }

            timeoutJob = scope.launch {
                for (remaining in burstSeconds downTo 1) {
                    _scanState.value = BleScanState.Scanning(remainingSeconds = remaining)
                    delay(1000L)
                }
                stopScan()
            }
        }
    }

    /**
     * Suspends for a brief scan window (ideal for Glance Widget tap-to-refresh).
     */
    suspend fun runQuickScanBurst(durationSeconds: Int = 5) {
        if (!hasBleScanPermissions() || !isBluetoothEnabled()) return
        startScanBurst(durationSeconds = durationSeconds)
        delay(durationSeconds * 1000L)
        stopScan()
    }

    @SuppressLint("MissingPermission")
    fun stopScan(preserveError: Boolean = false) {
        timeoutJob?.cancel()
        timeoutJob = null
        val cb = activeCallback
        val scanner = activeScanner
        activeCallback = null
        activeScanner = null

        if (cb != null && scanner != null && hasBleScanPermissions() && isBluetoothEnabled()) {
            try {
                scanner.stopScan(cb)
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping BLE scan: ${e.message}")
            }
        }
        if (!preserveError && _scanState.value is BleScanState.Scanning) {
            _scanState.value = BleScanState.Idle
        }
    }

    private fun buildScanFilters(savedMac: String): List<ScanFilter> {
        val serviceParcelUuid = ParcelUuid.fromString(NoiseBleDecoder.SERVICE_UUID_STRING)
        val filters = mutableListOf<ScanFilter>()

        // Filter 1: Service Data UUID 0x4351 with 4-byte protocol header prefix 01 01 00 06
        filters.add(
            ScanFilter.Builder()
                .setServiceData(
                    serviceParcelUuid,
                    NoiseBleDecoder.HEADER_PREFIX,
                    NoiseBleDecoder.HEADER_MASK
                )
                .build()
        )

        // Filter 2: Saved target MAC address (supports MAC matching even before header check)
        if (NoiseBleDecoder.isValidMacAddress(savedMac)) {
            filters.add(
                ScanFilter.Builder()
                    .setDeviceAddress(savedMac)
                    .build()
            )
        }

        return filters
    }

    @SuppressLint("MissingPermission")
    private fun handleScanResult(result: ScanResult, savedMac: String) {
        val scanRecord = result.scanRecord ?: return
        val rawBytes = scanRecord.bytes
        val serviceParcelUuid = ParcelUuid.fromString(NoiseBleDecoder.SERVICE_UUID_STRING)
        val serviceData = scanRecord.getServiceData(serviceParcelUuid)

        val advName = scanRecord.deviceName
            ?: try {
                result.device?.name
            } catch (_: SecurityException) {
                null
            }
            ?: NoiseBleDecoder.DEFAULT_DEVICE_NAME

        val mac = result.device?.address?.uppercase().orEmpty()

        val decoded = when {
            serviceData != null -> NoiseBleDecoder.decodeServiceData(
                serviceData = serviceData,
                rawAdvertisementBytes = rawBytes,
                parsedDeviceName = advName
            )
            rawBytes != null -> NoiseBleDecoder.decodeRawAdvertisement(rawBytes)
            else -> null
        }

        val matchesSavedMac = savedMac.isNotBlank() && mac.equals(savedMac, ignoreCase = true)
        if (decoded == null && !matchesSavedMac) return

        val now = System.currentTimeMillis()
        val discovered = DiscoveredNoiseDevice(
            name = decoded?.parsedDeviceName?.takeIf { it.isNotBlank() } ?: advName,
            macAddress = mac.ifBlank { savedMac },
            rssi = result.rssi,
            lastSeenMillis = now,
            decodedPacket = decoded
        )

        val currentList = _discoveredDevices.value.toMutableList()
        val existingIdx = currentList.indexOfFirst { it.macAddress.equals(discovered.macAddress, ignoreCase = true) }
        if (existingIdx >= 0) {
            currentList[existingIdx] = discovered
        } else {
            currentList.add(0, discovered)
        }
        _discoveredDevices.value = currentList

        if (decoded != null) {
            scope.launch {
                repository.saveDecodedPacket(
                    packet = decoded,
                    macAddress = discovered.macAddress,
                    deviceName = discovered.name,
                    rssi = result.rssi,
                    timestampMillis = now
                )
                WidgetUpdater.refreshAll(appContext)
            }
        }
    }

    companion object {
        private const val TAG = "NoiseBleScannerManager"

        @Volatile
        private var instance: NoiseBleScannerManager? = null

        fun getInstance(context: Context): NoiseBleScannerManager =
            instance ?: synchronized(this) {
                instance ?: NoiseBleScannerManager(context.applicationContext).also { instance = it }
            }
    }
}
