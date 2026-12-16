package com.example

import com.example.ble.NoiseBleDecoder.ChargingState
import com.example.data.BatteryRepository
import com.example.data.ComponentBatteryState
import com.example.data.ComponentPresence
import com.example.data.PersistedBudsState
import com.example.data.RefreshOutcomeStatus
import com.example.widget.BudsBatteryWidget
import com.example.widget.CircularBatteryRingRenderer
import com.example.widget.RefreshBatteryWidgetAction
import com.example.widget.RingRenderSpec
import com.example.widget.WidgetComponentKind
import com.example.widget.WidgetGlassPalette
import com.example.widget.WidgetLayoutTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BudsWidgetRendererTest {

    @Test
    fun sweepAngleCalculationsCoverZeroThroughHundredAndBounds() {
        assertEquals(0f, CircularBatteryRingRenderer.computeSweepAngle(null), 0.001f)
        assertEquals(0f, CircularBatteryRingRenderer.computeSweepAngle(0), 0.001f)
        assertEquals(3.6f, CircularBatteryRingRenderer.computeSweepAngle(1), 0.001f)
        assertEquals(180f, CircularBatteryRingRenderer.computeSweepAngle(50), 0.001f)
        assertEquals(356.4f, CircularBatteryRingRenderer.computeSweepAngle(99), 0.001f)
        assertEquals(360f, CircularBatteryRingRenderer.computeSweepAngle(100), 0.001f)
        assertEquals(0f, CircularBatteryRingRenderer.computeSweepAngle(-10), 0.001f)
        assertEquals(360f, CircularBatteryRingRenderer.computeSweepAngle(135), 0.001f)
    }

    @Test
    fun ringColorSpecDistinguishesHealthyLowChargingStaleUnavailableAndAbsent() {
        val healthy = RingRenderSpec.fromState(
            kind = WidgetComponentKind.LEFT,
            percent = 70,
            chargingState = ChargingState.NOT_CHARGING,
            presence = ComponentPresence.PRESENT,
            isStale = false
        )
        val healthyColors = CircularBatteryRingRenderer.resolveRingColorSpec(healthy)
        assertEquals(WidgetGlassPalette.RING_GREEN_START_ARGB, healthyColors.gradientColorsArgb[0])
        assertEquals(0.96f, healthyColors.productAlpha, 0.01f)

        val low = RingRenderSpec.fromState(
            kind = WidgetComponentKind.RIGHT,
            percent = 18,
            chargingState = ChargingState.NOT_CHARGING,
            presence = ComponentPresence.PRESENT,
            isStale = false
        )
        val lowColors = CircularBatteryRingRenderer.resolveRingColorSpec(low)
        assertEquals(WidgetGlassPalette.RING_LOW_START_ARGB, lowColors.gradientColorsArgb[0])

        val fullCharging = RingRenderSpec.fromState(
            kind = WidgetComponentKind.CASE,
            percent = 100,
            chargingState = ChargingState.CHARGING,
            presence = ComponentPresence.PRESENT,
            isStale = false
        )
        val fullColors = CircularBatteryRingRenderer.resolveRingColorSpec(fullCharging)
        assertEquals(WidgetGlassPalette.BOLT_FILL_FULL_ARGB, fullColors.boltFillArgb)

        // Charging indicator (0xFD / 0x70-0x7F) when percentage is unknown must still preserve isCharging
        val chargingNoPct = RingRenderSpec.fromState(
            kind = WidgetComponentKind.LEFT,
            percent = null,
            chargingState = ChargingState.CHARGING,
            presence = ComponentPresence.PRESENT,
            isStale = false
        )
        assertTrue(chargingNoPct.isCharging)
        assertNull(chargingNoPct.percentage)
        val chargingNoPctColors = CircularBatteryRingRenderer.resolveRingColorSpec(chargingNoPct)
        assertEquals(WidgetGlassPalette.BOLT_FILL_CHARGING_ARGB, chargingNoPctColors.boltFillArgb)
        assertEquals(0.96f, chargingNoPctColors.productAlpha, 0.01f)

        val stale = RingRenderSpec.fromState(
            kind = WidgetComponentKind.LEFT,
            percent = 64,
            chargingState = ChargingState.NOT_CHARGING,
            presence = ComponentPresence.PRESENT,
            isStale = true
        )
        val staleColors = CircularBatteryRingRenderer.resolveRingColorSpec(stale)
        assertEquals(WidgetGlassPalette.RING_STALE_GREEN_START_ARGB, staleColors.gradientColorsArgb[0])
        assertEquals(0.78f, staleColors.productAlpha, 0.01f)

        val unavailable = RingRenderSpec.fromState(
            kind = WidgetComponentKind.CASE,
            percent = null,
            chargingState = ChargingState.UNKNOWN,
            presence = ComponentPresence.UNKNOWN,
            isStale = false
        )
        val unavailableColors = CircularBatteryRingRenderer.resolveRingColorSpec(unavailable)
        assertEquals(WidgetGlassPalette.TRACK_COLOR_ARGB, unavailableColors.trackColorArgb)
        assertEquals(0.44f, unavailableColors.productAlpha, 0.01f)

        val absent = RingRenderSpec.fromState(
            kind = WidgetComponentKind.RIGHT,
            percent = 80,
            chargingState = ChargingState.CHARGING,
            presence = ComponentPresence.ABSENT,
            isStale = false
        )
        assertFalse(absent.isCharging)
        assertNull(absent.percentage)
        val absentColors = CircularBatteryRingRenderer.resolveRingColorSpec(absent)
        assertEquals(WidgetGlassPalette.TRACK_ABSENT_ARGB, absentColors.trackColorArgb)
        assertEquals(0.25f, absentColors.productAlpha, 0.01f)
    }

    @Test
    fun swapLeftRightProjectionPropagatesIntoWidgetRingSpecs() {
        val t0 = 1_700_000_000_000L
        val base = PersistedBudsState(
            rawLeft = ComponentBatteryState(percentage = 85, charging = true, presence = ComponentPresence.PRESENT, percentageUpdatedAt = t0, chargingUpdatedAt = t0),
            rawRight = ComponentBatteryState(percentage = 35, charging = false, presence = ComponentPresence.PRESENT, percentageUpdatedAt = t0, chargingUpdatedAt = t0),
            chargingCase = ComponentBatteryState(percentage = 90, charging = true, presence = ComponentPresence.PRESENT, percentageUpdatedAt = t0, chargingUpdatedAt = t0),
            lastSyncedAt = t0,
            swapLeftRight = false
        )
        assertEquals(85, base.leftPercent)
        assertEquals(35, base.rightPercent)
        assertTrue(base.leftCharging)
        assertFalse(base.rightCharging)

        val swapped = base.copy(swapLeftRight = true)
        val leftRing = RingRenderSpec.fromState(
            kind = WidgetComponentKind.LEFT,
            percent = swapped.leftPercent,
            chargingState = swapped.leftChargingState,
            presence = swapped.leftPresence,
            isStale = false
        )
        val rightRing = RingRenderSpec.fromState(
            kind = WidgetComponentKind.RIGHT,
            percent = swapped.rightPercent,
            chargingState = swapped.rightChargingState,
            presence = swapped.rightPresence,
            isStale = false
        )
        assertEquals(35, leftRing.percentage)
        assertFalse(leftRing.isCharging)
        assertEquals(85, rightRing.percentage)
        assertTrue(rightRing.isCharging)
    }

    @Test
    fun cacheKeysDiscriminateAllVisualAttributes() {
        val base = RingRenderSpec(
            kind = WidgetComponentKind.LEFT,
            percentage = 70,
            isCharging = false,
            presence = ComponentPresence.PRESENT,
            isStale = false
        )
        val baseKey = base.toCacheKey(156)

        assertNotEquals(baseKey, base.copy(kind = WidgetComponentKind.RIGHT).toCacheKey(156))
        assertNotEquals(baseKey, base.copy(percentage = 71).toCacheKey(156))
        assertNotEquals(baseKey, base.copy(isCharging = true).toCacheKey(156))
        assertNotEquals(baseKey, base.copy(presence = ComponentPresence.ABSENT).toCacheKey(156))
        assertNotEquals(baseKey, base.copy(isStale = true).toCacheKey(156))
        assertNotEquals(baseKey, base.toCacheKey(96))
        assertEquals(baseKey, base.toCacheKey(156))
    }

    @Test
    fun responsiveLayoutTierSelectsCompactWideShortAndWideFullCorrectly() {
        assertEquals(192, CircularBatteryRingRenderer.FULL_RING_SIZE_PX)
        assertEquals(120, CircularBatteryRingRenderer.SHORT_RING_SIZE_PX)
        assertEquals(68, CircularBatteryRingRenderer.COMPACT_RING_SIZE_PX)

        assertEquals(WidgetLayoutTier.COMPACT_2X1, CircularBatteryRingRenderer.resolveLayoutTier(110f, 56f))
        assertEquals(WidgetLayoutTier.COMPACT_2X1, CircularBatteryRingRenderer.resolveLayoutTier(185f, 120f))
        assertEquals(WidgetLayoutTier.WIDE_SHORT_4X1, CircularBatteryRingRenderer.resolveLayoutTier(250f, 72f))
        assertEquals(WidgetLayoutTier.WIDE_SHORT_4X1, CircularBatteryRingRenderer.resolveLayoutTier(300f, 96f))
        assertEquals(WidgetLayoutTier.WIDE_FULL_4X2, CircularBatteryRingRenderer.resolveLayoutTier(250f, 168f))
        assertEquals(WidgetLayoutTier.WIDE_FULL_4X2, CircularBatteryRingRenderer.resolveLayoutTier(320f, 190f))
    }

    @Test
    fun widgetFormattingHelpersReflectLiveStaleChargingAndAbsentStates() {
        assertEquals("100%", BudsBatteryWidget.formatRingPercentText(100, ChargingState.CHARGING, ComponentPresence.PRESENT))
        assertEquals("70%", BudsBatteryWidget.formatRingPercentText(70, ChargingState.NOT_CHARGING, ComponentPresence.PRESENT))
        assertEquals("--%", BudsBatteryWidget.formatRingPercentText(null, ChargingState.CHARGING, ComponentPresence.PRESENT))
        assertEquals("--", BudsBatteryWidget.formatRingPercentText(null, ChargingState.UNKNOWN, ComponentPresence.UNKNOWN))
        assertEquals("--", BudsBatteryWidget.formatRingPercentText(80, ChargingState.CHARGING, ComponentPresence.ABSENT))

        val t0 = 1_700_000_000_000L
        val liveState = PersistedBudsState(
            rawLeft = ComponentBatteryState(percentage = 90, charging = false, presence = ComponentPresence.PRESENT, percentageUpdatedAt = t0),
            lastSyncedAt = t0
        )
        assertEquals("Live", BudsBatteryWidget.formatStatusBadge(liveState, t0 + 10_000L, compact = false))
        assertEquals("Stale", BudsBatteryWidget.formatStatusBadge(liveState, t0 + BatteryRepository.FRESHNESS_WINDOW_MS + 10_000L, compact = false))
        assertEquals("Updated just now", BudsBatteryWidget.formatFooterSummary(liveState, t0 + 10_000L))

        val btOff = liveState.copy(lastRefreshStatus = RefreshOutcomeStatus.BLUETOOTH_OFF, lastRefreshAt = t0 + 5_000L)
        assertEquals("Bluetooth Off", BudsBatteryWidget.formatStatusBadge(btOff, t0 + 6_000L, compact = false))
        assertEquals("BT Off", BudsBatteryWidget.formatStatusBadge(btOff, t0 + 6_000L, compact = true))
    }

    @Test
    fun refreshActionGuardPreventsConcurrentDuplicateScans() {
        RefreshBatteryWidgetAction.releaseRefresh()
        assertTrue(RefreshBatteryWidgetAction.tryAcquireRefresh())
        assertFalse(RefreshBatteryWidgetAction.tryAcquireRefresh())
        RefreshBatteryWidgetAction.releaseRefresh()
        assertTrue(RefreshBatteryWidgetAction.tryAcquireRefresh())
        RefreshBatteryWidgetAction.releaseRefresh()
    }
}
