package com.example.ble

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.example.data.BatteryRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Lightweight BroadcastReceiver listening for earbud ACL connection events and Bluetooth adapter
 * power-on transitions to trigger a 15-second passive BLE scan burst when Auto-Scan is enabled.
 */
class BluetoothConnectionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != BluetoothDevice.ACTION_ACL_CONNECTED &&
            action != BluetoothAdapter.ACTION_STATE_CHANGED
        ) {
            return
        }

        if (action == BluetoothAdapter.ACTION_STATE_CHANGED) {
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
                NoiseBleScannerManager.getInstance(context.applicationContext)
                    .onBluetoothStateChanged(enabled = false)
                return
            }
            if (state != BluetoothAdapter.STATE_ON) return
            NoiseBleScannerManager.getInstance(context.applicationContext)
                .onBluetoothStateChanged(enabled = true)
        }

        val pendingResult = goAsync()
        val appContext = context.applicationContext

        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val repo = BatteryRepository.getInstance(appContext)
                val prefs = repo.getCurrentState()
                if (!prefs.autoScanEnabled) return@launch
                if (action == BluetoothAdapter.ACTION_STATE_CHANGED &&
                    (!prefs.onboardingCompleted || !prefs.hasConfiguredDevice)
                ) {
                    // Never race with Find Your Device discovery while onboarding is incomplete
                    return@launch
                }

                val scanner = NoiseBleScannerManager.getInstance(appContext)
                if (!scanner.hasBleScanPermissions() || !scanner.isBluetoothEnabled()) return@launch

                if (action == BluetoothDevice.ACTION_ACL_CONNECTED) {
                    val device: BluetoothDevice? =
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(
                                BluetoothDevice.EXTRA_DEVICE,
                                BluetoothDevice::class.java
                            )
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                        }

                    val connectedMac = device?.address?.uppercase().orEmpty()
                    val targetMac = prefs.targetMacAddress.trim().uppercase()
                    val deviceName = try {
                        device?.name.orEmpty()
                    } catch (_: SecurityException) {
                        ""
                    }

                    val isTargetDevice = if (targetMac.isNotBlank()) {
                        connectedMac.equals(targetMac, ignoreCase = true) ||
                            deviceName.contains("Noise", ignoreCase = true)
                    } else {
                        prefs.onboardingCompleted && deviceName.contains("Noise", ignoreCase = true)
                    }

                    if (!isTargetDevice) return@launch
                }

                runCatching {
                    val triggerReason = if (action == BluetoothDevice.ACTION_ACL_CONNECTED) {
                        "ACL connected"
                    } else {
                        "Bluetooth adapter enabled"
                    }
                    ClassicRfcommBatteryClient.getInstance(appContext)
                        .triggerQueryAsync(reason = triggerReason, isManual = false)
                }

                BlePipelineLogger.debug("Auto-triggering ${prefs.scanDurationSeconds}s passive BLE scan burst ($action)")
                scanner.startScanBurst(
                    durationSeconds = prefs.scanDurationSeconds,
                    caller = ScanCaller.AUTO_RECEIVER,
                    replaceExisting = false
                )
            } catch (e: Exception) {
                Log.w(TAG, "Auto-scan trigger skipped: ${e.message}")
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "BluetoothConnReceiver"
    }
}
