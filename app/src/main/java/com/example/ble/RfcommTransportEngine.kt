package com.example.ble

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.job

/**
 * Minimal socket contract wrapping Android's public [android.bluetooth.BluetoothSocket] so
 * timeout safety, cancellation-forced socket closure, secure->insecure fallback, and protocol
 * parsing can all be verified directly on the JVM.
 */
interface RfcommSocketConnection {
    @Throws(IOException::class)
    fun connect()

    @Throws(IOException::class)
    fun write(bytes: ByteArray)

    /**
     * Reads up to [buffer.size] bytes into [buffer]. Returns -1 on end-of-stream.
     */
    @Throws(IOException::class)
    fun read(buffer: ByteArray): Int

    fun close()
}

data class SdpDiscoveryOutcome(
    val uuids: List<String>,
    val status: RfcommSdpStatus,
    val error: String = ""
)

/**
 * Environment boundary for public Android Bluetooth APIs (implemented by
 * [ClassicRfcommBatteryClient] on Android and by fakes in pure-JVM tests).
 */
interface RfcommEnvironment {
    fun isBluetoothEnabled(): Boolean
    fun hasConnectPermission(): Boolean
    fun isTargetDeviceBonded(targetMac: String): Boolean
    suspend fun discoverSdpUuids(targetMac: String, timeoutMs: Long): SdpDiscoveryOutcome
    fun createSecureSocket(targetMac: String, serviceUuid: UUID): RfcommSocketConnection
    fun createInsecureSocket(targetMac: String, serviceUuid: UUID): RfcommSocketConnection
    fun nowMillis(): Long = System.currentTimeMillis()
}

sealed interface RfcommQueryOutcome {
    data class Success(
        val snapshot: RfcommBatterySnapshot,
        val diagnostics: RfcommDiagnosticsSnapshot
    ) : RfcommQueryOutcome

    data class Skipped(
        val reason: String,
        val diagnostics: RfcommDiagnosticsSnapshot
    ) : RfcommQueryOutcome

    data class Failed(
        val reason: String,
        val diagnostics: RfcommDiagnosticsSnapshot
    ) : RfcommQueryOutcome
}

/**
 * Cancellation-safe, single-flight Classic Bluetooth RFCOMM query engine with:
 * - Short-lived socket lifecycle (always closed in finally)
 * - Watchdog-forced socket close on connect timeout (~1.5s), response timeout (~1.5s),
 *   overall deadline, and coroutine cancellation (never assuming InputStream.read supports
 *   setSoTimeout or interrupts on withTimeout alone)
 * - Secure RFCOMM connection with optional insecure UUID-based fallback
 * - Automatic 15s minimum interval + bounded exponential backoff after failures
 * - Manual trigger cooldown bypass while strictly blocking duplicate simultaneous queries
 */
class RfcommTransportEngine(
    private val environment: RfcommEnvironment,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    private val responseTimeoutMs: Long = DEFAULT_RESPONSE_TIMEOUT_MS,
    private val sdpTimeoutMs: Long = DEFAULT_SDP_TIMEOUT_MS,
    private val autoMinIntervalMs: Long = DEFAULT_AUTO_MIN_INTERVAL_MS,
    private val maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS
) {
    private val queryMutex = Mutex()
    private val activeSocketRef = AtomicReference<RfcommSocketConnection?>(null)

    private val _diagnostics = MutableStateFlow(RfcommDiagnosticsSnapshot())
    val diagnostics: StateFlow<RfcommDiagnosticsSnapshot> = _diagnostics.asStateFlow()

    @Volatile
    private var lastAutoEligibleAtMs: Long = 0L

    @Volatile
    private var cooldownUntilMs: Long = 0L

    @Volatile
    private var consecutiveFailures: Int = 0

    @Volatile
    private var lastSuccessfulQueryAtMs: Long = 0L

    @Volatile
    private var cachedSdpMac: String = ""

    @Volatile
    private var cachedSdpUuids: List<String> = emptyList()

    @Volatile
    private var cachedSdpTimestampMs: Long = 0L

    fun isQueryInProgress(): Boolean = queryMutex.isLocked

    /**
     * Immediately closes any currently open RFCOMM socket to unblock a pending connect() or
     * read() without leaking threads.
     */
    fun cancelActiveSocket() {
        val socket = activeSocketRef.getAndSet(null) ?: return
        runCatching { socket.close() }
    }

    /**
     * Clears cached SDP UUIDs and backoff when the user switches target MAC address.
     */
    fun resetForTargetChange(newTargetMac: String) {
        cancelActiveSocket()
        cachedSdpMac = ""
        cachedSdpUuids = emptyList()
        cachedSdpTimestampMs = 0L
        consecutiveFailures = 0
        cooldownUntilMs = 0L
        lastAutoEligibleAtMs = 0L
        _diagnostics.value = RfcommDiagnosticsSnapshot(
            targetMacAddress = newTargetMac.trim().uppercase()
        )
    }

    /**
     * Executes a single bounded RFCOMM telemetry query on [ioDispatcher].
     *
     * - Never runs two queries concurrently (`tryLock` immediately rejects duplicate simultaneous
     *   requests even for manual refreshes).
     * - Enforces 15s minimum interval and exponential backoff for automatic triggers.
     * - Manual triggers (`isManual = true`) bypass automatic cooldown/backoff.
     */
    suspend fun executeQuery(
        targetMacAddress: String,
        isManual: Boolean = false
    ): RfcommQueryOutcome {
        val normMac = targetMacAddress.trim().uppercase()
        if (!queryMutex.tryLock()) {
            return RfcommQueryOutcome.Skipped(
                reason = "RFCOMM query already in progress",
                diagnostics = _diagnostics.value
            )
        }

        try {
            val nowStart = environment.nowMillis()

            // Rate-limit / backoff gate for automatic triggers only
            if (!isManual) {
                val effectiveCooldownUntil = maxOf(
                    cooldownUntilMs,
                    if (lastAutoEligibleAtMs > 0L) lastAutoEligibleAtMs + autoMinIntervalMs else 0L
                )
                if (nowStart < effectiveCooldownUntil) {
                    val remaining = effectiveCooldownUntil - nowStart
                    val snap = _diagnostics.value.copy(
                        targetMacAddress = normMac,
                        connectionStatus = RfcommConnectionStatus.RATE_LIMITED,
                        cooldownUntilTimestamp = effectiveCooldownUntil
                    )
                    _diagnostics.value = snap
                    return RfcommQueryOutcome.Skipped(
                        reason = "RFCOMM cooldown active (${remaining}ms remaining)",
                        diagnostics = snap
                    )
                }
            }

            // 1. Validate target MAC
            if (!NoiseBleDecoder.isValidMacAddress(normMac)) {
                val snap = _diagnostics.value.copy(
                    targetMacAddress = normMac,
                    connectionStatus = RfcommConnectionStatus.UNAVAILABLE,
                    lastConnectionError = "No valid target Bluetooth MAC configured"
                )
                _diagnostics.value = snap
                return RfcommQueryOutcome.Failed("Invalid target MAC", snap)
            }

            // 2. Permission check
            val hasPerm = environment.hasConnectPermission()
            if (!hasPerm) {
                val snap = _diagnostics.value.copy(
                    targetMacAddress = normMac,
                    hasConnectPermission = false,
                    isBluetoothEnabled = runCatching { environment.isBluetoothEnabled() }.getOrDefault(false),
                    isTargetBonded = false,
                    connectionStatus = RfcommConnectionStatus.PERMISSION_DENIED,
                    lastConnectionError = "BLUETOOTH_CONNECT permission not granted"
                )
                _diagnostics.value = snap
                return RfcommQueryOutcome.Failed("BLUETOOTH_CONNECT permission denied", snap)
            }

            // 3. Bluetooth enabled check
            val btEnabled = environment.isBluetoothEnabled()
            if (!btEnabled) {
                val snap = _diagnostics.value.copy(
                    targetMacAddress = normMac,
                    hasConnectPermission = true,
                    isBluetoothEnabled = false,
                    isTargetBonded = false,
                    connectionStatus = RfcommConnectionStatus.BLUETOOTH_DISABLED,
                    lastConnectionError = "Bluetooth adapter is disabled"
                )
                _diagnostics.value = snap
                return RfcommQueryOutcome.Failed("Bluetooth is disabled", snap)
            }

            // 4. Bonded device check
            val isBonded = try {
                environment.isTargetDeviceBonded(normMac)
            } catch (se: SecurityException) {
                val snap = _diagnostics.value.copy(
                    targetMacAddress = normMac,
                    hasConnectPermission = false,
                    isBluetoothEnabled = true,
                    isTargetBonded = false,
                    connectionStatus = RfcommConnectionStatus.PERMISSION_DENIED,
                    lastConnectionError = se.message ?: "Bluetooth permission denied"
                )
                _diagnostics.value = snap
                return RfcommQueryOutcome.Failed("Bluetooth permission denied", snap)
            }

            if (!isBonded) {
                val snap = _diagnostics.value.copy(
                    targetMacAddress = normMac,
                    hasConnectPermission = true,
                    isBluetoothEnabled = true,
                    isTargetBonded = false,
                    connectionStatus = RfcommConnectionStatus.DEVICE_NOT_BONDED,
                    lastConnectionError = "Target $normMac is not paired/bonded in Android Bluetooth settings"
                )
                _diagnostics.value = snap
                return RfcommQueryOutcome.Failed("Target device not bonded", snap)
            }

            // 5. SDP UUID discovery (cached when fresh and target UUID was already found)
            val useCachedSdp = cachedSdpMac.equals(normMac, ignoreCase = true) &&
                cachedSdpUuids.any { it.equals(RfcommBatteryProtocol.SERVICE_UUID_STRING, ignoreCase = true) } &&
                (nowStart - cachedSdpTimestampMs) in 0L..SDP_CACHE_TTL_MS

            val sdpOutcome: SdpDiscoveryOutcome = if (useCachedSdp) {
                SdpDiscoveryOutcome(
                    uuids = cachedSdpUuids,
                    status = RfcommSdpStatus.FOUND_TARGET_UUID
                )
            } else {
                _diagnostics.value = _diagnostics.value.copy(
                    targetMacAddress = normMac,
                    hasConnectPermission = true,
                    isBluetoothEnabled = true,
                    isTargetBonded = true,
                    sdpStatus = RfcommSdpStatus.DISCOVERING
                )
                val discovered = environment.discoverSdpUuids(normMac, sdpTimeoutMs)
                cachedSdpMac = normMac
                cachedSdpUuids = discovered.uuids
                cachedSdpTimestampMs = environment.nowMillis()
                discovered
            }

            val selection = RfcommSdpUuidSelector.selectTelemetryUuid(sdpOutcome.uuids)
            val resolvedSdpStatus = when {
                selection.expectedUuidFound -> RfcommSdpStatus.FOUND_TARGET_UUID
                sdpOutcome.status == RfcommSdpStatus.UNAVAILABLE -> RfcommSdpStatus.UNAVAILABLE
                selection.normalizedDiscoveredUuids.isEmpty() -> RfcommSdpStatus.CACHED_FALLBACK
                else -> RfcommSdpStatus.UUID_NOT_FOUND
            }

            // Always attempt ONLY the configured vendor UUID (even on stale/empty cache)
            val connectUuid = UUID.fromString(selection.selectedConnectUuid)

            // 6. Execute blocking connect -> query -> framed read on Dispatchers.IO with strict watchdog & cancellation safety
            return withContext(ioDispatcher) {
                runSocketSession(
                    targetMac = normMac,
                    connectUuid = connectUuid,
                    selection = selection,
                    sdpStatus = resolvedSdpStatus,
                    sdpError = sdpOutcome.error,
                    queryStartedAt = environment.nowMillis()
                )
            }
        } finally {
            cancelActiveSocket()
            queryMutex.unlock()
        }
    }

    private suspend fun runSocketSession(
        targetMac: String,
        connectUuid: UUID,
        selection: RfcommSdpUuidSelector.SdpSelectionResult,
        sdpStatus: RfcommSdpStatus,
        sdpError: String,
        queryStartedAt: Long
    ): RfcommQueryOutcome {
        val parentJob = coroutineContext.job
        val cancelRegistration = parentJob.invokeOnCompletion {
            cancelActiveSocket()
        }

        val attemptTimestamp = environment.nowMillis()
        _diagnostics.value = _diagnostics.value.copy(
            targetMacAddress = targetMac,
            hasConnectPermission = true,
            isBluetoothEnabled = true,
            isTargetBonded = true,
            sdpStatus = sdpStatus,
            discoveredUuids = selection.normalizedDiscoveredUuids,
            expectedUuidFound = selection.expectedUuidFound,
            channelMappingVerified = false, // Android public UUID API does not expose verified channel number
            lastDiscoveryTimestamp = cachedSdpTimestampMs,
            connectionStatus = RfcommConnectionStatus.CONNECTING,
            connectionMethod = RfcommConnectionMethod.NONE,
            lastConnectionAttemptAt = attemptTimestamp,
            lastQueryTimestamp = queryStartedAt,
            lastConnectionError = sdpError
        )

        try {
            // Step A: Secure RFCOMM connection with optional insecure UUID-based fallback
            val connectResult = connectWithFallback(targetMac, connectUuid)
            if (connectResult !is ConnectOutcome.Connected) {
                val failInfo = connectResult as ConnectOutcome.Failed
                return recordFailure(
                    status = if (failInfo.timedOut) RfcommConnectionStatus.TIMEOUT else RfcommConnectionStatus.UNAVAILABLE,
                    method = failInfo.lastMethodAttempted,
                    error = failInfo.error,
                    queryStartedAt = queryStartedAt,
                    accumulator = null
                )
            }

            val socket = connectResult.socket
            val method = connectResult.method

            _diagnostics.value = _diagnostics.value.copy(
                connectionStatus = RfcommConnectionStatus.QUERYING,
                connectionMethod = method,
                lastConnectionError = ""
            )

            // Step B: Send 6-byte query command (03 08 00 02 01 24) and read framed responses
            // under a strict response timeout watchdog that closes the socket to unblock InputStream.read()
            val timedOut = AtomicBoolean(false)
            val watchdogJob = CoroutineScope(ioDispatcher).launch {
                delay(responseTimeoutMs)
                timedOut.set(true)
                cancelActiveSocket()
            }

            val accumulator = RfcommStreamAccumulator(expectedTargetMac = targetMac)
            var streamError: String? = null

            try {
                socket.write(RfcommBatteryProtocol.QUERY_COMMAND_BYTES)

                val readBuffer = ByteArray(256)
                while (!accumulator.isComplete && !accumulator.identityMismatchDetected && !accumulator.bufferOverflowed) {
                    if (!parentJob.isActive) {
                        throw CancellationException("RFCOMM query cancelled")
                    }
                    val bytesRead = socket.read(readBuffer)
                    if (bytesRead < 0) {
                        // End-of-stream before both identity and battery frames completed
                        break
                    }
                    if (bytesRead == 0) {
                        continue
                    }
                    val status = accumulator.feed(readBuffer, 0, bytesRead)
                    if (status == RfcommStreamAccumulator.FeedStatus.COMPLETE ||
                        status == RfcommStreamAccumulator.FeedStatus.IDENTITY_MISMATCH ||
                        status == RfcommStreamAccumulator.FeedStatus.BUFFER_OVERFLOW
                    ) {
                        break
                    }
                }
            } catch (ce: CancellationException) {
                cancelActiveSocket()
                throw ce
            } catch (e: IOException) {
                if (!timedOut.get() && parentJob.isActive) {
                    streamError = e.message ?: "RFCOMM I/O error"
                }
            } finally {
                watchdogJob.cancel()
                closeSocketSafely(socket)
            }

            if (!parentJob.isActive) {
                throw CancellationException("RFCOMM query cancelled")
            }

            val finishedAt = environment.nowMillis()
            val validatedSnapshot = accumulator.buildValidatedSnapshot(
                queryStartedAt = queryStartedAt,
                receivedAt = finishedAt
            )

            if (validatedSnapshot != null) {
                consecutiveFailures = 0
                lastSuccessfulQueryAtMs = finishedAt
                lastAutoEligibleAtMs = finishedAt
                cooldownUntilMs = finishedAt + autoMinIntervalMs

                val successSnap = _diagnostics.value.copy(
                    connectionStatus = RfcommConnectionStatus.SUCCESS,
                    connectionMethod = method,
                    channelMappingVerified = false,
                    lastConnectionError = "",
                    lastQueryTimestamp = queryStartedAt,
                    lastSuccessfulQueryTimestamp = finishedAt,
                    queryDurationMs = (finishedAt - queryStartedAt).coerceAtLeast(0L),
                    cooldownUntilTimestamp = cooldownUntilMs,
                    consecutiveFailures = 0,
                    rawQueryFrameHex = RfcommBatteryProtocol.QUERY_COMMAND_HEX,
                    rawStatusFrameHex = accumulator.statusFrameHex,
                    rawIdentificationFrameHex = accumulator.identificationFrameHex,
                    rawBatteryResponseHex = accumulator.batteryFrameHex,
                    lastSnapshot = validatedSnapshot
                )
                _diagnostics.value = successSnap
                return RfcommQueryOutcome.Success(validatedSnapshot, successSnap)
            }

            val failureReason = when {
                timedOut.get() -> "RFCOMM response timed out after ${responseTimeoutMs}ms"
                accumulator.bufferOverflowed -> accumulator.errors.lastOrNull() ?: "RFCOMM buffer overflow"
                accumulator.identityMismatchDetected -> accumulator.errors.lastOrNull() ?: "Device MAC validation failed"
                streamError != null -> streamError
                accumulator.parsedBatteryFrame != null && !accumulator.identityValidated ->
                    "Battery frame rejected: device identification frame missing or unvalidated"
                accumulator.errors.isNotEmpty() -> accumulator.errors.joinToString("; ")
                else -> "Incomplete or empty RFCOMM response stream"
            }

            return recordFailure(
                status = if (timedOut.get()) RfcommConnectionStatus.TIMEOUT else RfcommConnectionStatus.FAILED,
                method = method,
                error = failureReason,
                queryStartedAt = queryStartedAt,
                accumulator = accumulator
            )
        } finally {
            cancelRegistration.dispose()
            cancelActiveSocket()
        }
    }

    private sealed interface ConnectOutcome {
        data class Connected(
            val socket: RfcommSocketConnection,
            val method: RfcommConnectionMethod
        ) : ConnectOutcome

        data class Failed(
            val error: String,
            val timedOut: Boolean,
            val lastMethodAttempted: RfcommConnectionMethod
        ) : ConnectOutcome
    }

    private suspend fun connectWithFallback(
        targetMac: String,
        serviceUuid: UUID
    ): ConnectOutcome {
        // 1. Primary attempt: secure public RFCOMM socket
        val secureResult = attemptSingleConnect(
            method = RfcommConnectionMethod.SECURE,
            factory = { environment.createSecureSocket(targetMac, serviceUuid) }
        )
        if (secureResult is ConnectOutcome.Connected) return secureResult
        val secureFailure = secureResult as ConnectOutcome.Failed

        // Do not retry insecure if coroutine was cancelled
        if (!coroutineContext.job.isActive) {
            throw CancellationException("RFCOMM connect cancelled")
        }

        // 2. Fallback attempt: insecure public UUID-based RFCOMM socket
        val insecureResult = attemptSingleConnect(
            method = RfcommConnectionMethod.INSECURE_FALLBACK,
            factory = { environment.createInsecureSocket(targetMac, serviceUuid) }
        )
        if (insecureResult is ConnectOutcome.Connected) return insecureResult
        val insecureFailure = insecureResult as ConnectOutcome.Failed

        return ConnectOutcome.Failed(
            error = "Secure failed (${secureFailure.error}); Insecure fallback failed (${insecureFailure.error})",
            timedOut = secureFailure.timedOut && insecureFailure.timedOut,
            lastMethodAttempted = RfcommConnectionMethod.INSECURE_FALLBACK
        )
    }

    private suspend fun attemptSingleConnect(
        method: RfcommConnectionMethod,
        factory: () -> RfcommSocketConnection
    ): ConnectOutcome {
        val socket = try {
            factory()
        } catch (se: SecurityException) {
            return ConnectOutcome.Failed(se.message ?: "Bluetooth permission denied", timedOut = false, method)
        } catch (e: Throwable) {
            return ConnectOutcome.Failed(e.message ?: "Unable to create RFCOMM socket", timedOut = false, method)
        }

        activeSocketRef.set(socket)
        val timedOut = AtomicBoolean(false)
        val watchdog = CoroutineScope(ioDispatcher).launch {
            delay(connectTimeoutMs)
            timedOut.set(true)
            closeSocketSafely(socket)
        }

        return try {
            socket.connect()
            watchdog.cancel()
            if (timedOut.get() || !coroutineContext.job.isActive) {
                closeSocketSafely(socket)
                if (!coroutineContext.job.isActive) throw CancellationException("RFCOMM connect cancelled")
                ConnectOutcome.Failed("Connect timed out after ${connectTimeoutMs}ms", timedOut = true, method)
            } else {
                ConnectOutcome.Connected(socket, method)
            }
        } catch (ce: CancellationException) {
            watchdog.cancel()
            closeSocketSafely(socket)
            throw ce
        } catch (e: Throwable) {
            watchdog.cancel()
            closeSocketSafely(socket)
            if (!coroutineContext.job.isActive) throw CancellationException("RFCOMM connect cancelled")
            val msg = if (timedOut.get()) {
                "Connect timed out after ${connectTimeoutMs}ms"
            } else {
                e.message ?: e::class.simpleName ?: "RFCOMM connect failed"
            }
            ConnectOutcome.Failed(msg, timedOut = timedOut.get(), method)
        }
    }

    private fun closeSocketSafely(socket: RfcommSocketConnection) {
        activeSocketRef.compareAndSet(socket, null)
        runCatching { socket.close() }
    }

    private fun recordFailure(
        status: RfcommConnectionStatus,
        method: RfcommConnectionMethod,
        error: String,
        queryStartedAt: Long,
        accumulator: RfcommStreamAccumulator?
    ): RfcommQueryOutcome.Failed {
        val finishedAt = environment.nowMillis()
        consecutiveFailures++
        val backoffMs = computeBackoffMs(consecutiveFailures, autoMinIntervalMs, maxBackoffMs)
        lastAutoEligibleAtMs = finishedAt
        cooldownUntilMs = finishedAt + backoffMs

        val failedSnap = _diagnostics.value.copy(
            connectionStatus = status,
            connectionMethod = method,
            channelMappingVerified = false,
            lastConnectionError = error,
            lastQueryTimestamp = queryStartedAt,
            lastSuccessfulQueryTimestamp = lastSuccessfulQueryAtMs,
            queryDurationMs = (finishedAt - queryStartedAt).coerceAtLeast(0L),
            cooldownUntilTimestamp = cooldownUntilMs,
            consecutiveFailures = consecutiveFailures,
            rawQueryFrameHex = RfcommBatteryProtocol.QUERY_COMMAND_HEX,
            rawStatusFrameHex = accumulator?.statusFrameHex ?: _diagnostics.value.rawStatusFrameHex,
            rawIdentificationFrameHex = accumulator?.identificationFrameHex ?: _diagnostics.value.rawIdentificationFrameHex,
            rawBatteryResponseHex = accumulator?.batteryFrameHex ?: _diagnostics.value.rawBatteryResponseHex
        )
        _diagnostics.value = failedSnap
        return RfcommQueryOutcome.Failed(error, failedSnap)
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS: Long = 1_500L
        const val DEFAULT_RESPONSE_TIMEOUT_MS: Long = 1_500L
        const val DEFAULT_SDP_TIMEOUT_MS: Long = 2_000L
        const val DEFAULT_AUTO_MIN_INTERVAL_MS: Long = 15_000L
        const val DEFAULT_MAX_BACKOFF_MS: Long = 5 * 60 * 1000L
        const val SDP_CACHE_TTL_MS: Long = 10 * 60 * 1000L

        /**
         * Bounded exponential backoff: 15s -> 30s -> 60s -> 120s -> 240s -> 300s cap.
         */
        fun computeBackoffMs(
            consecutiveFailures: Int,
            baseIntervalMs: Long = DEFAULT_AUTO_MIN_INTERVAL_MS,
            maxBackoffMs: Long = DEFAULT_MAX_BACKOFF_MS
        ): Long {
            if (consecutiveFailures <= 0) return baseIntervalMs
            val shift = (consecutiveFailures - 1).coerceAtMost(5)
            val multiplier = 1L shl shift
            return (baseIntervalMs * multiplier).coerceAtMost(maxBackoffMs)
        }
    }
}
