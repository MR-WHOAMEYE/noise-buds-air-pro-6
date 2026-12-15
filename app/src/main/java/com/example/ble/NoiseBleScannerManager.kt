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
import com.example.ui.DiscoveryScannerGateway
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class DiscoveredNoiseDevice(
    val name: String,
    val macAddress: String,
    val rssi: Int,
    val lastSeenMillis: Long,
    val decodedPacket: NoiseBleDecoder.DecodedBatteryPacket?
)

sealed interface BleScanState {
    data object Idle : BleScanState
    data class Scanning(val remainingSeconds: Int, val mode: BleScanMode = BleScanMode.TELEMETRY) : BleScanState
    data class Completed(
        val freshDataReceived: Boolean,
        val message: String,
        val completedAtMillis: Long
    ) : BleScanState
    data class NoValidPacket(
        val message: String,
        val rejectionReason: String,
        val completedAtMillis: Long
    ) : BleScanState
    data object PermissionMissing : BleScanState
    data object BluetoothDisabled : BleScanState
    data class Error(val message: String) : BleScanState
}

sealed interface ScanBurstOutcome {
    data class FreshDataReceived(val receivedAtMillis: Long, val macAddress: String) : ScanBurstOutcome
    data class NoAdvertisementFound(val targetMac: String, val reason: String) : ScanBurstOutcome
    data object PermissionMissing : ScanBurstOutcome
    data object BluetoothDisabled : ScanBurstOutcome
    data class Error(val message: String) : ScanBurstOutcome
}

/**
 * Passive BLE scanner for Noise Air Buds Pro 6.
 *
 * Strategy:
 * - Hardware scan filter targets Service UUID 0x4351 (not saved MAC) so rotating or alternate
 *   earbud BLE addresses are never silently dropped by the controller.
 * - Application code extracts device MAC, RSSI, Local Name, and 0x4351 service-data payload,
 *   validates confirmed headers (00 01 00 06... and 01 01 00 06...), decodes TLV battery fields,
 *   and validates device identity (configured MAC OR "Noise Air Buds Pro 6").
 * - Uses [BleScanCoordinator] (Mutex + sessionId) to guarantee at most one active BLE scan across
 *   Dashboard, Widget, Discovery, Foreground Service, and Auto-Scan Receiver.
 */
class NoiseBleScannerManager private constructor(context: Context) : DiscoveryScannerGateway {

    private val appContext = context.applicationContext
    private val repository = BatteryRepository.getInstance(appContext)
    private val diagnostics = BleDiagnosticsTracker.shared
    private val coordinator = BleScanCoordinator()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _scanState = MutableStateFlow<BleScanState>(BleScanState.Idle)
    override val scanState: StateFlow<BleScanState> = _scanState.asStateFlow()

    private val _discoveredDevices = MutableStateFlow<List<DiscoveredNoiseDevice>>(emptyList())
    override val discoveredDevices: StateFlow<List<DiscoveredNoiseDevice>> = _discoveredDevices.asStateFlow()

    private val freshPacketReceivedInBurst = AtomicBoolean(false)

    // Controlled continuous discovery loop coordination (single active discovery session)
    private val discoveryLoopMutex = Mutex()
    private var discoveryLoopJob: Job? = null
    private val discoveryGeneration = AtomicLong(0L)
    private val lastDiscoveryStartAtMs = AtomicLong(0L)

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
     * Ensures passive telemetry monitoring (Service UUID 0x4351) is active when entering Dashboard
     * after onboarding or foreground resume. Replaces any winding-down DISCOVERY session while
     * safely coalescing if a TELEMETRY session is already running.
     */
    fun ensureTelemetryMonitoring(
        durationSeconds: Int? = null,
        caller: ScanCaller = ScanCaller.DASHBOARD
    ) {
        startScanBurst(
            durationSeconds = durationSeconds,
            discoveryMode = false,
            caller = caller,
            replaceExisting = true,
            coalesceIfActiveMode = BleScanMode.TELEMETRY
        )
    }

    /**
     * Starts a serialized passive BLE scan burst. Automatically stops after [durationSeconds]
     * and cleans up its session-scoped callback on timeout, failure, or cancellation.
     */
    @SuppressLint("MissingPermission")
    fun startScanBurst(
        durationSeconds: Int? = null,
        discoveryMode: Boolean = false,
        caller: ScanCaller = if (discoveryMode) ScanCaller.DISCOVERY else ScanCaller.DASHBOARD,
        replaceExisting: Boolean = true,
        coalesceIfActiveMode: BleScanMode? = null
    ) {
        val mode = if (discoveryMode) BleScanMode.DISCOVERY else BleScanMode.TELEMETRY

        if (!hasBleScanPermissions()) {
            _scanState.value = BleScanState.PermissionMissing
            diagnostics.failScanStart("Bluetooth scan permission missing")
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
            diagnostics.failScanStart("Bluetooth adapter is disabled")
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
            diagnostics.failScanStart(msg)
            scope.launch {
                repository.recordRefreshOutcome(RefreshOutcomeStatus.ERROR, msg)
                WidgetUpdater.refreshAll(appContext)
            }
            return
        }

        scope.launch {
            val prefs = repository.getCurrentState()
            val burstSeconds = (durationSeconds ?: prefs.scanDurationSeconds).coerceIn(5, 60)
            val savedMac = prefs.targetMacAddress.trim().uppercase()

            val filters = buildServiceUuidScanFilters()
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setReportDelay(0L)
                .build()

            var startedSessionId = 0L
            val beginResult = coordinator.beginSession(
                caller = caller,
                mode = mode,
                replaceExisting = replaceExisting,
                coalesceIfActiveMode = coalesceIfActiveMode
            ) { sessionId ->
                startedSessionId = sessionId
                freshPacketReceivedInBurst.set(false)
                diagnostics.beginScanSession(
                    modeLabel = "${caller.label} (${mode.name})",
                    filterSummary = "Service UUID 0x4351"
                )

                val callback = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        if (!coordinator.isSessionActive(sessionId)) return
                        handleScanResult(
                            sessionId = sessionId,
                            result = result,
                            savedMac = savedMac,
                            mode = mode,
                            onFreshPacketPersisted = null
                        )
                    }

                    override fun onBatchScanResults(results: MutableList<ScanResult>) {
                        if (!coordinator.isSessionActive(sessionId)) return
                        results.forEach {
                            if (!coordinator.isSessionActive(sessionId)) return@forEach
                            handleScanResult(
                                sessionId = sessionId,
                                result = it,
                                savedMac = savedMac,
                                mode = mode,
                                onFreshPacketPersisted = null
                            )
                        }
                    }

                    override fun onScanFailed(errorCode: Int) {
                        if (!coordinator.isSessionActive(sessionId)) return
                        val msg = "BLE scan failed (error code $errorCode)"
                        diagnostics.failScanStart(msg)
                        _scanState.value = BleScanState.Error(msg)
                        scope.launch {
                            coordinator.stopSessionIfMatches(sessionId, msg)
                            repository.recordRefreshOutcome(RefreshOutcomeStatus.ERROR, msg)
                            WidgetUpdater.refreshAll(appContext)
                        }
                    }
                }

                scanner.startScan(filters, settings, callback)
                PlatformScanHandle {
                    safeStopPlatformScan(scanner, callback)
                }
            }

            when (beginResult) {
                is BleScanCoordinator.BeginResult.CoalescedWithActive -> {
                    BlePipelineLogger.debug(
                        "scan_coalesced caller=${caller.name} activeSession=${beginResult.activeSessionId} activeCaller=${beginResult.activeCaller.name}"
                    )
                    return@launch
                }
                is BleScanCoordinator.BeginResult.FailedToStart -> {
                    val err = beginResult.error
                    val msg = if (err is SecurityException) {
                        _scanState.value = BleScanState.PermissionMissing
                        "Missing Bluetooth scan permission"
                    } else {
                        val text = err.message ?: "Unable to start BLE scan"
                        _scanState.value = BleScanState.Error(text)
                        text
                    }
                    diagnostics.failScanStart(msg)
                    repository.recordRefreshOutcome(
                        if (err is SecurityException) RefreshOutcomeStatus.PERMISSION_MISSING else RefreshOutcomeStatus.ERROR,
                        msg
                    )
                    WidgetUpdater.refreshAll(appContext)
                    return@launch
                }
                is BleScanCoordinator.BeginResult.Started -> Unit
            }

            val activeSessionId = startedSessionId
            _scanState.value = BleScanState.Scanning(remainingSeconds = burstSeconds, mode = mode)
            if (mode == BleScanMode.TELEMETRY) {
                repository.recordRefreshOutcome(
                    status = RefreshOutcomeStatus.SCANNING,
                    message = "Scanning for 0x4351 telemetry…"
                )
                WidgetUpdater.refreshAll(appContext)
            }

            val job = scope.launch {
                try {
                    for (remaining in burstSeconds downTo 1) {
                        if (!coordinator.isSessionActive(activeSessionId)) return@launch
                        _scanState.value = BleScanState.Scanning(remainingSeconds = remaining, mode = mode)
                        delay(1000L)
                    }

                    // Only proceed if this exact session is still the active owner
                    val stoppedThisSession = coordinator.stopSessionIfMatches(
                        sessionId = activeSessionId,
                        reason = "Burst timeout completed"
                    )
                    if (!stoppedThisSession) return@launch

                    val completedAt = System.currentTimeMillis()
                    if (mode == BleScanMode.DISCOVERY) {
                        val count = _discoveredDevices.value.size
                        _scanState.value = BleScanState.Completed(
                            freshDataReceived = count > 0,
                            message = if (count > 0) "Found $count 0x4351 device(s)" else "No 0x4351 earbuds found nearby",
                            completedAtMillis = completedAt
                        )
                        return@launch
                    }

                    val gotFresh = freshPacketReceivedInBurst.get()
                    if (gotFresh) {
                        val detected = repository.getCurrentState().detectedMacAddress.ifBlank { savedMac }
                        val summary = "Fresh telemetry received ($detected)"
                        _scanState.value = BleScanState.Completed(
                            freshDataReceived = true,
                            message = summary,
                            completedAtMillis = completedAt
                        )
                        repository.recordRefreshOutcome(
                            status = RefreshOutcomeStatus.FRESH_DATA_RECEIVED,
                            message = summary,
                            timestampMillis = completedAt
                        )
                    } else {
                        val lastReason = diagnostics.snapshot.value.lastRejectionReason
                            .ifBlank { "No 0x4351 advertisement received during ${burstSeconds}s scan" }
                        val summary = "No valid 0x4351 packet received"
                        diagnostics.recordScanCompletedWithoutValidPacket(lastReason, completedAt)
                        _scanState.value = BleScanState.NoValidPacket(
                            message = summary,
                            rejectionReason = lastReason,
                            completedAtMillis = completedAt
                        )
                        repository.recordRefreshOutcome(
                            status = RefreshOutcomeStatus.NO_FRESH_DATA,
                            message = "$summary · $lastReason",
                            timestampMillis = completedAt
                        )
                    }
                    WidgetUpdater.refreshAll(appContext)
                } finally {
                    coordinator.stopSessionIfMatches(activeSessionId, "Coroutine ended/cancelled")
                }
            }
            coordinator.attachTimeoutJob(activeSessionId, job)
        }
    }

    /**
     * Suspends for a serialized quick passive BLE scan burst (ideal for Glance Widget tap-to-refresh).
     * Exits immediately once a valid 0x4351 packet is persisted or returns [ScanBurstOutcome.NoAdvertisementFound].
     */
    @SuppressLint("MissingPermission")
    suspend fun runQuickScanBurst(durationSeconds: Int = 6): ScanBurstOutcome {
        if (!hasBleScanPermissions()) {
            _scanState.value = BleScanState.PermissionMissing
            diagnostics.failScanStart("Bluetooth permission missing")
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
            diagnostics.failScanStart("Bluetooth adapter is disabled")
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
            diagnostics.failScanStart(msg)
            repository.recordRefreshOutcome(RefreshOutcomeStatus.ERROR, msg)
            WidgetUpdater.refreshAll(appContext)
            return ScanBurstOutcome.Error(msg)
        }

        val prefs = repository.getCurrentState()
        val savedMac = prefs.targetMacAddress.trim().uppercase()
        val burstSeconds = durationSeconds.coerceIn(3, 15)
        val freshDeferred = CompletableDeferred<Pair<Long, String>>()
        val filters = buildServiceUuidScanFilters()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setReportDelay(0L)
            .build()

        var startedSessionId = 0L
        val beginResult = coordinator.beginSession(
            caller = ScanCaller.WIDGET,
            mode = BleScanMode.TELEMETRY,
            replaceExisting = true
        ) { sessionId ->
            startedSessionId = sessionId
            freshPacketReceivedInBurst.set(false)
            diagnostics.beginScanSession(
                modeLabel = "Widget (TELEMETRY)",
                filterSummary = "Service UUID 0x4351"
            )

            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    if (!coordinator.isSessionActive(sessionId)) return
                    handleScanResult(
                        sessionId = sessionId,
                        result = result,
                        savedMac = savedMac,
                        mode = BleScanMode.TELEMETRY,
                        onFreshPacketPersisted = { persistedAt, mac ->
                            if (!freshDeferred.isCompleted) {
                                freshDeferred.complete(persistedAt to mac)
                            }
                        }
                    )
                }

                override fun onBatchScanResults(results: MutableList<ScanResult>) {
                    if (!coordinator.isSessionActive(sessionId)) return
                    results.forEach {
                        if (!coordinator.isSessionActive(sessionId)) return@forEach
                        handleScanResult(
                            sessionId = sessionId,
                            result = it,
                            savedMac = savedMac,
                            mode = BleScanMode.TELEMETRY,
                            onFreshPacketPersisted = { persistedAt, mac ->
                                if (!freshDeferred.isCompleted) {
                                    freshDeferred.complete(persistedAt to mac)
                                }
                            }
                        )
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                    if (!coordinator.isSessionActive(sessionId)) return
                    diagnostics.failScanStart("Widget BLE scan failed (code $errorCode)")
                    freshDeferred.cancel()
                }
            }

            scanner.startScan(filters, settings, callback)
            PlatformScanHandle {
                safeStopPlatformScan(scanner, callback)
            }
        }

        if (beginResult is BleScanCoordinator.BeginResult.FailedToStart) {
            val msg = beginResult.error.message ?: "Unable to start BLE scan"
            diagnostics.failScanStart(msg)
            _scanState.value = BleScanState.Error(msg)
            repository.recordRefreshOutcome(RefreshOutcomeStatus.ERROR, msg)
            WidgetUpdater.refreshAll(appContext)
            return ScanBurstOutcome.Error(msg)
        }

        val activeSessionId = startedSessionId
        _scanState.value = BleScanState.Scanning(remainingSeconds = burstSeconds, mode = BleScanMode.TELEMETRY)
        repository.recordRefreshOutcome(
            status = RefreshOutcomeStatus.SCANNING,
            message = "Scanning for 0x4351…"
        )
        WidgetUpdater.refreshAll(appContext)

        val resultPair = try {
            withTimeoutOrNull(burstSeconds * 1000L) {
                freshDeferred.await()
            }
        } finally {
            coordinator.stopSessionIfMatches(activeSessionId, "Widget quick scan finished/cancelled")
        }

        val now = System.currentTimeMillis()
        return if (resultPair != null) {
            val (receivedAt, resolvedMac) = resultPair
            val msg = "Fresh telemetry received ($resolvedMac)"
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
            ScanBurstOutcome.FreshDataReceived(receivedAt, resolvedMac)
        } else {
            val reason = diagnostics.snapshot.value.lastRejectionReason
                .ifBlank { "No valid 0x4351 packet received during ${burstSeconds}s refresh" }
            val msg = "No valid 0x4351 packet received"
            diagnostics.recordScanCompletedWithoutValidPacket(reason, now)
            _scanState.value = BleScanState.NoValidPacket(
                message = msg,
                rejectionReason = reason,
                completedAtMillis = now
            )
            repository.recordRefreshOutcome(
                status = RefreshOutcomeStatus.NO_FRESH_DATA,
                message = msg,
                timestampMillis = now
            )
            WidgetUpdater.refreshAll(appContext)
            ScanBurstOutcome.NoAdvertisementFound(savedMac, reason)
        }
    }

    /**
     * Starts or maintains a controlled continuous BLE discovery session while the Find My Device
     * screen is active. Runs 25-second low-latency windows separated by a 3-second cooldown so
     * Android's 5-starts-per-30s scan throttle and 30-minute uninterrupted scan downgrade are
     * never triggered, while continuously refreshing RSSI and last-seen values.
     *
     * Calling with [forceRestart] = false when a discovery session is already active is a safe no-op
     * and never creates duplicate callbacks.
     */
    @SuppressLint("MissingPermission")
    override fun startDiscoverySession(clearPrevious: Boolean, forceRestart: Boolean) {
        if (!hasBleScanPermissions()) {
            stopDiscoverySession()
            _scanState.value = BleScanState.PermissionMissing
            diagnostics.failScanStart("Bluetooth scan permission missing")
            return
        }

        val bluetoothManager =
            appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter? = bluetoothManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            stopDiscoverySession()
            _scanState.value = BleScanState.BluetoothDisabled
            diagnostics.failScanStart("Bluetooth adapter is disabled")
            return
        }

        if (adapter.bluetoothLeScanner == null) {
            stopDiscoverySession()
            val msg = "BLE scanner unavailable on this device."
            _scanState.value = BleScanState.Error(msg)
            diagnostics.failScanStart(msg)
            return
        }

        scope.launch {
            discoveryLoopMutex.withLock {
                val alreadyRunning = discoveryLoopJob?.isActive == true
                if (alreadyRunning && !forceRestart) {
                    return@withLock
                }

                val generation = discoveryGeneration.incrementAndGet()
                discoveryLoopJob?.cancel()
                discoveryLoopJob = null
                coordinator.stopActiveSession("Restarting discovery session") { it == ScanCaller.DISCOVERY }

                if (clearPrevious) {
                    _discoveredDevices.value = emptyList()
                }

                discoveryLoopJob = scope.launch {
                    runContinuousDiscoveryLoop(generation)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun runContinuousDiscoveryLoop(generation: Long) {
        while (scope.isActive && discoveryGeneration.get() == generation) {
            if (!hasBleScanPermissions()) {
                _scanState.value = BleScanState.PermissionMissing
                diagnostics.failScanStart("Bluetooth scan permission missing")
                return
            }

            val bluetoothManager =
                appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = bluetoothManager?.adapter
            if (adapter == null || !adapter.isEnabled) {
                _scanState.value = BleScanState.BluetoothDisabled
                diagnostics.failScanStart("Bluetooth adapter is disabled")
                return
            }

            val scanner = adapter.bluetoothLeScanner
            if (scanner == null) {
                val msg = "BLE scanner unavailable on this device."
                _scanState.value = BleScanState.Error(msg)
                diagnostics.failScanStart(msg)
                return
            }

            // Mild spacing guard so rapid manual Rescan taps never trip Android's scan throttle
            val elapsedSinceLastStart = System.currentTimeMillis() - lastDiscoveryStartAtMs.get()
            if (elapsedSinceLastStart in 0L until MIN_RESCAN_INTERVAL_MS) {
                delay(MIN_RESCAN_INTERVAL_MS - elapsedSinceLastStart)
            }
            if (discoveryGeneration.get() != generation) return

            val filters = buildServiceUuidScanFilters()
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setReportDelay(0L)
                .build()

            val windowFailed = AtomicBoolean(false)
            var startedSessionId = 0L

            val beginResult = coordinator.beginSession(
                caller = ScanCaller.DISCOVERY,
                mode = BleScanMode.DISCOVERY,
                replaceExisting = true
            ) { sessionId ->
                startedSessionId = sessionId
                diagnostics.beginScanSession(
                    modeLabel = "${ScanCaller.DISCOVERY.label} (${BleScanMode.DISCOVERY.name})",
                    filterSummary = "Service UUID 0x4351"
                )

                val callback = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        if (!coordinator.isSessionActive(sessionId)) return
                        handleScanResult(
                            sessionId = sessionId,
                            result = result,
                            savedMac = "",
                            mode = BleScanMode.DISCOVERY,
                            onFreshPacketPersisted = null
                        )
                    }

                    override fun onBatchScanResults(results: MutableList<ScanResult>) {
                        if (!coordinator.isSessionActive(sessionId)) return
                        results.forEach {
                            if (!coordinator.isSessionActive(sessionId)) return@forEach
                            handleScanResult(
                                sessionId = sessionId,
                                result = it,
                                savedMac = "",
                                mode = BleScanMode.DISCOVERY,
                                onFreshPacketPersisted = null
                            )
                        }
                    }

                    override fun onScanFailed(errorCode: Int) {
                        if (!coordinator.isSessionActive(sessionId)) return
                        windowFailed.set(true)
                        val msg = formatScanErrorMessage(errorCode)
                        diagnostics.failScanStart(msg)
                        _scanState.value = BleScanState.Error(msg)
                        scope.launch {
                            coordinator.stopSessionIfMatches(sessionId, msg)
                        }
                    }
                }

                scanner.startScan(filters, settings, callback)
                PlatformScanHandle {
                    safeStopPlatformScan(scanner, callback)
                }
            }

            when (beginResult) {
                is BleScanCoordinator.BeginResult.FailedToStart -> {
                    val err = beginResult.error
                    val msg = if (err is SecurityException) {
                        _scanState.value = BleScanState.PermissionMissing
                        "Missing Bluetooth scan permission"
                    } else {
                        val text = err.message ?: "Unable to start BLE discovery scan"
                        _scanState.value = BleScanState.Error(text)
                        text
                    }
                    diagnostics.failScanStart(msg)
                    return
                }
                is BleScanCoordinator.BeginResult.CoalescedWithActive -> return
                is BleScanCoordinator.BeginResult.Started -> Unit
            }

            lastDiscoveryStartAtMs.set(System.currentTimeMillis())
            val activeSessionId = startedSessionId
            var displacedByAnotherCaller = false

            try {
                for (remaining in DISCOVERY_WINDOW_SECONDS downTo 1) {
                    if (discoveryGeneration.get() != generation || windowFailed.get()) {
                        break
                    }
                    if (!coordinator.isSessionActive(activeSessionId)) {
                        displacedByAnotherCaller = true
                        break
                    }
                    _scanState.value = BleScanState.Scanning(
                        remainingSeconds = remaining,
                        mode = BleScanMode.DISCOVERY
                    )
                    delay(1000L)
                }
            } finally {
                coordinator.stopSessionIfMatches(activeSessionId, "Discovery scan window ended")
            }

            // Stop immediately on error, replacement by Dashboard/Widget, or screen exit (no infinite loop)
            if (windowFailed.get() || displacedByAnotherCaller || discoveryGeneration.get() != generation) {
                return
            }

            // Controlled cooldown pause between windows to respect Android BLE scan rate limits
            delay(DISCOVERY_COOLDOWN_MS)
        }
    }

    override fun stopDiscoverySession() {
        discoveryGeneration.incrementAndGet()
        scope.launch {
            discoveryLoopMutex.withLock {
                discoveryLoopJob?.cancel()
                discoveryLoopJob = null
            }
            val stopped = coordinator.stopActiveSession(
                reason = "Discovery session stopped",
                predicate = { caller -> caller == ScanCaller.DISCOVERY }
            )
            val currentScan = _scanState.value
            if (stopped || (currentScan is BleScanState.Scanning && currentScan.mode == BleScanMode.DISCOVERY)) {
                _scanState.value = BleScanState.Idle
            }
        }
    }

    override fun clearDiscoveredDevices() {
        _discoveredDevices.value = emptyList()
    }

    fun stopScan(callerFilter: ScanCaller? = null) {
        if (callerFilter == null || callerFilter == ScanCaller.DISCOVERY) {
            discoveryGeneration.incrementAndGet()
        }
        scope.launch {
            if (callerFilter == null || callerFilter == ScanCaller.DISCOVERY) {
                discoveryLoopMutex.withLock {
                    discoveryLoopJob?.cancel()
                    discoveryLoopJob = null
                }
            }
            val stopped = coordinator.stopActiveSession(
                reason = callerFilter?.let { "Stopped by ${it.label}" } ?: "Explicit stop",
                predicate = callerFilter?.let { target -> { caller -> caller == target } }
            )
            if (stopped && _scanState.value is BleScanState.Scanning) {
                _scanState.value = BleScanState.Idle
            }
        }
    }

    fun stopUiScans() {
        discoveryGeneration.incrementAndGet()
        val uiCallers = setOf(ScanCaller.DASHBOARD, ScanCaller.DISCOVERY, ScanCaller.INSPECTOR)
        scope.launch {
            discoveryLoopMutex.withLock {
                discoveryLoopJob?.cancel()
                discoveryLoopJob = null
            }
            val stopped = coordinator.stopActiveSession(
                reason = "UI lifecycle cleared",
                predicate = { caller -> caller in uiCallers }
            )
            if (stopped && _scanState.value is BleScanState.Scanning) {
                _scanState.value = BleScanState.Idle
            }
        }
    }

    /**
     * Filters strictly on Service UUID 0x4351 Service Data (no hardware MAC filter) so rotating
     * or alternate BLE addresses from Noise Air Buds Pro 6 are always delivered to app code.
     */
    private fun buildServiceUuidScanFilters(): List<ScanFilter> {
        val serviceParcelUuid = ParcelUuid.fromString(NoiseBleDecoder.SERVICE_UUID_STRING)
        return listOf(
            ScanFilter.Builder()
                .setServiceData(serviceParcelUuid, ByteArray(0))
                .build()
        )
    }

    @SuppressLint("MissingPermission")
    private fun handleScanResult(
        sessionId: Long,
        result: ScanResult,
        savedMac: String,
        mode: BleScanMode,
        onFreshPacketPersisted: ((Long, String) -> Unit)?
    ) {
        if (!coordinator.isSessionActive(sessionId)) return

        val scanRecord = result.scanRecord ?: return
        val rawBytes = scanRecord.bytes
        val serviceParcelUuid = ParcelUuid.fromString(NoiseBleDecoder.SERVICE_UUID_STRING)
        val platformServiceData = scanRecord.getServiceData(serviceParcelUuid)
        val extracted = rawBytes?.let { NoiseBleDecoder.extractFromRawAdvertisement(it) }
        val resolvedServiceData = platformServiceData ?: extracted?.servicePayload0x4351

        val advName = scanRecord.deviceName
            ?: extracted?.deviceName
            ?: try {
                result.device?.name
            } catch (_: SecurityException) {
                null
            }

        val mac = result.device?.address?.uppercase().orEmpty()
        val now = System.currentTimeMillis()
        val hasUuid0x4351 = resolvedServiceData != null

        // If an unrelated advertisement lacks 0x4351 entirely, record sanitized Stage 4 failure
        // only when not flooding and never expose unrelated raw bytes/names
        if (resolvedServiceData == null) {
            diagnostics.recordAdvertisementStages(
                macAddress = mac,
                rssi = result.rssi,
                hasServiceUuid0x4351 = false,
                rawServiceDataHex = "",
                headerResult = null,
                decodeResult = NoiseBleDecoder.DecodeResult.Rejected(
                    reason = "Service UUID 0x4351 missing"
                ),
                identityResult = null,
                timestampMillis = now
            )
            return
        }

        val serviceHex = resolvedServiceData.toHexString()
        val decodeResult = NoiseBleDecoder.decodeServiceDataWithResult(
            serviceData = resolvedServiceData,
            rawAdvertisementBytes = rawBytes,
            parsedDeviceName = advName
        )

        val acceptedPacket = (decodeResult as? NoiseBleDecoder.DecodeResult.Accepted)?.packet
        val headerResult = when (decodeResult) {
            is NoiseBleDecoder.DecodeResult.Accepted -> decodeResult.headerResult
            is NoiseBleDecoder.DecodeResult.Rejected -> decodeResult.headerResult
        }

        if (mode == BleScanMode.DISCOVERY) {
            val isCompatibleNoiseDevice = (acceptedPacket != null || headerResult?.isValid == true) &&
                NoiseBleDecoder.isValidMacAddress(mac)
            if (isCompatibleNoiseDevice) {
                val actualName = advName?.trim()?.takeIf { it.isNotBlank() }
                    ?: acceptedPacket?.parsedDeviceName?.trim()?.takeIf { it.isNotBlank() }
                    ?: FALLBACK_UNNAMED_DEVICE_LABEL
                val discovered = DiscoveredNoiseDevice(
                    name = actualName,
                    macAddress = mac,
                    rssi = result.rssi,
                    lastSeenMillis = now,
                    decodedPacket = acceptedPacket
                )
                updateDiscoveredList(discovered)
            }
            diagnostics.recordAdvertisementStages(
                macAddress = mac,
                rssi = result.rssi,
                hasServiceUuid0x4351 = hasUuid0x4351,
                rawServiceDataHex = serviceHex,
                headerResult = headerResult,
                decodeResult = decodeResult,
                identityResult = null,
                timestampMillis = now
            )
            return
        }

        val identityResult = if (acceptedPacket != null) {
            NoiseBleDecoder.validateDeviceIdentity(
                configuredMac = savedMac,
                advertisedMac = mac,
                advertisedName = acceptedPacket.parsedDeviceName
            )
        } else {
            null
        }

        diagnostics.recordAdvertisementStages(
            macAddress = mac,
            rssi = result.rssi,
            hasServiceUuid0x4351 = hasUuid0x4351,
            rawServiceDataHex = serviceHex,
            headerResult = headerResult,
            decodeResult = decodeResult,
            identityResult = identityResult,
            timestampMillis = now
        )

        if (acceptedPacket == null) return
        if (identityResult !is NoiseBleDecoder.IdentityValidationResult.Accepted) return

        scope.launch {
            val rfcommClient = runCatching {
                ClassicRfcommBatteryClient.getInstance(appContext)
            }.getOrNull()
            val currentRfcomm = rfcommClient?.diagnostics?.value?.lastSnapshot

            val saved = repository.saveDecodedPacket(
                packet = acceptedPacket,
                macAddress = identityResult.normalizedMac,
                deviceName = acceptedPacket.parsedDeviceName,
                rssi = result.rssi,
                timestampMillis = now,
                identityMatch = identityResult,
                rfcommSnapshot = currentRfcomm
            )

            diagnostics.recordRepositoryPersistence(
                committed = saved,
                detail = if (saved) {
                    val leftSummary = acceptedPacket.left?.toLogSummary()
                        ?: "unchanged (${acceptedPacket.leftStatus.name})"
                    val rightSummary = acceptedPacket.right?.toLogSummary()
                        ?: "unchanged (${acceptedPacket.rightStatus.name})"
                    val caseSummary = acceptedPacket.chargingCase?.toLogSummary()
                        ?: "unchanged (${acceptedPacket.caseStatus.name})"
                    "Saved L=$leftSummary, R=$rightSummary, Case=$caseSummary (${identityResult.normalizedMac})"
                } else {
                    "Repository rejected commit for ${identityResult.normalizedMac}"
                },
                timestampMillis = now
            )

            if (saved) {
                freshPacketReceivedInBurst.set(true)
                WidgetUpdater.refreshAll(appContext)
                onFreshPacketPersisted?.invoke(now, identityResult.normalizedMac)

                // If BLE reported charging-status-only (0x70-0x7F / 0xFD) for any component whose
                // percentage is missing or stale, launch a rate-limited Classic RFCOMM query.
                val latestState = repository.getCurrentState()
                val needsRfcommEnrichment =
                    (acceptedPacket.left?.status == NoiseBleDecoder.DecodeStatus.CHARGING_STATUS_ONLY &&
                        (latestState.rawLeft.percentage == null ||
                            latestState.rawLeft.percentageFreshness(
                                nowMillis = now,
                                liveSessionPercentageAt = latestState.liveRawLeftPercentageAt,
                                requireLiveSession = true
                            ) != com.example.data.ReadingFreshness.LIVE)) ||
                    (acceptedPacket.right?.status == NoiseBleDecoder.DecodeStatus.CHARGING_STATUS_ONLY &&
                        (latestState.rawRight.percentage == null ||
                            latestState.rawRight.percentageFreshness(
                                nowMillis = now,
                                liveSessionPercentageAt = latestState.liveRawRightPercentageAt,
                                requireLiveSession = true
                            ) != com.example.data.ReadingFreshness.LIVE)) ||
                    (acceptedPacket.chargingCase?.status == NoiseBleDecoder.DecodeStatus.CHARGING_STATUS_ONLY &&
                        (latestState.chargingCase.percentage == null ||
                            latestState.chargingCase.percentageFreshness(
                                nowMillis = now,
                                liveSessionPercentageAt = latestState.liveCasePercentageAt,
                                requireLiveSession = true
                            ) != com.example.data.ReadingFreshness.LIVE))

                if (needsRfcommEnrichment) {
                    rfcommClient?.triggerQueryAsync(
                        reason = "BLE charging-only status with missing/stale percentage",
                        isManual = false
                    )
                }
            }
        }
    }

    private fun updateDiscoveredList(discovered: DiscoveredNoiseDevice) {
        _discoveredDevices.update { currentList ->
            val updated = currentList.toMutableList()
            val existingIdx = updated.indexOfFirst {
                it.macAddress.equals(discovered.macAddress, ignoreCase = true)
            }
            if (existingIdx >= 0) {
                val previous = updated[existingIdx]
                // Preserve a real Bluetooth name if a subsequent advertisement omits AD Local Name
                val resolvedName = if (
                    discovered.name == FALLBACK_UNNAMED_DEVICE_LABEL &&
                    previous.name != FALLBACK_UNNAMED_DEVICE_LABEL
                ) {
                    previous.name
                } else {
                    discovered.name
                }
                updated[existingIdx] = discovered.copy(
                    name = resolvedName,
                    decodedPacket = discovered.decodedPacket ?: previous.decodedPacket
                )
            } else {
                updated.add(discovered)
            }
            updated
        }
    }

    @SuppressLint("MissingPermission")
    private fun safeStopPlatformScan(scanner: BluetoothLeScanner, callback: ScanCallback) {
        if (!hasBleScanPermissions() || !isBluetoothEnabled()) return
        try {
            scanner.stopScan(callback)
        } catch (e: Exception) {
            BlePipelineLogger.warn("Error stopping BLE scan: ${e.message}")
        }
    }

    private fun formatScanErrorMessage(errorCode: Int): String = when (errorCode) {
        ScanCallback.SCAN_FAILED_ALREADY_STARTED ->
            "BLE scanner already active (code $errorCode). Tap Rescan to retry."
        ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED ->
            "Bluetooth scanner registration failed (code $errorCode). Toggle Bluetooth and retry."
        ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED ->
            "BLE scanning is not supported on this device (code $errorCode)."
        ScanCallback.SCAN_FAILED_INTERNAL_ERROR ->
            "Internal Bluetooth stack error (code $errorCode). Tap Rescan to retry."
        ScanCallback.SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES ->
            "Bluetooth hardware scan resources exhausted (code $errorCode). Tap Rescan to retry."
        ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY ->
            "Scanning paused briefly by Android rate limits (code $errorCode). Wait a moment and tap Rescan."
        else -> "BLE scan failed (error code $errorCode). Tap Rescan to retry."
    }

    companion object {
        private const val DISCOVERY_WINDOW_SECONDS = 25
        private const val DISCOVERY_COOLDOWN_MS = 3_000L
        private const val MIN_RESCAN_INTERVAL_MS = 1_500L
        private const val FALLBACK_UNNAMED_DEVICE_LABEL = "Bluetooth Device (0x4351)"

        @Volatile
        private var instance: NoiseBleScannerManager? = null

        fun getInstance(context: Context): NoiseBleScannerManager =
            instance ?: synchronized(this) {
                instance ?: NoiseBleScannerManager(context.applicationContext).also { instance = it }
            }
    }
}
