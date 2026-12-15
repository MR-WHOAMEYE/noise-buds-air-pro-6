package com.example.ble

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class ScanCaller(val label: String) {
    DASHBOARD("Dashboard"),
    WIDGET("Widget"),
    DISCOVERY("Discovery"),
    INSPECTOR("BLE Inspector"),
    FOREGROUND_SERVICE("Background Monitor"),
    AUTO_RECEIVER("Bluetooth Auto-Scan")
}

enum class BleScanMode {
    TELEMETRY,
    DISCOVERY
}

/**
 * Abstract handle representing an active platform scan callback/registration.
 * Kept as a `fun interface` so unit tests can construct lightweight handles cleanly, while
 * Android implementations can override [callbackIdentity] to expose the exact ScanCallback identity.
 */
fun interface PlatformScanHandle {
    fun stopPlatformScan()

    fun callbackIdentity(): String = "cb@${Integer.toHexString(System.identityHashCode(this))}"
}

/**
 * Snapshot of platform BLE readiness checked immediately prior to every registration attempt.
 */
data class PlatformPreconditions(
    val bluetoothEnabled: Boolean,
    val permissionsGranted: Boolean,
    val scannerAvailable: Boolean,
    val detail: String = ""
)

/**
 * Single registration hook invoked strictly under [BleScanCoordinator]'s serialized lock.
 * Must create and retain ONE callback bound to [sessionId], call platform `startScan()`, and
 * return the handle that stops that exact callback instance.
 */
fun interface PlatformScanRegistrar {
    fun register(
        sessionId: Long,
        attemptNumber: Int,
        onRegistrationConfirmed: () -> Unit,
        onPlatformScanFailed: (errorCode: Int) -> Unit
    ): PlatformScanHandle
}

/**
 * Centralized, mutex-serialized BLE scanner lifecycle coordinator enforcing:
 * - Explicit lifecycle states: [ScannerLifecycleState.IDLE], [ScannerLifecycleState.STARTING],
 *   [ScannerLifecycleState.SCANNING], [ScannerLifecycleState.STOPPING], [ScannerLifecycleState.FAILED].
 * - Strictly at most ONE active platform scan registration across the entire app.
 * - Idempotent cleanup of the exact active callback instance before releasing its reference or
 *   registering any successor callback.
 * - Never marking a session as [ScannerLifecycleState.SCANNING] before platform registration
 *   passes its confirmation window without an asynchronous `onScanFailed()`.
 * - Bounded, cancellable recovery for recoverable registration failures (especially code 2
 *   `SCAN_FAILED_APPLICATION_REGISTRATION_FAILED`) with zero concurrent recovery attempts.
 * - Enforced cooldown after code 6 (`SCAN_FAILED_SCANNING_TOO_FREQUENTLY`).
 * - Complete immunity to stale/late callbacks or timeouts from obsolete session IDs.
 * - Structured lifecycle diagnostics for every transition.
 */
class BleScanCoordinator(
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val postStopSettleMs: Long = DEFAULT_POST_STOP_SETTLE_MS,
    private val registrationConfirmWindowMs: Long = DEFAULT_REGISTRATION_CONFIRM_WINDOW_MS,
    private val code2RecoveryDelayMs: Long = DEFAULT_CODE2_RECOVERY_DELAY_MS,
    private val otherRecoveryDelayMs: Long = DEFAULT_OTHER_RECOVERY_DELAY_MS,
    private val rateLimitCooldownMs: Long = DEFAULT_RATE_LIMIT_COOLDOWN_MS,
    private val maxRecoveryAttempts: Int = DEFAULT_MAX_RECOVERY_ATTEMPTS
) {

    private val stateMutex = Mutex()
    private val sessionSeq = AtomicLong(0L)
    private val eventSeq = AtomicLong(1L)
    private val transitionBuffer = ArrayDeque<ScannerLifecycleEvent>()

    private class IdempotentHandle(
        private val delegate: PlatformScanHandle
    ) {
        val callbackId: String = delegate.callbackIdentity()
        private val stopped = AtomicBoolean(false)

        /**
         * Guarantees [delegate.stopPlatformScan] is invoked AT MOST ONCE on the exact callback
         * instance. Returns (wasFirstStop, succeeded, errorMessage).
         */
        fun stopOnce(): Triple<Boolean, Boolean, String> {
            if (!stopped.compareAndSet(false, true)) {
                return Triple(false, true, "ALREADY_STOPPED")
            }
            return try {
                delegate.stopPlatformScan()
                Triple(true, true, "STOPPED_OK")
            } catch (t: Throwable) {
                Triple(true, false, "STOPPED_ERROR(${t.message ?: t::class.simpleName})")
            }
        }
    }

    private data class ActiveSession(
        val sessionId: Long,
        val caller: ScanCaller,
        val mode: BleScanMode,
        val attemptNumber: Int,
        val handle: IdempotentHandle,
        var timeoutJob: Job? = null
    )

    private sealed interface RegistrationSignal {
        data object Confirmed : RegistrationSignal
        data class Failed(val errorCode: Int) : RegistrationSignal
    }

    private var activeSession: ActiveSession? = null

    @Volatile
    private var activeSessionId: Long = 0L

    @Volatile
    private var rateLimitCooldownUntilMs: Long = 0L

    private val _lifecycleState = MutableStateFlow(ScannerLifecycleState.IDLE)
    val lifecycleState: StateFlow<ScannerLifecycleState> = _lifecycleState.asStateFlow()

    private val _diagnostics = MutableStateFlow(BleScannerDiagnosticsSnapshot())
    val diagnostics: StateFlow<BleScannerDiagnosticsSnapshot> = _diagnostics.asStateFlow()

    sealed interface BeginResult {
        data class Started(
            val sessionId: Long,
            val attemptNumber: Int = 1,
            val recoveredFromFailure: Boolean = false
        ) : BeginResult

        data class CoalescedWithActive(
            val activeSessionId: Long,
            val activeCaller: ScanCaller,
            val activeMode: BleScanMode
        ) : BeginResult

        data class Busy(
            val currentState: ScannerLifecycleState
        ) : BeginResult

        data class PreconditionFailed(
            val category: ScanFailureCategory,
            val descriptor: ScanErrorDescriptor
        ) : BeginResult

        data class RateLimited(
            val cooldownRemainingMs: Long,
            val descriptor: ScanErrorDescriptor
        ) : BeginResult

        data class RegistrationFailed(
            val errorCode: Int,
            val descriptor: ScanErrorDescriptor,
            val recoveryAttempted: Boolean,
            val cooldownRemainingMs: Long = 0L
        ) : BeginResult

        data class FailedToStart(val error: Throwable) : BeginResult
    }

    data class LateFailureResolution(
        val wasActiveSession: Boolean,
        val caller: ScanCaller? = null,
        val mode: BleScanMode? = null,
        val attemptNumber: Int = 0,
        val descriptor: ScanErrorDescriptor? = null,
        val canAttemptBoundedRecovery: Boolean = false,
        val cooldownRemainingMs: Long = 0L
    )

    fun isSessionActive(sessionId: Long): Boolean = sessionId > 0L && activeSessionId == sessionId

    fun currentActiveSessionId(): Long = activeSessionId

    fun currentCooldownRemainingMs(): Long =
        (rateLimitCooldownUntilMs - clockMillis()).coerceAtLeast(0L)

    /**
     * Backward-compatible fast session entry used by existing coordinator/discovery unit tests.
     */
    suspend fun beginSession(
        caller: ScanCaller,
        mode: BleScanMode,
        replaceExisting: Boolean,
        coalesceIfActiveMode: BleScanMode? = null,
        startPlatformScan: (sessionId: Long) -> PlatformScanHandle
    ): BeginResult = startManagedSession(
        caller = caller,
        mode = mode,
        replaceExisting = replaceExisting,
        coalesceIfActiveMode = coalesceIfActiveMode,
        rejectIfBusy = false,
        skipSettleAndConfirm = true,
        checkPreconditions = {
            PlatformPreconditions(
                bluetoothEnabled = true,
                permissionsGranted = true,
                scannerAvailable = true
            )
        },
        registrar = PlatformScanRegistrar { sessionId, _, _, _ ->
            startPlatformScan(sessionId)
        }
    )

    /**
     * Authoritative centralized scan startup with strict precondition verification, serialized
     * old-session teardown, registration confirmation window, bounded code-2/1/5 recovery,
     * code-6 cooldown enforcement, and cancellation-safe cleanup.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun startManagedSession(
        caller: ScanCaller,
        mode: BleScanMode,
        replaceExisting: Boolean,
        coalesceIfActiveMode: BleScanMode? = null,
        rejectIfBusy: Boolean = false,
        skipSettleAndConfirm: Boolean = false,
        checkPreconditions: () -> PlatformPreconditions,
        onStateProgress: ((isRecovering: Boolean, attemptNumber: Int) -> Unit)? = null,
        onLateScanFailed: ((sessionId: Long, errorCode: Int) -> Unit)? = null,
        registrar: PlatformScanRegistrar
    ): BeginResult {
        if (rejectIfBusy) {
            if (!stateMutex.tryLock()) {
                return BeginResult.Busy(_lifecycleState.value)
            }
        } else {
            stateMutex.lock()
        }

        try {
            val now = clockMillis()

            // 1. Enforce cooldown if Android previously returned SCAN_FAILED_SCANNING_TOO_FREQUENTLY (6)
            val cooldownRemaining = (rateLimitCooldownUntilMs - now).coerceAtLeast(0L)
            if (cooldownRemaining > 0L) {
                val descriptor = BleScanErrorCatalog.describeErrorCode(
                    errorCode = BleScanErrorCatalog.SCAN_FAILED_SCANNING_TOO_FREQUENTLY
                )
                val pre = runCatching { checkPreconditions() }.getOrElse {
                    PlatformPreconditions(bluetoothEnabled = false, permissionsGranted = false, scannerAvailable = false)
                }
                setStateLocked(ScannerLifecycleState.FAILED)
                recordTransitionLocked(
                    sessionId = 0L,
                    caller = caller,
                    mode = mode,
                    state = ScannerLifecycleState.FAILED,
                    preconditions = pre,
                    attemptNumber = 0,
                    callbackId = "",
                    registrationResult = "THROTTLED_COOLDOWN",
                    errorCode = BleScanErrorCatalog.SCAN_FAILED_SCANNING_TOO_FREQUENTLY,
                    stopReason = "",
                    cleanupResult = "NOT_NEEDED",
                    recoveryAttempted = false,
                    recoveryResult = "NONE",
                    detail = "Blocked start during rate-limit cooldown (${cooldownRemaining}ms remaining)",
                    diagnosticExplanation = descriptor.diagnosticExplanation,
                    failureCategory = descriptor.category
                )
                return BeginResult.RateLimited(cooldownRemaining, descriptor)
            }

            // 2. Check existing active session: coalesce or cleanly stop before any new registration
            var hadPriorActiveSession = false
            val existing = activeSession
            if (existing != null) {
                val shouldCoalesce = !replaceExisting ||
                    (coalesceIfActiveMode != null && existing.mode == coalesceIfActiveMode)
                if (shouldCoalesce) {
                    val pre = runCatching { checkPreconditions() }.getOrElse {
                        PlatformPreconditions(bluetoothEnabled = true, permissionsGranted = true, scannerAvailable = true)
                    }
                    recordTransitionLocked(
                        sessionId = existing.sessionId,
                        caller = caller,
                        mode = mode,
                        state = _lifecycleState.value,
                        preconditions = pre,
                        attemptNumber = existing.attemptNumber,
                        callbackId = existing.handle.callbackId,
                        registrationResult = "COALESCED",
                        errorCode = null,
                        stopReason = "",
                        cleanupResult = "NOT_NEEDED",
                        recoveryAttempted = false,
                        recoveryResult = "NONE",
                        detail = "Coalesced with active session #${existing.sessionId} (${existing.caller.label}/${existing.mode.name})"
                    )
                    return BeginResult.CoalescedWithActive(
                        activeSessionId = existing.sessionId,
                        activeCaller = existing.caller,
                        activeMode = existing.mode
                    )
                }

                hadPriorActiveSession = true
                withContext(NonCancellable) {
                    stopSessionLocked(
                        session = existing,
                        reason = "Replaced by ${caller.label} (${mode.name})",
                        preconditions = runCatching { checkPreconditions() }.getOrNull()
                    )
                }

                // Allow Android's asynchronous GATT scanner unregistration to settle before registering a new callback
                val settleMs = if (skipSettleAndConfirm) 0L else postStopSettleMs
                if (settleMs > 0L) {
                    delay(settleMs)
                }
            }

            // 3. Execute attempt 1 (and at most 1 bounded, cancellable recovery attempt if eligible)
            var attemptNumber = 1
            var recoveryAttempted = false

            while (true) {
                // Verify all preconditions fresh before EVERY registration attempt
                val pre = checkPreconditions()
                if (!pre.permissionsGranted) {
                    val descriptor = BleScanErrorCatalog.describePrecondition(
                        ScanFailureCategory.PERMISSION_MISSING,
                        pre.detail
                    )
                    setStateLocked(ScannerLifecycleState.FAILED)
                    recordTransitionLocked(
                        sessionId = 0L,
                        caller = caller,
                        mode = mode,
                        state = ScannerLifecycleState.FAILED,
                        preconditions = pre,
                        attemptNumber = attemptNumber,
                        callbackId = "",
                        registrationResult = "PRECONDITION_FAILED",
                        errorCode = null,
                        stopReason = "",
                        cleanupResult = "NOT_NEEDED",
                        recoveryAttempted = recoveryAttempted,
                        recoveryResult = if (recoveryAttempted) "FAILED" else "NONE",
                        detail = descriptor.userMessage,
                        diagnosticExplanation = descriptor.diagnosticExplanation,
                        failureCategory = descriptor.category
                    )
                    return BeginResult.PreconditionFailed(ScanFailureCategory.PERMISSION_MISSING, descriptor)
                }
                if (!pre.bluetoothEnabled) {
                    val descriptor = BleScanErrorCatalog.describePrecondition(
                        ScanFailureCategory.BLUETOOTH_DISABLED,
                        pre.detail
                    )
                    setStateLocked(ScannerLifecycleState.FAILED)
                    recordTransitionLocked(
                        sessionId = 0L,
                        caller = caller,
                        mode = mode,
                        state = ScannerLifecycleState.FAILED,
                        preconditions = pre,
                        attemptNumber = attemptNumber,
                        callbackId = "",
                        registrationResult = "PRECONDITION_FAILED",
                        errorCode = null,
                        stopReason = "",
                        cleanupResult = "NOT_NEEDED",
                        recoveryAttempted = recoveryAttempted,
                        recoveryResult = if (recoveryAttempted) "FAILED" else "NONE",
                        detail = descriptor.userMessage,
                        diagnosticExplanation = descriptor.diagnosticExplanation,
                        failureCategory = descriptor.category
                    )
                    return BeginResult.PreconditionFailed(ScanFailureCategory.BLUETOOTH_DISABLED, descriptor)
                }
                if (!pre.scannerAvailable) {
                    val descriptor = BleScanErrorCatalog.describePrecondition(
                        ScanFailureCategory.SCANNER_UNAVAILABLE,
                        pre.detail
                    )
                    setStateLocked(ScannerLifecycleState.FAILED)
                    recordTransitionLocked(
                        sessionId = 0L,
                        caller = caller,
                        mode = mode,
                        state = ScannerLifecycleState.FAILED,
                        preconditions = pre,
                        attemptNumber = attemptNumber,
                        callbackId = "",
                        registrationResult = "PRECONDITION_FAILED",
                        errorCode = null,
                        stopReason = "",
                        cleanupResult = "NOT_NEEDED",
                        recoveryAttempted = recoveryAttempted,
                        recoveryResult = if (recoveryAttempted) "FAILED" else "NONE",
                        detail = descriptor.userMessage,
                        diagnosticExplanation = descriptor.diagnosticExplanation,
                        failureCategory = descriptor.category
                    )
                    return BeginResult.PreconditionFailed(ScanFailureCategory.SCANNER_UNAVAILABLE, descriptor)
                }

                // Invariant check: no prior active session may exist before registering a new callback
                check(activeSession == null) { "Previous BLE scan session was not cleaned up before registration" }

                setStateLocked(ScannerLifecycleState.STARTING)
                onStateProgress?.invoke(attemptNumber > 1, attemptNumber)

                val newSessionId = sessionSeq.incrementAndGet()
                val registrationSignal = CompletableDeferred<RegistrationSignal>()
                val startupWindowClosed = AtomicBoolean(false)

                // Publish activeSessionId BEFORE platform startScan so early callbacks pass session check
                activeSessionId = newSessionId

                val rawHandle = try {
                    registrar.register(
                        sessionId = newSessionId,
                        attemptNumber = attemptNumber,
                        onRegistrationConfirmed = {
                            if (activeSessionId == newSessionId && !registrationSignal.isCompleted) {
                                registrationSignal.complete(RegistrationSignal.Confirmed)
                            }
                        },
                        onPlatformScanFailed = { errorCode ->
                            if (activeSessionId != newSessionId) return@register
                            if (!startupWindowClosed.get() && !registrationSignal.isCompleted) {
                                registrationSignal.complete(RegistrationSignal.Failed(errorCode))
                            } else {
                                onLateScanFailed?.invoke(newSessionId, errorCode)
                            }
                        }
                    )
                } catch (t: Throwable) {
                    if (activeSessionId == newSessionId) {
                        activeSessionId = 0L
                    }
                    activeSession = null
                    setStateLocked(ScannerLifecycleState.FAILED)
                    recordTransitionLocked(
                        sessionId = newSessionId,
                        caller = caller,
                        mode = mode,
                        state = ScannerLifecycleState.FAILED,
                        preconditions = pre,
                        attemptNumber = attemptNumber,
                        callbackId = "",
                        registrationResult = "START_EXCEPTION",
                        errorCode = null,
                        stopReason = "",
                        cleanupResult = "NOT_NEEDED",
                        recoveryAttempted = recoveryAttempted,
                        recoveryResult = if (recoveryAttempted) "FAILED" else "NONE",
                        detail = t.message ?: t::class.simpleName ?: "startScan() threw exception",
                        diagnosticExplanation = "Platform startScan() threw ${t::class.simpleName}: ${t.message}",
                        failureCategory = if (t is SecurityException) {
                            ScanFailureCategory.PERMISSION_MISSING
                        } else {
                            ScanFailureCategory.GENERIC
                        }
                    )
                    return BeginResult.FailedToStart(t)
                }

                val managedHandle = IdempotentHandle(rawHandle)
                val session = ActiveSession(
                    sessionId = newSessionId,
                    caller = caller,
                    mode = mode,
                    attemptNumber = attemptNumber,
                    handle = managedHandle
                )
                activeSession = session

                recordTransitionLocked(
                    sessionId = newSessionId,
                    caller = caller,
                    mode = mode,
                    state = ScannerLifecycleState.STARTING,
                    preconditions = pre,
                    attemptNumber = attemptNumber,
                    callbackId = managedHandle.callbackId,
                    registrationResult = "ASYNC_PENDING",
                    errorCode = null,
                    stopReason = "",
                    cleanupResult = "NONE",
                    recoveryAttempted = recoveryAttempted,
                    recoveryResult = if (recoveryAttempted) "IN_PROGRESS" else "NONE",
                    detail = "Registered ${managedHandle.callbackId} (attempt #$attemptNumber); awaiting confirmation"
                )

                // Wait for platform async acceptance or immediate onScanFailed without leaving callback leaked on cancel
                val earlySignal = try {
                    val confirmMs = if (skipSettleAndConfirm) 0L else registrationConfirmWindowMs
                    when {
                        registrationSignal.isCompleted -> registrationSignal.getCompleted()
                        confirmMs > 0L -> withTimeoutOrNull(confirmMs) { registrationSignal.await() }
                        else -> null
                    }
                } catch (ce: CancellationException) {
                    startupWindowClosed.set(true)
                    withContext(NonCancellable) {
                        stopSessionLocked(
                            session = session,
                            reason = "Cancelled while starting/recovering",
                            preconditions = pre,
                            recoveryAttempted = recoveryAttempted,
                            recoveryResult = if (recoveryAttempted) "CANCELLED" else "NONE"
                        )
                    }
                    throw ce
                }

                startupWindowClosed.set(true)

                // Check one last time if onScanFailed completed right as the window closed
                val finalSignal = earlySignal ?: if (registrationSignal.isCompleted) {
                    registrationSignal.getCompleted()
                } else {
                    null
                }

                if (finalSignal !is RegistrationSignal.Failed) {
                    // Registration accepted! Now transition STARTING -> SCANNING
                    setStateLocked(ScannerLifecycleState.SCANNING)
                    recordTransitionLocked(
                        sessionId = newSessionId,
                        caller = caller,
                        mode = mode,
                        state = ScannerLifecycleState.SCANNING,
                        preconditions = pre,
                        attemptNumber = attemptNumber,
                        callbackId = managedHandle.callbackId,
                        registrationResult = if (finalSignal is RegistrationSignal.Confirmed) {
                            "ACCEPTED_CONFIRMED"
                        } else {
                            "ACCEPTED"
                        },
                        errorCode = null,
                        stopReason = "",
                        cleanupResult = "NONE",
                        recoveryAttempted = recoveryAttempted,
                        recoveryResult = if (recoveryAttempted) "SUCCEEDED" else "NONE",
                        detail = if (recoveryAttempted) {
                            "Recovered BLE scanner registration on attempt #$attemptNumber (${managedHandle.callbackId})"
                        } else {
                            "BLE scanner active (${managedHandle.callbackId})"
                        }
                    )
                    return BeginResult.Started(
                        sessionId = newSessionId,
                        attemptNumber = attemptNumber,
                        recoveredFromFailure = recoveryAttempted
                    )
                }

                // Registration FAILED asynchronously with errorCode!
                val errorCode = finalSignal.errorCode
                val cleanupOk = withContext(NonCancellable) {
                    stopSessionLocked(
                        session = session,
                        reason = "onScanFailed($errorCode) during startup",
                        preconditions = pre,
                        errorCode = errorCode,
                        targetStateAfterStop = ScannerLifecycleState.FAILED
                    )
                }

                var enforcedCooldownMs = 0L
                if (errorCode == BleScanErrorCatalog.SCAN_FAILED_SCANNING_TOO_FREQUENTLY) {
                    rateLimitCooldownUntilMs = clockMillis() + rateLimitCooldownMs
                    enforcedCooldownMs = rateLimitCooldownMs
                }

                val initialDescriptor = BleScanErrorCatalog.describeErrorCode(
                    errorCode = errorCode,
                    hadPriorActiveSession = hadPriorActiveSession,
                    cleanupSucceeded = cleanupOk,
                    recoveryAttempted = recoveryAttempted,
                    recoveryFailed = recoveryAttempted
                )

                val shouldRecover = initialDescriptor.allowsBoundedRecovery &&
                    attemptNumber <= maxRecoveryAttempts &&
                    maxRecoveryAttempts > 0

                if (shouldRecover) {
                    recoveryAttempted = true
                    attemptNumber += 1

                    val recoveryDescriptor = BleScanErrorCatalog.describeErrorCode(
                        errorCode = errorCode,
                        hadPriorActiveSession = hadPriorActiveSession,
                        cleanupSucceeded = cleanupOk,
                        recoveryAttempted = true,
                        recoveryFailed = false
                    )
                    setStateLocked(ScannerLifecycleState.STARTING)
                    recordTransitionLocked(
                        sessionId = newSessionId,
                        caller = caller,
                        mode = mode,
                        state = ScannerLifecycleState.STARTING,
                        preconditions = pre,
                        attemptNumber = attemptNumber,
                        callbackId = managedHandle.callbackId,
                        registrationResult = "FAILED(code=$errorCode)",
                        errorCode = errorCode,
                        stopReason = "onScanFailed($errorCode) cleanup before bounded recovery",
                        cleanupResult = if (cleanupOk) "STOPPED_OK" else "STOPPED_ERROR",
                        recoveryAttempted = true,
                        recoveryResult = "IN_PROGRESS",
                        detail = "Cleaned up ${managedHandle.callbackId}; starting bounded recovery attempt #$attemptNumber",
                        diagnosticExplanation = recoveryDescriptor.diagnosticExplanation,
                        failureCategory = recoveryDescriptor.category
                    )

                    onStateProgress?.invoke(true, attemptNumber)

                    val waitMs = if (errorCode == BleScanErrorCatalog.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED) {
                        code2RecoveryDelayMs
                    } else {
                        otherRecoveryDelayMs
                    }
                    try {
                        if (waitMs > 0L) {
                            delay(waitMs)
                        }
                    } catch (ce: CancellationException) {
                        setStateLocked(ScannerLifecycleState.IDLE)
                        recordTransitionLocked(
                            sessionId = newSessionId,
                            caller = caller,
                            mode = mode,
                            state = ScannerLifecycleState.IDLE,
                            preconditions = pre,
                            attemptNumber = attemptNumber,
                            callbackId = "",
                            registrationResult = "RECOVERY_CANCELLED",
                            errorCode = errorCode,
                            stopReason = "Cancelled during recovery wait",
                            cleanupResult = "STOPPED_OK",
                            recoveryAttempted = true,
                            recoveryResult = "CANCELLED",
                            detail = "Recovery cancelled before attempt #$attemptNumber"
                        )
                        throw ce
                    }
                    continue
                }

                // Final failure (no more recovery attempts allowed)
                val finalDescriptor = BleScanErrorCatalog.describeErrorCode(
                    errorCode = errorCode,
                    hadPriorActiveSession = hadPriorActiveSession,
                    cleanupSucceeded = cleanupOk,
                    recoveryAttempted = recoveryAttempted,
                    recoveryFailed = recoveryAttempted
                )
                setStateLocked(ScannerLifecycleState.FAILED)
                recordTransitionLocked(
                    sessionId = newSessionId,
                    caller = caller,
                    mode = mode,
                    state = ScannerLifecycleState.FAILED,
                    preconditions = pre,
                    attemptNumber = attemptNumber,
                    callbackId = managedHandle.callbackId,
                    registrationResult = "FAILED(code=$errorCode)",
                    errorCode = errorCode,
                    stopReason = "onScanFailed($errorCode)",
                    cleanupResult = if (cleanupOk) "STOPPED_OK" else "STOPPED_ERROR",
                    recoveryAttempted = recoveryAttempted,
                    recoveryResult = if (recoveryAttempted) "FAILED" else "NONE",
                    detail = finalDescriptor.userMessage,
                    diagnosticExplanation = finalDescriptor.diagnosticExplanation,
                    failureCategory = finalDescriptor.category
                )
                return BeginResult.RegistrationFailed(
                    errorCode = errorCode,
                    descriptor = finalDescriptor,
                    recoveryAttempted = recoveryAttempted,
                    cooldownRemainingMs = enforcedCooldownMs
                )
            }
        } finally {
            stateMutex.unlock()
        }
    }

    /**
     * Handles an asynchronous `onScanFailed(errorCode)` delivered AFTER the initial startup
     * confirmation window elapsed. Ignores stale session IDs, cleans up the exact callback,
     * updates diagnostics, and indicates whether a single bounded recovery is eligible.
     */
    suspend fun handleLateScanFailure(
        sessionId: Long,
        errorCode: Int,
        preconditions: PlatformPreconditions
    ): LateFailureResolution = withContext(NonCancellable) {
        stateMutex.withLock {
            val current = activeSession
            if (current == null || current.sessionId != sessionId) {
                return@withLock LateFailureResolution(wasActiveSession = false)
            }

            val cleanupOk = stopSessionLocked(
                session = current,
                reason = "Late onScanFailed($errorCode)",
                preconditions = preconditions,
                errorCode = errorCode,
                targetStateAfterStop = ScannerLifecycleState.FAILED
            )

            var enforcedCooldownMs = 0L
            if (errorCode == BleScanErrorCatalog.SCAN_FAILED_SCANNING_TOO_FREQUENTLY) {
                rateLimitCooldownUntilMs = clockMillis() + rateLimitCooldownMs
                enforcedCooldownMs = rateLimitCooldownMs
            }

            val descriptor = BleScanErrorCatalog.describeErrorCode(
                errorCode = errorCode,
                hadPriorActiveSession = true,
                cleanupSucceeded = cleanupOk,
                recoveryAttempted = current.attemptNumber > 1,
                recoveryFailed = current.attemptNumber > 1
            )
            val canRecover = descriptor.allowsBoundedRecovery &&
                current.attemptNumber <= maxRecoveryAttempts &&
                maxRecoveryAttempts > 0

            recordTransitionLocked(
                sessionId = current.sessionId,
                caller = current.caller,
                mode = current.mode,
                state = ScannerLifecycleState.FAILED,
                preconditions = preconditions,
                attemptNumber = current.attemptNumber,
                callbackId = current.handle.callbackId,
                registrationResult = "LATE_FAILED(code=$errorCode)",
                errorCode = errorCode,
                stopReason = "Late onScanFailed($errorCode)",
                cleanupResult = if (cleanupOk) "STOPPED_OK" else "STOPPED_ERROR",
                recoveryAttempted = current.attemptNumber > 1,
                recoveryResult = if (current.attemptNumber > 1) "FAILED" else "NONE",
                detail = descriptor.userMessage,
                diagnosticExplanation = descriptor.diagnosticExplanation,
                failureCategory = descriptor.category
            )

            LateFailureResolution(
                wasActiveSession = true,
                caller = current.caller,
                mode = current.mode,
                attemptNumber = current.attemptNumber,
                descriptor = descriptor,
                canAttemptBoundedRecovery = canRecover,
                cooldownRemainingMs = enforcedCooldownMs
            )
        }
    }

    suspend fun attachTimeoutJob(sessionId: Long, job: Job) {
        stateMutex.withLock {
            val current = activeSession
            if (current != null && current.sessionId == sessionId) {
                current.timeoutJob?.cancel()
                current.timeoutJob = job
            } else {
                job.cancel()
            }
        }
    }

    /**
     * Stops the active scan ONLY if its ID equals [sessionId].
     * Prevents an older timeout or finally block from stopping a newer scan session.
     */
    suspend fun stopSessionIfMatches(
        sessionId: Long,
        reason: String,
        preconditions: PlatformPreconditions? = null
    ): Boolean = withContext(NonCancellable) {
        stateMutex.withLock {
            val current = activeSession
            if (current == null || current.sessionId != sessionId) {
                return@withLock false
            }
            stopSessionLocked(current, reason, preconditions)
            true
        }
    }

    /**
     * Stops the active scan unconditionally or when [predicate] matches its [ScanCaller].
     */
    suspend fun stopActiveSession(
        reason: String,
        preconditions: PlatformPreconditions? = null,
        predicate: ((ScanCaller) -> Boolean)? = null
    ): Boolean = withContext(NonCancellable) {
        stateMutex.withLock {
            val current = activeSession ?: return@withLock false
            if (predicate != null && !predicate(current.caller)) {
                return@withLock false
            }
            stopSessionLocked(current, reason, preconditions)
            true
        }
    }

    /**
     * Clears any active session when Bluetooth turns OFF externally (e.g. Quick Settings toggle).
     * Guarantees cleanup runs and lifecycle returns cleanly to [ScannerLifecycleState.IDLE].
     */
    suspend fun handleBluetoothDisabled(reason: String = "Bluetooth adapter turned off"): Boolean =
        withContext(NonCancellable) {
            stateMutex.withLock {
                val current = activeSession
                rateLimitCooldownUntilMs = 0L
                if (current == null) {
                    setStateLocked(ScannerLifecycleState.IDLE)
                    return@withLock false
                }
                stopSessionLocked(
                    session = current,
                    reason = reason,
                    preconditions = PlatformPreconditions(
                        bluetoothEnabled = false,
                        permissionsGranted = true,
                        scannerAvailable = false
                    ),
                    targetStateAfterStop = ScannerLifecycleState.IDLE
                )
                true
            }
        }

    fun clearDiagnostics() {
        synchronized(transitionBuffer) {
            transitionBuffer.clear()
        }
        _diagnostics.value = BleScannerDiagnosticsSnapshot(
            lifecycleState = _lifecycleState.value,
            activeSessionId = activeSessionId
        )
    }

    /**
     * Stops the exact active callback first, and releases the callback/session reference
     * ONLY AFTER cleanup completes.
     */
    private fun stopSessionLocked(
        session: ActiveSession,
        reason: String,
        preconditions: PlatformPreconditions? = null,
        errorCode: Int? = null,
        targetStateAfterStop: ScannerLifecycleState = ScannerLifecycleState.IDLE,
        recoveryAttempted: Boolean = false,
        recoveryResult: String = "NONE"
    ): Boolean {
        setStateLocked(ScannerLifecycleState.STOPPING)

        // Prevent further scan results from being processed by this session
        if (activeSessionId == session.sessionId) {
            activeSessionId = 0L
        }
        session.timeoutJob?.cancel()
        session.timeoutJob = null

        // Stop the EXACT registered callback instance BEFORE clearing the session reference
        val (_, cleanupOk, cleanupLabel) = session.handle.stopOnce()

        // Release activeSession reference ONLY AFTER cleanup has finished
        if (activeSession?.sessionId == session.sessionId) {
            activeSession = null
        }

        setStateLocked(targetStateAfterStop)

        val resolvedPre = preconditions ?: PlatformPreconditions(
            bluetoothEnabled = true,
            permissionsGranted = true,
            scannerAvailable = true
        )
        recordTransitionLocked(
            sessionId = session.sessionId,
            caller = session.caller,
            mode = session.mode,
            state = targetStateAfterStop,
            preconditions = resolvedPre,
            attemptNumber = session.attemptNumber,
            callbackId = session.handle.callbackId,
            registrationResult = if (errorCode != null) "STOPPED_AFTER_ERROR($errorCode)" else "STOPPED",
            errorCode = errorCode,
            stopReason = reason,
            cleanupResult = cleanupLabel,
            recoveryAttempted = recoveryAttempted,
            recoveryResult = recoveryResult,
            detail = "Session #${session.sessionId} stopped ($cleanupLabel): $reason"
        )

        if (!cleanupOk) {
            BlePipelineLogger.warn(
                "scan_cleanup_error session=${session.sessionId} cb=${session.handle.callbackId} reason=\"$reason\" result=$cleanupLabel"
            )
        } else {
            BlePipelineLogger.debug(
                "scan_stopped session=${session.sessionId} caller=${session.caller.name} cb=${session.handle.callbackId} reason=\"$reason\""
            )
        }
        return cleanupOk
    }

    private fun setStateLocked(next: ScannerLifecycleState) {
        _lifecycleState.value = next
    }

    private fun recordTransitionLocked(
        sessionId: Long,
        caller: ScanCaller,
        mode: BleScanMode,
        state: ScannerLifecycleState,
        preconditions: PlatformPreconditions,
        attemptNumber: Int,
        callbackId: String,
        registrationResult: String,
        errorCode: Int?,
        stopReason: String,
        cleanupResult: String,
        recoveryAttempted: Boolean,
        recoveryResult: String,
        detail: String,
        diagnosticExplanation: String? = null,
        failureCategory: ScanFailureCategory? = null
    ) {
        val now = clockMillis()
        val event = ScannerLifecycleEvent(
            id = eventSeq.getAndIncrement(),
            timestampMillis = now,
            sessionId = sessionId,
            caller = caller,
            mode = mode,
            lifecycleState = state,
            bluetoothEnabled = preconditions.bluetoothEnabled,
            permissionsGranted = preconditions.permissionsGranted,
            scannerAvailable = preconditions.scannerAvailable,
            attemptNumber = attemptNumber,
            callbackId = callbackId,
            registrationResult = registrationResult,
            errorCode = errorCode,
            stopReason = stopReason,
            cleanupResult = cleanupResult,
            recoveryAttempted = recoveryAttempted,
            recoveryResult = recoveryResult,
            detail = detail
        )

        val snapshotList = synchronized(transitionBuffer) {
            transitionBuffer.addFirst(event)
            while (transitionBuffer.size > MAX_TRANSITION_LOG) {
                transitionBuffer.removeLast()
            }
            transitionBuffer.toList()
        }

        val active = activeSession
        val prev = _diagnostics.value
        _diagnostics.value = BleScannerDiagnosticsSnapshot(
            lifecycleState = state,
            activeSessionId = active?.sessionId ?: 0L,
            activeCaller = active?.caller,
            activeMode = active?.mode,
            activeCallbackId = active?.handle?.callbackId.orEmpty(),
            lastAttemptNumber = attemptNumber,
            lastRegistrationResult = registrationResult,
            lastErrorCode = errorCode ?: if (state == ScannerLifecycleState.SCANNING) null else prev.lastErrorCode,
            lastFailureCategory = failureCategory ?: if (state == ScannerLifecycleState.SCANNING) null else prev.lastFailureCategory,
            lastDiagnosticExplanation = diagnosticExplanation
                ?: if (state == ScannerLifecycleState.SCANNING) "" else prev.lastDiagnosticExplanation,
            lastStopReason = stopReason.ifBlank { prev.lastStopReason },
            lastCleanupResult = if (cleanupResult != "NONE") cleanupResult else prev.lastCleanupResult,
            lastRecoveryAttempted = recoveryAttempted,
            lastRecoveryResult = if (recoveryResult != "NONE") recoveryResult else prev.lastRecoveryResult,
            cooldownUntilMillis = rateLimitCooldownUntilMs,
            recentTransitions = snapshotList
        )
    }

    companion object {
        const val DEFAULT_POST_STOP_SETTLE_MS: Long = 150L
        const val DEFAULT_REGISTRATION_CONFIRM_WINDOW_MS: Long = 150L
        const val DEFAULT_CODE2_RECOVERY_DELAY_MS: Long = 600L
        const val DEFAULT_OTHER_RECOVERY_DELAY_MS: Long = 350L
        const val DEFAULT_RATE_LIMIT_COOLDOWN_MS: Long = 10_000L
        const val DEFAULT_MAX_RECOVERY_ATTEMPTS: Int = 1
        private const val MAX_TRANSITION_LOG: Int = 30
    }
}
