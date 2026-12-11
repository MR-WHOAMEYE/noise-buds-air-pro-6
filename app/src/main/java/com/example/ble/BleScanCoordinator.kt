package com.example.ble

import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
 * Kept interface-based so [BleScanCoordinator] can be unit-tested deterministically on JVM.
 */
fun interface PlatformScanHandle {
    fun stopPlatformScan()
}

/**
 * Serialized BLE scan lifecycle coordinator backed by a coroutine [Mutex] and monotonic session IDs.
 *
 * Guarantees:
 * - At most one BLE scan session is active at any time.
 * - Start and stop transitions are strictly serialized (cannot interleave or leak callbacks).
 * - Every callback checks [isSessionActive] against its own [sessionId], ignoring late/stale callbacks.
 * - An older scan timeout or cancellation can NEVER stop a newer scan session.
 */
class BleScanCoordinator {

    private val stateMutex = Mutex()
    private val sessionSeq = AtomicLong(0L)

    private data class ActiveSession(
        val sessionId: Long,
        val caller: ScanCaller,
        val mode: BleScanMode,
        val handle: PlatformScanHandle,
        var timeoutJob: Job? = null
    )

    private var activeSession: ActiveSession? = null

    @Volatile
    private var activeSessionId: Long = 0L

    sealed interface BeginResult {
        data class Started(val sessionId: Long) : BeginResult
        data class CoalescedWithActive(
            val activeSessionId: Long,
            val activeCaller: ScanCaller,
            val activeMode: BleScanMode
        ) : BeginResult
        data class FailedToStart(val error: Throwable) : BeginResult
    }

    fun isSessionActive(sessionId: Long): Boolean = sessionId > 0L && activeSessionId == sessionId

    fun currentActiveSessionId(): Long = activeSessionId

    /**
     * Enters a new BLE scan session under [stateMutex].
     *
     * @param replaceExisting When false (used by background service / auto-scan receiver), coalesces
     * with an active scan instead of disrupting it. When true (used by explicit Dashboard, Widget,
     * Discovery, or Inspector requests), cleanly stops and cleans up any active scan first unless
     * [coalesceIfActiveMode] matches the currently active scan mode.
     * @param coalesceIfActiveMode Optional mode guard: when set and the active session is already in
     * this mode, returns [BeginResult.CoalescedWithActive] instead of restarting the scan, while
     * still replacing sessions in any other mode (e.g., TELEMETRY replacing DISCOVERY).
     */
    suspend fun beginSession(
        caller: ScanCaller,
        mode: BleScanMode,
        replaceExisting: Boolean,
        coalesceIfActiveMode: BleScanMode? = null,
        startPlatformScan: (sessionId: Long) -> PlatformScanHandle
    ): BeginResult = withContext(NonCancellable) {
        stateMutex.withLock {
            val current = activeSession
            if (current != null) {
                val shouldCoalesce = !replaceExisting ||
                    (coalesceIfActiveMode != null && current.mode == coalesceIfActiveMode)
                if (shouldCoalesce) {
                    return@withLock BeginResult.CoalescedWithActive(
                        activeSessionId = current.sessionId,
                        activeCaller = current.caller,
                        activeMode = current.mode
                    )
                }
                stopSessionLocked(current, reason = "Replaced by ${caller.label} (${mode.name})")
            }

            val newSessionId = sessionSeq.incrementAndGet()
            // Publish activeSessionId BEFORE invoking platform start so early synchronous callbacks see it
            activeSessionId = newSessionId
            try {
                val handle = startPlatformScan(newSessionId)
                activeSession = ActiveSession(
                    sessionId = newSessionId,
                    caller = caller,
                    mode = mode,
                    handle = handle
                )
                BeginResult.Started(newSessionId)
            } catch (t: Throwable) {
                if (activeSessionId == newSessionId) {
                    activeSessionId = 0L
                }
                activeSession = null
                BeginResult.FailedToStart(t)
            }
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
    suspend fun stopSessionIfMatches(sessionId: Long, reason: String): Boolean =
        withContext(NonCancellable) {
            stateMutex.withLock {
                val current = activeSession
                if (current == null || current.sessionId != sessionId) {
                    return@withLock false
                }
                stopSessionLocked(current, reason)
                true
            }
        }

    /**
     * Stops the active scan unconditionally or when [predicate] matches its [ScanCaller].
     */
    suspend fun stopActiveSession(
        reason: String,
        predicate: ((ScanCaller) -> Boolean)? = null
    ): Boolean =
        withContext(NonCancellable) {
            stateMutex.withLock {
                val current = activeSession ?: return@withLock false
                if (predicate != null && !predicate(current.caller)) {
                    return@withLock false
                }
                stopSessionLocked(current, reason)
                true
            }
        }

    private fun stopSessionLocked(session: ActiveSession, reason: String) {
        activeSession = null
        if (activeSessionId == session.sessionId) {
            activeSessionId = 0L
        }
        session.timeoutJob?.cancel()
        session.timeoutJob = null
        runCatching {
            session.handle.stopPlatformScan()
        }.onFailure { err ->
            BlePipelineLogger.warn("scan_cleanup_error session=${session.sessionId} reason=\"$reason\" err=\"${err.message}\"")
        }
        BlePipelineLogger.debug("scan_stopped session=${session.sessionId} caller=${session.caller.name} reason=\"$reason\"")
    }
}
