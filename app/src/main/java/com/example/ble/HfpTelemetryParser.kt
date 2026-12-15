package com.example.ble

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Operational capability/status of the optional Classic Bluetooth HFP battery source.
 * BLE 0x4351 remains independently operational regardless of this status.
 */
enum class HfpStatus(val displayLabel: String) {
    AVAILABLE("Available"),
    UNAVAILABLE("Unavailable"),
    PERMISSION_DENIED("Permission Denied"),
    API_RESTRICTED("API Restricted"),
    BLUETOOTH_DISABLED("Bluetooth Disabled"),
    DEVICE_NOT_BONDED("Not Bonded"),
    DEVICE_DISCONNECTED("Disconnected")
}

/**
 * Fine-grained Android SDK accessibility status for each HFP battery mechanism.
 */
enum class HfpApiAccessStatus(val displayLabel: String) {
    AVAILABLE("Available"),
    API_RESTRICTED("Restricted (@SystemApi / Hidden)"),
    UNSUPPORTED("Unsupported"),
    PERMISSION_DENIED("Permission Denied"),
    UNAVAILABLE("Unavailable")
}

/**
 * Verified primary earbud role when an overall HFP battery reading is confirmed to belong
 * to a specific earbud. Left null when primary earbud ownership is not proven.
 */
enum class HfpPrimaryEarbud {
    LEFT,
    RIGHT
}

/**
 * Diagnostic and telemetry snapshot emitted by the optional Classic Bluetooth HFP monitor.
 */
data class HfpTelemetrySnapshot(
    val status: HfpStatus = HfpStatus.UNAVAILABLE,
    val targetMacAddress: String = "",
    val isBluetoothEnabled: Boolean = false,
    val hasConnectPermission: Boolean = false,
    val isTargetBonded: Boolean = false,
    val isTargetConnected: Boolean? = null,
    val overallBatteryPercent: Int? = null,
    val overallBatteryUpdatedAt: Long? = null,
    val leftBatteryPercent: Int? = null,
    val rightBatteryPercent: Int? = null,
    val caseBatteryPercent: Int? = null,
    val leftCharging: Boolean? = null,
    val rightCharging: Boolean? = null,
    val caseCharging: Boolean? = null,
    val metadataUpdatedAt: Long? = null,
    val primaryEarbud: HfpPrimaryEarbud? = null,
    val batteryBroadcastAccess: HfpApiAccessStatus = HfpApiAccessStatus.API_RESTRICTED,
    val getBatteryLevelAccess: HfpApiAccessStatus = HfpApiAccessStatus.API_RESTRICTED,
    val metadataApiAccess: HfpApiAccessStatus = HfpApiAccessStatus.API_RESTRICTED,
    val vendorAtEventAccess: HfpApiAccessStatus = HfpApiAccessStatus.UNAVAILABLE,
    val lastError: String = "",
    val lastPolledAt: Long = 0L
) {
    val hasAnyBatteryReading: Boolean
        get() = overallBatteryPercent != null ||
            leftBatteryPercent != null ||
            rightBatteryPercent != null ||
            caseBatteryPercent != null ||
            leftCharging != null ||
            rightCharging != null ||
            caseCharging != null

    val hasAnyComponentMetadata: Boolean
        get() = leftBatteryPercent != null ||
            rightBatteryPercent != null ||
            caseBatteryPercent != null ||
            leftCharging != null ||
            rightCharging != null ||
            caseCharging != null
}

/**
 * Minimal abstraction over platform HFP telemetry reads so both the Android runtime
 * (strictly public SDK) and pure-JVM unit tests can exercise every parsing, restriction,
 * and exception path cleanly.
 */
interface HfpDeviceTelemetryAdapter {
    fun readOverallBatteryLevel(): Int?
    fun readMetadata(key: Int): ByteArray?
    val supportsOverallBatteryApi: Boolean
    val supportsMetadataApi: Boolean
}

/**
 * Pure-Kotlin parser for Classic Bluetooth HFP battery values, public vendor-specific AT events,
 * and AOSP untethered component metadata (keys 10..15).
 *
 * Strictly validates ranges and UTF-8 encoding and NEVER coerces invalid values to 0% or false.
 */
object HfpTelemetryParser {

    // AOSP BluetoothDevice untethered metadata key identifiers (SystemApi / BLUETOOTH_PRIVILEGED)
    const val METADATA_UNTETHERED_LEFT_BATTERY: Int = 10
    const val METADATA_UNTETHERED_RIGHT_BATTERY: Int = 11
    const val METADATA_UNTETHERED_CASE_BATTERY: Int = 12
    const val METADATA_UNTETHERED_LEFT_CHARGING: Int = 13
    const val METADATA_UNTETHERED_RIGHT_CHARGING: Int = 14
    const val METADATA_UNTETHERED_CASE_CHARGING: Int = 15

    const val MIN_VALID_BATTERY_PERCENT: Int = 0
    const val MAX_VALID_BATTERY_PERCENT: Int = 100

    /**
     * Validates an overall HFP battery reading.
     * 0..100 = valid; anything else (including -1 / BluetoothDevice.BATTERY_LEVEL_UNKNOWN) = null.
     */
    fun parseOverallBatteryPercent(rawLevel: Int?): Int? {
        if (rawLevel == null) return null
        return if (rawLevel in MIN_VALID_BATTERY_PERCENT..MAX_VALID_BATTERY_PERCENT) {
            rawLevel
        } else {
            null
        }
    }

    /**
     * Safely decodes an untethered component battery metadata byte array as strict UTF-8.
     * Returns 0..100 only for well-formed integer strings in range; null otherwise.
     */
    fun parseBatteryMetadata(bytes: ByteArray?): Int? {
        val text = decodeStrictUtf8(bytes)?.trim() ?: return null
        if (text.isEmpty()) return null
        val parsed = text.toIntOrNull() ?: return null
        return if (parsed in MIN_VALID_BATTERY_PERCENT..MAX_VALID_BATTERY_PERCENT) {
            parsed
        } else {
            null
        }
    }

    /**
     * Safely decodes an untethered component charging metadata byte array as strict UTF-8.
     * Accepts ONLY explicitly recognized Boolean representations ("true", "false", "1", "0").
     * Never interprets malformed strings or invalid bytes as false.
     */
    fun parseChargingMetadata(bytes: ByteArray?): Boolean? {
        val text = decodeStrictUtf8(bytes)?.trim()?.lowercase() ?: return null
        return when (text) {
            "true", "1" -> true
            "false", "0" -> false
            else -> null
        }
    }

    /**
     * Parses public Android `BluetoothHeadset.ACTION_VENDOR_SPECIFIC_HEADSET_EVENT` arguments
     * for standard HFP vendor battery commands (e.g. Apple `AT+IPHONEACCEV` key 1, value 0..9).
     * Returns a validated 0..100 overall battery percentage or null if unrecognized/invalid.
     */
    fun parseVendorHeadsetBattery(command: String?, args: Array<out Any>?): Int? {
        if (command.isNullOrBlank() || args.isNullOrEmpty()) return null
        val normalizedCmd = command.trim().uppercase()

        if (normalizedCmd == "+IPHONEACCEV" || normalizedCmd == "IPHONEACCEV") {
            // Format: [pairCount, key1, value1, key2, value2, ...]
            val pairCount = (args.firstOrNull() as? Number)?.toInt()
                ?: args.firstOrNull()?.toString()?.toIntOrNull()
                ?: return null
            if (pairCount <= 0) return null

            var argIndex = 1
            var pairsProcessed = 0
            while (pairsProcessed < pairCount && argIndex + 1 < args.size) {
                val key = (args[argIndex] as? Number)?.toInt()
                    ?: args[argIndex].toString().toIntOrNull()
                val value = (args[argIndex + 1] as? Number)?.toInt()
                    ?: args[argIndex + 1].toString().toIntOrNull()
                // Key 1 = Battery Level, value 0..9 -> (value + 1) * 10%
                if (key == 1 && value != null && value in 0..9) {
                    return parseOverallBatteryPercent((value + 1) * 10)
                }
                argIndex += 2
                pairsProcessed++
            }
            return null
        }

        if (normalizedCmd == "+XEVENT" || normalizedCmd == "XEVENT") {
            // Format: ["BATTERY", level, numLevels, ...]
            val eventType = args.firstOrNull()?.toString()?.trim()?.uppercase()
            if (eventType == "BATTERY" && args.size >= 3) {
                val level = (args[1] as? Number)?.toInt() ?: args[1].toString().toIntOrNull()
                val numLevels = (args[2] as? Number)?.toInt() ?: args[2].toString().toIntOrNull()
                if (level != null && numLevels != null && numLevels > 1 && level in 0 until numLevels) {
                    val pct = ((level + 1) * 100) / numLevels
                    return parseOverallBatteryPercent(pct)
                }
            }
        }

        return null
    }

    /**
     * Reads overall battery and untethered component metadata through [adapter] while isolating
     * [SecurityException], [NoSuchMethodError], [UnsupportedOperationException], and unexpected
     * runtime failures so HFP restrictions never crash the application.
     */
    fun readFromAdapter(
        targetMacAddress: String,
        isBluetoothEnabled: Boolean,
        hasConnectPermission: Boolean,
        isTargetBonded: Boolean,
        isTargetConnected: Boolean?,
        adapter: HfpDeviceTelemetryAdapter,
        primaryEarbud: HfpPrimaryEarbud? = null,
        batteryBroadcastAccess: HfpApiAccessStatus = HfpApiAccessStatus.API_RESTRICTED,
        vendorAtEventAccess: HfpApiAccessStatus = HfpApiAccessStatus.UNAVAILABLE,
        existingOverallPercent: Int? = null,
        existingOverallUpdatedAt: Long? = null,
        timestampMillis: Long = System.currentTimeMillis()
    ): HfpTelemetrySnapshot {
        val normMac = targetMacAddress.trim().uppercase()

        if (!hasConnectPermission) {
            return HfpTelemetrySnapshot(
                status = HfpStatus.PERMISSION_DENIED,
                targetMacAddress = normMac,
                isBluetoothEnabled = isBluetoothEnabled,
                hasConnectPermission = false,
                isTargetBonded = false,
                isTargetConnected = null,
                batteryBroadcastAccess = batteryBroadcastAccess,
                getBatteryLevelAccess = HfpApiAccessStatus.PERMISSION_DENIED,
                metadataApiAccess = HfpApiAccessStatus.PERMISSION_DENIED,
                vendorAtEventAccess = HfpApiAccessStatus.PERMISSION_DENIED,
                lastError = "BLUETOOTH_CONNECT permission not granted",
                lastPolledAt = timestampMillis
            )
        }

        if (!isBluetoothEnabled) {
            return HfpTelemetrySnapshot(
                status = HfpStatus.BLUETOOTH_DISABLED,
                targetMacAddress = normMac,
                isBluetoothEnabled = false,
                hasConnectPermission = true,
                isTargetBonded = false,
                isTargetConnected = false,
                batteryBroadcastAccess = batteryBroadcastAccess,
                getBatteryLevelAccess = if (adapter.supportsOverallBatteryApi) {
                    HfpApiAccessStatus.UNAVAILABLE
                } else {
                    HfpApiAccessStatus.API_RESTRICTED
                },
                metadataApiAccess = if (adapter.supportsMetadataApi) {
                    HfpApiAccessStatus.UNAVAILABLE
                } else {
                    HfpApiAccessStatus.API_RESTRICTED
                },
                vendorAtEventAccess = vendorAtEventAccess,
                lastError = "Bluetooth adapter is turned off",
                lastPolledAt = timestampMillis
            )
        }

        if (!isTargetBonded) {
            return HfpTelemetrySnapshot(
                status = HfpStatus.DEVICE_NOT_BONDED,
                targetMacAddress = normMac,
                isBluetoothEnabled = true,
                hasConnectPermission = true,
                isTargetBonded = false,
                isTargetConnected = false,
                batteryBroadcastAccess = batteryBroadcastAccess,
                getBatteryLevelAccess = if (adapter.supportsOverallBatteryApi) {
                    HfpApiAccessStatus.UNAVAILABLE
                } else {
                    HfpApiAccessStatus.API_RESTRICTED
                },
                metadataApiAccess = if (adapter.supportsMetadataApi) {
                    HfpApiAccessStatus.UNAVAILABLE
                } else {
                    HfpApiAccessStatus.API_RESTRICTED
                },
                vendorAtEventAccess = vendorAtEventAccess,
                lastError = if (normMac.isBlank()) {
                    "No target headset MAC configured"
                } else {
                    "Configured headset $normMac is not bonded in Android Bluetooth settings"
                },
                lastPolledAt = timestampMillis
            )
        }

        if (isTargetConnected == false) {
            return HfpTelemetrySnapshot(
                status = HfpStatus.DEVICE_DISCONNECTED,
                targetMacAddress = normMac,
                isBluetoothEnabled = true,
                hasConnectPermission = true,
                isTargetBonded = true,
                isTargetConnected = false,
                batteryBroadcastAccess = batteryBroadcastAccess,
                getBatteryLevelAccess = if (adapter.supportsOverallBatteryApi) {
                    HfpApiAccessStatus.UNAVAILABLE
                } else {
                    HfpApiAccessStatus.API_RESTRICTED
                },
                metadataApiAccess = if (adapter.supportsMetadataApi) {
                    HfpApiAccessStatus.UNAVAILABLE
                } else {
                    HfpApiAccessStatus.API_RESTRICTED
                },
                vendorAtEventAccess = vendorAtEventAccess,
                lastError = "Headset $normMac is bonded but HFP is currently disconnected",
                lastPolledAt = timestampMillis
            )
        }

        val errors = mutableListOf<String>()

        // 1. Overall HFP battery level
        var overallPercent: Int? = parseOverallBatteryPercent(existingOverallPercent)
        var overallUpdatedAt: Long? = if (overallPercent != null) existingOverallUpdatedAt else null
        val getBatteryAccess: HfpApiAccessStatus = if (!adapter.supportsOverallBatteryApi) {
            errors.add("getBatteryLevel() restricted in public Android SDK")
            HfpApiAccessStatus.API_RESTRICTED
        } else {
            try {
                val read = parseOverallBatteryPercent(adapter.readOverallBatteryLevel())
                if (read != null) {
                    overallPercent = read
                    overallUpdatedAt = timestampMillis
                }
                HfpApiAccessStatus.AVAILABLE
            } catch (se: SecurityException) {
                errors.add("Overall battery SecurityException: ${se.message ?: "permission denied"}")
                HfpApiAccessStatus.PERMISSION_DENIED
            } catch (e: NoSuchMethodError) {
                errors.add("getBatteryLevel() unsupported: ${e.message ?: "not found"}")
                HfpApiAccessStatus.UNSUPPORTED
            } catch (e: UnsupportedOperationException) {
                errors.add("getBatteryLevel() unsupported: ${e.message ?: "unsupported"}")
                HfpApiAccessStatus.UNSUPPORTED
            } catch (e: Throwable) {
                errors.add("Overall battery read failed: ${e.message ?: e::class.simpleName}")
                HfpApiAccessStatus.UNAVAILABLE
            }
        }

        // 2. Untethered component metadata (keys 10..15)
        var leftPct: Int? = null
        var rightPct: Int? = null
        var casePct: Int? = null
        var leftChg: Boolean? = null
        var rightChg: Boolean? = null
        var caseChg: Boolean? = null
        var metaUpdatedAt: Long? = null

        val metadataAccess: HfpApiAccessStatus = if (!adapter.supportsMetadataApi) {
            errors.add("getMetadata(10..15) requires BLUETOOTH_PRIVILEGED (@SystemApi)")
            HfpApiAccessStatus.API_RESTRICTED
        } else {
            try {
                leftPct = parseBatteryMetadata(adapter.readMetadata(METADATA_UNTETHERED_LEFT_BATTERY))
                rightPct = parseBatteryMetadata(adapter.readMetadata(METADATA_UNTETHERED_RIGHT_BATTERY))
                casePct = parseBatteryMetadata(adapter.readMetadata(METADATA_UNTETHERED_CASE_BATTERY))
                leftChg = parseChargingMetadata(adapter.readMetadata(METADATA_UNTETHERED_LEFT_CHARGING))
                rightChg = parseChargingMetadata(adapter.readMetadata(METADATA_UNTETHERED_RIGHT_CHARGING))
                caseChg = parseChargingMetadata(adapter.readMetadata(METADATA_UNTETHERED_CASE_CHARGING))
                if (leftPct != null || rightPct != null || casePct != null ||
                    leftChg != null || rightChg != null || caseChg != null
                ) {
                    metaUpdatedAt = timestampMillis
                }
                HfpApiAccessStatus.AVAILABLE
            } catch (se: SecurityException) {
                errors.add("Metadata SecurityException (BLUETOOTH_PRIVILEGED required): ${se.message ?: "denied"}")
                HfpApiAccessStatus.API_RESTRICTED
            } catch (e: NoSuchMethodError) {
                errors.add("getMetadata() unsupported: ${e.message ?: "not found"}")
                HfpApiAccessStatus.UNSUPPORTED
            } catch (e: UnsupportedOperationException) {
                errors.add("getMetadata() unsupported: ${e.message ?: "unsupported"}")
                HfpApiAccessStatus.UNSUPPORTED
            } catch (e: Throwable) {
                errors.add("Metadata read failed: ${e.message ?: e::class.simpleName}")
                HfpApiAccessStatus.UNAVAILABLE
            }
        }

        val anyTelemetryAvailable = overallPercent != null ||
            metaUpdatedAt != null ||
            getBatteryAccess == HfpApiAccessStatus.AVAILABLE ||
            metadataAccess == HfpApiAccessStatus.AVAILABLE ||
            vendorAtEventAccess == HfpApiAccessStatus.AVAILABLE

        val resolvedStatus = when {
            overallPercent != null || metaUpdatedAt != null -> HfpStatus.AVAILABLE
            getBatteryAccess == HfpApiAccessStatus.PERMISSION_DENIED -> HfpStatus.PERMISSION_DENIED
            getBatteryAccess == HfpApiAccessStatus.API_RESTRICTED &&
                metadataAccess == HfpApiAccessStatus.API_RESTRICTED &&
                batteryBroadcastAccess == HfpApiAccessStatus.API_RESTRICTED &&
                vendorAtEventAccess != HfpApiAccessStatus.AVAILABLE -> HfpStatus.API_RESTRICTED
            anyTelemetryAvailable -> HfpStatus.AVAILABLE
            else -> HfpStatus.UNAVAILABLE
        }

        return HfpTelemetrySnapshot(
            status = resolvedStatus,
            targetMacAddress = normMac,
            isBluetoothEnabled = true,
            hasConnectPermission = true,
            isTargetBonded = true,
            isTargetConnected = isTargetConnected,
            overallBatteryPercent = overallPercent,
            overallBatteryUpdatedAt = overallUpdatedAt,
            leftBatteryPercent = leftPct,
            rightBatteryPercent = rightPct,
            caseBatteryPercent = casePct,
            leftCharging = leftChg,
            rightCharging = rightChg,
            caseCharging = caseChg,
            metadataUpdatedAt = metaUpdatedAt,
            primaryEarbud = primaryEarbud,
            batteryBroadcastAccess = batteryBroadcastAccess,
            getBatteryLevelAccess = getBatteryAccess,
            metadataApiAccess = metadataAccess,
            vendorAtEventAccess = vendorAtEventAccess,
            lastError = errors.joinToString(" · "),
            lastPolledAt = timestampMillis
        )
    }

    private fun decodeStrictUtf8(bytes: ByteArray?): String? {
        if (bytes == null || bytes.isEmpty()) return null
        return try {
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            null
        } catch (_: Throwable) {
            null
        }
    }
}
