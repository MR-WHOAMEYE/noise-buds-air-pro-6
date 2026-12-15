package com.example.data

import com.example.ble.NoiseBleDecoder.ChargingState

/**
 * Provenance of a battery percentage or charging-state observation.
 */
enum class BatterySource(val displayLabel: String) {
    BLE("BLE 0x4351"),
    HFP_COMPONENT("HFP Metadata"),
    HFP_PRIMARY_FALLBACK("HFP Primary Fallback"),
    NONE("None")
}

/**
 * Explicit component presence classification.
 * Distinguishes an absent/disconnected component (0xFF) from an unknown/unverified byte.
 */
enum class ComponentPresence(val displayLabel: String) {
    PRESENT("Present"),
    ABSENT("Absent"),
    UNKNOWN("Unknown")
}

/**
 * Unified per-component telemetry model shared across BLE 0x4351, Classic Bluetooth HFP,
 * DataStore persistence, Dashboard, Detail screens, BLE Inspector, Notifications, and Widgets.
 *
 * Percentage, charging, and presence timestamps are strictly independent so a charging-only
 * BLE packet (0x70-0x7F or 0xFD) never refreshes a cached percentage timestamp or marks
 * stale percentage data as LIVE.
 */
data class ComponentBatteryState(
    val percentage: Int? = null,
    val charging: Boolean? = null,
    val presence: ComponentPresence = ComponentPresence.UNKNOWN,
    val percentageSource: BatterySource = BatterySource.NONE,
    val chargingSource: BatterySource = BatterySource.NONE,
    val percentageUpdatedAt: Long? = null,
    val chargingUpdatedAt: Long? = null,
    val presenceUpdatedAt: Long? = null,
    val rawBleValue: Int? = null
) {
    val chargingState: ChargingState
        get() = when (charging) {
            true -> ChargingState.CHARGING
            false -> ChargingState.NOT_CHARGING
            null -> ChargingState.UNKNOWN
        }

    val isCharging: Boolean
        get() = charging == true

    val hasValidPercentage: Boolean
        get() = presence != ComponentPresence.ABSENT && percentage != null

    val latestActivityAt: Long
        get() = maxOf(
            percentageUpdatedAt ?: 0L,
            chargingUpdatedAt ?: 0L,
            presenceUpdatedAt ?: 0L
        )

    fun percentageFreshness(
        nowMillis: Long,
        liveSessionPercentageAt: Long = 0L,
        requireLiveSession: Boolean = false,
        windowMs: Long = BatteryRepository.FRESHNESS_WINDOW_MS
    ): ReadingFreshness {
        if (presence == ComponentPresence.ABSENT) return ReadingFreshness.UNAVAILABLE
        val updatedAt = percentageUpdatedAt ?: return ReadingFreshness.UNAVAILABLE
        if (percentage == null || updatedAt <= 0L) return ReadingFreshness.UNAVAILABLE
        val ageMs = nowMillis - updatedAt
        if (ageMs !in 0L..windowMs) return ReadingFreshness.STALE
        if (requireLiveSession && liveSessionPercentageAt <= 0L) return ReadingFreshness.STALE
        return ReadingFreshness.LIVE
    }

    fun chargingFreshness(
        nowMillis: Long,
        liveSessionChargingAt: Long = 0L,
        requireLiveSession: Boolean = false,
        windowMs: Long = BatteryRepository.FRESHNESS_WINDOW_MS
    ): ReadingFreshness {
        val updatedAt = chargingUpdatedAt ?: return ReadingFreshness.UNAVAILABLE
        if (charging == null || updatedAt <= 0L) return ReadingFreshness.UNAVAILABLE
        val ageMs = nowMillis - updatedAt
        if (ageMs !in 0L..windowMs) return ReadingFreshness.STALE
        if (requireLiveSession && liveSessionChargingAt <= 0L) return ReadingFreshness.STALE
        return ReadingFreshness.LIVE
    }

    fun presenceFreshness(
        nowMillis: Long,
        liveSessionPresenceAt: Long = 0L,
        requireLiveSession: Boolean = false,
        windowMs: Long = BatteryRepository.FRESHNESS_WINDOW_MS
    ): ReadingFreshness {
        val updatedAt = presenceUpdatedAt ?: return ReadingFreshness.UNAVAILABLE
        if (presence == ComponentPresence.UNKNOWN || updatedAt <= 0L) return ReadingFreshness.UNAVAILABLE
        val ageMs = nowMillis - updatedAt
        if (ageMs !in 0L..windowMs) return ReadingFreshness.STALE
        if (requireLiveSession && liveSessionPresenceAt <= 0L) return ReadingFreshness.STALE
        return ReadingFreshness.LIVE
    }
}
