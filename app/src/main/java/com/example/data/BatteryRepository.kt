package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.ble.BlePipelineLogger
import com.example.ble.NoiseBleDecoder
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.noiseBudsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "noise_buds_telemetry"
)

/**
 * Explicit freshness classification for telemetry readings.
 * - [LIVE]: Valid reading received within the freshness window (and in the active session when required).
 * - [STALE]: Cached last-known reading that is outside the freshness window or loaded from prior disk cache.
 * - [UNAVAILABLE]: No valid reading has ever been received for this component/device.
 */
enum class ReadingFreshness {
    LIVE,
    STALE,
    UNAVAILABLE
}

/**
 * Shared refresh scan outcome persisted so both the Dashboard and Glance Widget report
 * whether the latest scan burst actually received fresh BLE telemetry.
 */
enum class RefreshOutcomeStatus {
    NONE,
    SCANNING,
    FRESH_DATA_RECEIVED,
    NO_FRESH_DATA,
    BLUETOOTH_OFF,
    PERMISSION_MISSING,
    ERROR
}

data class BatteryHistoryPoint(
    val timestampMillis: Long,
    val percentage: Int
)

/**
 * Combined persisted + session telemetry state exposed by [BatteryRepository].
 * Default state strictly contains zero battery percentages (all null) and [ReadingFreshness.UNAVAILABLE].
 */
data class PersistedBudsState(
    val rawLeftPercent: Int? = null,
    val rawLeftCharging: Boolean = false,
    val rawLeftUpdatedAt: Long = 0L,
    val rawRightPercent: Int? = null,
    val rawRightCharging: Boolean = false,
    val rawRightUpdatedAt: Long = 0L,
    val casePercent: Int? = null,
    val caseCharging: Boolean = false,
    val caseUpdatedAt: Long = 0L,
    val lastSyncedAt: Long = 0L,
    val deviceName: String = NoiseBleDecoder.DEFAULT_DEVICE_NAME,
    val detectedMacAddress: String = "",
    val identityMatchType: String = "",
    val lastRssi: Int? = null,
    val lastServicePayloadHex: String = "",
    val lastRawAdvertisementHex: String = "",
    val caseHistory: List<BatteryHistoryPoint> = emptyList(),
    // Runtime live-session tracking (never persisted across cold restarts)
    val liveSessionSyncedAt: Long = 0L,
    // Latest manual/widget refresh outcome
    val lastRefreshStatus: RefreshOutcomeStatus = RefreshOutcomeStatus.NONE,
    val lastRefreshMessage: String = "",
    val lastRefreshAt: Long = 0L,
    // Settings
    val onboardingCompleted: Boolean = false,
    val targetMacAddress: String = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
    val swapLeftRight: Boolean = false,
    val backgroundMonitoringEnabled: Boolean = false,
    val autoScanEnabled: Boolean = true,
    val scanDurationSeconds: Int = 15
) {
    val leftPercent: Int?
        get() = if (swapLeftRight) rawRightPercent else rawLeftPercent

    val leftCharging: Boolean
        get() = if (swapLeftRight) rawRightCharging else rawLeftCharging

    val leftUpdatedAt: Long
        get() = if (swapLeftRight) rawRightUpdatedAt else rawLeftUpdatedAt

    val rightPercent: Int?
        get() = if (swapLeftRight) rawLeftPercent else rawRightPercent

    val rightCharging: Boolean
        get() = if (swapLeftRight) rawLeftCharging else rawRightCharging

    val rightUpdatedAt: Long
        get() = if (swapLeftRight) rawLeftUpdatedAt else rawRightUpdatedAt

    val hasAnyBatteryData: Boolean
        get() = leftPercent != null || rightPercent != null || casePercent != null

    val hasLiveReadingInSession: Boolean
        get() = liveSessionSyncedAt > 0L

    val hasMacMismatch: Boolean
        get() = detectedMacAddress.isNotBlank() &&
            NoiseBleDecoder.isValidMacAddress(detectedMacAddress) &&
            !detectedMacAddress.equals(targetMacAddress.trim(), ignoreCase = true)

    fun componentFreshness(
        percentage: Int?,
        updatedAtMillis: Long,
        nowMillis: Long,
        requireLiveSession: Boolean = false
    ): ReadingFreshness {
        if (percentage == null || updatedAtMillis <= 0L) return ReadingFreshness.UNAVAILABLE
        val ageMs = nowMillis - updatedAtMillis
        val withinWindow = ageMs in 0L..BatteryRepository.FRESHNESS_WINDOW_MS
        if (!withinWindow) return ReadingFreshness.STALE
        if (requireLiveSession && liveSessionSyncedAt <= 0L) return ReadingFreshness.STALE
        return ReadingFreshness.LIVE
    }

    fun leftFreshness(nowMillis: Long, requireLiveSession: Boolean = false): ReadingFreshness =
        componentFreshness(leftPercent, leftUpdatedAt, nowMillis, requireLiveSession)

    fun rightFreshness(nowMillis: Long, requireLiveSession: Boolean = false): ReadingFreshness =
        componentFreshness(rightPercent, rightUpdatedAt, nowMillis, requireLiveSession)

    fun caseFreshness(nowMillis: Long, requireLiveSession: Boolean = false): ReadingFreshness =
        componentFreshness(casePercent, caseUpdatedAt, nowMillis, requireLiveSession)

    fun overallFreshness(nowMillis: Long, requireLiveSession: Boolean = false): ReadingFreshness {
        if (!hasAnyBatteryData || lastSyncedAt <= 0L) return ReadingFreshness.UNAVAILABLE
        val ageMs = nowMillis - lastSyncedAt
        val withinWindow = ageMs in 0L..BatteryRepository.FRESHNESS_WINDOW_MS
        if (!withinWindow) return ReadingFreshness.STALE
        if (requireLiveSession && liveSessionSyncedAt <= 0L) return ReadingFreshness.STALE
        return ReadingFreshness.LIVE
    }

    fun formatNotificationSummary(): String {
        val l = leftPercent?.let { if (leftCharging) "$it%+" else "$it%" } ?: "--"
        val r = rightPercent?.let { if (rightCharging) "$it%+" else "$it%" } ?: "--"
        val c = casePercent?.let { if (caseCharging) "$it%+" else "$it%" } ?: "--"
        return "L: $l | R: $r | Case: $c"
    }
}

/**
 * Minimal storage abstraction over DataStore so pure JVM unit tests can verify repository
 * behavior without requiring Android instrumentation or Robolectric.
 */
internal interface TelemetryPreferencesStore {
    val stateFlow: Flow<PersistedBudsState>
    suspend fun update(transform: (PersistedBudsState) -> PersistedBudsState)
}

private class DataStoreTelemetryStore(
    private val dataStore: DataStore<Preferences>
) : TelemetryPreferencesStore {

    private object Keys {
        val LEFT_PERCENT = intPreferencesKey("left_percent")
        val LEFT_CHARGING = booleanPreferencesKey("left_charging")
        val LEFT_UPDATED_AT = longPreferencesKey("left_updated_at")

        val RIGHT_PERCENT = intPreferencesKey("right_percent")
        val RIGHT_CHARGING = booleanPreferencesKey("right_charging")
        val RIGHT_UPDATED_AT = longPreferencesKey("right_updated_at")

        val CASE_PERCENT = intPreferencesKey("case_percent")
        val CASE_CHARGING = booleanPreferencesKey("case_charging")
        val CASE_UPDATED_AT = longPreferencesKey("case_updated_at")

        val LAST_SYNCED_AT = longPreferencesKey("last_synced_at")
        val DEVICE_NAME = stringPreferencesKey("device_name")
        val DETECTED_MAC = stringPreferencesKey("detected_mac")
        val IDENTITY_MATCH_TYPE = stringPreferencesKey("identity_match_type")
        val LAST_RSSI = intPreferencesKey("last_rssi")
        val LAST_SERVICE_HEX = stringPreferencesKey("last_service_hex")
        val LAST_RAW_ADV_HEX = stringPreferencesKey("last_raw_adv_hex")
        val CASE_HISTORY = stringPreferencesKey("case_history")

        val LAST_REFRESH_STATUS = stringPreferencesKey("last_refresh_status")
        val LAST_REFRESH_MESSAGE = stringPreferencesKey("last_refresh_message")
        val LAST_REFRESH_AT = longPreferencesKey("last_refresh_at")

        val ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
        val TARGET_MAC = stringPreferencesKey("target_mac")
        val SWAP_LEFT_RIGHT = booleanPreferencesKey("swap_left_right")
        val BACKGROUND_MONITORING = booleanPreferencesKey("background_monitoring")
        val AUTO_SCAN = booleanPreferencesKey("auto_scan")
        val SCAN_DURATION_SEC = intPreferencesKey("scan_duration_sec")
    }

    override val stateFlow: Flow<PersistedBudsState> = dataStore.data.map { prefs ->
        fromPreferences(prefs)
    }

    override suspend fun update(transform: (PersistedBudsState) -> PersistedBudsState) {
        dataStore.edit { prefs ->
            val current = fromPreferences(prefs)
            val updated = transform(current)
            writePreferences(prefs, updated)
        }
    }

    private fun fromPreferences(prefs: Preferences): PersistedBudsState {
        val refreshStatus = prefs[Keys.LAST_REFRESH_STATUS]
            ?.let { raw -> runCatching { RefreshOutcomeStatus.valueOf(raw) }.getOrNull() }
            ?: RefreshOutcomeStatus.NONE

        return PersistedBudsState(
            rawLeftPercent = prefs[Keys.LEFT_PERCENT],
            rawLeftCharging = prefs[Keys.LEFT_CHARGING] ?: false,
            rawLeftUpdatedAt = prefs[Keys.LEFT_UPDATED_AT] ?: 0L,
            rawRightPercent = prefs[Keys.RIGHT_PERCENT],
            rawRightCharging = prefs[Keys.RIGHT_CHARGING] ?: false,
            rawRightUpdatedAt = prefs[Keys.RIGHT_UPDATED_AT] ?: 0L,
            casePercent = prefs[Keys.CASE_PERCENT],
            caseCharging = prefs[Keys.CASE_CHARGING] ?: false,
            caseUpdatedAt = prefs[Keys.CASE_UPDATED_AT] ?: 0L,
            lastSyncedAt = prefs[Keys.LAST_SYNCED_AT] ?: 0L,
            deviceName = prefs[Keys.DEVICE_NAME] ?: NoiseBleDecoder.DEFAULT_DEVICE_NAME,
            detectedMacAddress = prefs[Keys.DETECTED_MAC] ?: "",
            identityMatchType = prefs[Keys.IDENTITY_MATCH_TYPE] ?: "",
            lastRssi = prefs[Keys.LAST_RSSI],
            lastServicePayloadHex = prefs[Keys.LAST_SERVICE_HEX] ?: "",
            lastRawAdvertisementHex = prefs[Keys.LAST_RAW_ADV_HEX] ?: "",
            caseHistory = BatteryRepository.decodeHistory(prefs[Keys.CASE_HISTORY].orEmpty()),
            lastRefreshStatus = refreshStatus,
            lastRefreshMessage = prefs[Keys.LAST_REFRESH_MESSAGE] ?: "",
            lastRefreshAt = prefs[Keys.LAST_REFRESH_AT] ?: 0L,
            onboardingCompleted = prefs[Keys.ONBOARDING_COMPLETED] ?: false,
            targetMacAddress = prefs[Keys.TARGET_MAC] ?: NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
            swapLeftRight = prefs[Keys.SWAP_LEFT_RIGHT] ?: false,
            backgroundMonitoringEnabled = prefs[Keys.BACKGROUND_MONITORING] ?: false,
            autoScanEnabled = prefs[Keys.AUTO_SCAN] ?: true,
            scanDurationSeconds = prefs[Keys.SCAN_DURATION_SEC] ?: 15
        )
    }

    private fun writePreferences(prefs: MutablePreferences, state: PersistedBudsState) {
        setOrRemove(prefs, Keys.LEFT_PERCENT, state.rawLeftPercent)
        if (state.rawLeftPercent != null) {
            prefs[Keys.LEFT_CHARGING] = state.rawLeftCharging
            prefs[Keys.LEFT_UPDATED_AT] = state.rawLeftUpdatedAt
        } else {
            prefs.remove(Keys.LEFT_CHARGING)
            prefs.remove(Keys.LEFT_UPDATED_AT)
        }

        setOrRemove(prefs, Keys.RIGHT_PERCENT, state.rawRightPercent)
        if (state.rawRightPercent != null) {
            prefs[Keys.RIGHT_CHARGING] = state.rawRightCharging
            prefs[Keys.RIGHT_UPDATED_AT] = state.rawRightUpdatedAt
        } else {
            prefs.remove(Keys.RIGHT_CHARGING)
            prefs.remove(Keys.RIGHT_UPDATED_AT)
        }

        setOrRemove(prefs, Keys.CASE_PERCENT, state.casePercent)
        if (state.casePercent != null) {
            prefs[Keys.CASE_CHARGING] = state.caseCharging
            prefs[Keys.CASE_UPDATED_AT] = state.caseUpdatedAt
        } else {
            prefs.remove(Keys.CASE_CHARGING)
            prefs.remove(Keys.CASE_UPDATED_AT)
        }

        if (state.lastSyncedAt > 0L) {
            prefs[Keys.LAST_SYNCED_AT] = state.lastSyncedAt
        } else {
            prefs.remove(Keys.LAST_SYNCED_AT)
        }

        prefs[Keys.DEVICE_NAME] = state.deviceName
        if (state.detectedMacAddress.isNotBlank()) {
            prefs[Keys.DETECTED_MAC] = state.detectedMacAddress
        } else {
            prefs.remove(Keys.DETECTED_MAC)
        }
        if (state.identityMatchType.isNotBlank()) {
            prefs[Keys.IDENTITY_MATCH_TYPE] = state.identityMatchType
        } else {
            prefs.remove(Keys.IDENTITY_MATCH_TYPE)
        }
        setOrRemove(prefs, Keys.LAST_RSSI, state.lastRssi)

        if (state.lastServicePayloadHex.isNotBlank()) {
            prefs[Keys.LAST_SERVICE_HEX] = state.lastServicePayloadHex
        } else {
            prefs.remove(Keys.LAST_SERVICE_HEX)
        }
        if (state.lastRawAdvertisementHex.isNotBlank()) {
            prefs[Keys.LAST_RAW_ADV_HEX] = state.lastRawAdvertisementHex
        } else {
            prefs.remove(Keys.LAST_RAW_ADV_HEX)
        }
        if (state.caseHistory.isNotEmpty()) {
            prefs[Keys.CASE_HISTORY] = BatteryRepository.encodeHistory(state.caseHistory)
        } else {
            prefs.remove(Keys.CASE_HISTORY)
        }

        prefs[Keys.LAST_REFRESH_STATUS] = state.lastRefreshStatus.name
        prefs[Keys.LAST_REFRESH_MESSAGE] = state.lastRefreshMessage
        prefs[Keys.LAST_REFRESH_AT] = state.lastRefreshAt

        prefs[Keys.ONBOARDING_COMPLETED] = state.onboardingCompleted
        prefs[Keys.TARGET_MAC] = state.targetMacAddress
        prefs[Keys.SWAP_LEFT_RIGHT] = state.swapLeftRight
        prefs[Keys.BACKGROUND_MONITORING] = state.backgroundMonitoringEnabled
        prefs[Keys.AUTO_SCAN] = state.autoScanEnabled
        prefs[Keys.SCAN_DURATION_SEC] = state.scanDurationSeconds
    }

    private fun <T> setOrRemove(
        prefs: MutablePreferences,
        key: Preferences.Key<T>,
        value: T?
    ) {
        if (value != null) {
            prefs[key] = value
        } else {
            prefs.remove(key)
        }
    }
}

class BatteryRepository internal constructor(
    private val store: TelemetryPreferencesStore
) {
    constructor(context: Context) : this(
        DataStoreTelemetryStore(context.applicationContext.noiseBudsDataStore)
    )

    // In-memory runtime marker: stays 0L across app restarts until a live BLE packet arrives
    private val _liveSessionSyncedAt = MutableStateFlow(0L)

    val stateFlow: Flow<PersistedBudsState> = combine(
        store.stateFlow,
        _liveSessionSyncedAt
    ) { persisted, liveTs ->
        persisted.copy(liveSessionSyncedAt = liveTs)
    }

    suspend fun getCurrentState(): PersistedBudsState = stateFlow.first()

    /**
     * Persists a decoded BLE telemetry packet ONLY when:
     * 1. [packet.hasAnyReading] is true (never commits empty/all-0xFF frames), AND
     * 2. Device identity passes validation against configured MAC or exact "Noise Air Buds Pro 6" name.
     *
     * Missing components in [packet] preserve their previous cached values and original timestamps
     * (never invented or overwritten with 0%).
     */
    suspend fun saveDecodedPacket(
        packet: NoiseBleDecoder.DecodedBatteryPacket,
        macAddress: String,
        deviceName: String?,
        rssi: Int?,
        timestampMillis: Long = System.currentTimeMillis(),
        identityMatch: NoiseBleDecoder.IdentityValidationResult.Accepted? = null
    ): Boolean {
        if (!packet.hasAnyReading) {
            BlePipelineLogger.warn("repo_reject reason=\"Packet contains no valid battery readings\" mac=$macAddress")
            return false
        }

        val normalizedMac = macAddress.trim().uppercase()
        if (!NoiseBleDecoder.isValidMacAddress(normalizedMac)) {
            BlePipelineLogger.warn("repo_reject reason=\"Invalid or blank MAC address\" mac=$macAddress")
            return false
        }

        var committed = false
        store.update { current ->
            val validatedIdentity = identityMatch ?: when (
                val check = NoiseBleDecoder.validateDeviceIdentity(
                    configuredMac = current.targetMacAddress,
                    advertisedMac = normalizedMac,
                    advertisedName = deviceName ?: packet.parsedDeviceName
                )
            ) {
                is NoiseBleDecoder.IdentityValidationResult.Accepted -> check
                is NoiseBleDecoder.IdentityValidationResult.Rejected -> {
                    BlePipelineLogger.warn("repo_reject reason=\"${check.reason}\" mac=$normalizedMac")
                    return@update current
                }
            }

            val updatedHistory = packet.chargingCase?.let { c ->
                val existing = current.caseHistory.toMutableList()
                val lastPoint = existing.lastOrNull()
                val shouldRecord = lastPoint == null ||
                    lastPoint.percentage != c.percentage ||
                    (timestampMillis - lastPoint.timestampMillis) >= HISTORY_MIN_INTERVAL_MS
                if (shouldRecord) {
                    existing.add(BatteryHistoryPoint(timestampMillis, c.percentage))
                    existing.takeLast(MAX_HISTORY_POINTS)
                } else {
                    existing
                }
            } ?: current.caseHistory

            committed = true
            current.copy(
                rawLeftPercent = packet.left?.percentage ?: current.rawLeftPercent,
                rawLeftCharging = packet.left?.isCharging ?: current.rawLeftCharging,
                rawLeftUpdatedAt = if (packet.left != null) timestampMillis else current.rawLeftUpdatedAt,
                rawRightPercent = packet.right?.percentage ?: current.rawRightPercent,
                rawRightCharging = packet.right?.isCharging ?: current.rawRightCharging,
                rawRightUpdatedAt = if (packet.right != null) timestampMillis else current.rawRightUpdatedAt,
                casePercent = packet.chargingCase?.percentage ?: current.casePercent,
                caseCharging = packet.chargingCase?.isCharging ?: current.caseCharging,
                caseUpdatedAt = if (packet.chargingCase != null) timestampMillis else current.caseUpdatedAt,
                lastSyncedAt = timestampMillis,
                deviceName = deviceName?.takeIf { it.isNotBlank() } ?: current.deviceName,
                detectedMacAddress = validatedIdentity.normalizedMac,
                identityMatchType = validatedIdentity.matchType.name,
                lastRssi = rssi ?: current.lastRssi,
                lastServicePayloadHex = packet.servicePayloadHex,
                lastRawAdvertisementHex = packet.rawAdvertisementHex,
                caseHistory = updatedHistory,
                lastRefreshStatus = RefreshOutcomeStatus.FRESH_DATA_RECEIVED,
                lastRefreshMessage = "Fresh BLE telemetry received",
                lastRefreshAt = timestampMillis
            )
        }

        if (committed) {
            _liveSessionSyncedAt.value = timestampMillis
            BlePipelineLogger.logRepositoryUpdate(
                macAddress = normalizedMac,
                leftSummary = packet.left?.toLogSummary() ?: "unchanged",
                rightSummary = packet.right?.toLogSummary() ?: "unchanged",
                caseSummary = packet.chargingCase?.toLogSummary() ?: "unchanged",
                updatedAtMs = timestampMillis
            )
        }
        return committed
    }

    suspend fun recordRefreshOutcome(
        status: RefreshOutcomeStatus,
        message: String,
        timestampMillis: Long = System.currentTimeMillis()
    ) {
        store.update { current ->
            current.copy(
                lastRefreshStatus = status,
                lastRefreshMessage = message,
                lastRefreshAt = timestampMillis
            )
        }
    }

    suspend fun setOnboardingCompleted(completed: Boolean) {
        store.update { it.copy(onboardingCompleted = completed) }
    }

    /**
     * Adopts the currently detected rotating/alternate earbuds MAC address as the new saved
     * [PersistedBudsState.targetMacAddress] while keeping the already verified battery readings.
     */
    suspend fun adoptDetectedMacAsTarget(): Boolean {
        var adopted = false
        store.update { current ->
            val detected = current.detectedMacAddress.trim().uppercase()
            if (!NoiseBleDecoder.isValidMacAddress(detected)) return@update current
            adopted = true
            current.copy(
                targetMacAddress = detected,
                identityMatchType = NoiseBleDecoder.IdentityMatchType.CONFIGURED_MAC.name
            )
        }
        return adopted
    }

    /**
     * Updates the configured target earbuds MAC. If switching to a different MAC address than the
     * last detected device, clears stale telemetry so values are never misattributed.
     */
    suspend fun setTargetMacAddress(mac: String) {
        val normalized = mac.trim().uppercase()
        if (!NoiseBleDecoder.isValidMacAddress(normalized)) return
        var clearedOldData = false
        store.update { current ->
            val matchesDetected = current.detectedMacAddress.equals(normalized, ignoreCase = true)
            val changed = !current.targetMacAddress.equals(normalized, ignoreCase = true)
            if (changed && !matchesDetected) {
                clearedOldData = true
                current.copy(
                    targetMacAddress = normalized,
                    rawLeftPercent = null,
                    rawLeftCharging = false,
                    rawLeftUpdatedAt = 0L,
                    rawRightPercent = null,
                    rawRightCharging = false,
                    rawRightUpdatedAt = 0L,
                    casePercent = null,
                    caseCharging = false,
                    caseUpdatedAt = 0L,
                    lastSyncedAt = 0L,
                    detectedMacAddress = "",
                    identityMatchType = "",
                    lastRssi = null,
                    lastServicePayloadHex = "",
                    lastRawAdvertisementHex = "",
                    caseHistory = emptyList(),
                    lastRefreshStatus = RefreshOutcomeStatus.NONE,
                    lastRefreshMessage = "",
                    lastRefreshAt = 0L
                )
            } else {
                current.copy(
                    targetMacAddress = normalized,
                    identityMatchType = if (matchesDetected) {
                        NoiseBleDecoder.IdentityMatchType.CONFIGURED_MAC.name
                    } else {
                        current.identityMatchType
                    }
                )
            }
        }
        if (clearedOldData) {
            _liveSessionSyncedAt.value = 0L
        }
    }

    suspend fun setSwapLeftRight(swap: Boolean) {
        store.update { it.copy(swapLeftRight = swap) }
    }

    suspend fun setBackgroundMonitoringEnabled(enabled: Boolean) {
        store.update { it.copy(backgroundMonitoringEnabled = enabled) }
    }

    suspend fun setAutoScanEnabled(enabled: Boolean) {
        store.update { it.copy(autoScanEnabled = enabled) }
    }

    suspend fun setScanDurationSeconds(seconds: Int) {
        store.update { it.copy(scanDurationSeconds = seconds.coerceIn(5, 60)) }
    }

    suspend fun clearCachedTelemetry() {
        _liveSessionSyncedAt.value = 0L
        store.update { current ->
            current.copy(
                rawLeftPercent = null,
                rawLeftCharging = false,
                rawLeftUpdatedAt = 0L,
                rawRightPercent = null,
                rawRightCharging = false,
                rawRightUpdatedAt = 0L,
                casePercent = null,
                caseCharging = false,
                caseUpdatedAt = 0L,
                lastSyncedAt = 0L,
                detectedMacAddress = "",
                identityMatchType = "",
                lastRssi = null,
                lastServicePayloadHex = "",
                lastRawAdvertisementHex = "",
                caseHistory = emptyList(),
                lastRefreshStatus = RefreshOutcomeStatus.NONE,
                lastRefreshMessage = "",
                lastRefreshAt = 0L
            )
        }
    }

    companion object {
        const val FRESHNESS_WINDOW_MS: Long = 3 * 60 * 1000L // 3 minutes
        private const val MAX_HISTORY_POINTS = 24
        private const val HISTORY_MIN_INTERVAL_MS = 10 * 60 * 1000L

        internal fun encodeHistory(points: List<BatteryHistoryPoint>): String =
            points.joinToString("|") { "${it.timestampMillis}:${it.percentage}" }

        internal fun decodeHistory(encoded: String): List<BatteryHistoryPoint> {
            if (encoded.isBlank()) return emptyList()
            return encoded.split("|").mapNotNull { token ->
                val parts = token.split(":")
                if (parts.size != 2) return@mapNotNull null
                val ts = parts[0].toLongOrNull() ?: return@mapNotNull null
                val pct = parts[1].toIntOrNull()?.coerceIn(0, 100) ?: return@mapNotNull null
                BatteryHistoryPoint(ts, pct)
            }
        }

        @Volatile
        private var instance: BatteryRepository? = null

        fun getInstance(context: Context): BatteryRepository =
            instance ?: synchronized(this) {
                instance ?: BatteryRepository(context.applicationContext).also { instance = it }
            }
    }
}
