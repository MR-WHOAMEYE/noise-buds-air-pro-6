package com.example

import com.example.ble.NoiseBleDecoder.ChargingState
import com.example.data.PersistedBudsState
import com.example.data.ReadingFreshness
import com.example.ui.NoiseBudsUiState
import com.example.ui.screens.EarbudSide
import com.example.ui.screens.EarbudSwipeDetector
import com.example.ui.screens.EarbudSwipeSessionTracker
import com.example.ui.screens.resolveEarbudTelemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for Earbud Detail horizontal swipe navigation and side-synchronized telemetry.
 */
class EarbudSwipeNavigationTest {

    private val thresholdPx = 168f // ~56dp at 3.0 density

    @Test
    fun routeArg_parsesLeftAndRightCaseInsensitively() {
        assertEquals(EarbudSide.LEFT, EarbudSide.fromRouteArg("left"))
        assertEquals(EarbudSide.LEFT, EarbudSide.fromRouteArg(" LEFT "))
        assertEquals(EarbudSide.RIGHT, EarbudSide.fromRouteArg("right"))
        assertEquals(EarbudSide.RIGHT, EarbudSide.fromRouteArg("anything_else"))
        assertEquals(EarbudSide.RIGHT, EarbudSide.LEFT.opposite())
        assertEquals(EarbudSide.LEFT, EarbudSide.RIGHT.opposite())
    }

    @Test
    fun swipeLeftOnLeft_switchesToRight_andSwipeRightOnRight_switchesToLeft() {
        assertEquals(
            EarbudSide.RIGHT,
            EarbudSwipeDetector.resolveSwipeTarget(
                currentSide = EarbudSide.LEFT,
                deltaX = -200f,
                deltaY = 10f,
                thresholdPx = thresholdPx
            )
        )

        assertEquals(
            EarbudSide.LEFT,
            EarbudSwipeDetector.resolveSwipeTarget(
                currentSide = EarbudSide.RIGHT,
                deltaX = 200f,
                deltaY = -12f,
                thresholdPx = thresholdPx
            )
        )
    }

    @Test
    fun outOfBoundsSwipes_stayOnCurrentSide() {
        // Swiping right while already on LEFT must not switch or trigger out-of-bounds navigation
        assertNull(
            EarbudSwipeDetector.resolveSwipeTarget(
                currentSide = EarbudSide.LEFT,
                deltaX = 260f,
                deltaY = 0f,
                thresholdPx = thresholdPx
            )
        )

        // Swiping left while already on RIGHT must not switch or trigger out-of-bounds navigation
        assertNull(
            EarbudSwipeDetector.resolveSwipeTarget(
                currentSide = EarbudSide.RIGHT,
                deltaX = -260f,
                deltaY = 0f,
                thresholdPx = thresholdPx
            )
        )
    }

    @Test
    fun smallHorizontalMovementsBelowThreshold_areIgnored() {
        assertNull(
            EarbudSwipeDetector.resolveSwipeTarget(
                currentSide = EarbudSide.LEFT,
                deltaX = -(thresholdPx - 1f),
                deltaY = 0f,
                thresholdPx = thresholdPx
            )
        )
        assertNull(
            EarbudSwipeDetector.resolveSwipeTarget(
                currentSide = EarbudSide.RIGHT,
                deltaX = 45f,
                deltaY = 0f,
                thresholdPx = thresholdPx
            )
        )
    }

    @Test
    fun verticalScrollingWithHorizontalDrift_doesNotTriggerSwitch() {
        // Horizontal delta exceeds 168px, but vertical delta is larger or violates 1.35x dominance
        assertNull(
            EarbudSwipeDetector.resolveSwipeTarget(
                currentSide = EarbudSide.LEFT,
                deltaX = -180f,
                deltaY = 220f,
                thresholdPx = thresholdPx
            )
        )
        assertNull(
            EarbudSwipeDetector.resolveSwipeTarget(
                currentSide = EarbudSide.RIGHT,
                deltaX = 200f,
                deltaY = -160f, // 200 <= 160 * 1.35 (216)
                thresholdPx = thresholdPx
            )
        )
    }

    @Test
    fun continuousSingleGesture_switchesAtMostOnce_evenWithBackAndForthDrag() {
        val tracker = EarbudSwipeSessionTracker(thresholdPx)
        var currentSide = EarbudSide.LEFT

        tracker.onGestureStart()
        assertFalse(tracker.isGestureConsumed)

        // Small partial drag does not trigger yet
        assertNull(tracker.onHorizontalDrag(currentSide, dragAmountX = -90f, dragAmountY = 5f))
        assertFalse(tracker.isGestureConsumed)

        // Crossing threshold triggers switch LEFT -> RIGHT
        val switched = tracker.onHorizontalDrag(currentSide, dragAmountX = -100f, dragAmountY = 5f)
        assertEquals(EarbudSide.RIGHT, switched)
        assertTrue(tracker.isGestureConsumed)
        currentSide = switched!!

        // Dragging further or reversing sharply in the SAME gesture must NOT trigger again
        assertNull(tracker.onHorizontalDrag(currentSide, dragAmountX = 400f, dragAmountY = 0f))
        assertNull(tracker.onHorizontalDrag(currentSide, dragAmountX = 300f, dragAmountY = 0f))
        assertEquals(EarbudSide.RIGHT, currentSide)

        tracker.onGestureEnd()
        assertFalse(tracker.isGestureConsumed)
    }

    @Test
    fun rapidRepeatedGestures_andCancellation_resetCleanlyWithoutStaleAccumulation() {
        val tracker = EarbudSwipeSessionTracker(thresholdPx)
        var currentSide = EarbudSide.LEFT

        // Cancelled partial drag must not leak leftover delta into the next gesture
        tracker.onGestureStart()
        assertNull(tracker.onHorizontalDrag(currentSide, dragAmountX = -120f, dragAmountY = 0f))
        tracker.onGestureCancel()
        assertFalse(tracker.isGestureConsumed)

        // Next gesture starts from zero: -100px alone must NOT combine with previous -120px
        tracker.onGestureStart()
        assertNull(tracker.onHorizontalDrag(currentSide, dragAmountX = -100f, dragAmountY = 0f))
        tracker.onGestureEnd()

        // Rapid sequence: LEFT -> RIGHT -> LEFT -> boundary stay LEFT -> RIGHT
        tracker.onGestureStart()
        currentSide = tracker.onHorizontalDrag(currentSide, -210f, 10f) ?: currentSide
        tracker.onGestureEnd()
        assertEquals(EarbudSide.RIGHT, currentSide)

        tracker.onGestureStart()
        currentSide = tracker.onHorizontalDrag(currentSide, 210f, -10f) ?: currentSide
        tracker.onGestureEnd()
        assertEquals(EarbudSide.LEFT, currentSide)

        tracker.onGestureStart()
        val blocked = tracker.onHorizontalDrag(currentSide, 210f, 0f)
        tracker.onGestureEnd()
        assertNull(blocked)
        assertEquals(EarbudSide.LEFT, currentSide)

        tracker.onGestureStart()
        currentSide = tracker.onHorizontalDrag(currentSide, -210f, 0f) ?: currentSide
        tracker.onGestureEnd()
        assertEquals(EarbudSide.RIGHT, currentSide)
    }

    @Test
    fun resolveEarbudTelemetry_keepsLeftAndRightBatteryChargingAndFreshnessSynchronized() {
        val now = 1_000_000L
        val uiState = NoiseBudsUiState(
            persisted = PersistedBudsState(
                rawLeft = com.example.data.ComponentBatteryState(
                    percentage = 72,
                    charging = false,
                    presence = com.example.data.ComponentPresence.PRESENT,
                    percentageSource = com.example.data.BatterySource.BLE,
                    chargingSource = com.example.data.BatterySource.BLE,
                    percentageUpdatedAt = now - 5_000L,
                    chargingUpdatedAt = now - 5_000L,
                    presenceUpdatedAt = now - 5_000L
                ),
                rawRight = com.example.data.ComponentBatteryState(
                    percentage = 94,
                    charging = true,
                    presence = com.example.data.ComponentPresence.PRESENT,
                    percentageSource = com.example.data.BatterySource.BLE,
                    chargingSource = com.example.data.BatterySource.BLE,
                    percentageUpdatedAt = now - 250_000L, // > 3 minutes -> STALE
                    chargingUpdatedAt = now - 250_000L,
                    presenceUpdatedAt = now - 250_000L
                ),
                liveRawLeftPercentageAt = now - 5_000L,
                liveRawLeftChargingAt = now - 5_000L,
                liveRawRightPercentageAt = now - 250_000L,
                liveRawRightChargingAt = now - 250_000L,
                liveSessionSyncedAt = now - 5_000L,
                onboardingCompleted = true,
                targetMacAddress = "AA:BB:CC:DD:EE:FF",
                detectedMacAddress = "11:22:33:44:55:66",
                lastRssi = -54,
                swapLeftRight = false
            ),
            nowMillis = now
        )

        val left = resolveEarbudTelemetry(EarbudSide.LEFT, uiState)
        assertEquals(EarbudSide.LEFT, left.side)
        assertEquals(72, left.percentage)
        assertEquals(ChargingState.NOT_CHARGING, left.chargingState)
        assertEquals(ReadingFreshness.LIVE, left.freshness)
        assertEquals(now - 5_000L, left.updatedAtMillis)
        assertEquals("0x11", left.tlvChannelLabel)
        assertEquals("11:22:33:44:55:66", left.deviceAddressLabel)
        assertEquals("-54 dBm", left.rssiLabel)

        val right = resolveEarbudTelemetry(EarbudSide.RIGHT, uiState)
        assertEquals(EarbudSide.RIGHT, right.side)
        assertEquals(94, right.percentage)
        assertEquals(ChargingState.CHARGING, right.chargingState)
        assertEquals(ReadingFreshness.STALE, right.freshness)
        assertEquals(now - 250_000L, right.updatedAtMillis)
        assertEquals("0x12 / 0x13", right.tlvChannelLabel)
        assertEquals("11:22:33:44:55:66", right.deviceAddressLabel)
        assertEquals("-54 dBm", right.rssiLabel)
    }

    @Test
    fun resolveEarbudTelemetry_respectsSwapLeftRight_andCleanUnavailableDefaults() {
        val now = 2_000_000L
        val swappedState = NoiseBudsUiState(
            persisted = PersistedBudsState(
                rawLeft = com.example.data.ComponentBatteryState(
                    percentage = 40,
                    charging = true,
                    presence = com.example.data.ComponentPresence.PRESENT,
                    percentageSource = com.example.data.BatterySource.BLE,
                    chargingSource = com.example.data.BatterySource.BLE,
                    percentageUpdatedAt = now - 2_000L,
                    chargingUpdatedAt = now - 2_000L,
                    presenceUpdatedAt = now - 2_000L
                ),
                rawRight = com.example.data.ComponentBatteryState(),
                liveRawLeftPercentageAt = now - 2_000L,
                liveRawLeftChargingAt = now - 2_000L,
                liveSessionSyncedAt = now - 2_000L,
                targetMacAddress = "",
                detectedMacAddress = "",
                lastRssi = null,
                swapLeftRight = true
            ),
            nowMillis = now
        )

        // When swapped, UI LEFT maps to rawRight (unavailable) and UI RIGHT maps to rawLeft (40% live)
        val left = resolveEarbudTelemetry(EarbudSide.LEFT, swappedState)
        assertNull(left.percentage)
        assertEquals(ChargingState.UNKNOWN, left.chargingState)
        assertEquals(ReadingFreshness.UNAVAILABLE, left.freshness)
        assertEquals("0x12 / 0x13 (Swapped)", left.tlvChannelLabel)
        assertEquals("--", left.deviceAddressLabel)
        assertEquals("--", left.rssiLabel)

        val right = resolveEarbudTelemetry(EarbudSide.RIGHT, swappedState)
        assertEquals(40, right.percentage)
        assertEquals(ChargingState.CHARGING, right.chargingState)
        assertEquals(ReadingFreshness.LIVE, right.freshness)
        assertEquals("0x11 (Swapped)", right.tlvChannelLabel)
    }
}
