package com.example.data

import com.example.ble.HfpPrimaryEarbud
import com.example.ble.HfpTelemetryParser
import com.example.ble.HfpTelemetrySnapshot
import com.example.ble.NoiseBleDecoder
import com.example.ble.NoiseBleDecoder.DecodeStatus

/**
 * Single authoritative hybrid state merger combining BLE 0x4351 (primary) and optional
 * Classic Bluetooth HFP telemetry (secondary) for Left, Right, and Charging Case.
 *
 * Guarantees:
 * - Direct BLE numeric percentages (0x00..0x64) remain authoritative and set charging = false.
 * - BLE charging-status bytes (0x70..0x7F, 0xFD) set charging = true, preserve previous valid
 *   percentage (without refreshing percentageUpdatedAt), or adopt newer valid HFP component
 *   metadata / verified primary earbud fallback when available.
 * - BLE absent sentinel (0xFF) clears percentage to null, sets charging = false and presence = ABSENT,
 *   and is never silently overridden by HFP.
 * - Unknown BLE bytes never alter percentage, charging state, presence, or valid timestamps.
 * - Overall HFP readings NEVER populate the charging case and are NEVER copied to both earbuds.
 * - Older HFP data NEVER overwrites newer BLE percentages or charging states.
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
     * Merges a decoded BLE 0x4351 packet (with optional current HFP snapshot for charging-status
     * enrichment) into the raw Left, Right, and Case component states.
     *
     * Note: Operates strictly on raw BLE channels (0x11 = rawLeft, 0x12/0x13 = rawRight, 0x14 = case).
     * Any user-configured Left/Right swap stays strictly in the presentation layer.
     */
    fun mergeBlePacket(
        currentLeft: ComponentBatteryState,
        currentRight: ComponentBatteryState,
        currentCase: ComponentBatteryState,
        packet: NoiseBleDecoder.DecodedBatteryPacket,
        hfpSnapshot: HfpTelemetrySnapshot? = null,
        timestampMillis: Long
    ): MergedDeviceSnapshot {
        val activeHfp = hfpSnapshot?.takeIf { it.isTargetConnected != false }

        val leftHfpOverall = if (activeHfp?.primaryEarbud == HfpPrimaryEarbud.LEFT) {
            activeHfp.overallBatteryPercent
        } else {
            null
        }
        val rightHfpOverall = if (activeHfp?.primaryEarbud == HfpPrimaryEarbud.RIGHT) {
            activeHfp.overallBatteryPercent
        } else {
            null
        }

        val leftMerged = mergeBleComponent(
            current = currentLeft,
            bleObservation = packet.left,
            hfpComponentPercent = activeHfp?.leftBatteryPercent,
            hfpComponentUpdatedAt = activeHfp?.metadataUpdatedAt,
            hfpOverallPrimaryPercent = leftHfpOverall,
            hfpOverallUpdatedAt = activeHfp?.overallBatteryUpdatedAt,
            timestampMillis = timestampMillis
        )

        val rightMerged = mergeBleComponent(
            current = currentRight,
            bleObservation = packet.right,
            hfpComponentPercent = activeHfp?.rightBatteryPercent,
            hfpComponentUpdatedAt = activeHfp?.metadataUpdatedAt,
            hfpOverallPrimaryPercent = rightHfpOverall,
            hfpOverallUpdatedAt = activeHfp?.overallBatteryUpdatedAt,
            timestampMillis = timestampMillis
        )

        // Overall HFP fallback is NEVER passed to the charging case.
        val caseMerged = mergeBleComponent(
            current = currentCase,
            bleObservation = packet.chargingCase,
            hfpComponentPercent = activeHfp?.caseBatteryPercent,
            hfpComponentUpdatedAt = activeHfp?.metadataUpdatedAt,
            hfpOverallPrimaryPercent = null,
            hfpOverallUpdatedAt = null,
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
     * Merges a single component's BLE TLV observation according to the verified protocol rules.
     */
    fun mergeBleComponent(
        current: ComponentBatteryState,
        bleObservation: NoiseBleDecoder.ComponentReading?,
        hfpComponentPercent: Int? = null,
        hfpComponentUpdatedAt: Long? = null,
        hfpOverallPrimaryPercent: Int? = null,
        hfpOverallUpdatedAt: Long? = null,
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
            // Sets charging = true, updates chargingUpdatedAt, and resolves percentage by priority:
            //   1. Newer valid component-specific HFP percentage (if strictly newer or no cached BLE pct)
            //   2. Previously cached valid percentage (preserving its original percentageUpdatedAt!)
            //   3. Verified primary earbud overall HFP fallback (only if explicitly established)
            //   4. null (never fabricated)
            DecodeStatus.CHARGING_STATUS_ONLY -> {
                val validHfpComp = HfpTelemetryParser.parseOverallBatteryPercent(hfpComponentPercent)
                val validHfpOverall = HfpTelemetryParser.parseOverallBatteryPercent(hfpOverallPrimaryPercent)

                val existingValidPct = if (current.presence == ComponentPresence.ABSENT) null else current.percentage
                val existingPctTs = if (existingValidPct != null) (current.percentageUpdatedAt ?: 0L) else 0L
                val hfpCompTs = hfpComponentUpdatedAt ?: 0L

                val useHfpComponent = validHfpComp != null && (
                    existingValidPct == null ||
                        (hfpCompTs > existingPctTs)
                    )

                val finalPct: Int?
                val finalPctSource: BatterySource
                val finalPctUpdatedAt: Long?
                val pctWasUpdated: Boolean

                when {
                    useHfpComponent -> {
                        finalPct = validHfpComp
                        finalPctSource = BatterySource.HFP_COMPONENT
                        finalPctUpdatedAt = if (hfpCompTs > 0L) hfpCompTs else timestampMillis
                        pctWasUpdated = true
                    }
                    existingValidPct != null -> {
                        finalPct = existingValidPct
                        finalPctSource = current.percentageSource
                        finalPctUpdatedAt = current.percentageUpdatedAt
                        pctWasUpdated = false
                    }
                    validHfpOverall != null -> {
                        finalPct = validHfpOverall
                        finalPctSource = BatterySource.HFP_PRIMARY_FALLBACK
                        finalPctUpdatedAt = hfpOverallUpdatedAt?.takeIf { it > 0L } ?: timestampMillis
                        pctWasUpdated = true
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
     * Merges an optional Classic Bluetooth HFP snapshot into Left, Right, and Charging Case states.
     * Enforces BLE priority, never overrides BLE ABSENT components, never copies overall HFP
     * readings to both earbuds, and never applies overall HFP readings to the charging case.
     */
    fun mergeHfpSnapshot(
        currentLeft: ComponentBatteryState,
        currentRight: ComponentBatteryState,
        currentCase: ComponentBatteryState,
        snapshot: HfpTelemetrySnapshot,
        freshnessWindowMs: Long = BatteryRepository.FRESHNESS_WINDOW_MS
    ): MergedDeviceSnapshot {
        if (!snapshot.hasAnyBatteryReading || snapshot.isTargetConnected == false) {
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

        val leftMerged = mergeHfpComponent(
            current = currentLeft,
            isCase = false,
            isVerifiedPrimaryEarbud = snapshot.primaryEarbud == HfpPrimaryEarbud.LEFT,
            hfpComponentPercent = snapshot.leftBatteryPercent,
            hfpComponentCharging = snapshot.leftCharging,
            hfpOverallPercent = snapshot.overallBatteryPercent,
            hfpMetadataTimestampMillis = snapshot.metadataUpdatedAt,
            hfpOverallTimestampMillis = snapshot.overallBatteryUpdatedAt,
            freshnessWindowMs = freshnessWindowMs
        )

        val rightMerged = mergeHfpComponent(
            current = currentRight,
            isCase = false,
            isVerifiedPrimaryEarbud = snapshot.primaryEarbud == HfpPrimaryEarbud.RIGHT,
            hfpComponentPercent = snapshot.rightBatteryPercent,
            hfpComponentCharging = snapshot.rightCharging,
            hfpOverallPercent = snapshot.overallBatteryPercent,
            hfpMetadataTimestampMillis = snapshot.metadataUpdatedAt,
            hfpOverallTimestampMillis = snapshot.overallBatteryUpdatedAt,
            freshnessWindowMs = freshnessWindowMs
        )

        // Charging case NEVER uses overall HFP fallback.
        val caseMerged = mergeHfpComponent(
            current = currentCase,
            isCase = true,
            isVerifiedPrimaryEarbud = false,
            hfpComponentPercent = snapshot.caseBatteryPercent,
            hfpComponentCharging = snapshot.caseCharging,
            hfpOverallPercent = null,
            hfpMetadataTimestampMillis = snapshot.metadataUpdatedAt,
            hfpOverallTimestampMillis = null,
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

    fun mergeHfpComponent(
        current: ComponentBatteryState,
        isCase: Boolean,
        isVerifiedPrimaryEarbud: Boolean,
        hfpComponentPercent: Int?,
        hfpComponentCharging: Boolean?,
        hfpOverallPercent: Int?,
        hfpMetadataTimestampMillis: Long?,
        hfpOverallTimestampMillis: Long?,
        freshnessWindowMs: Long = BatteryRepository.FRESHNESS_WINDOW_MS
    ): ComponentMergeOutcome {
        // Explicit BLE ABSENT (0xFF) is never silently overridden by HFP.
        if (current.presence == ComponentPresence.ABSENT) {
            return ComponentMergeOutcome(
                state = current,
                percentageUpdated = false,
                chargingUpdated = false,
                presenceUpdated = false
            )
        }

        val validCompPct = HfpTelemetryParser.parseOverallBatteryPercent(hfpComponentPercent)
        val validOverallPct = if (!isCase && isVerifiedPrimaryEarbud) {
            HfpTelemetryParser.parseOverallBatteryPercent(hfpOverallPercent)
        } else {
            null
        }

        val metaTs = hfpMetadataTimestampMillis ?: 0L
        val overallTs = hfpOverallTimestampMillis ?: 0L
        val currentPctTs = current.percentageUpdatedAt ?: 0L
        val currentChargeTs = current.chargingUpdatedAt ?: 0L

        var nextPct = current.percentage
        var nextPctSource = current.percentageSource
        var nextPctUpdatedAt = current.percentageUpdatedAt
        var pctUpdated = false

        // 1. Component-specific HFP percentage (keys 10/11/12)
        if (validCompPct != null && metaTs > 0L) {
            val bleNumericIsFreshAndNewerOrEqual = current.percentageSource == BatterySource.BLE &&
                current.percentage != null &&
                current.charging != true &&
                (metaTs <= currentPctTs || (metaTs - currentPctTs) <= freshnessWindowMs)

            val hfpIsOlderThanExisting = current.percentage != null && metaTs <= currentPctTs

            if (!bleNumericIsFreshAndNewerOrEqual && !hfpIsOlderThanExisting) {
                nextPct = validCompPct
                nextPctSource = BatterySource.HFP_COMPONENT
                nextPctUpdatedAt = metaTs
                pctUpdated = true
            }
        } else if (validOverallPct != null && overallTs > 0L) {
            // 2. Verified primary earbud overall HFP fallback ONLY when no valid percentage exists
            //    (or updating an existing HFP_PRIMARY_FALLBACK with a newer reading).
            val canApplyOverall = current.percentage == null ||
                (current.percentageSource == BatterySource.HFP_PRIMARY_FALLBACK && overallTs > currentPctTs)
            if (canApplyOverall) {
                nextPct = validOverallPct
                nextPctSource = BatterySource.HFP_PRIMARY_FALLBACK
                nextPctUpdatedAt = overallTs
                pctUpdated = true
            }
        }

        // 3. Component-specific HFP charging metadata (keys 13/14/15) - independent of percentage!
        var nextCharging = current.charging
        var nextChargingSource = current.chargingSource
        var nextChargingUpdatedAt = current.chargingUpdatedAt
        var chargingUpdated = false

        if (hfpComponentCharging != null && metaTs > 0L) {
            val bleChargingIsNewerOrEqual = current.chargingSource == BatterySource.BLE &&
                current.charging != null &&
                metaTs <= currentChargeTs
            val bleChargingIsFresh = current.chargingSource == BatterySource.BLE &&
                current.charging != null &&
                (metaTs - currentChargeTs) in 0L..freshnessWindowMs
            val hfpChargingIsOlder = current.charging != null && metaTs <= currentChargeTs

            if (!bleChargingIsNewerOrEqual && !bleChargingIsFresh && !hfpChargingIsOlder) {
                nextCharging = hfpComponentCharging
                nextChargingSource = BatterySource.HFP_COMPONENT
                nextChargingUpdatedAt = metaTs
                chargingUpdated = true
            }
        }

        // 4. Presence: mark PRESENT only when component-specific HFP metadata arrived and presence was UNKNOWN.
        var nextPresence = current.presence
        var nextPresenceUpdatedAt = current.presenceUpdatedAt
        var presenceUpdated = false
        if (current.presence == ComponentPresence.UNKNOWN && (pctUpdated || chargingUpdated) &&
            (validCompPct != null || hfpComponentCharging != null) && metaTs > 0L
        ) {
            nextPresence = ComponentPresence.PRESENT
            nextPresenceUpdatedAt = metaTs
            presenceUpdated = true
        }

        val updatedState = current.copy(
            percentage = nextPct,
            charging = nextCharging,
            presence = nextPresence,
            percentageSource = nextPctSource,
            chargingSource = nextChargingSource,
            percentageUpdatedAt = nextPctUpdatedAt,
            chargingUpdatedAt = nextChargingUpdatedAt,
            presenceUpdatedAt = nextPresenceUpdatedAt
        )

        return ComponentMergeOutcome(
            state = updatedState,
            percentageUpdated = pctUpdated,
            chargingUpdated = chargingUpdated,
            presenceUpdated = presenceUpdated
        )
    }
}
