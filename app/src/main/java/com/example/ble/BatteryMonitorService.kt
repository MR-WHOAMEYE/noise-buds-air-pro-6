package com.example.ble

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.BatteryRepository
import com.example.data.PersistedBudsState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Optional low-priority Foreground Service (connectedDevice) displaying a persistent monochrome
 * notification: "L: XX% | R: XX% | Case: XX%" with periodic passive BLE refresh bursts.
 */
class BatteryMonitorService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var repository: BatteryRepository
    private lateinit var scannerManager: NoiseBleScannerManager
    private var periodicScanJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        repository = BatteryRepository.getInstance(applicationContext)
        scannerManager = NoiseBleScannerManager.getInstance(applicationContext)
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SCAN_NOW -> {
                scannerManager.startScanBurst(
                    caller = ScanCaller.FOREGROUND_SERVICE,
                    replaceExisting = true
                )
                runCatching {
                    ClassicRfcommBatteryClient.getInstance(applicationContext)
                        .triggerQueryAsync(reason = "Notification scan action", isManual = false)
                }
                return START_STICKY
            }
        }

        if (!scannerManager.hasBleScanPermissions()) {
            Log.w(TAG, "Cannot start connectedDevice FGS without Bluetooth permissions")
            stopSelf()
            return START_NOT_STICKY
        }

        val initialNotification = buildNotification(PersistedBudsState())
        try {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, initialNotification, fgsType)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enter foreground state: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }

        observeTelemetry()
        startPeriodicPassiveBursts()
        return START_STICKY
    }

    private fun observeTelemetry() {
        serviceScope.launch {
            val notificationManager =
                getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            var lastWidgetFingerprint: String? = null
            repository.stateFlow.collectLatest { state ->
                notificationManager.notify(NOTIFICATION_ID, buildNotification(state))
                val fingerprint = buildString {
                    append(state.leftPercent).append('|').append(state.leftChargingState).append('|').append(state.leftPresence).append('|')
                    append(state.rightPercent).append('|').append(state.rightChargingState).append('|').append(state.rightPresence).append('|')
                    append(state.casePercent).append('|').append(state.caseChargingState).append('|').append(state.casePresence).append('|')
                    append(state.lastSyncedAt).append('|').append(state.lastRefreshStatus).append('|').append(state.swapLeftRight)
                }
                if (fingerprint != lastWidgetFingerprint) {
                    lastWidgetFingerprint = fingerprint
                    com.example.widget.WidgetUpdater.refreshAll(applicationContext)
                }
            }
        }
    }

    private fun startPeriodicPassiveBursts() {
        periodicScanJob?.cancel()
        periodicScanJob = serviceScope.launch {
            while (isActive) {
                if (scannerManager.hasBleScanPermissions() && scannerManager.isBluetoothEnabled()) {
                    scannerManager.startScanBurst(
                        durationSeconds = 8,
                        caller = ScanCaller.FOREGROUND_SERVICE,
                        replaceExisting = false
                    )
                }
                delay(PERIODIC_BURST_INTERVAL_MS)
            }
        }
    }

    private fun buildNotification(state: PersistedBudsState): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val scanIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, BatteryMonitorService::class.java).apply {
                action = ACTION_SCAN_NOW
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val summary = state.formatNotificationSummary()
        val subtitle = if (state.lastSyncedAt > 0L) {
            state.deviceName
        } else {
            "Listening for Noise 0x4351 battery packets"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_noise_buds)
            .setContentTitle(summary)
            .setContentText(subtitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.action_scan_now), scanIntent)
            .build()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
                setShowBadge(false)
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        periodicScanJob?.cancel()
        if (::scannerManager.isInitialized) {
            scannerManager.stopScan(callerFilter = ScanCaller.FOREGROUND_SERVICE)
        }
        runCatching {
            ClassicRfcommBatteryClient.getInstance(applicationContext).cancelActiveQuery()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "BatteryMonitorService"
        private const val CHANNEL_ID = "noise_buds_battery_monitor"
        private const val NOTIFICATION_ID = 4351
        private const val PERIODIC_BURST_INTERVAL_MS = 3 * 60 * 1000L

        const val ACTION_START = "com.example.action.START_MONITOR"
        const val ACTION_STOP = "com.example.action.STOP_MONITOR"
        const val ACTION_SCAN_NOW = "com.example.action.SCAN_NOW"

        fun start(context: Context) {
            val intent = Intent(context, BatteryMonitorService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, BatteryMonitorService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
