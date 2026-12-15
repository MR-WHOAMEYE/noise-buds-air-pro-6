package com.example.ui.screens

import com.example.ble.NoiseBleDecoder
import com.example.data.BatterySource
import com.example.data.ComponentPresence
import com.example.data.ReadingFreshness
import com.example.ui.NoiseBudsUiState
import kotlin.math.abs

enum class EarbudSide {
    LEFT,
    RIGHT;

    fun opposite(): EarbudSide = when (this) {
        LEFT -> RIGHT
        RIGHT -> LEFT
    }

    companion object {
        fun fromRouteArg(side: String): EarbudSide =
            if (side.trim().equals("left", ignoreCase = true)) LEFT else RIGHT
    }
}

data class EarbudTelemetryDisplay(
    val side: EarbudSide,
    val percentage: Int?,
    val chargingState: NoiseBleDecoder.ChargingState,
    val presence: ComponentPresence,
    val percentageSource: BatterySource,
    val chargingSource: BatterySource,
    val updatedAtMillis: Long,
    val chargingUpdatedAtMillis: Long,
    val freshness: ReadingFreshness,
    val chargingFreshness: ReadingFreshness,
    val tlvChannelLabel: String,
    val deviceAddressLabel: String,
    val rssiLabel: String
)

/**
 * Pure-Kotlin projection mapping [EarbudSide] and [NoiseBudsUiState] to the exact unified
 * telemetry shown on the Earbud Detail screen without altering underlying BLE/RFCOMM state.
 */
fun resolveEarbudTelemetry(
    side: EarbudSide,
    uiState: NoiseBudsUiState
): EarbudTelemetryDisplay {
    val persisted = uiState.persisted
    val isLeft = side == EarbudSide.LEFT
    val component = if (isLeft) persisted.leftComponent else persisted.rightComponent

    val percentage = if (component.presence == ComponentPresence.ABSENT) null else component.percentage
    val chargingState = component.chargingState
    val updatedAtMillis = component.percentageUpdatedAt ?: 0L
    val chargingUpdatedAtMillis = component.chargingUpdatedAt ?: 0L
    val freshness = if (isLeft) uiState.leftFreshness else uiState.rightFreshness
    val chargingFreshness = if (isLeft) uiState.leftChargingFreshness else uiState.rightChargingFreshness

    val tlvChannelLabel = when {
        isLeft && !persisted.swapLeftRight -> "0x11"
        !isLeft && !persisted.swapLeftRight -> "0x12 / 0x13"
        isLeft && persisted.swapLeftRight -> "0x12 / 0x13 (Swapped)"
        else -> "0x11 (Swapped)"
    }

    val deviceAddressLabel = persisted.detectedMacAddress
        .ifBlank { persisted.targetMacAddress }
        .ifBlank { "--" }

    val rssiLabel = persisted.lastRssi?.let { "$it dBm" } ?: "--"

    return EarbudTelemetryDisplay(
        side = side,
        percentage = percentage,
        chargingState = chargingState,
        presence = component.presence,
        percentageSource = component.percentageSource,
        chargingSource = component.chargingSource,
        updatedAtMillis = updatedAtMillis,
        chargingUpdatedAtMillis = chargingUpdatedAtMillis,
        freshness = freshness,
        chargingFreshness = chargingFreshness,
        tlvChannelLabel = tlvChannelLabel,
        deviceAddressLabel = deviceAddressLabel,
        rssiLabel = rssiLabel
    )
}

/**
 * Stateless horizontal swipe target resolver for switching between [EarbudSide.LEFT] and
 * [EarbudSide.RIGHT] while blocking small accidental drags, vertically biased scrolls, and
 * out-of-bounds swipes.
 */
object EarbudSwipeDetector {
    const val MIN_SWIPE_DISTANCE_DP: Float = 56f
    const val HORIZONTAL_DOMINANCE_RATIO: Float = 1.35f

    fun resolveSwipeTarget(
        currentSide: EarbudSide,
        deltaX: Float,
        deltaY: Float,
        thresholdPx: Float
    ): EarbudSide? {
        if (thresholdPx <= 0f) return null
        if (abs(deltaX) < thresholdPx) return null
        if (abs(deltaX) <= abs(deltaY) * HORIZONTAL_DOMINANCE_RATIO) return null

        return when {
            deltaX < 0f && currentSide == EarbudSide.LEFT -> EarbudSide.RIGHT
            deltaX > 0f && currentSide == EarbudSide.RIGHT -> EarbudSide.LEFT
            else -> null
        }
    }
}

/**
 * Per-gesture horizontal drag accumulator enforcing:
 * - Minimum swipe distance threshold
 * - Horizontal-over-vertical dominance (prevents vertical scroll triggers)
 * - At most one page switch per continuous drag gesture
 * - Clean state reset on gesture end/cancel so rapid repeated swipes stay consistent
 */
class EarbudSwipeSessionTracker(
    private val thresholdPx: Float
) {
    private var accumulatedX: Float = 0f
    private var accumulatedY: Float = 0f
    private var consumedThisGesture: Boolean = false

    val isGestureConsumed: Boolean
        get() = consumedThisGesture

    fun onGestureStart() {
        accumulatedX = 0f
        accumulatedY = 0f
        consumedThisGesture = false
    }

    fun onHorizontalDrag(
        currentSide: EarbudSide,
        dragAmountX: Float,
        dragAmountY: Float
    ): EarbudSide? {
        if (consumedThisGesture) return null
        accumulatedX += dragAmountX
        accumulatedY += dragAmountY

        val target = EarbudSwipeDetector.resolveSwipeTarget(
            currentSide = currentSide,
            deltaX = accumulatedX,
            deltaY = accumulatedY,
            thresholdPx = thresholdPx
        ) ?: return null

        consumedThisGesture = true
        return target
    }

    fun onGestureEnd() {
        accumulatedX = 0f
        accumulatedY = 0f
        consumedThisGesture = false
    }

    fun onGestureCancel() {
        accumulatedX = 0f
        accumulatedY = 0f
        consumedThisGesture = false
    }
}
