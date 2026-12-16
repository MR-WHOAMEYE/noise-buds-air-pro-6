package com.example.widget

import androidx.compose.ui.graphics.Color
import androidx.glance.unit.ColorProvider

/**
 * Reusable glassmorphism visual tokens for the Noise Air Buds Pro 6 Glance widgets.
 */
object WidgetGlassPalette {
    val FallbackBackdrop = ColorProvider(Color(0xDE141827))
    val FallbackPill = ColorProvider(Color(0x28FFFFFF))

    val TextPrimary = ColorProvider(Color(0xFFF3F6FC))
    val TextSecondary = ColorProvider(Color(0xFFB7C2D6))
    val TextMuted = ColorProvider(Color(0xFF8C97AD))
    val TextCharging = ColorProvider(Color(0xFF63EB8E))
    val TextLowBattery = ColorProvider(Color(0xFFFBBF24))
    val TextWarning = ColorProvider(Color(0xFFFCA5A5))
    val StatusLive = ColorProvider(Color(0xFF4ADE80))

    // Canvas ARGB colors for circular battery progress ring & glass highlight
    const val TRACK_COLOR_ARGB: Int = 0x456F7996
    const val TRACK_ABSENT_ARGB: Int = 0x26565F78

    const val INNER_GLOW_CENTER_ARGB: Int = 0x3D8094BC
    const val INNER_GLOW_EDGE_ARGB: Int = 0x10141B2E
    const val INNER_RIM_ARGB: Int = 0x24FFFFFF

    const val RING_GREEN_START_ARGB: Int = 0xFF34DF6C.toInt()
    const val RING_GREEN_MID_ARGB: Int = 0xFF56EF89.toInt()
    const val RING_GREEN_END_ARGB: Int = 0xFF1FC255.toInt()

    const val RING_LOW_START_ARGB: Int = 0xFFF59E0B.toInt()
    const val RING_LOW_MID_ARGB: Int = 0xFFFBBF24.toInt()
    const val RING_LOW_END_ARGB: Int = 0xFFD97706.toInt()

    const val RING_STALE_GREEN_START_ARGB: Int = 0xFF289F54.toInt()
    const val RING_STALE_GREEN_MID_ARGB: Int = 0xFF3CB569.toInt()
    const val RING_STALE_GREEN_END_ARGB: Int = 0xFF1E8444.toInt()

    const val RING_STALE_LOW_START_ARGB: Int = 0xFFB87814.toInt()
    const val RING_STALE_LOW_MID_ARGB: Int = 0xFFC98B20.toInt()
    const val RING_STALE_LOW_END_ARGB: Int = 0xFF96600E.toInt()

    const val BOLT_FILL_CHARGING_ARGB: Int = 0xFFF8FAFC.toInt()
    const val BOLT_FILL_FULL_ARGB: Int = 0xFF4AE87C.toInt()
    const val BOLT_OUTLINE_ARGB: Int = 0xFF101524.toInt()
}

/**
 * Color set used by [CircularBatteryRingRenderer] for a specific component state.
 */
data class RingColorSpec(
    val trackColorArgb: Int,
    val gradientColorsArgb: IntArray,
    val productAlpha: Float,
    val boltFillArgb: Int,
    val boltOutlineArgb: Int
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RingColorSpec) return false
        return trackColorArgb == other.trackColorArgb &&
            gradientColorsArgb.contentEquals(other.gradientColorsArgb) &&
            productAlpha == other.productAlpha &&
            boltFillArgb == other.boltFillArgb &&
            boltOutlineArgb == other.boltOutlineArgb
    }

    override fun hashCode(): Int {
        var result = trackColorArgb
        result = 31 * result + gradientColorsArgb.contentHashCode()
        result = 31 * result + productAlpha.hashCode()
        result = 31 * result + boltFillArgb
        result = 31 * result + boltOutlineArgb
        return result
    }
}
