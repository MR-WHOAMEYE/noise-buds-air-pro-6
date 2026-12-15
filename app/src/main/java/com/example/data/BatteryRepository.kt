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
import com.example.ble.RfcommBatterySnapshot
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
 * - [UNAVAILABLE]: No valid reading has ever been received for this component/device (or component is absent).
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
 * Tracks percentage, charging, and presence freshness independently per component so a
 * charging-only packet (0x70-0x7F or 0xFD) NEVER marks a cached percentage as LIVE.
 */
data class LiveSessionMarkers(
    val overallSyncedAt: Long = 0L,
    val rawLeftPercentageAt: Long = 0L,
    val rawLeftChargingAt: Long = 0L,
    val rawLeftPresenceAt: Long = 0L,
    val rawRightPercentageAt: Long = 0L,
    val rawRightChargingAt: Long = 0L,
    val rawRightPresenceAt: Long = 0L,
    val casePercentageAt: Long = 0L,
    val caseChargingAt: Long = 0L,
    val casePresenceAt: Long = 0L
)

/**
 * Combined persisted + live-session unified telemetry state exposed by [BatteryRepository].
 * Default state strictly contains zero battery percentages (all null), [ChargingState.UNKNOWN],
 * [ComponentPresence.UNKNOWN], and [ReadingFreshness.UNAVAILABLE].
 */
data class PersistedBudsState(
    val rawLeft: ComponentBatteryState = ComponentBatteryState(),
    val rawRight: ComponentBatteryState = ComponentBatteryState(),
    val chargingCase: ComponentBatteryState = ComponentBatteryState(),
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
    val liveRawLeftPercentageAt: Long = 0L,
    val liveRawLeftChargingAt: Long = 0L,
    val liveRawLeftPresenceAt: Long = 0L,
    val liveRawRightPercentageAt: Long = 0L,
    val liveRawRightChargingAt: Long = 0L,
    val liveRawRightPresenceAt: Long = 0L,
    val liveCasePercentageAt: Long = 0L,
    val liveCaseChargingAt: Long = 0L,
    val liveCasePresenceAt: Long = 0L,
    // Latest manual/widget refresh outcome
    val lastRefreshStatus: RefreshOutcomeStatus = RefreshOutcomeStatus.NONE,
    val lastRefreshMessage: String = "",
    val lastRefreshAt: Long = 0L,
    // Optional Classic RFCOMM telemetry query metadata
    val lastRfcommQueryAt: Long = 0L,
    val lastRfcommSuccessAt: Long = 0L,
    val lastRfcommStatus: String = "",
    // Settings
    val onboardingCompleted: Boolean = false,
    val targetMacAddress: String = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
    val swapLeftRight: Boolean = false,
    val backgroundMonitoringEnabled: Boolean = false,
    val autoScanEnabled: Boolean = true,
    val scanDurationSeconds: Int = 15
) {
    // Presentation-layer component projections (apply swapLeftRight only here, never in BLE decoder)
    val leftComponent: ComponentBatteryState
        get() = if (swapLeftRight) rawRight else rawLeft

    val rightComponent: ComponentBatteryState
        get() = if (swapLeftRight) rawLeft else rawRight

    val caseComponent: ComponentBatteryState
        get() = chargingCase

    // Raw channel accessors
    val rawLeftPercent: Int? get() = rawLeft.percentage
    val rawLeftChargingState: ChargingState get() = rawLeft.chargingState
    val rawLeftUpdatedAt: Long get() = rawLeft.percentageUpdatedAt ?: 0L

    val rawRightPercent: Int? get() = rawRight.percentage
    val rawRightChargingState: ChargingState get() = rawRight.chargingState
    val rawRightUpdatedAt: Long get() = rawRight.percentageUpdatedAt ?: 0L

    // Presentation-mapped Left accessors
    val leftPercent: Int? get() = leftComponent.percentage
    val leftChargingState: ChargingState get() = leftComponent.chargingState
    val leftCharging: Boolean get() = leftComponent.isCharging
    val leftPresence: ComponentPresence get() = leftComponent.presence
    val leftUpdatedAt: Long get() = leftComponent.percentageUpdatedAt ?: 0L
    val leftChargingUpdatedAt: Long get() = leftComponent.chargingUpdatedAt ?: 0L

    val leftLivePercentageAt: Long
        get() = if (swapLeftRight) liveRawRightPercentageAt else liveRawLeftPercentageAt
    val leftLiveChargingAt: Long
        get() = if (swapLeftRight) liveRawRightChargingAt else liveRawLeftChargingAt
    val leftLivePresenceAt: Long
        get() = if (swapLeftRight) liveRawRightPresenceAt else liveRawLeftPresenceAt

    // Presentation-mapped Right accessors
    val rightPercent: Int? get() = rightComponent.percentage
    val rightChargingState: ChargingState get() = rightComponent.chargingState
    val rightCharging: Boolean get() = rightComponent.isCharging
    val rightPresence: ComponentPresence get() = rightComponent.presence
    val rightUpdatedAt: Long get() = rightComponent.percentageUpdatedAt ?: 0L
    val rightChargingUpdatedAt: Long get() = rightComponent.chargingUpdatedAt ?: 0L

    val rightLivePercentageAt: Long
        get() = if (swapLeftRight) liveRawLeftPercentageAt else liveRawRightPercentageAt
    val rightLiveChargingAt: Long
        get() = if (swapLeftRight) liveRawLeftChargingAt else liveRawRightChargingAt
    val rightLivePresenceAt: Long
        get() = if (swapLeftRight) liveRawLeftPresenceAt else liveRawRightPresenceAt

    // Charging Case accessors
    val casePercent: Int? get() = chargingCase.percentage
    val caseChargingState: ChargingState get() = chargingCase.chargingState
    val caseCharging: Boolean get() = chargingCase.isCharging
    val casePresence: ComponentPresence get() = chargingCase.presence
    val caseUpdatedAt: Long get() = chargingCase.percentageUpdatedAt ?: 0L
    val caseChargingUpdatedAt: Long get() = chargingCase.chargingUpdatedAt ?: 0L

    val hasAnyBatteryData: Boolean
        get() = leftComponent.hasValidPercentage ||
            rightComponent.hasValidPercentage ||
            caseComponent.hasValidPercentage

    val hasAnyTelemetryActivity: Boolean
        get() = hasAnyBatteryData ||
            leftCharging || rightCharging || caseCharging ||
            leftPresence == ComponentPresence.ABSENT ||
            rightPresence == ComponentPresence.ABSENT ||
            casePresence == ComponentPresence.ABSENT

    val hasLiveReadingInSession: Boolean
        get() = liveSessionSyncedAt > 0L

    val hasConfiguredDevice: Boolean
        get() = onboardingCompleted && NoiseBleDecoder.isValidMacAddress(targetMacAddress)

    val hasMacMismatch: Boolean
        get() = detectedMacAddress.isNotBlank() &&
            NoiseBleDecoder.isValidMacAddress(detectedMacAddress) &&
            !detectedMacAddress.equals(targetMacAddress.trim(), ignoreCase = true)

    fun leftFreshness(nowMillis: Long, requireLiveSession: Boolean = false): ReadingFreshness =
        leftComponent.percentageFreshness(
            nowMillis = nowMillis,
            liveSessionPercentageAt = leftLivePercentageAt,
            requireLiveSession = requireLiveSession
        )

    fun leftChargingFreshness(nowMillis: Long, requireLiveSession: Boolean = false): ReadingFreshness =
        leftComponent.chargingFreshness(
            nowMillis = nowMillis,
            liveSessionChargingAt = leftLiveChargingAt,
            requireLiveSession = requireLiveSession
        )

    fun rightFreshness(nowMillis: Long, requireLiveSession: Boolean = false): ReadingFreshness =
        rightComponent.percentageFreshness(
            nowMillis = nowMillis,
            liveSessionPercentageAt = rightLivePercentageAt,
            requireLiveSession = requireLiveSession
        )

    fun rightChargingFreshness(nowMillis: Long, requireLiveSession: Boolean = false): ReadingFreshness =
        rightComponent.chargingFreshness(
            nowMillis = nowMillis,
            liveSessionChargingAt = rightLiveChargingAt,
            requireLiveSession = requireLiveSession
        )

    fun caseFreshness(nowMillis: Long, requireLiveSession: Boolean = false): ReadingFreshness =
        caseComponent.percentageFreshness(
            nowMillis = nowMillis,
            liveSessionPercentageAt = liveCasePercentageAt,
            requireLiveSession = requireLiveSession
        )

    fun caseChargingFreshness(nowMillis: Long, requireLiveSession: Boolean = false): ReadingFreshness =
        caseComponent.chargingFreshness(
            nowMillis = nowMillis,
            liveSessionChargingAt = liveCaseChargingAt,
            requireLiveSession = requireLiveSession
        )

    fun overallFreshness(nowMillis: Long, requireLiveSession: Boolean = false): ReadingFreshness {
        if (!hasAnyTelemetryActivity || lastSyncedAt <= 0L) return ReadingFreshness.UNAVAILABLE
        val ageMs = nowMillis - lastSyncedAt
        val withinWindow = ageMs in 0L..BatteryRepository.FRESHNESS_WINDOW_MS
        if (!withinWindow) return ReadingFreshness.STALE
        if (requireLiveSession && liveSessionSyncedAt <= 0L) return ReadingFreshness.STALE
        return ReadingFreshness.LIVE
    }

    fun formatNotificationSummary(): String {
        val l = formatSummaryValue(leftComponent)
        val r = formatSummaryValue(rightComponent)
        val c = formatSummaryValue(caseComponent)
        return "L: $l | R: $r | Case: $c"
    }

    private fun formatSummaryValue(component: ComponentBatteryState): String {
        if (component.presence == ComponentPresence.ABSENT) return "--"
        val pct = component.percentage
        return when {
            pct != null && component.isCharging -> "$pct%+"
            pct != null -> "$pct%"
            component.isCharging -> "--%+"
            else -> "--"
        }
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
        // Left component
        val LEFT_PERCENT = intPreferencesKey("left_percent")
        val LEFT_CHARGING_LEGACY = booleanPreferencesKey("left_charging")
        val LEFT_CHARGING_STATE = stringPreferencesKey("left_charging_state")
        val LEFT_PRESENCE = stringPreferencesKey("left_presence")
        val LEFT_PCT_SOURCE = stringPreferencesKey("left_pct_source")
        val LEFT_CHG_SOURCE = stringPreferencesKey("left_chg_source")
        val LEFT_UPDATED_AT = longPreferencesKey("left_updated_at")
        val LEFT_CHG_UPDATED_AT = longPreferencesKey("left_chg_updated_at")
        val LEFT_PRESENCE_UPDATED_AT = longPreferencesKey("left_presence_updated_at")
        val LEFT_RAW_BLE = intPreferencesKey("left_raw_ble")

        // Right component
        val RIGHT_PERCENT = intPreferencesKey("right_percent")
        val RIGHT_CHARGING_LEGACY = booleanPreferencesKey("right_charging")
        val RIGHT_CHARGING_STATE = stringPreferencesKey("right_charging_state")
        val RIGHT_PRESENCE = stringPreferencesKey("right_presence")
        val RIGHT_PCT_SOURCE = stringPreferencesKey("right_pct_source")
        val RIGHT_CHG_SOURCE = stringPreferencesKey("right_chg_source")
        val RIGHT_UPDATED_AT = longPreferencesKey("right_updated_at")
        val RIGHT_CHG_UPDATED_AT = longPreferencesKey("right_chg_updated_at")
        val RIGHT_PRESENCE_UPDATED_AT = longPreferencesKey("right_presence_updated_at")
        val RIGHT_RAW_BLE = intPreferencesKey("right_raw_ble")

        // Charging Case component
        val CASE_PERCENT = intPreferencesKey("case_percent")
        val CASE_CHARGING_LEGACY = booleanPreferencesKey("case_charging")
        val CASE_CHARGING_STATE = stringPreferencesKey("case_charging_state")
        val CASE_PRESENCE = stringPreferencesKey("case_presence")
        val CASE_PCT_SOURCE = stringPreferencesKey("case_pct_source")
        val CASE_CHG_SOURCE = stringPreferencesKey("case_chg_source")
        val CASE_UPDATED_AT = longPreferencesKey("case_updated_at")
        val CASE_CHG_UPDATED_AT = longPreferencesKey("case_chg_updated_at")
        val CASE_PRESENCE_UPDATED_AT = longPreferencesKey("case_presence_updated_at")
        val CASE_RAW_BLE = intPreferencesKey("case_raw_ble")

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

        val LAST_RFCOMM_QUERY_AT = longPreferencesKey("last_rfcomm_query_at")
        val LAST_RFCOMM_SUCCESS_AT = longPreferencesKey("last_rfcomm_success_at")
        val LAST_RFCOMM_STATUS = stringPreferencesKey("last_rfcomm_status")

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
            if (updated == current) return@edit
            writePreferences(prefs, updated)
        }
    }

    private fun parseChargingBool(
        rawState: String?,
        legacyBool: Boolean?,
        hasPercent: Boolean,
        allowLegacyMigration: Boolean
    ): Boolean? {
        rawState?.let {
            val parsed = runCatching { ChargingState.valueOf(it) }.getOrNull()
            return when (parsed) {
                ChargingState.CHARGING -> true
                ChargingState.NOT_CHARGING -> false
                ChargingState.UNKNOWN, null -> null
            }
        }
        if (allowLegacyMigration && hasPercent && legacyBool != null) {
            return legacyBool
        }
        return null
    }

    private fun parseSource(raw: String?, fallbackIfPresent: Boolean): BatterySource {
        if (raw != null) {
            return runCatching { BatterySource.valueOf(raw) }.getOrDefault(BatterySource.NONE)
        }
        return if (fallbackIfPresent) BatterySource.BLE else BatterySource.NONE
    }

    private fun parsePresence(raw: String?, hasData: Boolean): ComponentPresence {
        raw?.let {
            runCatching { ComponentPresence.valueOf(it) }.getOrNull()?.let { parsed -> return parsed }
        }
        return if (hasData) ComponentPresence.PRESENT else ComponentPresence.UNKNOWN
    }

    private fun readComponent(
        prefs: Preferences,
        pctKey: Preferences.Key<Int>,
        chgStateKey: Preferences.Key<String>,
        chgLegacyKey: Preferences.Key<Boolean>,
        presenceKey: Preferences.Key<String>,
        pctSourceKey: Preferences.Key<String>,
        chgSourceKey: Preferences.Key<String>,
        pctTsKey: Preferences.Key<Long>,
        chgTsKey: Preferences.Key<Long>,
        presenceTsKey: Preferences.Key<Long>,
        rawBleKey: Preferences.Key<Int>,
        allowLegacyMigration: Boolean
    ): ComponentBatteryState {
        val pct = prefs[pctKey]
        val charging = parseChargingBool(
            rawState = prefs[chgStateKey],
            legacyBool = prefs[chgLegacyKey],
            hasPercent = pct != null,
            allowLegacyMigration = allowLegacyMigration
        )
        val presence = parsePresence(prefs[presenceKey], hasData = pct != null || charging != null)
        val pctUpdatedAt = prefs[pctTsKey]?.takeIf { it > 0L }
        val chgUpdatedAt = prefs[chgTsKey]?.takeIf { it > 0L }
            ?: if (charging != null) pctUpdatedAt else null
        val presenceUpdatedAt = prefs[presenceTsKey]?.takeIf { it > 0L }
            ?: if (presence != ComponentPresence.UNKNOWN) (chgUpdatedAt ?: pctUpdatedAt) else null

        return ComponentBatteryState(
            percentage = if (presence == ComponentPresence.ABSENT) null else pct,
            charging = charging,
            presence = presence,
            percentageSource = parseSource(prefs[pctSourceKey], fallbackIfPresent = pct != null),
            chargingSource = parseSource(prefs[chgSourceKey], fallbackIfPresent = charging != null),
            percentageUpdatedAt = if (pct != null && presence != ComponentPresence.ABSENT) pctUpdatedAt else null,
            chargingUpdatedAt = if (charging != null) chgUpdatedAt else null,
            presenceUpdatedAt = if (presence != ComponentPresence.UNKNOWN) presenceUpdatedAt else null,
            rawBleValue = prefs[rawBleKey]
        )
    }

    private fun writeComponent(
        prefs: MutablePreferences,
        component: ComponentBatteryState,
        pctKey: Preferences.Key<Int>,
        chgStateKey: Preferences.Key<String>,
        chgLegacyKey: Preferences.Key<Boolean>,
        presenceKey: Preferences.Key<String>,
        pctSourceKey: Preferences.Key<String>,
        chgSourceKey: Preferences.Key<String>,
        pctTsKey: Preferences.Key<Long>,
        chgTsKey: Preferences.Key<Long>,
        presenceTsKey: Preferences.Key<Long>,
        rawBleKey: Preferences.Key<Int>
    ) {
        setOrRemove(prefs, pctKey, component.percentage)
        setOrRemove(prefs, pctTsKey, component.percentageUpdatedAt?.takeIf { it > 0L })
        if (component.percentage != null && component.percentageSource != BatterySource.NONE) {
            prefs[pctSourceKey] = component.percentageSource.name
        } else {
            prefs.remove(pctSourceKey)
        }

        if (component.charging != null) {
            prefs[chgStateKey] = component.chargingState.name
            setOrRemove(prefs, chgTsKey, component.chargingUpdatedAt?.takeIf { it > 0L })
            if (component.chargingSource != BatterySource.NONE) {
                prefs[chgSourceKey] = component.chargingSource.name
            } else {
                prefs.remove(chgSourceKey)
            }
        } else {
            prefs.remove(chgStateKey)
            prefs.remove(chgTsKey)
            prefs.remove(chgSourceKey)
        }
        prefs.remove(chgLegacyKey)

        if (component.presence != ComponentPresence.UNKNOWN) {
            prefs[presenceKey] = component.presence.name
            setOrRemove(prefs, presenceTsKey, component.presenceUpdatedAt?.takeIf { it > 0L })
        } else {
            prefs.remove(presenceKey)
            prefs.remove(presenceTsKey)
        }

        setOrRemove(prefs, rawBleKey, component.rawBleValue)
    }

    private fun fromPreferences(prefs: Preferences): PersistedBudsState {
        val refreshStatus = prefs[Keys.LAST_REFRESH_STATUS]
            ?.let { raw -> runCatching { RefreshOutcomeStatus.valueOf(raw) }.getOrNull() }
            ?: RefreshOutcomeStatus.NONE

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
            rawLeft = readComponent(
                prefs = prefs,
                pctKey = Keys.LEFT_PERCENT,
                chgStateKey = Keys.LEFT_CHARGING_STATE,
                chgLegacyKey = Keys.LEFT_CHARGING_LEGACY,
                presenceKey = Keys.LEFT_PRESENCE,
                pctSourceKey = Keys.LEFT_PCT_SOURCE,
                chgSourceKey = Keys.LEFT_CHG_SOURCE,
                pctTsKey = Keys.LEFT_UPDATED_AT,
                chgTsKey = Keys.LEFT_CHG_UPDATED_AT,
                presenceTsKey = Keys.LEFT_PRESENCE_UPDATED_AT,
                rawBleKey = Keys.LEFT_RAW_BLE,
                allowLegacyMigration = true
            ),
            rawRight = readComponent(
                prefs = prefs,
                pctKey = Keys.RIGHT_PERCENT,
                chgStateKey = Keys.RIGHT_CHARGING_STATE,
                chgLegacyKey = Keys.RIGHT_CHARGING_LEGACY,
                presenceKey = Keys.RIGHT_PRESENCE,
                pctSourceKey = Keys.RIGHT_PCT_SOURCE,
                chgSourceKey = Keys.RIGHT_CHG_SOURCE,
                pctTsKey = Keys.RIGHT_UPDATED_AT,
                chgTsKey = Keys.RIGHT_CHG_UPDATED_AT,
                presenceTsKey = Keys.RIGHT_PRESENCE_UPDATED_AT,
                rawBleKey = Keys.RIGHT_RAW_BLE,
                allowLegacyMigration = true
            ),
            chargingCase = readComponent(
                prefs = prefs,
                pctKey = Keys.CASE_PERCENT,
                chgStateKey = Keys.CASE_CHARGING_STATE,
                chgLegacyKey = Keys.CASE_CHARGING_LEGACY,
                presenceKey = Keys.CASE_PRESENCE,
                pctSourceKey = Keys.CASE_PCT_SOURCE,
                chgSourceKey = Keys.CASE_CHG_SOURCE,
                pctTsKey = Keys.CASE_UPDATED_AT,
                chgTsKey = Keys.CASE_CHG_UPDATED_AT,
                presenceTsKey = Keys.CASE_PRESENCE_UPDATED_AT,
                rawBleKey = Keys.CASE_RAW_BLE,
                allowLegacyMigration = false
            ),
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
            lastRfcommQueryAt = prefs[Keys.LAST_RFCOMM_QUERY_AT] ?: 0L,
            lastRfcommSuccessAt = prefs[Keys.LAST_RFCOMM_SUCCESS_AT] ?: 0L,
            lastRfcommStatus = prefs[Keys.LAST_RFCOMM_STATUS] ?: "",
            onboardingCompleted = onboardingCompleted,
            targetMacAddress = resolvedTargetMac,
            swapLeftRight = prefs[Keys.SWAP_LEFT_RIGHT] ?: false,
            backgroundMonitoringEnabled = prefs[Keys.BACKGROUND_MONITORING] ?: false,
            autoScanEnabled = prefs[Keys.AUTO_SCAN] ?: true,
            scanDurationSeconds = prefs[Keys.SCAN_DURATION_SEC] ?: 15
        )
    }

    private fun writePreferences(prefs: MutablePreferences, state: PersistedBudsState) {
        writeComponent(
            prefs = prefs,
            component = state.rawLeft,
            pctKey = Keys.LEFT_PERCENT,
            chgStateKey = Keys.LEFT_CHARGING_STATE,
            chgLegacyKey = Keys.LEFT_CHARGING_LEGACY,
            presenceKey = Keys.LEFT_PRESENCE,
            pctSourceKey = Keys.LEFT_PCT_SOURCE,
            chgSourceKey = Keys.LEFT_CHG_SOURCE,
            pctTsKey = Keys.LEFT_UPDATED_AT,
            chgTsKey = Keys.LEFT_CHG_UPDATED_AT,
            presenceTsKey = Keys.LEFT_PRESENCE_UPDATED_AT,
            rawBleKey = Keys.LEFT_RAW_BLE
        )
        writeComponent(
            prefs = prefs,
            component = state.rawRight,
            pctKey = Keys.RIGHT_PERCENT,
            chgStateKey = Keys.RIGHT_CHARGING_STATE,
            chgLegacyKey = Keys.RIGHT_CHARGING_LEGACY,
            presenceKey = Keys.RIGHT_PRESENCE,
            pctSourceKey = Keys.RIGHT_PCT_SOURCE,
            chgSourceKey = Keys.RIGHT_CHG_SOURCE,
            pctTsKey = Keys.RIGHT_UPDATED_AT,
            chgTsKey = Keys.RIGHT_CHG_UPDATED_AT,
            presenceTsKey = Keys.RIGHT_PRESENCE_UPDATED_AT,
            rawBleKey = Keys.RIGHT_RAW_BLE
        )
        writeComponent(
            prefs = prefs,
            component = state.chargingCase,
            pctKey = Keys.CASE_PERCENT,
            chgStateKey = Keys.CASE_CHARGING_STATE,
            chgLegacyKey = Keys.CASE_CHARGING_LEGACY,
            presenceKey = Keys.CASE_PRESENCE,
            pctSourceKey = Keys.CASE_PCT_SOURCE,
            chgSourceKey = Keys.CASE_CHG_SOURCE,
            pctTsKey = Keys.CASE_UPDATED_AT,
            chgTsKey = Keys.CASE_CHG_UPDATED_AT,
            presenceTsKey = Keys.CASE_PRESENCE_UPDATED_AT,
            rawBleKey = Keys.CASE_RAW_BLE
        )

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

        if (state.lastRfcommQueryAt > 0L) {
            prefs[Keys.LAST_RFCOMM_QUERY_AT] = state.lastRfcommQueryAt
        } else {
            prefs.remove(Keys.LAST_RFCOMM_QUERY_AT)
        }
        if (state.lastRfcommSuccessAt > 0L) {
            prefs[Keys.LAST_RFCOMM_SUCCESS_AT] = state.lastRfcommSuccessAt
        } else {
            prefs.remove(Keys.LAST_RFCOMM_SUCCESS_AT)
        }
        if (state.lastRfcommStatus.isNotBlank()) {
            prefs[Keys.LAST_RFCOMM_STATUS] = state.lastRfcommStatus
        } else {
            prefs.remove(Keys.LAST_RFCOMM_STATUS)
        }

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
            liveRawLeftPercentageAt = live.rawLeftPercentageAt,
            liveRawLeftChargingAt = live.rawLeftChargingAt,
            liveRawLeftPresenceAt = live.rawLeftPresenceAt,
            liveRawRightPercentageAt = live.rawRightPercentageAt,
            liveRawRightChargingAt = live.rawRightChargingAt,
            liveRawRightPresenceAt = live.rawRightPresenceAt,
            liveCasePercentageAt = live.casePercentageAt,
            liveCaseChargingAt = live.caseChargingAt,
            liveCasePresenceAt = live.casePresenceAt
        )
    }.distinctUntilChanged()

    suspend fun getCurrentState(): PersistedBudsState = stateFlow.first()

    /**
     * Merges and persists a decoded BLE 0x4351 packet (with optional validated Classic RFCOMM
     * snapshot for charging-status enrichment) atomically via [HybridBatteryMerger].
     *
     * Isolation & freshness guarantees:
     * - Direct numeric BLE bytes update percentage, charging (= false), presence, and timestamps.
     * - Charging-status BLE bytes (0x70-0x7F, 0xFD) update charging (= true) and chargingUpdatedAt
     *   WITHOUT touching percentageUpdatedAt or live-session percentage markers when preserving a cached value.
     * - Absent BLE bytes (0xFF) set percentage = null, charging = false, presence = ABSENT.
     * - Unknown or omitted components preserve prior cached state and original timestamps.
     */
    suspend fun saveDecodedPacket(
        packet: NoiseBleDecoder.DecodedBatteryPacket,
        macAddress: String,
        deviceName: String?,
        rssi: Int?,
        timestampMillis: Long = System.currentTimeMillis(),
        identityMatch: NoiseBleDecoder.IdentityValidationResult.Accepted? = null,
        rfcommSnapshot: RfcommBatterySnapshot? = null
    ): Boolean {
        if (!packet.hasAnyReading) {
            BlePipelineLogger.warn("repo_reject reason=\"Packet contains no actionable battery readings\" mac=$macAddress")
            return false
        }

        val normalizedMac = macAddress.trim().uppercase()
        if (!NoiseBleDecoder.isValidMacAddress(normalizedMac)) {
            BlePipelineLogger.warn("repo_reject reason=\"Invalid or blank MAC address\" mac=$macAddress")
            return false
        }

        var committed = false
        var mergedResult: HybridBatteryMerger.MergedDeviceSnapshot? = null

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

                    val matchingRfcomm = rfcommSnapshot?.takeIf {
                        it.identityValidated &&
                            (it.targetMacAddress.isBlank() ||
                                it.targetMacAddress.equals(current.targetMacAddress.trim(), ignoreCase = true))
                    }

                    val merged = HybridBatteryMerger.mergeBlePacket(
                        currentLeft = current.rawLeft,
                        currentRight = current.rawRight,
                        currentCase = current.chargingCase,
                        packet = packet,
                        rfcommSnapshot = matchingRfcomm,
                        timestampMillis = timestampMillis
                    )
                    mergedResult = merged

                    val updatedHistory = if (merged.casePercentageUpdated && merged.chargingCase.percentage != null) {
                        val casePct = merged.chargingCase.percentage
                        val existing = current.caseHistory.toMutableList()
                        val lastPoint = existing.lastOrNull()
                        val shouldRecord = lastPoint == null ||
                            lastPoint.percentage != casePct ||
                            (timestampMillis - lastPoint.timestampMillis) >= HISTORY_MIN_INTERVAL_MS
                        if (shouldRecord) {
                            existing.add(BatteryHistoryPoint(timestampMillis, casePct))
                            existing.takeLast(MAX_HISTORY_POINTS)
                        } else {
                            existing
                        }
                    } else {
                        current.caseHistory
                    }

                    committed = true
                    current.copy(
                        rawLeft = merged.rawLeft,
                        rawRight = merged.rawRight,
                        chargingCase = merged.chargingCase,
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

                val merged = mergedResult
                if (committed && merged != null) {
                    val prev = _liveSessionMarkers.value
                    _liveSessionMarkers.value = prev.copy(
                        overallSyncedAt = timestampMillis,
                        rawLeftPercentageAt = if (merged.leftPercentageUpdated) timestampMillis else prev.rawLeftPercentageAt,
                        rawLeftChargingAt = if (merged.leftChargingUpdated) timestampMillis else prev.rawLeftChargingAt,
                        rawLeftPresenceAt = if (merged.leftPresenceUpdated) timestampMillis else prev.rawLeftPresenceAt,
                        rawRightPercentageAt = if (merged.rightPercentageUpdated) timestampMillis else prev.rawRightPercentageAt,
                        rawRightChargingAt = if (merged.rightChargingUpdated) timestampMillis else prev.rawRightChargingAt,
                        rawRightPresenceAt = if (merged.rightPresenceUpdated) timestampMillis else prev.rawRightPresenceAt,
                        casePercentageAt = if (merged.casePercentageUpdated) timestampMillis else prev.casePercentageAt,
                        caseChargingAt = if (merged.caseChargingUpdated) timestampMillis else prev.caseChargingAt,
                        casePresenceAt = if (merged.casePresenceUpdated) timestampMillis else prev.casePresenceAt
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

    /**
     * Merges an optional identity-validated Classic Bluetooth RFCOMM battery snapshot into the
     * persisted unified state ONLY when the snapshot belongs to the currently configured headset
     * MAC and yields a valid state improvement according to [HybridBatteryMerger] priority rules.
     */
    suspend fun mergeRfcommTelemetry(
        snapshot: RfcommBatterySnapshot,
        timestampMillis: Long = snapshot.receivedAt
    ): Boolean {
        if (!snapshot.identityValidated || !snapshot.hasAnyValidPercentage) return false
        val snapMac = snapshot.targetMacAddress.trim().uppercase()
        if (!NoiseBleDecoder.isValidMacAddress(snapMac)) return false
        val effectiveTs = if (timestampMillis > 0L) timestampMillis else System.currentTimeMillis()
        val effectiveSnapshot = if (snapshot.receivedAt == effectiveTs) {
            snapshot
        } else {
            snapshot.copy(receivedAt = effectiveTs)
        }

        var committed = false
        var mergedResult: HybridBatteryMerger.MergedDeviceSnapshot? = null

        commitMutex.withLock {
            commitInProgress.value = true
            try {
                store.update { current ->
                    val configuredMac = current.targetMacAddress.trim().uppercase()
                    if (!NoiseBleDecoder.isValidMacAddress(configuredMac) ||
                        !snapMac.equals(configuredMac, ignoreCase = true)
                    ) {
                        return@update current
                    }

                    val merged = HybridBatteryMerger.mergeRfcommSnapshot(
                        currentLeft = current.rawLeft,
                        currentRight = current.rawRight,
                        currentCase = current.chargingCase,
                        snapshot = effectiveSnapshot
                    )
                    if (!merged.anyChanged) return@update current
                    mergedResult = merged

                    val updatedHistory = if (merged.casePercentageUpdated && merged.chargingCase.percentage != null) {
                        val casePct = merged.chargingCase.percentage
                        val existing = current.caseHistory.toMutableList()
                        val lastPoint = existing.lastOrNull()
                        val shouldRecord = lastPoint == null ||
                            lastPoint.percentage != casePct ||
                            (effectiveTs - lastPoint.timestampMillis) >= HISTORY_MIN_INTERVAL_MS
                        if (shouldRecord) {
                            existing.add(BatteryHistoryPoint(effectiveTs, casePct))
                            existing.takeLast(MAX_HISTORY_POINTS)
                        } else {
                            existing
                        }
                    } else {
                        current.caseHistory
                    }

                    committed = true
                    current.copy(
                        rawLeft = merged.rawLeft,
                        rawRight = merged.rawRight,
                        chargingCase = merged.chargingCase,
                        lastSyncedAt = maxOf(current.lastSyncedAt, effectiveTs),
                        caseHistory = updatedHistory
                    )
                }

                val merged = mergedResult
                if (committed && merged != null) {
                    val prev = _liveSessionMarkers.value
                    _liveSessionMarkers.value = prev.copy(
                        overallSyncedAt = maxOf(prev.overallSyncedAt, effectiveTs),
                        rawLeftPercentageAt = if (merged.leftPercentageUpdated) effectiveTs else prev.rawLeftPercentageAt,
                        rawLeftChargingAt = if (merged.leftChargingUpdated) effectiveTs else prev.rawLeftChargingAt,
                        rawLeftPresenceAt = if (merged.leftPresenceUpdated) effectiveTs else prev.rawLeftPresenceAt,
                        rawRightPercentageAt = if (merged.rightPercentageUpdated) effectiveTs else prev.rawRightPercentageAt,
                        rawRightChargingAt = if (merged.rightChargingUpdated) effectiveTs else prev.rawRightChargingAt,
                        rawRightPresenceAt = if (merged.rightPresenceUpdated) effectiveTs else prev.rawRightPresenceAt,
                        casePercentageAt = if (merged.casePercentageUpdated) effectiveTs else prev.casePercentageAt,
                        caseChargingAt = if (merged.caseChargingUpdated) effectiveTs else prev.caseChargingAt,
                        casePresenceAt = if (merged.casePresenceUpdated) effectiveTs else prev.casePresenceAt
                    )
                }
            } finally {
                commitInProgress.value = false
            }
        }
        return committed
    }

    suspend fun recordRfcommQueryMetadata(
        queriedAt: Long,
        succeededAt: Long?,
        statusLabel: String
    ) {
        commitMutex.withLock {
            store.update { current ->
                current.copy(
                    lastRfcommQueryAt = maxOf(current.lastRfcommQueryAt, queriedAt),
                    lastRfcommSuccessAt = succeededAt?.takeIf { it > 0L }
                        ?.let { maxOf(current.lastRfcommSuccessAt, it) }
                        ?: current.lastRfcommSuccessAt,
                    lastRfcommStatus = statusLabel
                )
            }
        }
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
                            rawLeft = ComponentBatteryState(),
                            rawRight = ComponentBatteryState(),
                            chargingCase = ComponentBatteryState(),
                            lastSyncedAt = 0L,
                            detectedMacAddress = "",
                            identityMatchType = "",
                            lastRssi = null,
                            lastServicePayloadHex = "",
                            lastRawAdvertisementHex = "",
                            caseHistory = emptyList(),
                            lastRefreshStatus = RefreshOutcomeStatus.NONE,
                            lastRefreshMessage = "",
                            lastRefreshAt = 0L,
                            lastRfcommQueryAt = 0L,
                            lastRfcommSuccessAt = 0L,
                            lastRfcommStatus = ""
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
                            rawLeft = ComponentBatteryState(),
                            rawRight = ComponentBatteryState(),
                            chargingCase = ComponentBatteryState(),
                            lastSyncedAt = 0L,
                            detectedMacAddress = "",
                            identityMatchType = "",
                            lastRssi = null,
                            lastServicePayloadHex = "",
                            lastRawAdvertisementHex = "",
                            caseHistory = emptyList(),
                            lastRefreshStatus = RefreshOutcomeStatus.NONE,
                            lastRefreshMessage = "",
                            lastRefreshAt = 0L,
                            lastRfcommQueryAt = 0L,
                            lastRfcommSuccessAt = 0L,
                            lastRfcommStatus = ""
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
                        rawLeft = ComponentBatteryState(),
                        rawRight = ComponentBatteryState(),
                        chargingCase = ComponentBatteryState(),
                        lastSyncedAt = 0L,
                        detectedMacAddress = "",
                        identityMatchType = "",
                        lastRssi = null,
                        lastServicePayloadHex = "",
                        lastRawAdvertisementHex = "",
                        caseHistory = emptyList(),
                        lastRefreshStatus = RefreshOutcomeStatus.NONE,
                        lastRefreshMessage = "",
                        lastRefreshAt = 0L,
                        lastRfcommQueryAt = 0L,
                        lastRfcommSuccessAt = 0L,
                        lastRfcommStatus = ""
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
