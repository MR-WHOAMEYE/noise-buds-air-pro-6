package com.example

import com.example.ble.BleScanCoordinator
import com.example.ble.BleScanMode
import com.example.ble.PlatformScanHandle
import com.example.ble.ScanCaller
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class BleScanCoordinatorTest {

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

    @Test
    fun nonReplacingBackgroundCaller_coalescesWithActiveForegroundScan() = runBlocking {
        val coordinator = BleScanCoordinator()
        var stopCount = 0

        val first = coordinator.beginSession(
            caller = ScanCaller.DASHBOARD,
            mode = BleScanMode.TELEMETRY,
            replaceExisting = true
        ) {
            PlatformScanHandle { stopCount++ }
        } as BleScanCoordinator.BeginResult.Started

        val second = coordinator.beginSession(
            caller = ScanCaller.FOREGROUND_SERVICE,
            mode = BleScanMode.TELEMETRY,
            replaceExisting = false
        ) {
            PlatformScanHandle { stopCount++ }
        }

        assertTrue(second is BleScanCoordinator.BeginResult.CoalescedWithActive)
        second as BleScanCoordinator.BeginResult.CoalescedWithActive
        assertEquals(first.sessionId, second.activeSessionId)
        assertEquals(ScanCaller.DASHBOARD, second.activeCaller)
        assertEquals(0, stopCount)
        assertTrue(coordinator.isSessionActive(first.sessionId))
    }

    @Test
    fun olderScanTimeoutCannotStopNewerScanSession() = runBlocking {
        val coordinator = BleScanCoordinator()
        var session1Stopped = 0
        var session2Stopped = 0

        val s1 = coordinator.beginSession(
            caller = ScanCaller.DASHBOARD,
            mode = BleScanMode.TELEMETRY,
            replaceExisting = true
        ) {
            PlatformScanHandle { session1Stopped++ }
        } as BleScanCoordinator.BeginResult.Started

        val s2 = coordinator.beginSession(
            caller = ScanCaller.WIDGET,
            mode = BleScanMode.TELEMETRY,
            replaceExisting = true
        ) {
            PlatformScanHandle { session2Stopped++ }
        } as BleScanCoordinator.BeginResult.Started

        assertEquals(1, session1Stopped)
        assertFalse(coordinator.isSessionActive(s1.sessionId))
        assertTrue(coordinator.isSessionActive(s2.sessionId))

        // Late timeout or finally block from s1 attempts to stop s1 -> MUST NOT stop s2
        assertFalse(coordinator.stopSessionIfMatches(s1.sessionId, "Late timeout from s1"))
        assertEquals(0, session2Stopped)
        assertTrue(coordinator.isSessionActive(s2.sessionId))

        // Matching s2 stops cleanly
        assertTrue(coordinator.stopSessionIfMatches(s2.sessionId, "s2 finished"))
        assertEquals(1, session2Stopped)
        assertFalse(coordinator.isSessionActive(s2.sessionId))
    }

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
            caller = ScanCaller.INSPECTOR,
            mode = BleScanMode.TELEMETRY,
            replaceExisting = true
        ) {
            PlatformScanHandle { uiStops++ }
        } as BleScanCoordinator.BeginResult.Started

        assertEquals(1, bgStops)
        assertTrue(coordinator.stopActiveSession("UI cleared") { it in uiCallers })
        assertEquals(1, uiStops)
        assertFalse(coordinator.isSessionActive(ui.sessionId))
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
