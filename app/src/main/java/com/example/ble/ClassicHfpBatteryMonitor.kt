package com.example.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothAssignedNumbers
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.example.data.BatteryRepository
import com.example.widget.WidgetUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Optional, strictly public-SDK Classic Bluetooth HFP monitor for Noise Air Buds Pro 6.
 *
 * Platform compatibility findings (compileSdk = 36 / targetSdk = 36):
 * - `BluetoothDevice.ACTION_BATTERY_LEVEL_CHANGED` and `EXTRA_BATTERY_LEVEL` are hidden `@SystemApi`
 *   constants not exposed in public Android SDK 36. Disabled cleanly without hidden-API workarounds.
 * - `BluetoothDevice.getBatteryLevel()` is not a public Android SDK API. Disabled without reflection.
 * - `BluetoothDevice.getMetadata(int)` (AOSP keys 10..15) is a `@SystemApi` requiring
 *   `BLUETOOTH_PRIVILEGED` (not granted by `BLUETOOTH_CONNECT`). Marked API_RESTRICTED cleanly.
 * - Public SDK capabilities actively used:
 *   1. `BluetoothAdapter.getBondedDevices()` to inspect bonded status of the configured headset MAC.
 *   2. `BluetoothProfile.HEADSET` (`BluetoothHeadset`) profile proxy to check live HFP connection state.
 *   3. `BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED`, `BluetoothDevice.ACTION_ACL_CONNECTED` /
 *      `ACTION_ACL_DISCONNECTED`, `BluetoothDevice.ACTION_BOND_STATE_CHANGED`, and
 *      `BluetoothAdapter.ACTION_STATE_CHANGED` for event-driven updates (zero battery-draining loops).
 *   4. Public `BluetoothHeadset.ACTION_VENDOR_SPECIFIC_HEADSET_EVENT` (`AT+IPHONEACCEV` / `AT+XEVENT`)
 *      for overall HFP battery level reports when broadcast by the headset.
 *
 * All errors are isolated so BLE 0x4351 monitoring always continues normally.
 */
class ClassicHfpBatteryMonitor private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val repository = BatteryRepository.getInstance(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pollMutex = Mutex()
    private val receiverRegistered = AtomicBoolean(false)
    private val monitoringActive = AtomicBoolean(false)

    @Volatile
    private var headsetProxy: BluetoothHeadset? = null

    @Volatile
    private var lastVendorOverallPercent: Int? = null

    @Volatile
    private var lastVendorOverallUpdatedAt: Long? = null

    private val _snapshot = MutableStateFlow(HfpTelemetrySnapshot())
    val snapshot: StateFlow<HfpTelemetrySnapshot> = _snapshot.asStateFlow()

    /**
     * Public-SDK adapter that never attempts hidden-API reflection or privileged system access.
     */
    private val publicSdkAdapter = object : HfpDeviceTelemetryAdapter {
        override val supportsOverallBatteryApi: Boolean = false
        override val supportsMetadataApi: Boolean = false
        override fun readOverallBatteryLevel(): Int? = null
        override fun readMetadata(key: Int): ByteArray? = null
    }

    private val profileListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            if (profile == BluetoothProfile.HEADSET) {
                headsetProxy = proxy as? BluetoothHeadset
                pollBondedTargetAsync()
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == BluetoothProfile.HEADSET) {
                headsetProxy = null
                pollBondedTargetAsync()
            }
        }
    }

    private val hfpReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action ?: return
            when (action) {
                BluetoothHeadset.ACTION_VENDOR_SPECIFIC_HEADSET_EVENT -> {
                    handleVendorHeadsetEvent(intent)
                }
                BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED,
                BluetoothDevice.ACTION_ACL_CONNECTED,
                BluetoothDevice.ACTION_ACL_DISCONNECTED,
                BluetoothDevice.ACTION_BOND_STATE_CHANGED,
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    if (action == BluetoothDevice.ACTION_ACL_DISCONNECTED) {
                        clearCachedVendorReadingIfMatching(intent)
                    } else if (action == BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED) {
                        val state = intent.getIntExtra(
                            BluetoothProfile.EXTRA_STATE,
                            BluetoothProfile.STATE_DISCONNECTED
                        )
                        if (state == BluetoothProfile.STATE_DISCONNECTED) {
                            clearCachedVendorReadingIfMatching(intent)
                        }
                    }
                    pollBondedTargetAsync()
                }
            }
        }
    }

    fun hasBluetoothConnectPermission(): Boolean {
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

    fun isBluetoothEnabled(): Boolean {
        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return try {
            manager?.adapter?.isEnabled == true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Begins event-driven HFP monitoring (registers public BroadcastReceiver once, opens
     * `BluetoothProfile.HEADSET` proxy, and performs one safe bonded-device poll on Dispatchers.IO).
     */
    fun startMonitoring() {
        monitoringActive.set(true)
        registerReceiverIfNeeded()
        bindHeadsetProfileProxyIfPossible()
        pollBondedTargetAsync()
    }

    /**
     * Unregisters receivers and releases the `BluetoothHeadset` profile proxy cleanly.
     */
    fun stopMonitoring() {
        monitoringActive.set(false)
        unregisterReceiverIfNeeded()
        closeHeadsetProfileProxy()
    }

    /**
     * Performs a safe, serialized, non-blocking poll of bonded devices and HFP connection status
     * on `Dispatchers.IO`. Never crashes on SecurityException, Bluetooth off, or disconnection.
     */
    fun pollBondedTargetAsync() {
        scope.launch {
            pollBondedTarget()
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun pollBondedTarget(): HfpTelemetrySnapshot = pollMutex.withLock {
        val now = System.currentTimeMillis()
        val persisted = runCatching { repository.getCurrentState() }.getOrNull()
        val configuredMac = persisted?.targetMacAddress?.trim()?.uppercase().orEmpty()
        val hasPermission = hasBluetoothConnectPermission()
        val btEnabled = isBluetoothEnabled()

        if (!hasPermission || !btEnabled || !NoiseBleDecoder.isValidMacAddress(configuredMac)) {
            val snap = HfpTelemetryParser.readFromAdapter(
                targetMacAddress = configuredMac,
                isBluetoothEnabled = btEnabled,
                hasConnectPermission = hasPermission,
                isTargetBonded = false,
                isTargetConnected = if (btEnabled) null else false,
                adapter = publicSdkAdapter,
                vendorAtEventAccess = if (hasPermission && btEnabled) {
                    HfpApiAccessStatus.UNAVAILABLE
                } else if (!hasPermission) {
                    HfpApiAccessStatus.PERMISSION_DENIED
                } else {
                    HfpApiAccessStatus.UNAVAILABLE
                },
                timestampMillis = now
            )
            _snapshot.value = snap
            return@withLock snap
        }

        val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter
        if (adapter == null) {
            val snap = HfpTelemetrySnapshot(
                status = HfpStatus.UNAVAILABLE,
                targetMacAddress = configuredMac,
                isBluetoothEnabled = false,
                hasConnectPermission = hasPermission,
                lastError = "BluetoothAdapter unavailable on this device",
                lastPolledAt = now
            )
            _snapshot.value = snap
            return@withLock snap
        }

        val bondedDevice: BluetoothDevice? = try {
            adapter.bondedDevices?.firstOrNull { device ->
                device.address?.equals(configuredMac, ignoreCase = true) == true
            }
        } catch (se: SecurityException) {
            val deniedSnap = HfpTelemetryParser.readFromAdapter(
                targetMacAddress = configuredMac,
                isBluetoothEnabled = btEnabled,
                hasConnectPermission = false,
                isTargetBonded = false,
                isTargetConnected = null,
                adapter = publicSdkAdapter,
                timestampMillis = now
            )
            _snapshot.value = deniedSnap
            return@withLock deniedSnap
        } catch (e: Throwable) {
            BlePipelineLogger.warn("hfp_bonded_lookup_failed error=\"${e.message}\"")
            null
        }

        val isBonded = bondedDevice != null
        val isConnected: Boolean? = if (bondedDevice == null) {
            false
        } else {
            resolveHeadsetConnectionState(adapter, bondedDevice)
        }

        if (isConnected == false) {
            lastVendorOverallPercent = null
            lastVendorOverallUpdatedAt = null
        }

        val vendorAccess = if (isBonded && isConnected == true && receiverRegistered.get()) {
            if (lastVendorOverallPercent != null) {
                HfpApiAccessStatus.AVAILABLE
            } else {
                HfpApiAccessStatus.UNAVAILABLE
            }
        } else {
            HfpApiAccessStatus.UNAVAILABLE
        }

        val snap = HfpTelemetryParser.readFromAdapter(
            targetMacAddress = configuredMac,
            isBluetoothEnabled = btEnabled,
            hasConnectPermission = hasPermission,
            isTargetBonded = isBonded,
            isTargetConnected = isConnected,
            adapter = publicSdkAdapter,
            primaryEarbud = null, // Never guess primary earbud ownership without hardware proof
            batteryBroadcastAccess = HfpApiAccessStatus.API_RESTRICTED,
            vendorAtEventAccess = vendorAccess,
            existingOverallPercent = if (isConnected == true) lastVendorOverallPercent else null,
            existingOverallUpdatedAt = if (isConnected == true) lastVendorOverallUpdatedAt else null,
            timestampMillis = now
        )
        _snapshot.value = snap

        if (snap.hasAnyBatteryReading && isBonded && isConnected == true) {
            runCatching {
                val merged = repository.mergeHfpTelemetry(snap, timestampMillis = now)
                if (merged) {
                    WidgetUpdater.refreshAll(appContext)
                }
            }.onFailure { err ->
                BlePipelineLogger.warn("hfp_merge_failed error=\"${err.message}\"")
            }
        }

        return@withLock snap
    }

    @SuppressLint("MissingPermission")
    private fun resolveHeadsetConnectionState(
        adapter: BluetoothAdapter,
        device: BluetoothDevice
    ): Boolean? {
        return try {
            val proxy = headsetProxy
            if (proxy != null) {
                proxy.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED
            } else {
                val profileState = adapter.getProfileConnectionState(BluetoothProfile.HEADSET)
                if (profileState == BluetoothProfile.STATE_DISCONNECTED) {
                    false
                } else {
                    // HEADSET profile is active on some device; wait for proxy to confirm exact device
                    null
                }
            }
        } catch (_: SecurityException) {
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun handleVendorHeadsetEvent(intent: Intent) {
        scope.launch {
            try {
                if (!hasBluetoothConnectPermission()) return@launch
                val device = extractBluetoothDevice(intent) ?: return@launch
                val deviceMac = device.address?.trim()?.uppercase().orEmpty()
                val configuredMac = repository.getCurrentState().targetMacAddress.trim().uppercase()
                if (!NoiseBleDecoder.isValidMacAddress(configuredMac) ||
                    !deviceMac.equals(configuredMac, ignoreCase = true)
                ) {
                    return@launch
                }

                val command = intent.getStringExtra(BluetoothHeadset.EXTRA_VENDOR_SPECIFIC_HEADSET_EVENT_CMD)
                @Suppress("DEPRECATION")
                val rawArgs = intent.extras?.get(BluetoothHeadset.EXTRA_VENDOR_SPECIFIC_HEADSET_EVENT_ARGS) as? Array<*>
                val safeArgs: Array<Any>? = rawArgs?.filterNotNull()?.toTypedArray()
                val percent = HfpTelemetryParser.parseVendorHeadsetBattery(command, safeArgs)
                    ?: return@launch

                val now = System.currentTimeMillis()
                lastVendorOverallPercent = percent
                lastVendorOverallUpdatedAt = now
                BlePipelineLogger.debug("hfp_vendor_battery mac=$deviceMac cmd=$command percent=$percent")
                pollBondedTarget()
            } catch (e: Throwable) {
                BlePipelineLogger.warn("hfp_vendor_event_ignored error=\"${e.message}\"")
            }
        }
    }

    private fun clearCachedVendorReadingIfMatching(intent: Intent) {
        val device = extractBluetoothDevice(intent) ?: return
        val deviceMac = device.address?.trim()?.uppercase().orEmpty()
        val currentMac = _snapshot.value.targetMacAddress
        if (currentMac.isNotBlank() && deviceMac.equals(currentMac, ignoreCase = true)) {
            lastVendorOverallPercent = null
            lastVendorOverallUpdatedAt = null
        }
    }

    private fun extractBluetoothDevice(intent: Intent): BluetoothDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    }

    private fun registerReceiverIfNeeded() {
        if (!receiverRegistered.compareAndSet(false, true)) return
        try {
            val filter = IntentFilter().apply {
                addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(BluetoothHeadset.ACTION_VENDOR_SPECIFIC_HEADSET_EVENT)
                addCategory(
                    "${BluetoothHeadset.VENDOR_SPECIFIC_HEADSET_EVENT_COMPANY_ID_CATEGORY}.${BluetoothAssignedNumbers.APPLE}"
                )
                addCategory(
                    "${BluetoothHeadset.VENDOR_SPECIFIC_HEADSET_EVENT_COMPANY_ID_CATEGORY}.${BluetoothAssignedNumbers.PLANTRONICS}"
                )
            }
            // System Bluetooth broadcasts require RECEIVER_EXPORTED on Android 13+
            ContextCompat.registerReceiver(
                appContext,
                hfpReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
        } catch (e: Throwable) {
            receiverRegistered.set(false)
            BlePipelineLogger.warn("hfp_receiver_register_failed error=\"${e.message}\"")
        }
    }

    private fun unregisterReceiverIfNeeded() {
        if (!receiverRegistered.compareAndSet(true, false)) return
        try {
            appContext.unregisterReceiver(hfpReceiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered
        } catch (e: Throwable) {
            BlePipelineLogger.warn("hfp_receiver_unregister_failed error=\"${e.message}\"")
        }
    }

    @SuppressLint("MissingPermission")
    private fun bindHeadsetProfileProxyIfPossible() {
        if (!hasBluetoothConnectPermission() || !isBluetoothEnabled()) return
        if (headsetProxy != null) return
        try {
            val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            manager?.adapter?.getProfileProxy(appContext, profileListener, BluetoothProfile.HEADSET)
        } catch (e: Throwable) {
            BlePipelineLogger.warn("hfp_proxy_bind_failed error=\"${e.message}\"")
        }
    }

    private fun closeHeadsetProfileProxy() {
        val proxy = headsetProxy ?: return
        headsetProxy = null
        try {
            val manager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            manager?.adapter?.closeProfileProxy(BluetoothProfile.HEADSET, proxy)
        } catch (e: Throwable) {
            BlePipelineLogger.warn("hfp_proxy_close_failed error=\"${e.message}\"")
        }
    }

    companion object {
        @Volatile
        private var instance: ClassicHfpBatteryMonitor? = null

        fun getInstance(context: Context): ClassicHfpBatteryMonitor =
            instance ?: synchronized(this) {
                instance ?: ClassicHfpBatteryMonitor(context.applicationContext).also { instance = it }
            }
    }
}
