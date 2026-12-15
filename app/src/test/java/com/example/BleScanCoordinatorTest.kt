package com.example

import com.example.ble.BleScanCoordinator
import com.example.ble.BleScanErrorCatalog
import com.example.ble.BleScanMode
import com.example.ble.PlatformPreconditions
import com.example.ble.PlatformScanHandle
import com.example.ble.PlatformScanRegistrar
import com.example.ble.ScanCaller
import com.example.ble.ScanFailureCategory
import com.example.ble.ScannerLifecycleState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class BleScanCoordinatorTest {

    private fun testCoordinator(
        clock: AtomicLong = AtomicLong(1_700_000_000_000L),
        postStopSettleMs: Long = 10L,
        registrationConfirmWindowMs: Long = 35L,
        code2RecoveryDelayMs: Long = 20L,
        otherRecoveryDelayMs: Long = 15L,
        rateLimitCooldownMs: Long = 5_000L,
        maxRecoveryAttempts: Int = 1
    ): BleScanCoordinator = BleScanCoordinator(
        clockMillis = { clock.get() },
        postStopSettleMs = postStopSettleMs,
        registrationConfirmWindowMs = registrationConfirmWindowMs,
        code2RecoveryDelayMs = code2RecoveryDelayMs,
        otherRecoveryDelayMs = otherRecoveryDelayMs,
        rateLimitCooldownMs = rateLimitCooldownMs,
        maxRecoveryAttempts = maxRecoveryAttempts
    )

    private fun readyPreconditions() = PlatformPreconditions(
        bluetoothEnabled = true,
        permissionsGranted = true,
        scannerAvailable = true
    )

    // 1. Starting a scan from IDLE
    @Test
    fun startFromIdle_transitionsIdleToStartingToScanningAndRecordsDiagnostics() = runBlocking {
        val coordinator = testCoordinator()
        assertEquals(ScannerLifecycleState.IDLE, coordinator.lifecycleState.value)

        val progressEvents = mutableListOf<Pair<Boolean, Int>>()
        var stoppedCount = 0

        val result = coordinator.startManagedSession(
            caller = ScanCaller.DISCOVERY,
            mode = BleScanMode.DISCOVERY,
            replaceExisting = true,
            checkPreconditions = { readyPreconditions() },
            onStateProgress = { recovering, attempt ->
                assertEquals(ScannerLifecycleState.STARTING, coordinator.lifecycleState.value)
                progressEvents.add(recovering to attempt)
            },
            registrar = PlatformScanRegistrar { sessionId, _, onConfirmed, _ ->
                onConfirmed()
                object : PlatformScanHandle {
                    override fun stopPlatformScan() {
                        stoppedCount++
                    }

                    override fun callbackIdentity(): String = "FakeCb#$sessionId"
                }
            }
        )

        assertTrue(result is BleScanCoordinator.BeginResult.Started)
        result as BleScanCoordinator.BeginResult.Started
        assertEquals(1, result.attemptNumber)
        assertFalse(result.recoveredFromFailure)
        assertEquals(listOf(false to 1), progressEvents)
        assertEquals(ScannerLifecycleState.SCANNING, coordinator.lifecycleState.value)
        assertTrue(coordinator.isSessionActive(result.sessionId))

        val diag = coordinator.diagnostics.value
        assertEquals(ScannerLifecycleState.SCANNING, diag.lifecycleState)
        assertEquals(result.sessionId, diag.activeSessionId)
        assertEquals("FakeCb#${result.sessionId}", diag.activeCallbackId)
        assertEquals("ACCEPTED_CONFIRMED", diag.lastRegistrationResult)
        assertNull(diag.lastErrorCode)
        assertEquals(0, stoppedCount)

        assertTrue(coordinator.stopSessionIfMatches(result.sessionId, "Done"))
        assertEquals(1, stoppedCount)
        assertEquals(ScannerLifecycleState.IDLE, coordinator.lifecycleState.value)
    }

    // 2. Preventing two simultaneous registrations
    @Test
    fun concurrentStartRequests_serializeAndMaintainAtMostOneActiveScan() = runBlocking {
        val coordinator = BleScanCoordinator()
        val activeCount = AtomicInteger(0)
        val maxConcurrentSeen = AtomicInteger(0)
        val totalStarts = AtomicInteger(0)
        val totalStops = AtomicInteger(0)

        val results = (1..10).map {
            async {
                coordinator.beginSession(
                    caller = ScanCaller.DASHBOARD,
                    mode = BleScanMode.TELEMETRY,
                    replaceExisting = true
                ) {
                    totalStarts.incrementAndGet()
                    val nowActive = activeCount.incrementAndGet()
                    maxConcurrentSeen.updateAndGet { prev -> maxOf(prev, nowActive) }
                    PlatformScanHandle {
                        activeCount.decrementAndGet()
                        totalStops.incrementAndGet()
                    }
                }
            }
        }.awaitAll()

        assertEquals(10, results.count { it is BleScanCoordinator.BeginResult.Started })
        assertEquals(1, maxConcurrentSeen.get())
        assertEquals(1, activeCount.get())
        assertEquals(10, totalStarts.get())
        assertEquals(9, totalStops.get())

        assertTrue(coordinator.stopActiveSession("Test cleanup"))
        assertEquals(0, activeCount.get())
        assertEquals(10, totalStops.get())
    }

    // 3. Repeated Rescan requests (rejects overlapping while STARTING/recovering; cleanly replaces sequentially)
    @Test
    fun repeatedRescanRequests_rejectOverlappingDuringStartupAndCleanlyReplaceSequentially() = runBlocking {
        val coordinator = testCoordinator(registrationConfirmWindowMs = 120L, postStopSettleMs = 10L)
        val registrationStarted = CompletableDeferred<Unit>()
        val startedIds = CopyOnWriteArrayList<String>()
        val stoppedIds = CopyOnWriteArrayList<String>()

        val firstRescan = async {
            coordinator.startManagedSession(
                caller = ScanCaller.DISCOVERY,
                mode = BleScanMode.DISCOVERY,
                replaceExisting = true,
                rejectIfBusy = true,
                checkPreconditions = { readyPreconditions() },
                registrar = PlatformScanRegistrar { sessionId, _, _, _ ->
                    val id = "RescanCb#$sessionId"
                    startedIds.add(id)
                    registrationStarted.complete(Unit)
                    object : PlatformScanHandle {
                        override fun stopPlatformScan() {
                            stoppedIds.add(id)
                        }

                        override fun callbackIdentity(): String = id
                    }
                }
            )
        }

        registrationStarted.await()

        // While first rescan is still STARTING inside confirmation window, overlapping rescan MUST return Busy
        val spamResult = coordinator.startManagedSession(
            caller = ScanCaller.DISCOVERY,
            mode = BleScanMode.DISCOVERY,
            replaceExisting = true,
            rejectIfBusy = true,
            checkPreconditions = { readyPreconditions() },
            registrar = PlatformScanRegistrar { _, _, _, _ ->
                throw AssertionError("Overlapping rescan must not register platform callback")
            }
        )
        assertTrue(spamResult is BleScanCoordinator.BeginResult.Busy)
        assertEquals(ScannerLifecycleState.STARTING, (spamResult as BleScanCoordinator.BeginResult.Busy).currentState)

        val firstOutcome = firstRescan.await() as BleScanCoordinator.BeginResult.Started
        assertEquals(ScannerLifecycleState.SCANNING, coordinator.lifecycleState.value)

        // Sequential manual rescan after first is active stops exact prior callback before registering successor
        val secondOutcome = coordinator.startManagedSession(
            caller = ScanCaller.DISCOVERY,
            mode = BleScanMode.DISCOVERY,
            replaceExisting = true,
            rejectIfBusy = true,
            checkPreconditions = { readyPreconditions() },
            registrar = PlatformScanRegistrar { sessionId, _, onConfirmed, _ ->
                val id = "RescanCb#$sessionId"
                startedIds.add(id)
                onConfirmed()
                object : PlatformScanHandle {
                    override fun stopPlatformScan() {
                        stoppedIds.add(id)
                    }

                    override fun callbackIdentity(): String = id
                }
            }
        ) as BleScanCoordinator.BeginResult.Started

        assertEquals(listOf("RescanCb#${firstOutcome.sessionId}", "RescanCb#${secondOutcome.sessionId}"), startedIds)
        assertEquals(listOf("RescanCb#${firstOutcome.sessionId}"), stoppedIds)
        assertTrue(coordinator.isSessionActive(secondOutcome.sessionId))
        assertFalse(coordinator.isSessionActive(firstOutcome.sessionId))
    }

    // 4. Stopping the exact registered callback instance (idempotent stop + reference cleared after stop)
    @Test
    fun stopSession_stopsExactRegisteredCallbackOnceAndReleasesReferenceAfterCleanup() = runBlocking {
        val coordinator = testCoordinator()
        val stoppedCallbacks = CopyOnWriteArrayList<String>()
        var activeSessionIdDuringStop = -1L

        val started = coordinator.startManagedSession(
            caller = ScanCaller.DASHBOARD,
            mode = BleScanMode.TELEMETRY,
            replaceExisting = true,
            checkPreconditions = { readyPreconditions() },
            registrar = PlatformScanRegistrar { sessionId, _, onConfirmed, _ ->
                onConfirmed()
                object : PlatformScanHandle {
                    override fun stopPlatformScan() {
                        // Lifecycle must be STOPPING while platform stopScan executes
                        assertEquals(ScannerLifecycleState.STOPPING, coordinator.lifecycleState.value)
                        activeSessionIdDuringStop = coordinator.currentActiveSessionId()
                        stoppedCallbacks.add("ExactCallback#$sessionId")
                    }

                    override fun callbackIdentity(): String = "ExactCallback#$sessionId"
                }
            }
        ) as BleScanCoordinator.BeginResult.Started

        assertTrue(coordinator.stopSessionIfMatches(started.sessionId, "Normal stop"))
        // Calling stop again is a safe no-op and never invokes stopPlatformScan twice
        assertFalse(coordinator.stopSessionIfMatches(started.sessionId, "Duplicate stop"))
        assertFalse(coordinator.stopActiveSession("Duplicate stop 2"))

        assertEquals(listOf("ExactCallback#${started.sessionId}"), stoppedCallbacks)
        assertEquals(0L, activeSessionIdDuringStop)
        assertEquals(0L, coordinator.currentActiveSessionId())
        assertEquals(ScannerLifecycleState.IDLE, coordinator.lifecycleState.value)
        assertEquals("STOPPED_OK", coordinator.diagnostics.value.lastCleanupResult)
    }

    // 5. Starting a new session after normal cleanup
    @Test
    fun startNewSessionAfterNormalCleanup_succeedsCleanlyWithDistinctCallbacks() = runBlocking {
        val coordinator = testCoordinator()
        val events = CopyOnWriteArrayList<String>()

        val first = coordinator.startManagedSession(
            caller = ScanCaller.DISCOVERY,
            mode = BleScanMode.DISCOVERY,
            replaceExisting = true,
            checkPreconditions = { readyPreconditions() },
            registrar = PlatformScanRegistrar { sessionId, _, onConfirmed, _ ->
                events.add("start:$sessionId")
                onConfirmed()
                PlatformScanHandle { events.add("stop:$sessionId") }
            }
        ) as BleScanCoordinator.BeginResult.Started

        assertTrue(coordinator.stopSessionIfMatches(first.sessionId, "Window completed"))
        assertEquals(ScannerLifecycleState.IDLE, coordinator.lifecycleState.value)

        val second = coordinator.startManagedSession(
            caller = ScanCaller.DASHBOARD,
            mode = BleScanMode.TELEMETRY,
            replaceExisting = true,
            checkPreconditions = { readyPreconditions() },
            registrar = PlatformScanRegistrar { sessionId, _, onConfirmed, _ ->
                events.add("start:$sessionId")
                onConfirmed()
                PlatformScanHandle { events.add("stop:$sessionId") }
            }
        ) as BleScanCoordinator.BeginResult.Started

        assertEquals(
            listOf("start:${first.sessionId}", "stop:${first.sessionId}", "start:${second.sessionId}"),
            events
        )
        assertEquals(ScannerLifecycleState.SCANNING, coordinator.lifecycleState.value)
        assertTrue(coordinator.stopActiveSession("End"))
        assertEquals(ScannerLifecycleState.IDLE, coordinator.lifecycleState.value)
    }

    // 6. Cancellation during scanning / startup confirmation / recovery delay
    @Test
    fun coroutineCancellationDuringStartupAndRecovery_stopsRegisteredCallbackWithoutLeaking() = runBlocking {
        val coordinator = testCoordinator(
            registrationConfirmWindowMs = 500L,
            code2RecoveryDelayMs = 500L
        )

        // Part A: Cancellation while waiting inside STARTING confirmation window
        val startupEntered = CompletableDeferred<Unit>()
        val startupStopped = AtomicInteger(0)
        val startupJob = launch {
            coordinator.startManagedSession(
                caller = ScanCaller.DISCOVERY,
                mode = BleScanMode.DISCOVERY,
                replaceExisting = true,
                checkPreconditions = { readyPreconditions() },
                registrar = PlatformScanRegistrar { _, _, _, _ ->
                    startupEntered.complete(Unit)
                    PlatformScanHandle { startupStopped.incrementAndGet() }
                }
            )
        }
        startupEntered.await()
        startupJob.cancel()
        startupJob.join()

        assertEquals(1, startupStopped.get())
        assertEquals(0L, coordinator.currentActiveSessionId())
        assertEquals(ScannerLifecycleState.IDLE, coordinator.lifecycleState.value)

        // Part B: Cancellation during code 2 recovery delay
        val recoveryWaitStarted = CompletableDeferred<Unit>()
        val attempt1Stopped = AtomicInteger(0)
        val recoveryJob = launch {
            coordinator.startManagedSession(
                caller = ScanCaller.DISCOVERY,
                mode = BleScanMode.DISCOVERY,
                replaceExisting = true,
                checkPreconditions = { readyPreconditions() },
                onStateProgress = { isRecovering, _ ->
                    if (isRecovering) recoveryWaitStarted.complete(Unit)
                },
                registrar = PlatformScanRegistrar { _, _, _, onFailed ->
                    onFailed(BleScanErrorCatalog.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED)
                    PlatformScanHandle { attempt1Stopped.incrementAndGet() }
                }
            )
        }
        recoveryWaitStarted.await()
        recoveryJob.cancel()
        recoveryJob.join()

        assertEquals(1, attempt1Stopped.get())
        assertEquals(0L, coordinator.currentActiveSessionId())
        assertEquals(ScannerLifecycleState.IDLE, coordinator.lifecycleState.value)
        assertEquals("CANCELLED", coordinator.diagnostics.value.lastRecoveryResult)
    }

    // 7. Navigation away while scanning
    @Test
    fun lifecycleStopWithPredicate_onlyStopsUiCallersAndCleansUpCallback() = runBlocking {
        val coordinator = BleScanCoordinator()
        var bgStops = 0
        var uiStops = 0

        val bg = coordinator.beginSession(
            caller = ScanCaller.FOREGROUND_SERVICE,
            mode = BleScanMode.TELEMETRY,
            replaceExisting = true
        ) {
            PlatformScanHandle { bgStops++ }
        } as BleScanCoordinator.BeginResult.Started

        val uiCallers = setOf(ScanCaller.DASHBOARD, ScanCaller.DISCOVERY, ScanCaller.INSPECTOR)
        assertFalse(coordinator.stopActiveSession("UI cleared") { it in uiCallers })
        assertEquals(0, bgStops)
        assertTrue(coordinator.isSessionActive(bg.sessionId))

        val ui = coordinator.beginSession(
            caller = ScanCaller.DISCOVERY,
            mode = BleScanMode.DISCOVERY,
            replaceExisting = true
        ) {
            PlatformScanHandle { uiStops++ }
        } as BleScanCoordinator.BeginResult.Started

        assertEquals(1, bgStops)
        assertTrue(coordinator.stopActiveSession("Navigated away from Find Your Device") { it == ScanCaller.DISCOVERY })
        assertEquals(1, uiStops)
        assertFalse(coordinator.isSessionActive(ui.sessionId))
        assertEquals(ScannerLifecycleState.IDLE, coordinator.lifecycleState.value)
    }

    // 8. Error code 2 recovery (fails attempt 1 -> cleans up exact callback -> recovers on attempt 2)
    @Test
    fun errorCode2_cleansUpFailedCallbackAndRecoversOnceOnSecondAttempt() = runBlocking {
        val coordinator = testCoordinator(code2RecoveryDelayMs = 15L, maxRecoveryAttempts = 1)
        val attemptsSeen = CopyOnWriteArrayList<Int>()
        val stoppedCallbacks = CopyOnWriteArrayList<String>()
        val progressSteps = CopyOnWriteArrayList<Pair<Boolean, Int>>()

        val result = coordinator.startManagedSession(
            caller = ScanCaller.DISCOVERY,
            mode = BleScanMode.DISCOVERY,
            replaceExisting = true,
            checkPreconditions = { readyPreconditions() },
            onStateProgress = { recovering, attempt ->
                progressSteps.add(recovering to attempt)
            },
            registrar = PlatformScanRegistrar { sessionId, attempt, onConfirmed, onFailed ->
                attemptsSeen.add(attempt)
                val cbId = "Cb-s$sessionId-a$attempt"
                if (attempt == 1) {
                    onFailed(BleScanErrorCatalog.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED)
                } else {
                    onConfirmed()
                }
                object : PlatformScanHandle {
                    override fun stopPlatformScan() {
                        stoppedCallbacks.add(cbId)
                    }

                    override fun callbackIdentity(): String = cbId
                }
            }
        )

        assertTrue(result is BleScanCoordinator.BeginResult.Started)
        result as BleScanCoordinator.BeginResult.Started
        assertEquals(2, result.attemptNumber)
        assertTrue(result.recoveredFromFailure)
        assertEquals(listOf(1, 2), attemptsSeen)
        assertEquals(1, stoppedCallbacks.size)
        assertTrue(stoppedCallbacks.first().endsWith("-a1"))
        assertTrue(progressSteps.contains(false to 1))
        assertTrue(progressSteps.contains(true to 2))

        assertEquals(ScannerLifecycleState.SCANNING, coordinator.lifecycleState.value)
        val diag = coordinator.diagnostics.value
        assertTrue(diag.lastRecoveryAttempted)
        assertEquals("SUCCEEDED", diag.lastRecoveryResult)
        assertNull(diag.lastErrorCode)

        // Cleanup final active recovery session
        assertTrue(coordinator.stopSessionIfMatches(result.sessionId, "Done"))
        assertEquals(2, stoppedCallbacks.size)
    }

    // 9. Error code 2 recovery failure (both attempts fail -> bounded, no infinite loop, actionable diagnostics)
    @Test
    fun errorCode2_whenRecoveryAlsoFails_stopsBothCallbacksAndReturnsActionableFailureWithoutInfiniteRetry() = runBlocking {
        val coordinator = testCoordinator(code2RecoveryDelayMs = 10L, maxRecoveryAttempts = 1)
        val attemptsSeen = CopyOnWriteArrayList<Int>()
        val stoppedCallbacks = CopyOnWriteArrayList<String>()

        val result = coordinator.startManagedSession(
            caller = ScanCaller.DISCOVERY,
            mode = BleScanMode.DISCOVERY,
            replaceExisting = true,
            checkPreconditions = { readyPreconditions() },
            registrar = PlatformScanRegistrar { sessionId, attempt, _, onFailed ->
                attemptsSeen.add(attempt)
                val cbId = "Code2Cb-s$sessionId-a$attempt"
                onFailed(BleScanErrorCatalog.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED)
                object : PlatformScanHandle {
                    override fun stopPlatformScan() {
                        stoppedCallbacks.add(cbId)
                    }

                    override fun callbackIdentity(): String = cbId
                }
            }
        )

        assertTrue(result is BleScanCoordinator.BeginResult.RegistrationFailed)
        result as BleScanCoordinator.BeginResult.RegistrationFailed
        assertEquals(BleScanErrorCatalog.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED, result.errorCode)
        assertTrue(result.recoveryAttempted)
        assertEquals(ScanFailureCategory.REGISTRATION_FAILED, result.descriptor.category)
        assertTrue(result.descriptor.canRetry)
        // Bounded: exactly 1 initial attempt + 1 recovery attempt (2 total), NEVER infinite retries
        assertEquals(listOf(1, 2), attemptsSeen)
        assertEquals(2, stoppedCallbacks.size)
        assertEquals(0L, coordinator.currentActiveSessionId())
        assertEquals(ScannerLifecycleState.FAILED, coordinator.lifecycleState.value)

        val diag = coordinator.diagnostics.value
        assertEquals(2, diag.lastErrorCode)
        assertEquals("FAILED", diag.lastRecoveryResult)
        assertTrue(diag.lastDiagnosticExplanation.contains("clean IDLE start"))
        assertTrue(diag.lastDiagnosticExplanation.contains("Android/OEM Bluetooth service"))
    }

    // 10. Bluetooth disabled during scanning AND before starting
    @Test
    fun bluetoothDisabled_blocksStartAndCleansUpActiveSessionMidScan() = runBlocking {
        val coordinator = testCoordinator()
        val platformStartCalled = AtomicInteger(0)

        // Starting while BT disabled must NOT call platform startScan
        val disabledResult = coordinator.startManagedSession(
            caller = ScanCaller.DISCOVERY,
            mode = BleScanMode.DISCOVERY,
            replaceExisting = true,
            checkPreconditions = {
                PlatformPreconditions(
                    bluetoothEnabled = false,
                    permissionsGranted = true,
                    scannerAvailable = false
                )
            },
            registrar = PlatformScanRegistrar { _, _, _, _ ->
                platformStartCalled.incrementAndGet()
                PlatformScanHandle { }
            }
        )
        assertTrue(disabledResult is BleScanCoordinator.BeginResult.PreconditionFailed)
        assertEquals(
            ScanFailureCategory.BLUETOOTH_DISABLED,
            (disabledResult as BleScanCoordinator.BeginResult.PreconditionFailed).category
        )
        assertEquals(0, platformStartCalled.get())

        // Start normally, then disable Bluetooth mid-scan
        val stoppedCount = AtomicInteger(0)
        val started = coordinator.startManagedSession(
            caller = ScanCaller.DISCOVERY,
            mode = BleScanMode.DISCOVERY,
            replaceExisting = true,
            checkPreconditions = { readyPreconditions() },
            registrar = PlatformScanRegistrar { _, _, onConfirmed, _ ->
                onConfirmed()
                PlatformScanHandle { stoppedCount.incrementAndGet() }
            }
        ) as BleScanCoordinator.BeginResult.Started

        assertTrue(coordinator.isSessionActive(started.sessionId))
        assertTrue(coordinator.handleBluetoothDisabled("Bluetooth toggled off"))
        assertEquals(1, stoppedCount.get())
        assertFalse(coordinator.isSessionActive(started.sessionId))
        assertEquals(ScannerLifecycleState.IDLE, coordinator.lifecycleState.value)
    }

    // 11. Missing runtime permissions & unavailable scanner preconditions
    @Test
    fun missingPermissionsAndNullScanner_returnDistinctPreconditionsWithoutCallingStartScan() = runBlocking {
        val coordinator = testCoordinator()
        val platformStartCalled = AtomicInteger(0)

        val permResult = coordinator.startManagedSession(
            caller = ScanCaller.DISCOVERY,
            mode = BleScanMode.DISCOVERY,
            replaceExisting = true,
            checkPreconditions = {
                PlatformPreconditions(
                    bluetoothEnabled = true,
                    permissionsGranted = false,
                    scannerAvailable = false
                )
            },
            registrar = PlatformScanRegistrar { _, _, _, _ ->
                platformStartCalled.incrementAndGet()
                PlatformScanHandle { }
            }
        )
        assertTrue(permResult is BleScanCoordinator.BeginResult.PreconditionFailed)
        assertEquals(
            ScanFailureCategory.PERMISSION_MISSING,
            (permResult as BleScanCoordinator.BeginResult.PreconditionFailed).category
        )
        assertEquals(0, platformStartCalled.get())

        val nullScannerResult = coordinator.startManagedSession(
            caller = ScanCaller.DISCOVERY,
            mode = BleScanMode.DISCOVERY,
            replaceExisting = true,
            checkPreconditions = {
                PlatformPreconditions(
                    bluetoothEnabled = true,
                    permissionsGranted = true,
                    scannerAvailable = false
                )
            },
            registrar = PlatformScanRegistrar { _, _, _, _ ->
                platformStartCalled.incrementAndGet()
                PlatformScanHandle { }
            }
        )
        assertTrue(nullScannerResult is BleScanCoordinator.BeginResult.PreconditionFailed)
        assertEquals(
            ScanFailureCategory.SCANNER_UNAVAILABLE,
            (nullScannerResult as BleScanCoordinator.BeginResult.PreconditionFailed).category
        )
        assertEquals(0, platformStartCalled.get())
    }

    // 12. Stale callbacks arriving after a new session begins
    @Test
    fun staleCallbacksAndTimeouts_cannotStopOrFailNewerSession() = runBlocking {
        val coordinator = testCoordinator()
        var session1Stopped = 0
        var session2Stopped = 0
        lateinit var session1FailedCallback: (Int) -> Unit
        val lateFailuresObserved = CopyOnWriteArrayList<Pair<Long, Int>>()

        val s1 = coordinator.startManagedSession(
            caller = ScanCaller.DISCOVERY,
            mode = BleScanMode.DISCOVERY,
            replaceExisting = true,
            checkPreconditions = { readyPreconditions() },
            onLateScanFailed = { sid, code -> lateFailuresObserved.add(sid to code) },
            registrar = PlatformScanRegistrar { _, _, onConfirmed, onFailed ->
                session1FailedCallback = onFailed
                onConfirmed()
                PlatformScanHandle { session1Stopped++ }
            }
        ) as BleScanCoordinator.BeginResult.Started

        val s2 = coordinator.startManagedSession(
            caller = ScanCaller.DASHBOARD,
            mode = BleScanMode.TELEMETRY,
            replaceExisting = true,
            checkPreconditions = { readyPreconditions() },
            registrar = PlatformScanRegistrar { _, _, onConfirmed, _ ->
                onConfirmed()
                PlatformScanHandle { session2Stopped++ }
            }
        ) as BleScanCoordinator.BeginResult.Started

        assertEquals(1, session1Stopped)
        assertFalse(coordinator.isSessionActive(s1.sessionId))
        assertTrue(coordinator.isSessionActive(s2.sessionId))

        // Stale onScanFailed(2) from s1 arrives AFTER s2 is active -> MUST be ignored!
        session1FailedCallback(BleScanErrorCatalog.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED)
        assertTrue(lateFailuresObserved.isEmpty())

        // Stale handleLateScanFailure and stopSessionIfMatches for s1 -> MUST NOT affect s2
        val staleResolution = coordinator.handleLateScanFailure(
            sessionId = s1.sessionId,
            errorCode = BleScanErrorCatalog.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED,
            preconditions = readyPreconditions()
        )
        assertFalse(staleResolution.wasActiveSession)
        assertFalse(coordinator.stopSessionIfMatches(s1.sessionId, "Late timeout from s1"))

        assertEquals(0, session2Stopped)
        assertTrue(coordinator.isSessionActive(s2.sessionId))
        assertEquals(ScannerLifecycleState.SCANNING, coordinator.lifecycleState.value)

        // Matching s2 stops cleanly
        assertTrue(coordinator.stopSessionIfMatches(s2.sessionId, "s2 finished"))
        assertEquals(1, session2Stopped)
        assertFalse(coordinator.isSessionActive(s2.sessionId))
    }

    // 13. Multiple callers requesting scans concurrently (Dashboard, Discovery, Widget, Service, Receiver)
    @Test
    fun multipleDistinctCallersConcurrent_enforceSingleRegistrationAndCoalescingRules() = runBlocking {
        val coordinator = testCoordinator(postStopSettleMs = 5L, registrationConfirmWindowMs = 10L)
        val activeCount = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)

        val callers = listOf(
            Triple(ScanCaller.DISCOVERY, BleScanMode.DISCOVERY, true),
            Triple(ScanCaller.DASHBOARD, BleScanMode.TELEMETRY, true),
            Triple(ScanCaller.WIDGET, BleScanMode.TELEMETRY, true),
            Triple(ScanCaller.FOREGROUND_SERVICE, BleScanMode.TELEMETRY, false),
            Triple(ScanCaller.AUTO_RECEIVER, BleScanMode.TELEMETRY, false)
        )

        val outcomes = callers.map { (caller, mode, replace) ->
            async {
                coordinator.startManagedSession(
                    caller = caller,
                    mode = mode,
                    replaceExisting = replace,
                    checkPreconditions = { readyPreconditions() },
                    registrar = PlatformScanRegistrar { _, _, onConfirmed, _ ->
                        val now = activeCount.incrementAndGet()
                        maxConcurrent.updateAndGet { prev -> maxOf(prev, now) }
                        onConfirmed()
                        PlatformScanHandle { activeCount.decrementAndGet() }
                    }
                )
            }
        }.awaitAll()

        assertEquals(1, maxConcurrent.get())
        assertEquals(1, activeCount.get())
        assertTrue(outcomes.any { it is BleScanCoordinator.BeginResult.Started })
        assertTrue(coordinator.stopActiveSession("Cleanup"))
        assertEquals(0, activeCount.get())
    }

    // Error codes 1, 3, 4, 5, and 6 handling & rate-limit cooldown enforcement
    @Test
    fun errorCodes1Through6_applyCorrectRecoverySupportAndRateLimitCooldown() = runBlocking {
        val clock = AtomicLong(1_700_000_000_000L)
        val coordinator = testCoordinator(
            clock = clock,
            otherRecoveryDelayMs = 10L,
            rateLimitCooldownMs = 10_000L,
            maxRecoveryAttempts = 1
        )

        // Code 1 (ALREADY_STARTED): bounded recovery succeeds on attempt 2
        val code1 = coordinator.startManagedSession(
            caller = ScanCaller.DISCOVERY,
            mode = BleScanMode.DISCOVERY,
            replaceExisting = true,
            checkPreconditions = { readyPreconditions() },
            registrar = PlatformScanRegistrar { _, attempt, onConfirmed, onFailed ->
                if (attempt == 1) onFailed(BleScanErrorCatalog.SCAN_FAILED_ALREADY_STARTED) else onConfirmed()
                PlatformScanHandle { }
            }
        )
        assertTrue(code1 is BleScanCoordinator.BeginResult.Started && code1.recoveredFromFailure)
        assertTrue(coordinator.stopActiveSession("Reset after code 1"))

        // Code 3 (INTERNAL_ERROR): no automatic recovery, retryable manually
        val code3 = coordinator.startManagedSession(
            caller = ScanCaller.DASHBOARD,
            mode = BleScanMode.TELEMETRY,
            replaceExisting = true,
            checkPreconditions = { readyPreconditions() },
            registrar = PlatformScanRegistrar { _, _, _, onFailed ->
                onFailed(BleScanErrorCatalog.SCAN_FAILED_INTERNAL_ERROR)
                PlatformScanHandle { }
            }
        ) as BleScanCoordinator.BeginResult.RegistrationFailed
        assertEquals(ScanFailureCategory.INTERNAL_ERROR, code3.descriptor.category)
        assertFalse(code3.recoveryAttempted)
        assertTrue(code3.descriptor.canRetry)

        // Code 4 (FEATURE_UNSUPPORTED): non-retryable, no recovery
        val code4 = coordinator.startManagedSession(
            caller = ScanCaller.DISCOVERY,
            mode = BleScanMode.DISCOVERY,
            replaceExisting = true,
            checkPreconditions = { readyPreconditions() },
            registrar = PlatformScanRegistrar { _, _, _, onFailed ->
                onFailed(BleScanErrorCatalog.SCAN_FAILED_FEATURE_UNSUPPORTED)
                PlatformScanHandle { }
            }
        ) as BleScanCoordinator.BeginResult.RegistrationFailed
        assertEquals(ScanFailureCategory.FEATURE_UNSUPPORTED, code4.descriptor.category)
        assertFalse(code4.recoveryAttempted)
        assertFalse(code4.descriptor.canRetry)

        // Code 5 (OUT_OF_HARDWARE_RESOURCES): bounded recovery succeeds on attempt 2
        val code5 = coordinator.startManagedSession(
            caller = ScanCaller.DISCOVERY,
            mode = BleScanMode.DISCOVERY,
            replaceExisting = true,
            checkPreconditions = { readyPreconditions() },
            registrar = PlatformScanRegistrar { _, attempt, onConfirmed, onFailed ->
                if (attempt == 1) onFailed(BleScanErrorCatalog.SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES) else onConfirmed()
                PlatformScanHandle { }
            }
        )
        assertTrue(code5 is BleScanCoordinator.BeginResult.Started && code5.recoveredFromFailure)
        assertTrue(coordinator.stopActiveSession("Reset after code 5"))

        // Code 6 (SCANNING_TOO_FREQUENTLY): enforces cooldown and blocks subsequent starts until expiry
        val code6 = coordinator.startManagedSession(
            caller = ScanCaller.DISCOVERY,
            mode = BleScanMode.DISCOVERY,
            replaceExisting = true,
            checkPreconditions = { readyPreconditions() },
            registrar = PlatformScanRegistrar { _, _, _, onFailed ->
                onFailed(BleScanErrorCatalog.SCAN_FAILED_SCANNING_TOO_FREQUENTLY)
                PlatformScanHandle { }
            }
        ) as BleScanCoordinator.BeginResult.RegistrationFailed
        assertEquals(ScanFailureCategory.SCANNING_TOO_FREQUENTLY, code6.descriptor.category)
        assertTrue(code6.cooldownRemainingMs > 0L)

        // Immediate retry during cooldown is blocked without calling platform registrar
        val throttled = coordinator.startManagedSession(
            caller = ScanCaller.DISCOVERY,
            mode = BleScanMode.DISCOVERY,
            replaceExisting = true,
            checkPreconditions = { readyPreconditions() },
            registrar = PlatformScanRegistrar { _, _, _, _ ->
                throw AssertionError("Platform startScan must be blocked during code 6 cooldown")
            }
        )
        assertTrue(throttled is BleScanCoordinator.BeginResult.RateLimited)

        // Advance clock past cooldown -> scan succeeds again
        clock.addAndGet(11_000L)
        val afterCooldown = coordinator.startManagedSession(
            caller = ScanCaller.DISCOVERY,
            mode = BleScanMode.DISCOVERY,
            replaceExisting = true,
            checkPreconditions = { readyPreconditions() },
            registrar = PlatformScanRegistrar { _, _, onConfirmed, _ ->
                onConfirmed()
                PlatformScanHandle { }
            }
        )
        assertTrue(afterCooldown is BleScanCoordinator.BeginResult.Started)
    }

    @Test
    fun startFailure_rollsBackSessionIdAndDoesNotLeakActiveState() = runBlocking {
        val coordinator = BleScanCoordinator()

        val result = coordinator.beginSession(
            caller = ScanCaller.DASHBOARD,
            mode = BleScanMode.TELEMETRY,
            replaceExisting = true
        ) {
            throw IllegalStateException("Bluetooth adapter failure")
        }

        assertTrue(result is BleScanCoordinator.BeginResult.FailedToStart)
        assertEquals(0L, coordinator.currentActiveSessionId())
        assertEquals(ScannerLifecycleState.FAILED, coordinator.lifecycleState.value)
        delay(10L)
        assertFalse(coordinator.stopActiveSession("Nothing active"))
    }

    @Test
    fun dashboardTelemetry_replacesDiscoveryAndCoalescesDuplicateTelemetryStarts() = runBlocking {
        val coordinator = BleScanCoordinator()
        var discoveryStops = 0
        var telemetryStarts = 0
        var telemetryStops = 0

        val discovery = coordinator.beginSession(
            caller = ScanCaller.DISCOVERY,
            mode = BleScanMode.DISCOVERY,
            replaceExisting = true
        ) {
            PlatformScanHandle { discoveryStops++ }
        } as BleScanCoordinator.BeginResult.Started

        // Transitioning to Dashboard with coalesceIfActiveMode = TELEMETRY MUST replace DISCOVERY
        val telemetry1 = coordinator.beginSession(
            caller = ScanCaller.DASHBOARD,
            mode = BleScanMode.TELEMETRY,
            replaceExisting = true,
            coalesceIfActiveMode = BleScanMode.TELEMETRY
        ) {
            telemetryStarts++
            PlatformScanHandle { telemetryStops++ }
        } as BleScanCoordinator.BeginResult.Started

        assertEquals(1, discoveryStops)
        assertFalse(coordinator.isSessionActive(discovery.sessionId))
        assertTrue(coordinator.isSessionActive(telemetry1.sessionId))
        assertEquals(1, telemetryStarts)

        // Repeated ON_START / LaunchedEffect entry on Dashboard MUST coalesce without restarting
        val telemetry2 = coordinator.beginSession(
            caller = ScanCaller.DASHBOARD,
            mode = BleScanMode.TELEMETRY,
            replaceExisting = true,
            coalesceIfActiveMode = BleScanMode.TELEMETRY
        ) {
            telemetryStarts++
            PlatformScanHandle { telemetryStops++ }
        }
        assertTrue(telemetry2 is BleScanCoordinator.BeginResult.CoalescedWithActive)
        assertEquals(1, telemetryStarts)
        assertEquals(0, telemetryStops)
        assertTrue(coordinator.isSessionActive(telemetry1.sessionId))
    }
}
