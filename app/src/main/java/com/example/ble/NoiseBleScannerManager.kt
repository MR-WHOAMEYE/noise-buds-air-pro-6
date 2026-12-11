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
import androidx.core.content.ContextCompat
import com.example.ble.NoiseBleDecoder.toHexString
import com.example.data.BatteryRepository
import com.example.data.RefreshOutcomeStatus
import com.example.widget.WidgetUpdater
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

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
    data class Completed(
        val freshDataReceived: Boolean,
        val message: String,
        val completedAtMillis: Long
    ) : BleScanState
    data object PermissionMissing : BleScanState
    data object BluetoothDisabled : BleScanState
    data class Error(val message: String) : BleScanState
}

sealed interface ScanBurstOutcome {
    data class FreshDataReceived(val receivedAtMillis: Long, val macAddress: String) : ScanBurstOutcome
    data class NoAdvertisementFound(val targetMac: String) : ScanBurstOutcome
    data object PermissionMissing : ScanBurstOutcome
    data object BluetoothDisabled : ScanBurstOutcome
    data class Error(val message: String) : ScanBurstOutcome
}

/**
 * Passive BLE scanner for Noise Air Buds Pro 6.
 *
 * Strictly persists telemetry ONLY when a valid 0x4351 Service Data advertisement is decoded
 * from the configured earbuds MAC address. Avoids brittle hardware ServiceData mask filtering
 * on Android/Vivo OEM controllers by filtering on MAC address in telemetry mode and validating
 * Service UUID 0x4351 + header + TLV strictly in software.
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
    private val freshPacketReceivedInBurst = AtomicBoolean(false)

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
     * Starts a bounded passive BLE scan burst. Automatically stops after [durationSeconds] and
     * explicitly reports whether a fresh valid 0x4351 packet was received from the configured MAC.
     */
    @SuppressLint("MissingPermission")
    fun startScanBurst(
        durationSeconds: Int? = null,
        discoveryMode: Boolean = false
    ) {
        if (!hasBleScanPermissions()) {
            _scanState.value = BleScanState.PermissionMissing
            scope.launch {
                repository.recordRefreshOutcome(
                    status = RefreshOutcomeStatus.PERMISSION_MISSING,
                    message = "Bluetooth scan permission required"
                )
                WidgetUpdater.refreshAll(appContext)
            }
            return
        }

        val bluetoothManager =
            appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter? = bluetoothManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            _scanState.value = BleScanState.BluetoothDisabled
            scope.launch {
                repository.recordRefreshOutcome(
                    status = RefreshOutcomeStatus.BLUETOOTH_OFF,
                    message = "Bluetooth is turned off"
                )
                WidgetUpdater.refreshAll(appContext)
            }
            return
        }

        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            val msg = "BLE scanner unavailable on this device."
            _scanState.value = BleScanState.Error(msg)
            scope.launch {
                repository.recordRefreshOutcome(RefreshOutcomeStatus.ERROR, msg)
                WidgetUpdater.refreshAll(appContext)
            }
            return
        }

        stopScan(preserveFinalState = false)

        scope.launch {
            val prefs = repository.getCurrentState()
            val burstSeconds = (durationSeconds ?: prefs.scanDurationSeconds).coerceIn(5, 60)
            val savedMac = prefs.targetMacAddress.trim().uppercase()

            freshPacketReceivedInBurst.set(false)
            repository.recordRefreshOutcome(
                status = RefreshOutcomeStatus.SCANNING,
                message = "Scanning for 0x4351 from $savedMac"
            )
            WidgetUpdater.refreshAll(appContext)

            val filters = buildScanFilters(savedMac = savedMac, discoveryMode = discoveryMode)
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setReportDelay(0L)
                .build()

            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    handleScanResult(
                        result = result,
                        savedMac = savedMac,
                        discoveryMode = discoveryMode,
                        onFreshPacketPersisted = null
                    )
                }

                override fun onBatchScanResults(results: MutableList<ScanResult>) {
                    results.forEach {
                        handleScanResult(
                            result = it,
                            savedMac = savedMac,
                            discoveryMode = discoveryMode,
                            onFreshPacketPersisted = null
                        )
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                    val msg = "BLE scan failed (code $errorCode)"
                    BlePipelineLogger.warn(msg)
                    _scanState.value = BleScanState.Error(msg)
                    stopScan(preserveFinalState = true)
                    scope.launch {
                        repository.recordRefreshOutcome(RefreshOutcomeStatus.ERROR, msg)
                        WidgetUpdater.refreshAll(appContext)
                    }
                }
            }

            activeScanner = scanner
            activeCallback = callback
            _scanState.value = BleScanState.Scanning(remainingSeconds = burstSeconds)
            BlePipelineLogger.info(
                "scan_start mode=${if (discoveryMode) "DISCOVERY" else "TELEMETRY"} targetMac=$savedMac durationSec=$burstSeconds filters=${filters.size}"
            )

            try {
                scanner.startScan(filters, settings, callback)
            } catch (e: SecurityException) {
                BlePipelineLogger.warn("scan_start_failed reason=\"Missing Bluetooth scan permission\"")
                _scanState.value = BleScanState.PermissionMissing
                repository.recordRefreshOutcome(
                    RefreshOutcomeStatus.PERMISSION_MISSING,
                    "Bluetooth scan permission required"
                )
                WidgetUpdater.refreshAll(appContext)
                return@launch
            } catch (e: Exception) {
                val msg = e.message ?: "Unable to start BLE scan"
                BlePipelineLogger.warn("scan_start_failed reason=\"$msg\"")
                _scanState.value = BleScanState.Error(msg)
                repository.recordRefreshOutcome(RefreshOutcomeStatus.ERROR, msg)
                WidgetUpdater.refreshAll(appContext)
                return@launch
            }

            timeoutJob = scope.launch {
                for (remaining in burstSeconds downTo 1) {
                    _scanState.value = BleScanState.Scanning(remainingSeconds = remaining)
                    delay(1000L)
                }
                val gotFresh = freshPacketReceivedInBurst.get()
                val completedAt = System.currentTimeMillis()
                val summary = if (gotFresh) {
                    "Fresh telemetry received from $savedMac"
                } else {
                    "No valid 0x4351 packet received from $savedMac"
                }
                BlePipelineLogger.info("scan_complete freshDataReceived=$gotFresh targetMac=$savedMac")
                _scanState.value = BleScanState.Completed(
                    freshDataReceived = gotFresh,
                    message = summary,
                    completedAtMillis = completedAt
                )
                stopScan(preserveFinalState = true)
                repository.recordRefreshOutcome(
                    status = if (gotFresh) RefreshOutcomeStatus.FRESH_DATA_RECEIVED else RefreshOutcomeStatus.NO_FRESH_DATA,
                    message = summary,
                    timestampMillis = completedAt
                )
                WidgetUpdater.refreshAll(appContext)
            }
        }
    }

    /**
     * Suspends for a real passive BLE scan burst (ideal for Glance Widget tap-to-refresh).
     * Completes early as soon as a valid 0x4351 packet from the configured MAC is persisted,
     * or returns [ScanBurstOutcome.NoAdvertisementFound] after [durationSeconds].
     */
    @SuppressLint("MissingPermission")
    suspend fun runQuickScanBurst(durationSeconds: Int = 6): ScanBurstOutcome {
        if (!hasBleScanPermissions()) {
            _scanState.value = BleScanState.PermissionMissing
            repository.recordRefreshOutcome(
                RefreshOutcomeStatus.PERMISSION_MISSING,
                "Bluetooth permission required"
            )
            WidgetUpdater.refreshAll(appContext)
            return ScanBurstOutcome.PermissionMissing
        }

        val bluetoothManager =
            appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter? = bluetoothManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            _scanState.value = BleScanState.BluetoothDisabled
            repository.recordRefreshOutcome(
                RefreshOutcomeStatus.BLUETOOTH_OFF,
                "Bluetooth is turned off"
            )
            WidgetUpdater.refreshAll(appContext)
            return ScanBurstOutcome.BluetoothDisabled
        }

        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            val msg = "BLE scanner unavailable"
            _scanState.value = BleScanState.Error(msg)
            repository.recordRefreshOutcome(RefreshOutcomeStatus.ERROR, msg)
            WidgetUpdater.refreshAll(appContext)
            return ScanBurstOutcome.Error(msg)
        }

        stopScan(preserveFinalState = false)

        val prefs = repository.getCurrentState()
        val savedMac = prefs.targetMacAddress.trim().uppercase()
        val burstSeconds = durationSeconds.coerceIn(3, 15)
        val freshDeferred = CompletableDeferred<Long>()
        freshPacketReceivedInBurst.set(false)

        repository.recordRefreshOutcome(
            status = RefreshOutcomeStatus.SCANNING,
            message = "Scanning for $savedMac"
        )
        WidgetUpdater.refreshAll(appContext)

        val filters = buildScanFilters(savedMac = savedMac, discoveryMode = false)
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setReportDelay(0L)
            .build()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handleScanResult(
                    result = result,
                    savedMac = savedMac,
                    discoveryMode = false,
                    onFreshPacketPersisted = { persistedAt ->
                        if (!freshDeferred.isCompleted) {
                            freshDeferred.complete(persistedAt)
                        }
                    }
                )
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach {
                    handleScanResult(
                        result = it,
                        savedMac = savedMac,
                        discoveryMode = false,
                        onFreshPacketPersisted = { persistedAt ->
                            if (!freshDeferred.isCompleted) {
                                freshDeferred.complete(persistedAt)
                            }
                        }
                    )
                }
            }

            override fun onScanFailed(errorCode: Int) {
                BlePipelineLogger.warn("widget_quick_scan_failed code=$errorCode")
                freshDeferred.cancel()
            }
        }

        activeScanner = scanner
        activeCallback = callback
        _scanState.value = BleScanState.Scanning(remainingSeconds = burstSeconds)
        BlePipelineLogger.info("widget_scan_start targetMac=$savedMac durationSec=$burstSeconds")

        try {
            scanner.startScan(filters, settings, callback)
        } catch (e: Exception) {
            val msg = e.message ?: "Unable to start BLE scan"
            BlePipelineLogger.warn("widget_scan_start_failed reason=\"$msg\"")
            _scanState.value = BleScanState.Error(msg)
            repository.recordRefreshOutcome(RefreshOutcomeStatus.ERROR, msg)
            WidgetUpdater.refreshAll(appContext)
            return ScanBurstOutcome.Error(msg)
        }

        val receivedAt = try {
            withTimeoutOrNull(burstSeconds * 1000L) {
                freshDeferred.await()
            }
        } catch (_: Exception) {
            null
        } finally {
            stopScan(preserveFinalState = true)
        }

        val now = System.currentTimeMillis()
        return if (receivedAt != null) {
            val msg = "Fresh telemetry received from $savedMac"
            _scanState.value = BleScanState.Completed(
                freshDataReceived = true,
                message = msg,
                completedAtMillis = receivedAt
            )
            repository.recordRefreshOutcome(
                status = RefreshOutcomeStatus.FRESH_DATA_RECEIVED,
                message = msg,
                timestampMillis = receivedAt
            )
            WidgetUpdater.refreshAll(appContext)
            BlePipelineLogger.info("widget_scan_complete freshDataReceived=true targetMac=$savedMac repoUpdatedAt=$receivedAt")
            ScanBurstOutcome.FreshDataReceived(receivedAt, savedMac)
        } else {
            val msg = "No valid 0x4351 packet received from $savedMac"
            _scanState.value = BleScanState.Completed(
                freshDataReceived = false,
                message = msg,
                completedAtMillis = now
            )
            repository.recordRefreshOutcome(
                status = RefreshOutcomeStatus.NO_FRESH_DATA,
                message = msg,
                timestampMillis = now
            )
            WidgetUpdater.refreshAll(appContext)
            BlePipelineLogger.info("widget_scan_complete freshDataReceived=false targetMac=$savedMac")
            ScanBurstOutcome.NoAdvertisementFound(savedMac)
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScan(preserveFinalState: Boolean = false) {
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
                BlePipelineLogger.warn("Error stopping BLE scan: ${e.message}")
            }
        }
        if (!preserveFinalState && _scanState.value is BleScanState.Scanning) {
            _scanState.value = BleScanState.Idle
        }
    }

    /**
     * Builds reliable hardware scan filters:
     * - Telemetry mode: filters specifically by the configured earbuds MAC address to prevent
     *   other nearby devices from polluting telemetry and avoid OEM BLE controller bugs where
     *   masked setServiceData filters silently drop 0x4351 frames.
     * - Discovery mode: filters on 0x4351 Service Data UUID (unmasked) and optionally the saved MAC
     *   so nearby Noise Air Buds Pro 6 appear in the discovery list.
     */
    private fun buildScanFilters(savedMac: String, discoveryMode: Boolean): List<ScanFilter> {
        val serviceParcelUuid = ParcelUuid.fromString(NoiseBleDecoder.SERVICE_UUID_STRING)
        val filters = mutableListOf<ScanFilter>()

        if (!discoveryMode && NoiseBleDecoder.isValidMacAddress(savedMac)) {
            filters.add(
                ScanFilter.Builder()
                    .setDeviceAddress(savedMac)
                    .build()
            )
            return filters
        }

        filters.add(
            ScanFilter.Builder()
                .setServiceData(serviceParcelUuid, ByteArray(0))
                .build()
        )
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
    private fun handleScanResult(
        result: ScanResult,
        savedMac: String,
        discoveryMode: Boolean,
        onFreshPacketPersisted: ((Long) -> Unit)?
    ) {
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
        val matchesConfiguredMac =
            NoiseBleDecoder.isValidMacAddress(savedMac) && mac.equals(savedMac, ignoreCase = true)

        val now = System.currentTimeMillis()

        val decodeResult = when {
            serviceData != null -> NoiseBleDecoder.decodeServiceDataWithResult(
                serviceData = serviceData,
                rawAdvertisementBytes = rawBytes,
                parsedDeviceName = advName
            )
            rawBytes != null -> NoiseBleDecoder.decodeRawAdvertisementWithResult(rawBytes)
            else -> NoiseBleDecoder.DecodeResult.Rejected(reason = "ScanRecord contained no bytes")
        }

        val acceptedPacket = (decodeResult as? NoiseBleDecoder.DecodeResult.Accepted)?.packet
        val servicePayloadHex = when (decodeResult) {
            is NoiseBleDecoder.DecodeResult.Accepted -> decodeResult.packet.servicePayloadHex
            is NoiseBleDecoder.DecodeResult.Rejected -> decodeResult.servicePayloadHex
                .ifBlank { serviceData?.toHexString().orEmpty() }
        }

        // Ignore unrelated BLE devices unless in discovery mode with a valid 0x4351 payload or matching MAC
        if (!matchesConfiguredMac && acceptedPacket == null) return

        // Update discovery candidate list (never writes to BatteryRepository by itself)
        if (discoveryMode || matchesConfiguredMac) {
            val discovered = DiscoveredNoiseDevice(
                name = acceptedPacket?.parsedDeviceName?.takeIf { it.isNotBlank() } ?: advName,
                macAddress = mac,
                rssi = result.rssi,
                lastSeenMillis = now,
                decodedPacket = acceptedPacket
            )
            if (discovered.macAddress.isNotBlank()) {
                val currentList = _discoveredDevices.value.toMutableList()
                val existingIdx = currentList.indexOfFirst {
                    it.macAddress.equals(discovered.macAddress, ignoreCase = true)
                }
                if (existingIdx >= 0) {
                    currentList[existingIdx] = discovered
                } else {
                    currentList.add(0, discovered)
                }
                _discoveredDevices.value = currentList
            }
        }

        if (acceptedPacket == null) {
            val reason = (decodeResult as NoiseBleDecoder.DecodeResult.Rejected).reason
            BlePipelineLogger.logAdvertisement(
                macAddress = mac,
                advertisementTimestampMs = now,
                serviceUuid = NoiseBleDecoder.SERVICE_UUID_SHORT_HEX,
                rawServiceDataHex = servicePayloadHex,
                accepted = false,
                reason = reason,
                leftSummary = "--",
                rightSummary = "--",
                caseSummary = "--",
                repositoryUpdatedAtMs = null
            )
            return
        }

        if (!matchesConfiguredMac) {
            BlePipelineLogger.logAdvertisement(
                macAddress = mac,
                advertisementTimestampMs = now,
                serviceUuid = NoiseBleDecoder.SERVICE_UUID_SHORT_HEX,
                rawServiceDataHex = acceptedPacket.servicePayloadHex,
                accepted = false,
                reason = "Ignored valid 0x4351 packet from unconfigured MAC (configured=$savedMac)",
                leftSummary = acceptedPacket.left?.toLogSummary() ?: "--",
                rightSummary = acceptedPacket.right?.toLogSummary() ?: "--",
                caseSummary = acceptedPacket.chargingCase?.toLogSummary() ?: "--",
                repositoryUpdatedAtMs = null
            )
            return
        }

        scope.launch {
            val saved = repository.saveDecodedPacket(
                packet = acceptedPacket,
                macAddress = mac,
                deviceName = acceptedPacket.parsedDeviceName?.takeIf { it.isNotBlank() } ?: advName,
                rssi = result.rssi,
                timestampMillis = now
            )

            BlePipelineLogger.logAdvertisement(
                macAddress = mac,
                advertisementTimestampMs = now,
                serviceUuid = NoiseBleDecoder.SERVICE_UUID_SHORT_HEX,
                rawServiceDataHex = acceptedPacket.servicePayloadHex,
                accepted = saved,
                reason = if (saved) "Valid 0x4351 packet from configured MAC" else "Repository rejected packet",
                leftSummary = acceptedPacket.left?.toLogSummary() ?: "--",
                rightSummary = acceptedPacket.right?.toLogSummary() ?: "--",
                caseSummary = acceptedPacket.chargingCase?.toLogSummary() ?: "--",
                repositoryUpdatedAtMs = if (saved) now else null
            )

            if (saved) {
                freshPacketReceivedInBurst.set(true)
                WidgetUpdater.refreshAll(appContext)
                onFreshPacketPersisted?.invoke(now)
            }
        }
    }

    companion object {
        @Volatile
        private var instance: NoiseBleScannerManager? = null

        fun getInstance(context: Context): NoiseBleScannerManager =
            instance ?: synchronized(this) {
                instance ?: NoiseBleScannerManager(context.applicationContext).also { instance = it }
            }
    }
}
