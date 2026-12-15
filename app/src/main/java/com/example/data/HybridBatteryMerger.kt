package com.example.data

import com.example.ble.NoiseBleDecoder
import com.example.ble.NoiseBleDecoder.DecodeStatus
import com.example.ble.RfcommBatteryProtocol
import com.example.ble.RfcommBatterySnapshot

/**
 * Single authoritative hybrid state merger combining BLE 0x4351 (primary) and optional
 * Classic Bluetooth RFCOMM telemetry (secondary) independently for Left, Right, and Charging Case.
 *
 * Guarantees:
 * - Direct BLE numeric percentages (0x00..0x64) remain authoritative for percentage, set
 *   charging = false, update percentage & charging timestamps, and reject older RFCOMM readings.
 * - BLE charging-status bytes (0x70..0x7F, 0xFD) set charging = true (chargingSource = BLE),
 *   update chargingUpdatedAt, and prefer a fresh valid RFCOMM percentage for that component; if
 *   RFCOMM is unavailable, preserve the previously cached valid percentage WITHOUT refreshing
 *   percentageUpdatedAt (or keep null if none exists).
 * - BLE absent sentinel (0xFF) clears percentage to null, sets charging = false and presence = ABSENT,
 *   and is never silently restored by an older or asynchronous RFCOMM response.
 * - Unknown BLE bytes never alter percentage, charging state, presence, or valid timestamps.
 * - RFCOMM NEVER fabricates or modifies charging states (including charging case).
 * - Delayed asynchronous RFCOMM responses whose query started before a newer BLE reading NEVER
 *   overwrite the newer BLE reading.
 * - Percentage, charging, and presence timestamps remain strictly independent.
 */
object HybridBatteryMerger {

    data class MergedDeviceSnapshot(
        val rawLeft: ComponentBatteryState,
        val rawRight: ComponentBatteryState,
        val chargingCase: ComponentBatteryState,
        val leftPercentageUpdated: Boolean,
        val leftChargingUpdated: Boolean,
        val leftPresenceUpdated: Boolean,
        val rightPercentageUpdated: Boolean,
        val rightChargingUpdated: Boolean,
        val rightPresenceUpdated: Boolean,
        val casePercentageUpdated: Boolean,
        val caseChargingUpdated: Boolean,
        val casePresenceUpdated: Boolean
    ) {
        val anyChanged: Boolean
            get() = leftPercentageUpdated || leftChargingUpdated || leftPresenceUpdated ||
                rightPercentageUpdated || rightChargingUpdated || rightPresenceUpdated ||
                casePercentageUpdated || caseChargingUpdated || casePresenceUpdated
    }

    data class ComponentMergeOutcome(
        val state: ComponentBatteryState,
        val percentageUpdated: Boolean,
        val chargingUpdated: Boolean,
        val presenceUpdated: Boolean
    )

    /**
     * Merges a decoded BLE 0x4351 packet (with optional validated RFCOMM snapshot for
     * charging-status enrichment) into the raw Left, Right, and Case component states.
     *
     * Note: Operates strictly on raw BLE channels (0x11 = rawLeft, 0x12/0x13 = rawRight, 0x14 = case).
     * Presentation-layer Left/Right swapping stays strictly in [PersistedBudsState].
     */
    fun mergeBlePacket(
        currentLeft: ComponentBatteryState,
        currentRight: ComponentBatteryState,
        currentCase: ComponentBatteryState,
        packet: NoiseBleDecoder.DecodedBatteryPacket,
        rfcommSnapshot: RfcommBatterySnapshot? = null,
        timestampMillis: Long
    ): MergedDeviceSnapshot {
        val validRfcomm = rfcommSnapshot?.takeIf { it.identityValidated && it.hasAnyValidPercentage }

        val leftMerged = mergeBleComponent(
            current = currentLeft,
            bleObservation = packet.left,
            rfcommComponentPercent = validRfcomm?.leftPercentage,
            rfcommOrderingTimestamp = validRfcomm?.effectiveOrderingTimestamp,
            rfcommReceivedAt = validRfcomm?.receivedAt,
            timestampMillis = timestampMillis
        )

        val rightMerged = mergeBleComponent(
            current = currentRight,
            bleObservation = packet.right,
            rfcommComponentPercent = validRfcomm?.rightPercentage,
            rfcommOrderingTimestamp = validRfcomm?.effectiveOrderingTimestamp,
            rfcommReceivedAt = validRfcomm?.receivedAt,
            timestampMillis = timestampMillis
        )

        val caseMerged = mergeBleComponent(
            current = currentCase,
            bleObservation = packet.chargingCase,
            rfcommComponentPercent = validRfcomm?.casePercentage,
            rfcommOrderingTimestamp = validRfcomm?.effectiveOrderingTimestamp,
            rfcommReceivedAt = validRfcomm?.receivedAt,
            timestampMillis = timestampMillis
        )

        return MergedDeviceSnapshot(
            rawLeft = leftMerged.state,
            rawRight = rightMerged.state,
            chargingCase = caseMerged.state,
            leftPercentageUpdated = leftMerged.percentageUpdated,
            leftChargingUpdated = leftMerged.chargingUpdated,
            leftPresenceUpdated = leftMerged.presenceUpdated,
            rightPercentageUpdated = rightMerged.percentageUpdated,
            rightChargingUpdated = rightMerged.chargingUpdated,
            rightPresenceUpdated = rightMerged.presenceUpdated,
            casePercentageUpdated = caseMerged.percentageUpdated,
            caseChargingUpdated = caseMerged.chargingUpdated,
            casePresenceUpdated = caseMerged.presenceUpdated
        )
    }

    /**
     * Merges a single component's BLE TLV observation according to verified protocol rules.
     */
    fun mergeBleComponent(
        current: ComponentBatteryState,
        bleObservation: NoiseBleDecoder.ComponentReading?,
        rfcommComponentPercent: Int? = null,
        rfcommOrderingTimestamp: Long? = null,
        rfcommReceivedAt: Long? = null,
        timestampMillis: Long
    ): ComponentMergeOutcome {
        if (bleObservation == null) {
            return ComponentMergeOutcome(
                state = current,
                percentageUpdated = false,
                chargingUpdated = false,
                presenceUpdated = false
            )
        }

        return when (bleObservation.status) {
            // Omitted TLV tag -> no update to this component (distinct from explicit 0xFF absent)
            DecodeStatus.ABSENT -> ComponentMergeOutcome(
                state = current,
                percentageUpdated = false,
                chargingUpdated = false,
                presenceUpdated = false
            )

            // Unknown BLE bytes must NEVER alter percentage, charging, presence, or timestamps.
            DecodeStatus.UNKNOWN_VALUE -> ComponentMergeOutcome(
                state = current.copy(rawBleValue = bleObservation.rawValue),
                percentageUpdated = false,
                chargingUpdated = false,
                presenceUpdated = false
            )

            // 0xFF: Component absent/disconnected -> percentage = null, charging = false, presence = ABSENT.
            DecodeStatus.ABSENT_COMPONENT -> ComponentMergeOutcome(
                state = ComponentBatteryState(
                    percentage = null,
                    charging = false,
                    presence = ComponentPresence.ABSENT,
                    percentageSource = BatterySource.NONE,
                    chargingSource = BatterySource.BLE,
                    percentageUpdatedAt = null,
                    chargingUpdatedAt = timestampMillis,
                    presenceUpdatedAt = timestampMillis,
                    rawBleValue = bleObservation.rawValue
                ),
                percentageUpdated = false,
                chargingUpdated = true,
                presenceUpdated = true
            )

            // 0x00..0x64: Direct numeric BLE reading -> authoritative percentage, charging = false, PRESENT.
            DecodeStatus.VALID_READING -> {
                val pct = bleObservation.percentage ?: return ComponentMergeOutcome(
                    state = current,
                    percentageUpdated = false,
                    chargingUpdated = false,
                    presenceUpdated = false
                )
                ComponentMergeOutcome(
                    state = ComponentBatteryState(
                        percentage = pct,
                        charging = false,
                        presence = ComponentPresence.PRESENT,
                        percentageSource = BatterySource.BLE,
                        chargingSource = BatterySource.BLE,
                        percentageUpdatedAt = timestampMillis,
                        chargingUpdatedAt = timestampMillis,
                        presenceUpdatedAt = timestampMillis,
                        rawBleValue = bleObservation.rawValue
                    ),
                    percentageUpdated = true,
                    chargingUpdated = true,
                    presenceUpdated = true
                )
            }

            // 0x70..0x7F or 0xFD: Charging/seated status only.
            // Sets charging = true (chargingSource = BLE), updates chargingUpdatedAt, and resolves percentage:
            //   1. Fresh valid RFCOMM percentage for this component (when newer than cached pct or cached is null)
            //   2. Previously cached valid percentage (preserving its ORIGINAL percentageUpdatedAt & source!)
            //   3. null (never fabricated)
            DecodeStatus.CHARGING_STATUS_ONLY -> {
                val validRfcommPct = rfcommComponentPercent?.let {
                    RfcommBatteryProtocol.parseBatteryPercentageByte(it)
                }

                val existingValidPct = if (current.presence == ComponentPresence.ABSENT) null else current.percentage
                val existingPctTs = if (existingValidPct != null) (current.percentageUpdatedAt ?: 0L) else 0L
                val rfcommOrderTs = rfcommOrderingTimestamp ?: rfcommReceivedAt ?: 0L
                val rfcommTs = rfcommReceivedAt ?: rfcommOrderTs

                val useRfcomm = validRfcommPct != null && rfcommTs > 0L && (
                    existingValidPct == null || rfcommOrderTs > existingPctTs
                    )

                val finalPct: Int?
                val finalPctSource: BatterySource
                val finalPctUpdatedAt: Long?
                val pctWasUpdated: Boolean

                when {
                    useRfcomm -> {
                        finalPct = validRfcommPct
                        finalPctSource = BatterySource.RFCOMM
                        finalPctUpdatedAt = rfcommTs
                        pctWasUpdated = true
                    }
                    existingValidPct != null -> {
                        finalPct = existingValidPct
                        finalPctSource = current.percentageSource
                        finalPctUpdatedAt = current.percentageUpdatedAt
                        pctWasUpdated = false
                    }
                    else -> {
                        finalPct = null
                        finalPctSource = BatterySource.NONE
                        finalPctUpdatedAt = null
                        pctWasUpdated = false
                    }
                }

                ComponentMergeOutcome(
                    state = ComponentBatteryState(
                        percentage = finalPct,
                        charging = true,
                        presence = ComponentPresence.PRESENT,
                        percentageSource = finalPctSource,
                        chargingSource = BatterySource.BLE,
                        percentageUpdatedAt = finalPctUpdatedAt,
                        chargingUpdatedAt = timestampMillis,
                        presenceUpdatedAt = timestampMillis,
                        rawBleValue = bleObservation.rawValue
                    ),
                    percentageUpdated = pctWasUpdated,
                    chargingUpdated = true,
                    presenceUpdated = true
                )
            }
        }
    }

    /**
     * Merges an identity-validated Classic Bluetooth RFCOMM battery snapshot independently
     * across Left, Right, and Charging Case.
     *
     * Rules enforced:
     * - Rejects unvalidated snapshots (`identityValidated == false`).
     * - Direct numeric BLE readings stay authoritative (delayed or stale RFCOMM never overwrites them).
     * - Never restores a component marked [ComponentPresence.ABSENT] by BLE `0xFF`.
     * - Never fabricates or modifies charging states (especially charging case).
     * - Keeps RFCOMM percentage timestamps strictly independent of BLE charging timestamps.
     */
    fun mergeRfcommSnapshot(
        currentLeft: ComponentBatteryState,
        currentRight: ComponentBatteryState,
        currentCase: ComponentBatteryState,
        snapshot: RfcommBatterySnapshot,
        freshnessWindowMs: Long = BatteryRepository.FRESHNESS_WINDOW_MS
    ): MergedDeviceSnapshot {
        if (!snapshot.identityValidated || !snapshot.hasAnyValidPercentage) {
            return MergedDeviceSnapshot(
                rawLeft = currentLeft,
                rawRight = currentRight,
                chargingCase = currentCase,
                leftPercentageUpdated = false,
                leftChargingUpdated = false,
                leftPresenceUpdated = false,
                rightPercentageUpdated = false,
                rightChargingUpdated = false,
                rightPresenceUpdated = false,
                casePercentageUpdated = false,
                caseChargingUpdated = false,
                casePresenceUpdated = false
            )
        }

        val leftMerged = mergeRfcommComponent(
            current = currentLeft,
            rfcommPercent = snapshot.leftPercentage,
            queryStartedAt = snapshot.effectiveOrderingTimestamp,
            receivedAt = snapshot.receivedAt,
            freshnessWindowMs = freshnessWindowMs
        )

        val rightMerged = mergeRfcommComponent(
            current = currentRight,
            rfcommPercent = snapshot.rightPercentage,
            queryStartedAt = snapshot.effectiveOrderingTimestamp,
            receivedAt = snapshot.receivedAt,
            freshnessWindowMs = freshnessWindowMs
        )

        val caseMerged = mergeRfcommComponent(
            current = currentCase,
            rfcommPercent = snapshot.casePercentage,
            queryStartedAt = snapshot.effectiveOrderingTimestamp,
            receivedAt = snapshot.receivedAt,
            freshnessWindowMs = freshnessWindowMs
        )

        return MergedDeviceSnapshot(
            rawLeft = leftMerged.state,
            rawRight = rightMerged.state,
            chargingCase = caseMerged.state,
            leftPercentageUpdated = leftMerged.percentageUpdated,
            leftChargingUpdated = leftMerged.chargingUpdated,
            leftPresenceUpdated = leftMerged.presenceUpdated,
            rightPercentageUpdated = rightMerged.percentageUpdated,
            rightChargingUpdated = rightMerged.chargingUpdated,
            rightPresenceUpdated = rightMerged.presenceUpdated,
            casePercentageUpdated = caseMerged.percentageUpdated,
            caseChargingUpdated = caseMerged.chargingUpdated,
            casePresenceUpdated = caseMerged.presenceUpdated
        )
    }

    fun mergeRfcommComponent(
        current: ComponentBatteryState,
        rfcommPercent: Int?,
        queryStartedAt: Long,
        receivedAt: Long,
        freshnessWindowMs: Long = BatteryRepository.FRESHNESS_WINDOW_MS
    ): ComponentMergeOutcome {
        // Explicit BLE ABSENT (0xFF) must NEVER be silently restored by an RFCOMM response.
        if (current.presence == ComponentPresence.ABSENT) {
            return ComponentMergeOutcome(
                state = current,
                percentageUpdated = false,
                chargingUpdated = false,
                presenceUpdated = false
            )
        }

        val validPct = rfcommPercent?.let { RfcommBatteryProtocol.parseBatteryPercentageByte(it) }
        if (validPct == null || receivedAt <= 0L) {
            return ComponentMergeOutcome(
                state = current,
                percentageUpdated = false,
                chargingUpdated = false,
                presenceUpdated = false
            )
        }

        val orderingTs = if (queryStartedAt > 0L) queryStartedAt else receivedAt
        val currentPctTs = current.percentageUpdatedAt ?: 0L

        // Stale response protection: if a newer reading arrived AFTER this RFCOMM query started
        // (e.g., BLE Left=95% -> RFCOMM starts -> BLE Left=98% -> RFCOMM returns 97%), REJECT!
        if (current.percentage != null && currentPctTs >= orderingTs) {
            return ComponentMergeOutcome(
                state = current,
                percentageUpdated = false,
                chargingUpdated = false,
                presenceUpdated = false
            )
        }

        // Direct numeric BLE readings (charging != true) remain authoritative while fresh.
        val bleDirectNumericIsFresh = current.percentageSource == BatterySource.BLE &&
            current.percentage != null &&
            current.charging != true &&
            (receivedAt - currentPctTs) in 0L..freshnessWindowMs
        if (bleDirectNumericIsFresh) {
            return ComponentMergeOutcome(
                state = current,
                percentageUpdated = false,
                chargingUpdated = false,
                presenceUpdated = false
            )
        }

        // If current percentage was already supplied by RFCOMM, reject older responses.
        if (current.percentage != null && receivedAt <= currentPctTs) {
            return ComponentMergeOutcome(
                state = current,
                percentageUpdated = false,
                chargingUpdated = false,
                presenceUpdated = false
            )
        }

        val presenceWasUnknown = current.presence == ComponentPresence.UNKNOWN
        val nextPresence = if (presenceWasUnknown) ComponentPresence.PRESENT else current.presence
        val nextPresenceUpdatedAt = if (presenceWasUnknown) receivedAt else current.presenceUpdatedAt

        // RFCOMM supplies ONLY percentage (and initial presence if UNKNOWN).
        // Charging state, charging source, and charging timestamp are NEVER fabricated or altered.
        val updatedState = current.copy(
            percentage = validPct,
            presence = nextPresence,
            percentageSource = BatterySource.RFCOMM,
            percentageUpdatedAt = receivedAt,
            presenceUpdatedAt = nextPresenceUpdatedAt
        )

        return ComponentMergeOutcome(
            state = updatedState,
            percentageUpdated = true,
            chargingUpdated = false,
            presenceUpdated = presenceWasUnknown
        )
    }
}
