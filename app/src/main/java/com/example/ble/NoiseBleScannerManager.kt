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
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import com.example.ble.NoiseBleDecoder.toHexString
import com.example.data.BatteryRepository
import com.example.data.RefreshOutcomeStatus
import com.example.ui.DiscoveryScannerGateway
import com.example.widget.WidgetUpdater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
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
    data class Starting(
        val mode: BleScanMode = BleScanMode.TELEMETRY,
        val isRecovering: Boolean = false,
        val attemptNumber: Int = 1,
        val message: String = "Starting BLE scanner…"
    ) : BleScanState
    data class Scanning(
        val remainingSeconds: Int,
        val mode: BleScanMode = BleScanMode.TELEMETRY
    ) : BleScanState
    data class Stopping(
        val mode: BleScanMode = BleScanMode.TELEMETRY
    ) : BleScanState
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
    data class Error(
        val message: String,
        val errorCode: Int? = null,
        val category: ScanFailureCategory = ScanFailureCategory.GENERIC,
        val title: String = "Unable to scan right now",
        val diagnosticHint: String = "",
        val canRetry: Boolean = true,
        val cooldownRemainingMs: Long = 0L
    ) : BleScanState
}

sealed interface ScanBurstOutcome {
    data class FreshDataReceived(val receivedAtMillis: Long, val macAddress: String) : ScanBurstOutcome
    data class NoAdvertisementFound(val targetMac: String, val reason: String) : ScanBurstOutcome
    data object PermissionMissing : ScanBurstOutcome
    data object BluetoothDisabled : ScanBurstOutcome
    data class Error(val message: String, val errorCode: Int? = null) : ScanBurstOutcome
}

/**
 * Passive BLE scanner for Noise Air Buds Pro 6.
 *
 * Architecture:
 * - Single authoritative platform `ScanCallback` registration path via [BleScanCoordinator].
 * - Hardware scan filter targets Service UUID 0x4351 (not saved MAC) so rotating or alternate
 *   earbud BLE addresses are never silently dropped by the controller.
 * - Application code extracts device MAC, RSSI, Local Name, and 0x4351 service-data payload,
 *   validates confirmed headers (00 01 00 06... and 01 01 00 06...), decodes TLV battery fields,
 *   and validates device identity (configured MAC OR "Noise Air Buds Pro 6").
 * - Enforces explicit scanner lifecycle states (IDLE, STARTING, SCANNING, STOPPING, FAILED),
 *   serialized start/stop, idempotent exact-callback cleanup, fresh `BluetoothLeScanner` lookup,
 *   bounded recovery for `SCAN_FAILED_APPLICATION_REGISTRATION_FAILED` (code 2), and
 *   structured lifecycle diagnostics without PII.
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

    private val _bluetoothEnabled = MutableStateFlow(isBluetoothEnabled())
    val bluetoothEnabledFlow: StateFlow<Boolean> = _bluetoothEnabled.asStateFlow()

    val scannerLifecycleState: StateFlow<ScannerLifecycleState> = coordinator.lifecycleState
    val scannerDiagnostics: StateFlow<BleScannerDiagnosticsSnapshot> = coordinator.diagnostics

    private val freshPacketReceivedInBurst = AtomicBoolean(false)

    // Controlled continuous discovery loop coordination (single active discovery session)
    private val discoveryLoopMutex = Mutex()
    private var discoveryLoopJob: Job? = null
    private val discoveryGeneration = AtomicLong(0L)
    private val lastDiscoveryStartAtMs = AtomicLong(0L)

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            when (state) {
                BluetoothAdapter.STATE_TURNING_OFF,
                BluetoothAdapter.STATE_OFF -> onBluetoothStateChanged(enabled = false)
                BluetoothAdapter.STATE_ON -> onBluetoothStateChanged(enabled = true)
            }
        }
    }

    init {
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                bluetoothStateReceiver,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED
            )
        }
    }

    fun onBluetoothStateChanged(enabled: Boolean) {
        _bluetoothEnabled.value = enabled
        if (!enabled) {
            discoveryGeneration.incrementAndGet()
            scope.launch {
                discoveryLoopMutex.withLock {
                    val previousJob = discoveryLoopJob
                    discoveryLoopJob = null
                    previousJob?.cancel()
                }
                coordinator.handleBluetoothDisabled("Bluetooth adapter turned off")
                _scanState.value = BleScanState.BluetoothDisabled
            }
        } else {
            if (_scanState.value is BleScanState.BluetoothDisabled) {
                _scanState.value = BleScanState.Idle
            }
        }
    }

    fun clearScannerDiagnostics() {
        coordinator.clearDiagnostics()
    }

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
        val enabled = manager?.adapter?.isEnabled == true
        return enabled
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
     * Inspects current Android Bluetooth runtime permissions, adapter state, and fresh
     * [BluetoothLeScanner] availability without caching stale scanner instances across sessions.
     */
    private fun inspectPlatformPreconditions(): PlatformPreconditions {
        val permissionsGranted = hasBleScanPermissions()
        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter? = manager?.adapter
        val btEnabled = adapter?.isEnabled == true
        _bluetoothEnabled.value = btEnabled
        val scannerAvailable = if (permissionsGranted && btEnabled && adapter != null) {
            runCatching { adapter.bluetoothLeScanner != null }.getOrDefault(false)
        } else {
            false
        }
        return PlatformPreconditions(
            bluetoothEnabled = btEnabled,
            permissionsGranted = permissionsGranted,
            scannerAvailable = scannerAvailable
        )
    }

    /**
     * Single authoritative platform [ScanCallback] registration path for the entire app.
     * Always fetches a fresh [BluetoothLeScanner], binds one callback strictly to [sessionId],
     * starts scanning, and returns a [PlatformScanHandle] referencing that exact callback instance.
     */
    @SuppressLint("MissingPermission")
    private fun createPlatformRegistrar(
        caller: ScanCaller,
        mode: BleScanMode,
        savedMac: String,
        onFreshPacketPersisted: ((Long, String) -> Unit)? = null
    ): PlatformScanRegistrar = PlatformScanRegistrar { sessionId, attemptNumber, onRegistrationConfirmed, onPlatformScanFailed ->
        val bluetoothManager =
            appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = bluetoothManager?.adapter
            ?: throw IllegalStateException("Bluetooth adapter is unavailable.")
        if (!adapter.isEnabled) {
            throw IllegalStateException("Bluetooth adapter is disabled.")
        }
        val scanner = adapter.bluetoothLeScanner
            ?: throw IllegalStateException("BLE scanner unavailable on this device.")

        val filters = buildServiceUuidScanFilters()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setReportDelay(0L)
            .build()

        if (mode == BleScanMode.TELEMETRY) {
            freshPacketReceivedInBurst.set(false)
        }

        val attemptSuffix = if (attemptNumber > 1) " · Recovery #$attemptNumber" else ""
        diagnostics.beginScanSession(
            modeLabel = "${caller.label} (${mode.name})$attemptSuffix",
            filterSummary = "Service UUID 0x4351"
        )

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (!coordinator.isSessionActive(sessionId)) return
                onRegistrationConfirmed()
                handleScanResult(
                    sessionId = sessionId,
                    result = result,
                    savedMac = savedMac,
                    mode = mode,
                    onFreshPacketPersisted = onFreshPacketPersisted
                )
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                if (!coordinator.isSessionActive(sessionId)) return
                onRegistrationConfirmed()
                results.forEach {
                    if (!coordinator.isSessionActive(sessionId)) return@forEach
                    handleScanResult(
                        sessionId = sessionId,
                        result = it,
                        savedMac = savedMac,
                        mode = mode,
                        onFreshPacketPersisted = onFreshPacketPersisted
                    )
                }
            }

            override fun onScanFailed(errorCode: Int) {
                if (!coordinator.isSessionActive(sessionId)) return
                onPlatformScanFailed(errorCode)
            }
        }

        val callbackId = "ScanCallback@${Integer.toHexString(System.identityHashCode(callback))}"
        scanner.startScan(filters, settings, callback)

        object : PlatformScanHandle {
            override fun stopPlatformScan() {
                safeStopPlatformScan(scanner, callback)
            }

            override fun callbackIdentity(): String = callbackId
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
        scope.launch {
            runManagedScanBurst(
                durationSeconds = durationSeconds,
                mode = mode,
                caller = caller,
                replaceExisting = replaceExisting,
                coalesceIfActiveMode = coalesceIfActiveMode,
                allowLateRecovery = true
            )
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun runManagedScanBurst(
        durationSeconds: Int?,
        mode: BleScanMode,
        caller: ScanCaller,
        replaceExisting: Boolean,
        coalesceIfActiveMode: BleScanMode?,
        allowLateRecovery: Boolean
    ) {
        val prefs = repository.getCurrentState()
        val burstSeconds = (durationSeconds ?: prefs.scanDurationSeconds).coerceIn(5, 60)
        val savedMac = prefs.targetMacAddress.trim().uppercase()

        val lateFailureSignal = CompletableDeferred<Int>()

        val beginResult = coordinator.startManagedSession(
            caller = caller,
            mode = mode,
            replaceExisting = replaceExisting,
            coalesceIfActiveMode = coalesceIfActiveMode,
            rejectIfBusy = false,
            checkPreconditions = { inspectPlatformPreconditions() },
            onStateProgress = { isRecovering, attemptNumber ->
                _scanState.value = BleScanState.Starting(
                    mode = mode,
                    isRecovering = isRecovering,
                    attemptNumber = attemptNumber,
                    message = if (isRecovering) {
                        "Recovering BLE scanner registration…"
                    } else {
                        "Starting BLE scanner…"
                    }
                )
            },
            onLateScanFailed = { _, errorCode ->
                if (!lateFailureSignal.isCompleted) {
                    lateFailureSignal.complete(errorCode)
                }
            },
            registrar = createPlatformRegistrar(
                caller = caller,
                mode = mode,
                savedMac = savedMac,
                onFreshPacketPersisted = null
            )
        )

        val started = when (beginResult) {
            is BleScanCoordinator.BeginResult.Started -> beginResult
            is BleScanCoordinator.BeginResult.CoalescedWithActive -> {
                BlePipelineLogger.debug(
                    "scan_coalesced caller=${caller.name} activeSession=${beginResult.activeSessionId} activeCaller=${beginResult.activeCaller.name}"
                )
                return
            }
            is BleScanCoordinator.BeginResult.Busy -> return
            is BleScanCoordinator.BeginResult.PreconditionFailed -> {
                applyPreconditionFailure(beginResult, updateRepository = mode == BleScanMode.TELEMETRY)
                return
            }
            is BleScanCoordinator.BeginResult.RateLimited -> {
                applyRateLimitedFailure(
                    descriptor = beginResult.descriptor,
                    cooldownRemainingMs = beginResult.cooldownRemainingMs,
                    updateRepository = mode == BleScanMode.TELEMETRY
                )
                return
            }
            is BleScanCoordinator.BeginResult.RegistrationFailed -> {
                applyRegistrationFailure(
                    descriptor = beginResult.descriptor,
                    cooldownRemainingMs = beginResult.cooldownRemainingMs,
                    updateRepository = mode == BleScanMode.TELEMETRY
                )
                return
            }
            is BleScanCoordinator.BeginResult.FailedToStart -> {
                applyStartException(beginResult.error, updateRepository = mode == BleScanMode.TELEMETRY)
                return
            }
        }

        val activeSessionId = started.sessionId
        _scanState.value = BleScanState.Scanning(remainingSeconds = burstSeconds, mode = mode)
        if (mode == BleScanMode.TELEMETRY) {
            repository.recordRefreshOutcome(
                status = RefreshOutcomeStatus.SCANNING,
                message = "Scanning for 0x4351 telemetry…"
            )
            WidgetUpdater.refreshAll(appContext)
        }

        val job = scope.launch {
            var lateErrorCode: Int? = null
            try {
                for (remaining in burstSeconds downTo 1) {
                    if (lateFailureSignal.isCompleted) {
                        lateErrorCode = lateFailureSignal.getCompleted()
                        break
                    }
                    if (!coordinator.isSessionActive(activeSessionId)) return@launch
                    _scanState.value = BleScanState.Scanning(remainingSeconds = remaining, mode = mode)

                    val late = withTimeoutOrNull(1000L) { lateFailureSignal.await() }
                    if (late != null) {
                        lateErrorCode = late
                        break
                    }
                }

                val lateCode = lateErrorCode
                if (lateCode != null) {
                    val resolution = coordinator.handleLateScanFailure(
                        sessionId = activeSessionId,
                        errorCode = lateCode,
                        preconditions = inspectPlatformPreconditions()
                    )
                    if (!resolution.wasActiveSession) return@launch
                    if (resolution.canAttemptBoundedRecovery && allowLateRecovery) {
                        _scanState.value = BleScanState.Starting(
                            mode = mode,
                            isRecovering = true,
                            attemptNumber = resolution.attemptNumber + 1,
                            message = "Recovering BLE scanner registration…"
                        )
                        val waitMs = if (lateCode == BleScanErrorCatalog.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED) {
                            BleScanCoordinator.DEFAULT_CODE2_RECOVERY_DELAY_MS
                        } else {
                            BleScanCoordinator.DEFAULT_OTHER_RECOVERY_DELAY_MS
                        }
                        delay(waitMs)
                        runManagedScanBurst(
                            durationSeconds = burstSeconds,
                            mode = mode,
                            caller = caller,
                            replaceExisting = true,
                            coalesceIfActiveMode = null,
                            allowLateRecovery = false
                        )
                    } else if (resolution.descriptor != null) {
                        applyRegistrationFailure(
                            descriptor = resolution.descriptor,
                            cooldownRemainingMs = resolution.cooldownRemainingMs,
                            updateRepository = mode == BleScanMode.TELEMETRY
                        )
                    }
                    return@launch
                }

                // Only proceed if this exact session is still the active owner
                val stoppedThisSession = coordinator.stopSessionIfMatches(
                    sessionId = activeSessionId,
                    reason = "Burst timeout completed",
                    preconditions = inspectPlatformPreconditions()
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
                coordinator.stopSessionIfMatches(
                    sessionId = activeSessionId,
                    reason = "Coroutine ended/cancelled"
                )
            }
        }
        coordinator.attachTimeoutJob(activeSessionId, job)
    }

    private sealed interface QuickBurstEvent {
        data class PacketReceived(val persistedAtMillis: Long, val macAddress: String) : QuickBurstEvent
        data class LateFailed(val errorCode: Int) : QuickBurstEvent
    }

    /**
     * Suspends for a serialized quick passive BLE scan burst (ideal for Glance Widget tap-to-refresh).
     * Exits immediately once a valid 0x4351 packet is persisted, propagates real registration
     * failures as [ScanBurstOutcome.Error], or returns [ScanBurstOutcome.NoAdvertisementFound].
     */
    @SuppressLint("MissingPermission")
    suspend fun runQuickScanBurst(durationSeconds: Int = 6): ScanBurstOutcome {
        val prefs = repository.getCurrentState()
        val savedMac = prefs.targetMacAddress.trim().uppercase()
        val burstSeconds = durationSeconds.coerceIn(3, 15)
        val eventDeferred = CompletableDeferred<QuickBurstEvent>()

        val beginResult = coordinator.startManagedSession(
            caller = ScanCaller.WIDGET,
            mode = BleScanMode.TELEMETRY,
            replaceExisting = true,
            rejectIfBusy = false,
            checkPreconditions = { inspectPlatformPreconditions() },
            onStateProgress = { isRecovering, attemptNumber ->
                _scanState.value = BleScanState.Starting(
                    mode = BleScanMode.TELEMETRY,
                    isRecovering = isRecovering,
                    attemptNumber = attemptNumber,
                    message = if (isRecovering) "Recovering BLE scanner…" else "Starting BLE scanner…"
                )
            },
            onLateScanFailed = { _, errorCode ->
                if (!eventDeferred.isCompleted) {
                    eventDeferred.complete(QuickBurstEvent.LateFailed(errorCode))
                }
            },
            registrar = createPlatformRegistrar(
                caller = ScanCaller.WIDGET,
                mode = BleScanMode.TELEMETRY,
                savedMac = savedMac,
                onFreshPacketPersisted = { persistedAt, mac ->
                    if (!eventDeferred.isCompleted) {
                        eventDeferred.complete(QuickBurstEvent.PacketReceived(persistedAt, mac))
                    }
                }
            )
        )

        val started = when (beginResult) {
            is BleScanCoordinator.BeginResult.Started -> beginResult
            is BleScanCoordinator.BeginResult.PreconditionFailed -> {
                applyPreconditionFailure(beginResult, updateRepository = true)
                return when (beginResult.category) {
                    ScanFailureCategory.PERMISSION_MISSING -> ScanBurstOutcome.PermissionMissing
                    ScanFailureCategory.BLUETOOTH_DISABLED -> ScanBurstOutcome.BluetoothDisabled
                    else -> ScanBurstOutcome.Error(beginResult.descriptor.userMessage)
                }
            }
            is BleScanCoordinator.BeginResult.RateLimited -> {
                applyRateLimitedFailure(beginResult.descriptor, beginResult.cooldownRemainingMs, updateRepository = true)
                return ScanBurstOutcome.Error(
                    message = beginResult.descriptor.userMessage,
                    errorCode = beginResult.descriptor.errorCode
                )
            }
            is BleScanCoordinator.BeginResult.RegistrationFailed -> {
                applyRegistrationFailure(beginResult.descriptor, beginResult.cooldownRemainingMs, updateRepository = true)
                return ScanBurstOutcome.Error(
                    message = beginResult.descriptor.userMessage,
                    errorCode = beginResult.errorCode
                )
            }
            is BleScanCoordinator.BeginResult.FailedToStart -> {
                applyStartException(beginResult.error, updateRepository = true)
                val msg = beginResult.error.message ?: "Unable to start BLE scan"
                return if (beginResult.error is SecurityException) {
                    ScanBurstOutcome.PermissionMissing
                } else {
                    ScanBurstOutcome.Error(msg)
                }
            }
            is BleScanCoordinator.BeginResult.Busy -> {
                return ScanBurstOutcome.Error("BLE scanner is currently busy starting or stopping.")
            }
            is BleScanCoordinator.BeginResult.CoalescedWithActive -> {
                return ScanBurstOutcome.NoAdvertisementFound(savedMac, "Coalesced with active scan")
            }
        }

        val activeSessionId = started.sessionId
        _scanState.value = BleScanState.Scanning(remainingSeconds = burstSeconds, mode = BleScanMode.TELEMETRY)
        repository.recordRefreshOutcome(
            status = RefreshOutcomeStatus.SCANNING,
            message = "Scanning for 0x4351…"
        )
        WidgetUpdater.refreshAll(appContext)

        val event = try {
            withTimeoutOrNull(burstSeconds * 1000L) {
                eventDeferred.await()
            }
        } finally {
            coordinator.stopSessionIfMatches(
                sessionId = activeSessionId,
                reason = "Widget quick scan finished/cancelled"
            )
        }

        val now = System.currentTimeMillis()
        return when (event) {
            is QuickBurstEvent.PacketReceived -> {
                val msg = "Fresh telemetry received (${event.macAddress})"
                _scanState.value = BleScanState.Completed(
                    freshDataReceived = true,
                    message = msg,
                    completedAtMillis = event.persistedAtMillis
                )
                repository.recordRefreshOutcome(
                    status = RefreshOutcomeStatus.FRESH_DATA_RECEIVED,
                    message = msg,
                    timestampMillis = event.persistedAtMillis
                )
                WidgetUpdater.refreshAll(appContext)
                ScanBurstOutcome.FreshDataReceived(event.persistedAtMillis, event.macAddress)
            }

            is QuickBurstEvent.LateFailed -> {
                val resolution = coordinator.handleLateScanFailure(
                    sessionId = activeSessionId,
                    errorCode = event.errorCode,
                    preconditions = inspectPlatformPreconditions()
                )
                val descriptor = resolution.descriptor ?: BleScanErrorCatalog.describeErrorCode(event.errorCode)
                applyRegistrationFailure(descriptor, resolution.cooldownRemainingMs, updateRepository = true)
                ScanBurstOutcome.Error(descriptor.userMessage, event.errorCode)
            }

            null -> {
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
    }

    /**
     * Starts or maintains a controlled continuous BLE discovery session while the Find Your Device
     * screen is active. Runs 25-second low-latency windows separated by a 3-second cooldown so
     * Android's 5-starts-per-30s scan throttle and 30-minute uninterrupted scan downgrade are
     * never triggered, while continuously refreshing RSSI and last-seen values.
     *
     * Calling with [forceRestart] = false when discovery is already active or starting is a safe
     * no-op. Rapid Rescan spam while the scanner is STARTING/STOPPING/recovering is ignored.
     */
    @SuppressLint("MissingPermission")
    override fun startDiscoverySession(clearPrevious: Boolean, forceRestart: Boolean) {
        val currentLifecycle = coordinator.lifecycleState.value
        val currentScan = _scanState.value
        if (currentLifecycle == ScannerLifecycleState.STARTING ||
            currentLifecycle == ScannerLifecycleState.STOPPING ||
            currentScan is BleScanState.Starting ||
            currentScan is BleScanState.Stopping
        ) {
            return
        }

        val cooldownRemaining = coordinator.currentCooldownRemainingMs()
        if (cooldownRemaining > 0L) {
            val descriptor = BleScanErrorCatalog.describeErrorCode(
                BleScanErrorCatalog.SCAN_FAILED_SCANNING_TOO_FREQUENTLY
            )
            _scanState.value = descriptor.toBleScanError(cooldownRemainingMs = cooldownRemaining)
            return
        }

        val preconditions = inspectPlatformPreconditions()
        if (!preconditions.permissionsGranted) {
            stopDiscoverySession()
            _scanState.value = BleScanState.PermissionMissing
            diagnostics.failScanStart("Bluetooth scan permission missing")
            return
        }
        if (!preconditions.bluetoothEnabled) {
            stopDiscoverySession()
            _scanState.value = BleScanState.BluetoothDisabled
            diagnostics.failScanStart("Bluetooth adapter is disabled")
            return
        }

        scope.launch {
            discoveryLoopMutex.withLock {
                val alreadyRunning = discoveryLoopJob?.isActive == true
                if (alreadyRunning && !forceRestart) {
                    return@withLock
                }

                // Reject rapid overlapping restarts while coordinator is mid-transition
                val lifecycleNow = coordinator.lifecycleState.value
                if (lifecycleNow == ScannerLifecycleState.STARTING ||
                    lifecycleNow == ScannerLifecycleState.STOPPING
                ) {
                    return@withLock
                }

                val generation = discoveryGeneration.incrementAndGet()
                val previousJob = discoveryLoopJob
                discoveryLoopJob = null
                if (previousJob != null) {
                    _scanState.value = BleScanState.Stopping(mode = BleScanMode.DISCOVERY)
                    previousJob.cancelAndJoin()
                }
                coordinator.stopActiveSession(
                    reason = if (forceRestart) "Manual discovery rescan" else "Starting discovery session",
                    preconditions = inspectPlatformPreconditions(),
                    predicate = { it == ScanCaller.DISCOVERY }
                )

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
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun runContinuousDiscoveryLoop(generation: Long) {
        var lateRecoveryUsedInLoop = false

        while (scope.isActive && discoveryGeneration.get() == generation) {
            // Spacing guard so rapid manual Rescan taps never trip Android's 5-starts/30s scan throttle
            val elapsedSinceLastStart = System.currentTimeMillis() - lastDiscoveryStartAtMs.get()
            if (elapsedSinceLastStart in 0L until MIN_RESCAN_INTERVAL_MS) {
                _scanState.value = BleScanState.Starting(
                    mode = BleScanMode.DISCOVERY,
                    isRecovering = false,
                    attemptNumber = 1,
                    message = "Preparing BLE scanner…"
                )
                delay(MIN_RESCAN_INTERVAL_MS - elapsedSinceLastStart)
            }
            if (discoveryGeneration.get() != generation) return

            val lateFailureSignal = CompletableDeferred<Int>()

            val beginResult = coordinator.startManagedSession(
                caller = ScanCaller.DISCOVERY,
                mode = BleScanMode.DISCOVERY,
                replaceExisting = true,
                rejectIfBusy = false,
                checkPreconditions = { inspectPlatformPreconditions() },
                onStateProgress = { isRecovering, attemptNumber ->
                    if (discoveryGeneration.get() == generation) {
                        _scanState.value = BleScanState.Starting(
                            mode = BleScanMode.DISCOVERY,
                            isRecovering = isRecovering,
                            attemptNumber = attemptNumber,
                            message = if (isRecovering) {
                                "Recovering BLE scanner registration…"
                            } else {
                                "Starting BLE scanner…"
                            }
                        )
                    }
                },
                onLateScanFailed = { _, errorCode ->
                    if (!lateFailureSignal.isCompleted) {
                        lateFailureSignal.complete(errorCode)
                    }
                },
                registrar = createPlatformRegistrar(
                    caller = ScanCaller.DISCOVERY,
                    mode = BleScanMode.DISCOVERY,
                    savedMac = "",
                    onFreshPacketPersisted = null
                )
            )

            val started = when (beginResult) {
                is BleScanCoordinator.BeginResult.Started -> beginResult
                is BleScanCoordinator.BeginResult.PreconditionFailed -> {
                    applyPreconditionFailure(beginResult, updateRepository = false)
                    return
                }
                is BleScanCoordinator.BeginResult.RateLimited -> {
                    applyRateLimitedFailure(beginResult.descriptor, beginResult.cooldownRemainingMs, updateRepository = false)
                    return
                }
                is BleScanCoordinator.BeginResult.RegistrationFailed -> {
                    applyRegistrationFailure(beginResult.descriptor, beginResult.cooldownRemainingMs, updateRepository = false)
                    return
                }
                is BleScanCoordinator.BeginResult.FailedToStart -> {
                    applyStartException(beginResult.error, updateRepository = false)
                    return
                }
                is BleScanCoordinator.BeginResult.Busy,
                is BleScanCoordinator.BeginResult.CoalescedWithActive -> return
            }

            if (started.recoveredFromFailure) {
                lateRecoveryUsedInLoop = true
            }
            lastDiscoveryStartAtMs.set(System.currentTimeMillis())
            val activeSessionId = started.sessionId
            var displacedByAnotherCaller = false
            var lateErrorCode: Int? = null

            try {
                for (remaining in DISCOVERY_WINDOW_SECONDS downTo 1) {
                    if (discoveryGeneration.get() != generation) break
                    if (lateFailureSignal.isCompleted) {
                        lateErrorCode = lateFailureSignal.getCompleted()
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
                    val late = withTimeoutOrNull(1000L) { lateFailureSignal.await() }
                    if (late != null) {
                        lateErrorCode = late
                        break
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                if (lateErrorCode == null) {
                    coordinator.stopSessionIfMatches(
                        sessionId = activeSessionId,
                        reason = "Discovery scan window ended"
                    )
                }
            }

            if (lateErrorCode != null) {
                val resolution = coordinator.handleLateScanFailure(
                    sessionId = activeSessionId,
                    errorCode = lateErrorCode,
                    preconditions = inspectPlatformPreconditions()
                )
                if (!resolution.wasActiveSession || discoveryGeneration.get() != generation) {
                    return
                }
                if (resolution.canAttemptBoundedRecovery && !lateRecoveryUsedInLoop) {
                    lateRecoveryUsedInLoop = true
                    _scanState.value = BleScanState.Starting(
                        mode = BleScanMode.DISCOVERY,
                        isRecovering = true,
                        attemptNumber = resolution.attemptNumber + 1,
                        message = "Recovering BLE scanner registration…"
                    )
                    val waitMs = if (lateErrorCode == BleScanErrorCatalog.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED) {
                        BleScanCoordinator.DEFAULT_CODE2_RECOVERY_DELAY_MS
                    } else {
                        BleScanCoordinator.DEFAULT_OTHER_RECOVERY_DELAY_MS
                    }
                    delay(waitMs)
                    if (discoveryGeneration.get() != generation) return
                    continue
                } else {
                    val descriptor = resolution.descriptor ?: BleScanErrorCatalog.describeErrorCode(lateErrorCode)
                    applyRegistrationFailure(descriptor, resolution.cooldownRemainingMs, updateRepository = false)
                    return
                }
            }

            // Stop immediately on replacement by Dashboard/Widget or screen exit (no infinite loop)
            if (displacedByAnotherCaller || discoveryGeneration.get() != generation) {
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
                val previousJob = discoveryLoopJob
                discoveryLoopJob = null
                previousJob?.cancelAndJoin()
            }
            val stopped = coordinator.stopActiveSession(
                reason = "Discovery session stopped",
                preconditions = inspectPlatformPreconditions(),
                predicate = { caller -> caller == ScanCaller.DISCOVERY }
            )
            val currentScan = _scanState.value
            val isDiscoveryState = (currentScan is BleScanState.Scanning && currentScan.mode == BleScanMode.DISCOVERY) ||
                (currentScan is BleScanState.Starting && currentScan.mode == BleScanMode.DISCOVERY) ||
                (currentScan is BleScanState.Stopping && currentScan.mode == BleScanMode.DISCOVERY)
            if (stopped || isDiscoveryState) {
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
                    val previousJob = discoveryLoopJob
                    discoveryLoopJob = null
                    previousJob?.cancelAndJoin()
                }
            }
            val stopped = coordinator.stopActiveSession(
                reason = callerFilter?.let { "Stopped by ${it.label}" } ?: "Explicit stop",
                preconditions = inspectPlatformPreconditions(),
                predicate = callerFilter?.let { target -> { caller -> caller == target } }
            )
            if (stopped && (_scanState.value is BleScanState.Scanning || _scanState.value is BleScanState.Starting)) {
                _scanState.value = BleScanState.Idle
            }
        }
    }

    fun stopUiScans() {
        discoveryGeneration.incrementAndGet()
        val uiCallers = setOf(ScanCaller.DASHBOARD, ScanCaller.DISCOVERY, ScanCaller.INSPECTOR)
        scope.launch {
            discoveryLoopMutex.withLock {
                val previousJob = discoveryLoopJob
                discoveryLoopJob = null
                previousJob?.cancelAndJoin()
            }
            val stopped = coordinator.stopActiveSession(
                reason = "UI lifecycle cleared",
                preconditions = inspectPlatformPreconditions(),
                predicate = { caller -> caller in uiCallers }
            )
            if (stopped && (_scanState.value is BleScanState.Scanning || _scanState.value is BleScanState.Starting)) {
                _scanState.value = BleScanState.Idle
            }
        }
    }

    private suspend fun applyPreconditionFailure(
        failure: BleScanCoordinator.BeginResult.PreconditionFailed,
        updateRepository: Boolean
    ) {
        when (failure.category) {
            ScanFailureCategory.PERMISSION_MISSING -> {
                _scanState.value = BleScanState.PermissionMissing
                diagnostics.failScanStart(failure.descriptor.userMessage)
                if (updateRepository) {
                    repository.recordRefreshOutcome(
                        status = RefreshOutcomeStatus.PERMISSION_MISSING,
                        message = "Bluetooth scan permission required"
                    )
                    WidgetUpdater.refreshAll(appContext)
                }
            }
            ScanFailureCategory.BLUETOOTH_DISABLED -> {
                _scanState.value = BleScanState.BluetoothDisabled
                diagnostics.failScanStart(failure.descriptor.userMessage)
                if (updateRepository) {
                    repository.recordRefreshOutcome(
                        status = RefreshOutcomeStatus.BLUETOOTH_OFF,
                        message = "Bluetooth is turned off"
                    )
                    WidgetUpdater.refreshAll(appContext)
                }
            }
            else -> {
                _scanState.value = failure.descriptor.toBleScanError()
                diagnostics.failScanStart(failure.descriptor.userMessage)
                if (updateRepository) {
                    repository.recordRefreshOutcome(RefreshOutcomeStatus.ERROR, failure.descriptor.userMessage)
                    WidgetUpdater.refreshAll(appContext)
                }
            }
        }
    }

    private suspend fun applyRateLimitedFailure(
        descriptor: ScanErrorDescriptor,
        cooldownRemainingMs: Long,
        updateRepository: Boolean
    ) {
        _scanState.value = descriptor.toBleScanError(cooldownRemainingMs = cooldownRemainingMs)
        diagnostics.failScanStart(descriptor.userMessage)
        if (updateRepository) {
            repository.recordRefreshOutcome(RefreshOutcomeStatus.ERROR, descriptor.userMessage)
            WidgetUpdater.refreshAll(appContext)
        }
    }

    private suspend fun applyRegistrationFailure(
        descriptor: ScanErrorDescriptor,
        cooldownRemainingMs: Long,
        updateRepository: Boolean
    ) {
        _scanState.value = descriptor.toBleScanError(cooldownRemainingMs = cooldownRemainingMs)
        diagnostics.failScanStart(descriptor.userMessage)
        if (updateRepository) {
            repository.recordRefreshOutcome(RefreshOutcomeStatus.ERROR, descriptor.userMessage)
            WidgetUpdater.refreshAll(appContext)
        }
    }

    private suspend fun applyStartException(
        error: Throwable,
        updateRepository: Boolean
    ) {
        val msg = if (error is SecurityException) {
            _scanState.value = BleScanState.PermissionMissing
            "Missing Bluetooth scan permission"
        } else {
            val text = error.message ?: "Unable to start BLE scan"
            _scanState.value = BleScanState.Error(
                message = text,
                category = ScanFailureCategory.GENERIC,
                title = "Unable to start BLE scan",
                diagnosticHint = "${error::class.simpleName}: $text",
                canRetry = true
            )
            text
        }
        diagnostics.failScanStart(msg)
        if (updateRepository) {
            repository.recordRefreshOutcome(
                if (error is SecurityException) RefreshOutcomeStatus.PERMISSION_MISSING else RefreshOutcomeStatus.ERROR,
                msg
            )
            WidgetUpdater.refreshAll(appContext)
        }
    }

    private fun ScanErrorDescriptor.toBleScanError(cooldownRemainingMs: Long = 0L): BleScanState.Error =
        BleScanState.Error(
            message = userMessage,
            errorCode = errorCode,
            category = category,
            title = userTitle,
            diagnosticHint = diagnosticExplanation,
            canRetry = canRetry,
            cooldownRemainingMs = cooldownRemainingMs
        )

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
        if (!hasBleScanPermissions()) return
        try {
            scanner.stopScan(callback)
        } catch (e: Exception) {
            BlePipelineLogger.warn("Error stopping BLE scan: ${e.message}")
        }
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
