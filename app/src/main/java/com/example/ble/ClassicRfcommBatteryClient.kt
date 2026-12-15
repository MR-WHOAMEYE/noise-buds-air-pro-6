package com.example.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import com.example.data.BatteryRepository
import com.example.widget.WidgetUpdater
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.UUID

/**
 * Strictly public-SDK Classic Bluetooth RFCOMM battery client for Noise Air Buds Pro 6.
 *
 * Uses ONLY ordinary public Android Bluetooth APIs:
 * - [BluetoothAdapter.getBondedDevices]
 * - [BluetoothDevice.getUuids], [BluetoothDevice.fetchUuidsWithSdp]
 * - [BluetoothDevice.ACTION_UUID], [BluetoothDevice.EXTRA_UUID] (registered with
 *   [ContextCompat.RECEIVER_EXPORTED] on Android 13+ / API 33+ so system broadcasts are delivered)
 * - [BluetoothDevice.createRfcommSocketToServiceRecord]
 * - [BluetoothDevice.createInsecureRfcommSocketToServiceRecord]
 *
 * NEVER uses reflection, hidden APIs, createRfcommSocket(int), @SystemApi, or privileged permissions.
 * All blocking socket I/O runs on [Dispatchers.IO] with cancellation-safe short-lived sockets.
 */
class ClassicRfcommBatteryClient private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val repository = BatteryRepository.getInstance(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val androidEnvironment = object : RfcommEnvironment {
        override fun isBluetoothEnabled(): Boolean =
            getBluetoothAdapter()?.isEnabled == true

        override fun hasConnectPermission(): Boolean = checkConnectPermission()

        @SuppressLint("MissingPermission")
        override fun isTargetDeviceBonded(targetMac: String): Boolean =
            findBondedDevice(targetMac) != null

        @SuppressLint("MissingPermission")
        override suspend fun discoverSdpUuids(targetMac: String, timeoutMs: Long): SdpDiscoveryOutcome {
            val device = findBondedDevice(targetMac)
                ?: return SdpDiscoveryOutcome(
                    uuids = emptyList(),
                    status = RfcommSdpStatus.UNAVAILABLE,
                    error = "Target device not bonded"
                )

            val cachedUuids = extractUuidStrings(device.uuids)
            val cachedSelection = RfcommSdpUuidSelector.selectTelemetryUuid(cachedUuids)
            if (cachedSelection.expectedUuidFound) {
                return SdpDiscoveryOutcome(
                    uuids = cachedSelection.normalizedDiscoveredUuids,
                    status = RfcommSdpStatus.FOUND_TARGET_UUID
                )
            }

            // Local UUID cache is missing or incomplete -> trigger public SDP fetch and listen for ACTION_UUID
            val sdpDeferred = CompletableDeferred<List<String>>()
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    if (intent.action != BluetoothDevice.ACTION_UUID) return
                    val eventDevice = extractDeviceExtra(intent) ?: return
                    if (!eventDevice.address.equals(targetMac, ignoreCase = true)) return
                    val parcelUuids = extractUuidArrayExtra(intent)
                    val parsed = extractUuidStrings(parcelUuids)
                    if (!sdpDeferred.isCompleted) {
                        sdpDeferred.complete(parsed)
                    }
                }
            }

            val filter = IntentFilter(BluetoothDevice.ACTION_UUID)
            var receiverRegistered = false
            return try {
                // Explicitly use RECEIVER_EXPORTED so Android 13+ (API 33+) delivers system ACTION_UUID broadcasts
                ContextCompat.registerReceiver(
                    appContext,
                    receiver,
                    filter,
                    ContextCompat.RECEIVER_EXPORTED
                )
                receiverRegistered = true

                val startedFetch = try {
                    device.fetchUuidsWithSdp()
                } catch (se: SecurityException) {
                    return SdpDiscoveryOutcome(
                        uuids = cachedUuids,
                        status = RfcommSdpStatus.UNAVAILABLE,
                        error = se.message ?: "BLUETOOTH_CONNECT denied during SDP discovery"
                    )
                } catch (e: Throwable) {
                    return SdpDiscoveryOutcome(
                        uuids = cachedUuids,
                        status = RfcommSdpStatus.UNAVAILABLE,
                        error = e.message ?: "SDP discovery failed"
                    )
                }

                val freshUuids = if (startedFetch) {
                    withTimeoutOrNull(timeoutMs) { sdpDeferred.await() }
                } else {
                    null
                }

                // Re-read device.uuids after SDP wait in case Android updated the local cache
                val mergedRaw = buildList {
                    addAll(freshUuids.orEmpty())
                    addAll(extractUuidStrings(runCatching { device.uuids }.getOrNull()))
                    addAll(cachedUuids)
                }
                val finalSelection = RfcommSdpUuidSelector.selectTelemetryUuid(mergedRaw)
                val status = when {
                    finalSelection.expectedUuidFound -> RfcommSdpStatus.FOUND_TARGET_UUID
                    finalSelection.normalizedDiscoveredUuids.isEmpty() -> RfcommSdpStatus.CACHED_FALLBACK
                    else -> RfcommSdpStatus.UUID_NOT_FOUND
                }
                SdpDiscoveryOutcome(
                    uuids = finalSelection.normalizedDiscoveredUuids,
                    status = status
                )
            } finally {
                if (receiverRegistered) {
                    runCatching { appContext.unregisterReceiver(receiver) }
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun createSecureSocket(targetMac: String, serviceUuid: UUID): RfcommSocketConnection {
            val device = findBondedDevice(targetMac)
                ?: throw IOException("Target headset $targetMac is not bonded")
            val socket = device.createRfcommSocketToServiceRecord(serviceUuid)
            return AndroidRfcommSocketConnection(socket)
        }

        @SuppressLint("MissingPermission")
        override fun createInsecureSocket(targetMac: String, serviceUuid: UUID): RfcommSocketConnection {
            val device = findBondedDevice(targetMac)
                ?: throw IOException("Target headset $targetMac is not bonded")
            val socket = device.createInsecureRfcommSocketToServiceRecord(serviceUuid)
            return AndroidRfcommSocketConnection(socket)
        }
    }

    private val engine = RfcommTransportEngine(
        environment = androidEnvironment,
        ioDispatcher = Dispatchers.IO
    )

    val diagnostics: StateFlow<RfcommDiagnosticsSnapshot> = engine.diagnostics

    fun hasConnectPermission(): Boolean = checkConnectPermission()

    fun cancelActiveQuery() {
        engine.cancelActiveSocket()
    }

    fun resetForTargetChange(newTargetMac: String) {
        engine.resetForTargetChange(newTargetMac)
    }

    /**
     * Launches a non-blocking, rate-limited (or manual cooldown-bypassing) Classic RFCOMM battery
     * query on [Dispatchers.IO]. Isolated from BLE so RFCOMM failures never disrupt BLE scanning.
     */
    fun triggerQueryAsync(
        reason: String,
        isManual: Boolean = false
    ) {
        scope.launch {
            runCatching {
                queryConfiguredDevice(reason = reason, isManual = isManual)
            }.onFailure { err ->
                BlePipelineLogger.warn("rfcomm_query_error reason=\"$reason\" error=\"${err.message}\"")
            }
        }
    }

    /**
     * Suspends while executing one short-lived RFCOMM query against the configured headset MAC,
     * merges any validated battery snapshot into [BatteryRepository], updates RFCOMM query
     * persistence metadata, and refreshes widgets on state change.
     */
    suspend fun queryConfiguredDevice(
        reason: String,
        isManual: Boolean = false
    ): RfcommQueryOutcome {
        val currentState = repository.getCurrentState()
        val targetMac = currentState.targetMacAddress.trim().uppercase()
        if (!NoiseBleDecoder.isValidMacAddress(targetMac)) {
            return RfcommQueryOutcome.Skipped(
                reason = "No configured target MAC address",
                diagnostics = diagnostics.value
            )
        }

        BlePipelineLogger.debug("rfcomm_query_start reason=\"$reason\" manual=$isManual mac=$targetMac")
        val outcome = engine.executeQuery(targetMacAddress = targetMac, isManual = isManual)

        when (outcome) {
            is RfcommQueryOutcome.Success -> {
                val merged = repository.mergeRfcommTelemetry(
                    snapshot = outcome.snapshot,
                    timestampMillis = outcome.snapshot.receivedAt
                )
                repository.recordRfcommQueryMetadata(
                    queriedAt = outcome.diagnostics.lastQueryTimestamp,
                    succeededAt = outcome.diagnostics.lastSuccessfulQueryTimestamp,
                    statusLabel = outcome.diagnostics.connectionStatus.displayLabel
                )
                if (merged) {
                    WidgetUpdater.refreshAll(appContext)
                }
                BlePipelineLogger.debug(
                    "rfcomm_query_success mac=$targetMac L=${outcome.snapshot.leftPercentage} " +
                        "R=${outcome.snapshot.rightPercentage} Case=${outcome.snapshot.casePercentage} " +
                        "merged=$merged durationMs=${outcome.diagnostics.queryDurationMs}"
                )
            }
            is RfcommQueryOutcome.Failed -> {
                repository.recordRfcommQueryMetadata(
                    queriedAt = outcome.diagnostics.lastQueryTimestamp.takeIf { it > 0L }
                        ?: System.currentTimeMillis(),
                    succeededAt = null,
                    statusLabel = outcome.diagnostics.connectionStatus.displayLabel
                )
                BlePipelineLogger.debug(
                    "rfcomm_query_failed mac=$targetMac status=${outcome.diagnostics.connectionStatus.name} " +
                        "error=\"${outcome.reason}\""
                )
            }
            is RfcommQueryOutcome.Skipped -> {
                BlePipelineLogger.debug("rfcomm_query_skipped reason=\"${outcome.reason}\"")
            }
        }

        return outcome
    }

    private fun checkConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun getBluetoothAdapter(): BluetoothAdapter? {
        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return manager?.adapter
    }

    @SuppressLint("MissingPermission")
    private fun findBondedDevice(targetMac: String): BluetoothDevice? {
        val adapter = getBluetoothAdapter() ?: return null
        if (!adapter.isEnabled || !checkConnectPermission()) return null
        return try {
            adapter.bondedDevices
                ?.firstOrNull { it.address.equals(targetMac, ignoreCase = true) }
        } catch (_: SecurityException) {
            null
        }
    }

    private fun extractUuidStrings(parcelUuids: Array<out ParcelUuid>?): List<String> {
        if (parcelUuids == null) return emptyList()
        return parcelUuids.mapNotNull { it.uuid?.toString()?.lowercase() }
    }

    private fun extractDeviceExtra(intent: Intent): BluetoothDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    }

    private fun extractUuidArrayExtra(intent: Intent): Array<ParcelUuid>? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID, ParcelUuid::class.java)
        } else {
            @Suppress("DEPRECATION")
            val raw = intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID) ?: return null
            raw.mapNotNull { it as? ParcelUuid }.toTypedArray()
        }
    }

    private class AndroidRfcommSocketConnection(
        private val socket: BluetoothSocket
    ) : RfcommSocketConnection {
        @SuppressLint("MissingPermission")
        override fun connect() {
            socket.connect()
        }

        override fun write(bytes: ByteArray) {
            val out = socket.outputStream
            out.write(bytes)
            out.flush()
        }

        override fun read(buffer: ByteArray): Int = socket.inputStream.read(buffer)

        override fun close() {
            runCatching { socket.close() }
        }
    }

    companion object {
        @Volatile
        private var instance: ClassicRfcommBatteryClient? = null

        fun getInstance(context: Context): ClassicRfcommBatteryClient =
            instance ?: synchronized(this) {
                instance ?: ClassicRfcommBatteryClient(context.applicationContext).also { instance = it }
            }
    }
}
