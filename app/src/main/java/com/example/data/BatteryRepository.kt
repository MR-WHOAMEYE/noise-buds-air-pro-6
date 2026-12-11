package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.ble.NoiseBleDecoder
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.noiseBudsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "noise_buds_telemetry"
)

data class BatteryHistoryPoint(
    val timestampMillis: Long,
    val percentage: Int
)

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
    val detectedMacAddress: String = NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
    val lastRssi: Int? = null,
    val lastServicePayloadHex: String = "",
    val lastRawAdvertisementHex: String = "",
    val caseHistory: List<BatteryHistoryPoint> = emptyList(),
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

    fun formatNotificationSummary(): String {
        val l = leftPercent?.let { if (leftCharging) "$it%+" else "$it%" } ?: "--"
        val r = rightPercent?.let { if (rightCharging) "$it%+" else "$it%" } ?: "--"
        val c = casePercent?.let { if (caseCharging) "$it%+" else "$it%" } ?: "--"
        return "L: $l | R: $r | Case: $c"
    }
}

class BatteryRepository(context: Context) {

    private val appContext = context.applicationContext
    private val dataStore = appContext.noiseBudsDataStore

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
        val LAST_RSSI = intPreferencesKey("last_rssi")
        val LAST_SERVICE_HEX = stringPreferencesKey("last_service_hex")
        val LAST_RAW_ADV_HEX = stringPreferencesKey("last_raw_adv_hex")
        val CASE_HISTORY = stringPreferencesKey("case_history")

        val ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
        val TARGET_MAC = stringPreferencesKey("target_mac")
        val SWAP_LEFT_RIGHT = booleanPreferencesKey("swap_left_right")
        val BACKGROUND_MONITORING = booleanPreferencesKey("background_monitoring")
        val AUTO_SCAN = booleanPreferencesKey("auto_scan")
        val SCAN_DURATION_SEC = intPreferencesKey("scan_duration_sec")
    }

    val stateFlow: Flow<PersistedBudsState> = dataStore.data.map { prefs ->
        PersistedBudsState(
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
            detectedMacAddress = prefs[Keys.DETECTED_MAC] ?: NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
            lastRssi = prefs[Keys.LAST_RSSI],
            lastServicePayloadHex = prefs[Keys.LAST_SERVICE_HEX] ?: "",
            lastRawAdvertisementHex = prefs[Keys.LAST_RAW_ADV_HEX] ?: "",
            caseHistory = decodeHistory(prefs[Keys.CASE_HISTORY].orEmpty()),
            onboardingCompleted = prefs[Keys.ONBOARDING_COMPLETED] ?: false,
            targetMacAddress = prefs[Keys.TARGET_MAC] ?: NoiseBleDecoder.DEFAULT_MAC_ADDRESS,
            swapLeftRight = prefs[Keys.SWAP_LEFT_RIGHT] ?: false,
            backgroundMonitoringEnabled = prefs[Keys.BACKGROUND_MONITORING] ?: false,
            autoScanEnabled = prefs[Keys.AUTO_SCAN] ?: true,
            scanDurationSeconds = prefs[Keys.SCAN_DURATION_SEC] ?: 15
        )
    }

    suspend fun getCurrentState(): PersistedBudsState = stateFlow.first()

    /**
     * Persists a decoded BLE telemetry packet while preserving last-known readings for components
     * that are not currently advertising (such as the charging case when its lid is closed).
     */
    suspend fun saveDecodedPacket(
        packet: NoiseBleDecoder.DecodedBatteryPacket,
        macAddress: String,
        deviceName: String?,
        rssi: Int?,
        timestampMillis: Long = System.currentTimeMillis()
    ) {
        dataStore.edit { prefs ->
            packet.left?.let { left ->
                prefs[Keys.LEFT_PERCENT] = left.percentage
                prefs[Keys.LEFT_CHARGING] = left.isCharging
                prefs[Keys.LEFT_UPDATED_AT] = timestampMillis
            }
            packet.right?.let { right ->
                prefs[Keys.RIGHT_PERCENT] = right.percentage
                prefs[Keys.RIGHT_CHARGING] = right.isCharging
                prefs[Keys.RIGHT_UPDATED_AT] = timestampMillis
            }
            packet.chargingCase?.let { c ->
                prefs[Keys.CASE_PERCENT] = c.percentage
                prefs[Keys.CASE_CHARGING] = c.isCharging
                prefs[Keys.CASE_UPDATED_AT] = timestampMillis

                val existing = decodeHistory(prefs[Keys.CASE_HISTORY].orEmpty()).toMutableList()
                val lastPoint = existing.lastOrNull()
                val shouldRecord = lastPoint == null ||
                    lastPoint.percentage != c.percentage ||
                    (timestampMillis - lastPoint.timestampMillis) >= HISTORY_MIN_INTERVAL_MS
                if (shouldRecord) {
                    existing.add(BatteryHistoryPoint(timestampMillis, c.percentage))
                    val trimmed = existing.takeLast(MAX_HISTORY_POINTS)
                    prefs[Keys.CASE_HISTORY] = encodeHistory(trimmed)
                }
            }

            prefs[Keys.LAST_SYNCED_AT] = timestampMillis
            if (!deviceName.isNullOrBlank()) {
                prefs[Keys.DEVICE_NAME] = deviceName
            }
            if (macAddress.isNotBlank()) {
                prefs[Keys.DETECTED_MAC] = macAddress.uppercase()
            }
            if (rssi != null) {
                prefs[Keys.LAST_RSSI] = rssi
            }
            prefs[Keys.LAST_SERVICE_HEX] = packet.servicePayloadHex
            prefs[Keys.LAST_RAW_ADV_HEX] = packet.rawAdvertisementHex
        }
    }

    suspend fun setOnboardingCompleted(completed: Boolean) {
        dataStore.edit { it[Keys.ONBOARDING_COMPLETED] = completed }
    }

    suspend fun setTargetMacAddress(mac: String) {
        val normalized = mac.trim().uppercase()
        dataStore.edit { it[Keys.TARGET_MAC] = normalized }
    }

    suspend fun setSwapLeftRight(swap: Boolean) {
        dataStore.edit { it[Keys.SWAP_LEFT_RIGHT] = swap }
    }

    suspend fun setBackgroundMonitoringEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.BACKGROUND_MONITORING] = enabled }
    }

    suspend fun setAutoScanEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.AUTO_SCAN] = enabled }
    }

    suspend fun setScanDurationSeconds(seconds: Int) {
        dataStore.edit { it[Keys.SCAN_DURATION_SEC] = seconds.coerceIn(5, 60) }
    }

    suspend fun clearCachedTelemetry() {
        dataStore.edit { prefs ->
            prefs.remove(Keys.LEFT_PERCENT)
            prefs.remove(Keys.LEFT_CHARGING)
            prefs.remove(Keys.LEFT_UPDATED_AT)
            prefs.remove(Keys.RIGHT_PERCENT)
            prefs.remove(Keys.RIGHT_CHARGING)
            prefs.remove(Keys.RIGHT_UPDATED_AT)
            prefs.remove(Keys.CASE_PERCENT)
            prefs.remove(Keys.CASE_CHARGING)
            prefs.remove(Keys.CASE_UPDATED_AT)
            prefs.remove(Keys.LAST_SYNCED_AT)
            prefs.remove(Keys.LAST_RSSI)
            prefs.remove(Keys.LAST_SERVICE_HEX)
            prefs.remove(Keys.LAST_RAW_ADV_HEX)
            prefs.remove(Keys.CASE_HISTORY)
        }
    }

    private fun encodeHistory(points: List<BatteryHistoryPoint>): String =
        points.joinToString("|") { "${it.timestampMillis}:${it.percentage}" }

    private fun decodeHistory(encoded: String): List<BatteryHistoryPoint> {
        if (encoded.isBlank()) return emptyList()
        return encoded.split("|").mapNotNull { token ->
            val parts = token.split(":")
            if (parts.size != 2) return@mapNotNull null
            val ts = parts[0].toLongOrNull() ?: return@mapNotNull null
            val pct = parts[1].toIntOrNull()?.coerceIn(0, 100) ?: return@mapNotNull null
            BatteryHistoryPoint(ts, pct)
        }
    }

    companion object {
        private const val MAX_HISTORY_POINTS = 24
        private const val HISTORY_MIN_INTERVAL_MS = 10 * 60 * 1000L

        @Volatile
        private var instance: BatteryRepository? = null

        fun getInstance(context: Context): BatteryRepository =
            instance ?: synchronized(this) {
                instance ?: BatteryRepository(context.applicationContext).also { instance = it }
            }
    }
}
