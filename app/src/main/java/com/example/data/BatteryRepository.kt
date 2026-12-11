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
import com.example.ble.NoiseBleDecoder.ChargingState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
 * Process-scoped in-memory live-session markers (never persisted across cold restarts).
 * Tracks overall packet sync and each component independently so a partial packet cannot
 * erroneously mark an unrefreshed cached component as LIVE after a cold restart.
 */
data class LiveSessionMarkers(
    val overallSyncedAt: Long = 0L,
    val rawLeftUpdatedAt: Long = 0L,
    val rawRightUpdatedAt: Long = 0L,
    val caseUpdatedAt: Long = 0L
)

/**
 * Combined persisted + live-session telemetry state exposed by [BatteryRepository].
 * Default state strictly contains zero battery percentages (all null), [ChargingState.UNKNOWN],
 * and [ReadingFreshness.UNAVAILABLE].
 */
data class PersistedBudsState(
    val rawLeftPercent: Int? = null,
    val rawLeftChargingState: ChargingState = ChargingState.UNKNOWN,
    val rawLeftUpdatedAt: Long = 0L,
    val rawRightPercent: Int? = null,
    val rawRightChargingState: ChargingState = ChargingState.UNKNOWN,
    val rawRightUpdatedAt: Long = 0L,
    val casePercent: Int? = null,
    val caseChargingState: ChargingState = ChargingState.UNKNOWN,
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
    val liveRawLeftSyncedAt: Long = 0L,
    val liveRawRightSyncedAt: Long = 0L,
    val liveCaseSyncedAt: Long = 0L,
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

    val leftChargingState: ChargingState
        get() = if (swapLeftRight) rawRightChargingState else rawLeftChargingState

    val leftCharging: Boolean
        get() = leftChargingState == ChargingState.CHARGING

    val leftUpdatedAt: Long
        get() = if (swapLeftRight) rawRightUpdatedAt else rawLeftUpdatedAt

    val leftLiveSessionSyncedAt: Long
        get() = if (swapLeftRight) liveRawRightSyncedAt else liveRawLeftSyncedAt

    val rightPercent: Int?
        get() = if (swapLeftRight) rawLeftPercent else rawRightPercent

    val rightChargingState: ChargingState
        get() = if (swapLeftRight) rawLeftChargingState else rawRightChargingState

    val rightCharging: Boolean
        get() = rightChargingState == ChargingState.CHARGING

    val rightUpdatedAt: Long
        get() = if (swapLeftRight) rawLeftUpdatedAt else rawRightUpdatedAt

    val rightLiveSessionSyncedAt: Long
        get() = if (swapLeftRight) liveRawLeftSyncedAt else liveRawRightSyncedAt

    val caseCharging: Boolean
        get() = caseChargingState == ChargingState.CHARGING

    val hasAnyBatteryData: Boolean
        get() = leftPercent != null || rightPercent != null || casePercent != null

    val hasLiveReadingInSession: Boolean
        get() = liveSessionSyncedAt > 0L

    val hasConfiguredDevice: Boolean
        get() = onboardingCompleted && NoiseBleDecoder.isValidMacAddress(targetMacAddress)

    val hasMacMismatch: Boolean
        get() = detectedMacAddress.isNotBlank() &&
            NoiseBleDecoder.isValidMacAddress(detectedMacAddress) &&
            !detectedMacAddress.equals(targetMacAddress.trim(), ignoreCase = true)

    fun componentFreshness(
        percentage: Int?,
        updatedAtMillis: Long,
        componentLiveSyncedAt: Long,
        nowMillis: Long,
        requireLiveSession: Boolean = false
    ): ReadingFreshness {
        if (percentage == null || updatedAtMillis <= 0L) return ReadingFreshness.UNAVAILABLE
        val ageMs = nowMillis - updatedAtMillis
        val withinWindow = ageMs in 0L..BatteryRepository.FRESHNESS_WINDOW_MS
        if (!withinWindow) return ReadingFreshness.STALE
        if (requireLiveSession && componentLiveSyncedAt <= 0L) return ReadingFreshness.STALE
        return ReadingFreshness.LIVE
    }

    fun leftFreshness(nowMillis: Long, requireLiveSession: Boolean = false): ReadingFreshness =
        componentFreshness(
            percentage = leftPercent,
            updatedAtMillis = leftUpdatedAt,
            componentLiveSyncedAt = leftLiveSessionSyncedAt,
            nowMillis = nowMillis,
            requireLiveSession = requireLiveSession
        )

    fun rightFreshness(nowMillis: Long, requireLiveSession: Boolean = false): ReadingFreshness =
        componentFreshness(
            percentage = rightPercent,
            updatedAtMillis = rightUpdatedAt,
            componentLiveSyncedAt = rightLiveSessionSyncedAt,
            nowMillis = nowMillis,
            requireLiveSession = requireLiveSession
        )

    fun caseFreshness(nowMillis: Long, requireLiveSession: Boolean = false): ReadingFreshness =
        componentFreshness(
            percentage = casePercent,
            updatedAtMillis = caseUpdatedAt,
            componentLiveSyncedAt = liveCaseSyncedAt,
            nowMillis = nowMillis,
            requireLiveSession = requireLiveSession
        )

    fun overallFreshness(nowMillis: Long, requireLiveSession: Boolean = false): ReadingFreshness {
        if (!hasAnyBatteryData || lastSyncedAt <= 0L) return ReadingFreshness.UNAVAILABLE
        val ageMs = nowMillis - lastSyncedAt
        val withinWindow = ageMs in 0L..BatteryRepository.FRESHNESS_WINDOW_MS
        if (!withinWindow) return ReadingFreshness.STALE
        if (requireLiveSession && liveSessionSyncedAt <= 0L) return ReadingFreshness.STALE
        return ReadingFreshness.LIVE
    }

    fun formatNotificationSummary(): String {
        val l = formatSummaryValue(leftPercent, leftChargingState)
        val r = formatSummaryValue(rightPercent, rightChargingState)
        val c = formatSummaryValue(casePercent, caseChargingState)
        return "L: $l | R: $r | Case: $c"
    }

    private fun formatSummaryValue(percent: Int?, chargingState: ChargingState): String {
        val value = percent ?: return "--"
        return if (chargingState == ChargingState.CHARGING) "$value%+" else "$value%"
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
        val LEFT_CHARGING_LEGACY = booleanPreferencesKey("left_charging")
        val LEFT_CHARGING_STATE = stringPreferencesKey("left_charging_state")
        val LEFT_UPDATED_AT = longPreferencesKey("left_updated_at")

        val RIGHT_PERCENT = intPreferencesKey("right_percent")
        val RIGHT_CHARGING_LEGACY = booleanPreferencesKey("right_charging")
        val RIGHT_CHARGING_STATE = stringPreferencesKey("right_charging_state")
        val RIGHT_UPDATED_AT = longPreferencesKey("right_updated_at")

        val CASE_PERCENT = intPreferencesKey("case_percent")
        val CASE_CHARGING_LEGACY = booleanPreferencesKey("case_charging")
        val CASE_CHARGING_STATE = stringPreferencesKey("case_charging_state")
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

    private fun parseChargingState(
        rawState: String?,
        legacyBool: Boolean?,
        hasPercent: Boolean,
        allowLegacyMigration: Boolean
    ): ChargingState {
        rawState?.let {
            runCatching { ChargingState.valueOf(it) }.getOrNull()?.let { parsed -> return parsed }
        }
        if (allowLegacyMigration && hasPercent && legacyBool != null) {
            return if (legacyBool) ChargingState.CHARGING else ChargingState.NOT_CHARGING
        }
        return ChargingState.UNKNOWN
    }

    private fun fromPreferences(prefs: Preferences): PersistedBudsState {
        val refreshStatus = prefs[Keys.LAST_REFRESH_STATUS]
            ?.let { raw -> runCatching { RefreshOutcomeStatus.valueOf(raw) }.getOrNull() }
            ?: RefreshOutcomeStatus.NONE

        val leftPct = prefs[Keys.LEFT_PERCENT]
        val rightPct = prefs[Keys.RIGHT_PERCENT]
        val casePct = prefs[Keys.CASE_PERCENT]

        val onboardingCompleted = prefs[Keys.ONBOARDING_COMPLETED] ?: false
        val storedTargetMac = prefs[Keys.TARGET_MAC]?.trim()?.uppercase().orEmpty()
        val storedDeviceName = prefs[Keys.DEVICE_NAME]?.trim().orEmpty()
        val resolvedTargetMac = when {
            storedTargetMac.isNotBlank() -> storedTargetMac
            onboardingCompleted -> NoiseBleDecoder.DEFAULT_MAC_ADDRESS
            else -> ""
        }
        val resolvedDeviceName = when {
            storedDeviceName.isNotBlank() -> storedDeviceName
            onboardingCompleted || storedTargetMac.isNotBlank() -> NoiseBleDecoder.DEFAULT_DEVICE_NAME
            else -> ""
        }

        return PersistedBudsState(
            rawLeftPercent = leftPct,
            rawLeftChargingState = parseChargingState(
                rawState = prefs[Keys.LEFT_CHARGING_STATE],
                legacyBool = prefs[Keys.LEFT_CHARGING_LEGACY],
                hasPercent = leftPct != null,
                allowLegacyMigration = true
            ),
            rawLeftUpdatedAt = prefs[Keys.LEFT_UPDATED_AT] ?: 0L,
            rawRightPercent = rightPct,
            rawRightChargingState = parseChargingState(
                rawState = prefs[Keys.RIGHT_CHARGING_STATE],
                legacyBool = prefs[Keys.RIGHT_CHARGING_LEGACY],
                hasPercent = rightPct != null,
                allowLegacyMigration = true
            ),
            rawRightUpdatedAt = prefs[Keys.RIGHT_UPDATED_AT] ?: 0L,
            casePercent = casePct,
            // Never inherit unverified legacy boolean case_charging; default to UNKNOWN
            caseChargingState = parseChargingState(
                rawState = prefs[Keys.CASE_CHARGING_STATE],
                legacyBool = null,
                hasPercent = casePct != null,
                allowLegacyMigration = false
            ),
            caseUpdatedAt = prefs[Keys.CASE_UPDATED_AT] ?: 0L,
            lastSyncedAt = prefs[Keys.LAST_SYNCED_AT] ?: 0L,
            deviceName = resolvedDeviceName,
            detectedMacAddress = prefs[Keys.DETECTED_MAC] ?: "",
            identityMatchType = prefs[Keys.IDENTITY_MATCH_TYPE] ?: "",
            lastRssi = prefs[Keys.LAST_RSSI],
            lastServicePayloadHex = prefs[Keys.LAST_SERVICE_HEX] ?: "",
            lastRawAdvertisementHex = prefs[Keys.LAST_RAW_ADV_HEX] ?: "",
            caseHistory = BatteryRepository.decodeHistory(prefs[Keys.CASE_HISTORY].orEmpty()),
            lastRefreshStatus = refreshStatus,
            lastRefreshMessage = prefs[Keys.LAST_REFRESH_MESSAGE] ?: "",
            lastRefreshAt = prefs[Keys.LAST_REFRESH_AT] ?: 0L,
            onboardingCompleted = onboardingCompleted,
            targetMacAddress = resolvedTargetMac,
            swapLeftRight = prefs[Keys.SWAP_LEFT_RIGHT] ?: false,
            backgroundMonitoringEnabled = prefs[Keys.BACKGROUND_MONITORING] ?: false,
            autoScanEnabled = prefs[Keys.AUTO_SCAN] ?: true,
            scanDurationSeconds = prefs[Keys.SCAN_DURATION_SEC] ?: 15
        )
    }

    private fun writePreferences(prefs: MutablePreferences, state: PersistedBudsState) {
        setOrRemove(prefs, Keys.LEFT_PERCENT, state.rawLeftPercent)
        if (state.rawLeftPercent != null) {
            prefs[Keys.LEFT_CHARGING_STATE] = state.rawLeftChargingState.name
            prefs[Keys.LEFT_UPDATED_AT] = state.rawLeftUpdatedAt
        } else {
            prefs.remove(Keys.LEFT_CHARGING_STATE)
            prefs.remove(Keys.LEFT_UPDATED_AT)
        }
        prefs.remove(Keys.LEFT_CHARGING_LEGACY)

        setOrRemove(prefs, Keys.RIGHT_PERCENT, state.rawRightPercent)
        if (state.rawRightPercent != null) {
            prefs[Keys.RIGHT_CHARGING_STATE] = state.rawRightChargingState.name
            prefs[Keys.RIGHT_UPDATED_AT] = state.rawRightUpdatedAt
        } else {
            prefs.remove(Keys.RIGHT_CHARGING_STATE)
            prefs.remove(Keys.RIGHT_UPDATED_AT)
        }
        prefs.remove(Keys.RIGHT_CHARGING_LEGACY)

        setOrRemove(prefs, Keys.CASE_PERCENT, state.casePercent)
        if (state.casePercent != null) {
            prefs[Keys.CASE_CHARGING_STATE] = state.caseChargingState.name
            prefs[Keys.CASE_UPDATED_AT] = state.caseUpdatedAt
        } else {
            prefs.remove(Keys.CASE_CHARGING_STATE)
            prefs.remove(Keys.CASE_UPDATED_AT)
        }
        prefs.remove(Keys.CASE_CHARGING_LEGACY)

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

    // Serializes disk persistence + in-memory live-session marker updates so observers NEVER
    // receive an intermediate DataStore emission with lastSyncedAt updated before liveSessionSyncedAt.
    private val commitMutex = Mutex()
    private val commitInProgress = MutableStateFlow(false)
    private val _liveSessionMarkers = MutableStateFlow(LiveSessionMarkers())

    val stateFlow: Flow<PersistedBudsState> = combine(
        store.stateFlow,
        _liveSessionMarkers,
        commitInProgress
    ) { persisted, live, inProgress ->
        Triple(persisted, live, inProgress)
    }.filter { (_, _, inProgress) ->
        !inProgress
    }.map { (persisted, live, _) ->
        persisted.copy(
            liveSessionSyncedAt = live.overallSyncedAt,
            liveRawLeftSyncedAt = live.rawLeftUpdatedAt,
            liveRawRightSyncedAt = live.rawRightUpdatedAt,
            liveCaseSyncedAt = live.caseUpdatedAt
        )
    }.distinctUntilChanged()

    suspend fun getCurrentState(): PersistedBudsState = stateFlow.first()

    /**
     * Persists a decoded BLE telemetry packet ONLY when:
     * 1. [packet.hasAnyReading] is true (never commits empty/all-unknown frames), AND
     * 2. Device identity passes validation against configured MAC or exact "Noise Air Buds Pro 6" name.
     *
     * Isolation & freshness guarantees:
     * - Missing or unknown components preserve their previous cached percentage, charging state,
     *   and original timestamp (never overwritten with 0% or refreshed).
     * - Case charging state is never inferred from percentage deltas; it stays [ChargingState.UNKNOWN].
     * - Live-session markers are updated ONLY after durable DataStore persistence completes, and
     *   published atomically with the persisted snapshot so no contradictory STALE state is emitted.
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
        commitMutex.withLock {
            commitInProgress.value = true
            try {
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
                        rawLeftChargingState = packet.left?.chargingState ?: current.rawLeftChargingState,
                        rawLeftUpdatedAt = if (packet.left != null) timestampMillis else current.rawLeftUpdatedAt,
                        rawRightPercent = packet.right?.percentage ?: current.rawRightPercent,
                        rawRightChargingState = packet.right?.chargingState ?: current.rawRightChargingState,
                        rawRightUpdatedAt = if (packet.right != null) timestampMillis else current.rawRightUpdatedAt,
                        casePercent = packet.chargingCase?.percentage ?: current.casePercent,
                        // Never infer case charging from percentage changes; keep decoded ChargingState (UNKNOWN)
                        caseChargingState = packet.chargingCase?.chargingState ?: current.caseChargingState,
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
                    val prevMarkers = _liveSessionMarkers.value
                    _liveSessionMarkers.value = prevMarkers.copy(
                        overallSyncedAt = timestampMillis,
                        rawLeftUpdatedAt = if (packet.left != null) timestampMillis else prevMarkers.rawLeftUpdatedAt,
                        rawRightUpdatedAt = if (packet.right != null) timestampMillis else prevMarkers.rawRightUpdatedAt,
                        caseUpdatedAt = if (packet.chargingCase != null) timestampMillis else prevMarkers.caseUpdatedAt
                    )
                }
            } finally {
                commitInProgress.value = false
            }
        }

        if (committed) {
            BlePipelineLogger.logRepositoryUpdate(
                macAddress = normalizedMac,
                leftSummary = packet.left?.toLogSummary() ?: "unchanged(${packet.leftStatus.name})",
                rightSummary = packet.right?.toLogSummary() ?: "unchanged(${packet.rightStatus.name})",
                caseSummary = packet.chargingCase?.toLogSummary() ?: "unchanged(${packet.caseStatus.name})",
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
        commitMutex.withLock {
            store.update { current ->
                current.copy(
                    lastRefreshStatus = status,
                    lastRefreshMessage = message,
                    lastRefreshAt = timestampMillis
                )
            }
        }
    }

    suspend fun setOnboardingCompleted(completed: Boolean) {
        commitMutex.withLock {
            store.update { it.copy(onboardingCompleted = completed) }
        }
    }

    /**
     * Adopts the currently detected rotating/alternate earbuds MAC address as the new saved
     * [PersistedBudsState.targetMacAddress] while keeping the already verified battery readings.
     */
    suspend fun adoptDetectedMacAsTarget(): Boolean {
        var adopted = false
        commitMutex.withLock {
            store.update { current ->
                val detected = current.detectedMacAddress.trim().uppercase()
                if (!NoiseBleDecoder.isValidMacAddress(detected)) return@update current
                adopted = true
                current.copy(
                    targetMacAddress = detected,
                    identityMatchType = NoiseBleDecoder.IdentityMatchType.CONFIGURED_MAC.name
                )
            }
        }
        return adopted
    }

    /**
     * Atomically persists a validated device MAC address selected during discovery and marks
     * onboarding as completed. If switching to a different MAC address than the last detected
     * device, clears stale telemetry so readings from another device are never carried over.
     *
     * @return true only when the MAC is valid and DataStore persistence completes without error.
     */
    suspend fun completeOnboardingWithDevice(
        macAddress: String,
        deviceName: String? = null
    ): Boolean {
        val normalized = macAddress.trim().uppercase()
        if (!NoiseBleDecoder.isValidMacAddress(normalized)) return false
        commitMutex.withLock {
            commitInProgress.value = true
            var clearedOldData = false
            try {
                store.update { current ->
                    val matchesDetected = current.detectedMacAddress.equals(normalized, ignoreCase = true)
                    val changed = !current.targetMacAddress.equals(normalized, ignoreCase = true)
                    val resolvedName = deviceName?.trim()?.takeIf { it.isNotBlank() }
                        ?: current.deviceName.takeIf { it.isNotBlank() }
                        ?: NoiseBleDecoder.DEFAULT_DEVICE_NAME
                    if (changed && !matchesDetected) {
                        clearedOldData = true
                        current.copy(
                            onboardingCompleted = true,
                            targetMacAddress = normalized,
                            deviceName = resolvedName,
                            rawLeftPercent = null,
                            rawLeftChargingState = ChargingState.UNKNOWN,
                            rawLeftUpdatedAt = 0L,
                            rawRightPercent = null,
                            rawRightChargingState = ChargingState.UNKNOWN,
                            rawRightUpdatedAt = 0L,
                            casePercent = null,
                            caseChargingState = ChargingState.UNKNOWN,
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
                            onboardingCompleted = true,
                            targetMacAddress = normalized,
                            deviceName = resolvedName,
                            identityMatchType = if (matchesDetected) {
                                NoiseBleDecoder.IdentityMatchType.CONFIGURED_MAC.name
                            } else {
                                current.identityMatchType
                            }
                        )
                    }
                }
                if (clearedOldData) {
                    _liveSessionMarkers.value = LiveSessionMarkers()
                }
                return true
            } finally {
                commitInProgress.value = false
            }
        }
    }

    /**
     * Updates the configured target earbuds MAC. If switching to a different MAC address than the
     * last detected device, clears stale telemetry so values are never misattributed.
     */
    suspend fun setTargetMacAddress(mac: String) {
        val normalized = mac.trim().uppercase()
        if (!NoiseBleDecoder.isValidMacAddress(normalized)) return
        commitMutex.withLock {
            commitInProgress.value = true
            var clearedOldData = false
            try {
                store.update { current ->
                    val matchesDetected = current.detectedMacAddress.equals(normalized, ignoreCase = true)
                    val changed = !current.targetMacAddress.equals(normalized, ignoreCase = true)
                    if (changed && !matchesDetected) {
                        clearedOldData = true
                        current.copy(
                            targetMacAddress = normalized,
                            rawLeftPercent = null,
                            rawLeftChargingState = ChargingState.UNKNOWN,
                            rawLeftUpdatedAt = 0L,
                            rawRightPercent = null,
                            rawRightChargingState = ChargingState.UNKNOWN,
                            rawRightUpdatedAt = 0L,
                            casePercent = null,
                            caseChargingState = ChargingState.UNKNOWN,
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
                    _liveSessionMarkers.value = LiveSessionMarkers()
                }
            } finally {
                commitInProgress.value = false
            }
        }
    }

    suspend fun setSwapLeftRight(swap: Boolean) {
        commitMutex.withLock {
            store.update { it.copy(swapLeftRight = swap) }
        }
    }

    suspend fun setBackgroundMonitoringEnabled(enabled: Boolean) {
        commitMutex.withLock {
            store.update { it.copy(backgroundMonitoringEnabled = enabled) }
        }
    }

    suspend fun setAutoScanEnabled(enabled: Boolean) {
        commitMutex.withLock {
            store.update { it.copy(autoScanEnabled = enabled) }
        }
    }

    suspend fun setScanDurationSeconds(seconds: Int) {
        commitMutex.withLock {
            store.update { it.copy(scanDurationSeconds = seconds.coerceIn(5, 60)) }
        }
    }

    suspend fun clearCachedTelemetry() {
        commitMutex.withLock {
            commitInProgress.value = true
            try {
                store.update { current ->
                    current.copy(
                        rawLeftPercent = null,
                        rawLeftChargingState = ChargingState.UNKNOWN,
                        rawLeftUpdatedAt = 0L,
                        rawRightPercent = null,
                        rawRightChargingState = ChargingState.UNKNOWN,
                        rawRightUpdatedAt = 0L,
                        casePercent = null,
                        caseChargingState = ChargingState.UNKNOWN,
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
                _liveSessionMarkers.value = LiveSessionMarkers()
            } finally {
                commitInProgress.value = false
            }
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
