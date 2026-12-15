package com.example.ui.screens

import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BluetoothDisabled
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.ble.BleScanState
import com.example.data.ReadingFreshness
import com.example.data.RefreshOutcomeStatus
import com.example.ui.DashboardTelemetryStatus
import com.example.ui.NoiseBudsUiState
import com.example.ui.components.MonochromeBatteryCard
import com.example.ui.components.NoiseHaptics
import com.example.ui.components.NoisePrimaryButton
import com.example.ui.components.ParallaxHardwareRender
import com.example.ui.components.StatusPillBadge
import com.example.ui.components.formatCompactSyncTime
import com.example.ui.components.formatComponentStatusLabel
import com.example.ui.components.formatComponentTimestamp
import com.example.ui.theme.MonoSmallStyle
import com.example.ui.theme.NoiseColors

/**
 * SCREEN 05 — MAIN BATTERY DASHBOARD
 * Flagship pure-black OLED screen featuring parallax open-case render, Left/Right/Case battery cards,
 * prominent SCAN NOW control, and live sync metadata.
 */
@Composable
fun DashboardScreen(
    uiState: NoiseBudsUiState,
    contentPadding: PaddingValues,
    onDashboardStarted: () -> Unit = {},
    onDashboardStopped: () -> Unit = {},
    onScanNowClick: () -> Unit,
    onRequestPermissionsClick: () -> Unit,
    onOpenLeftBudDetail: () -> Unit,
    onOpenRightBudDetail: () -> Unit,
    onOpenCaseDetail: () -> Unit
) {
    val scrollState = rememberScrollState()
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val persisted = uiState.persisted

    DisposableEffect(lifecycleOwner) {
        onDashboardStarted()
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> onDashboardStarted()
                Lifecycle.Event.ON_STOP -> onDashboardStopped()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            onDashboardStopped()
        }
    }

    LaunchedEffect(
        uiState.hasBlePermissions,
        uiState.isBluetoothEnabled,
        persisted.onboardingCompleted,
        persisted.targetMacAddress,
        uiState.isDiscoverySkipped
    ) {
        onDashboardStarted()
    }

    val statusLabel = when (uiState.dashboardStatus) {
        DashboardTelemetryStatus.PERMISSION_NEEDED -> stringResource(R.string.status_permission_needed)
        DashboardTelemetryStatus.BLUETOOTH_OFF -> stringResource(R.string.status_bluetooth_off)
        DashboardTelemetryStatus.SEARCHING -> stringResource(R.string.status_scanning)
        DashboardTelemetryStatus.LIVE -> stringResource(R.string.status_live)
        DashboardTelemetryStatus.STALE -> stringResource(R.string.status_stale)
        DashboardTelemetryStatus.UNAVAILABLE -> stringResource(R.string.status_unavailable)
    }

    val deviceSubtitle = if (uiState.hasConfiguredDevice || persisted.hasAnyBatteryData) {
        persisted.deviceName.ifBlank { stringResource(R.string.dashboard_no_device_selected) }
    } else {
        stringResource(R.string.dashboard_no_device_selected)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(NoiseColors.Surface)
            .padding(contentPadding)
            .windowInsetsPadding(
                WindowInsets.safeDrawing.only(
                    WindowInsetsSides.Top + WindowInsetsSides.Horizontal
                )
            ),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 600.dp)
                .verticalScroll(scrollState)
                .padding(horizontal = 20.dp, vertical = 16.dp)
        ) {
            // Header: NOISE BUDS + live connection indicator pill
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("dashboard_header"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 12.dp)
                ) {
                    Text(
                        text = stringResource(R.string.app_wordmark),
                        style = MaterialTheme.typography.titleMedium.copy(
                            letterSpacing = 3.2.sp,
                            fontWeight = FontWeight.SemiBold
                        ),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = deviceSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                StatusPillBadge(
                    label = statusLabel,
                    isActive = uiState.overallFreshness == ReadingFreshness.LIVE,
                    isPulsing = uiState.isScanning
                )
            }

            // Unobtrusive action banner if BT permissions are missing or Bluetooth is turned off
            AnimatedVisibility(
                visible = !uiState.hasBlePermissions || !uiState.isBluetoothEnabled,
                enter = fadeIn() + slideInVertically()
            ) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 14.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable {
                            NoiseHaptics.tap(view)
                            if (!uiState.hasBlePermissions) {
                                onRequestPermissionsClick()
                            } else {
                                try {
                                    context.startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                                } catch (_: SecurityException) {
                                    runCatching {
                                        context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                                    }
                                } catch (_: Exception) {
                                    runCatching {
                                        context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                                    }
                                }
                            }
                        }
                        .testTag("dashboard_bluetooth_banner"),
                    shape = RoundedCornerShape(12.dp),
                    color = NoiseColors.SurfaceContainer,
                    border = BorderStroke(1.dp, NoiseColors.Outline)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.BluetoothDisabled,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = if (!uiState.hasBlePermissions) {
                                "Tap to grant Bluetooth scan permission for live 0x4351 telemetry."
                            } else {
                                "Bluetooth is off. Tap to enable and scan your Noise Air Buds Pro 6."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            // Miniature open charging case render with scroll-driven graphicsLayer 3D parallax
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                ParallaxHardwareRender(
                    drawableRes = R.drawable.img_case_open,
                    contentDescription = "Noise Air Buds Pro 6 open charging case",
                    scrollOffsetPx = { scrollState.value.toFloat() },
                    imageHeight = 152.dp,
                    parallaxFactor = 0.34f,
                    maxTiltDegrees = 14f,
                    showStudioSpotlight = true
                )
            }

            if (persisted.swapLeftRight) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SwapHoriz,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = "L/R Calibration Swapped",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            val chargingLabel = stringResource(R.string.charge_state_charging)
            val notChargingLabel = stringResource(R.string.charge_state_not_charging)
            val chargingUnknownLabel = stringResource(R.string.charge_state_charging_unknown)
            val unavailableLabel = stringResource(R.string.charge_state_unknown)

            // Card 1: LEFT BUD
            MonochromeBatteryCard(
                title = stringResource(R.string.card_left_bud),
                percentage = persisted.leftPercent,
                chargingState = persisted.leftChargingState,
                statusText = formatComponentStatusLabel(
                    percentage = persisted.leftPercent,
                    chargingState = persisted.leftChargingState,
                    freshness = uiState.leftFreshness,
                    chargingText = chargingLabel,
                    notChargingText = notChargingLabel,
                    chargingUnknownText = chargingUnknownLabel,
                    unavailableText = unavailableLabel,
                    presence = persisted.leftPresence
                ),
                lastUpdatedText = formatComponentTimestamp(
                    percentageUpdatedAt = persisted.leftUpdatedAt,
                    chargingUpdatedAt = persisted.leftChargingUpdatedAt,
                    nowMillis = uiState.nowMillis,
                    percentageFreshness = uiState.leftFreshness,
                    chargingFreshness = uiState.leftChargingFreshness,
                    chargingState = persisted.leftChargingState,
                    presence = persisted.leftPresence
                ),
                testTagName = "left_bud_card",
                onClick = onOpenLeftBudDetail
            )

            Spacer(modifier = Modifier.height(12.dp))

            // Card 2: RIGHT BUD
            MonochromeBatteryCard(
                title = stringResource(R.string.card_right_bud),
                percentage = persisted.rightPercent,
                chargingState = persisted.rightChargingState,
                statusText = formatComponentStatusLabel(
                    percentage = persisted.rightPercent,
                    chargingState = persisted.rightChargingState,
                    freshness = uiState.rightFreshness,
                    chargingText = chargingLabel,
                    notChargingText = notChargingLabel,
                    chargingUnknownText = chargingUnknownLabel,
                    unavailableText = unavailableLabel,
                    presence = persisted.rightPresence
                ),
                lastUpdatedText = formatComponentTimestamp(
                    percentageUpdatedAt = persisted.rightUpdatedAt,
                    chargingUpdatedAt = persisted.rightChargingUpdatedAt,
                    nowMillis = uiState.nowMillis,
                    percentageFreshness = uiState.rightFreshness,
                    chargingFreshness = uiState.rightChargingFreshness,
                    chargingState = persisted.rightChargingState,
                    presence = persisted.rightPresence
                ),
                testTagName = "right_bud_card",
                onClick = onOpenRightBudDetail
            )

            Spacer(modifier = Modifier.height(12.dp))

            // Card 3: CHARGING CASE
            MonochromeBatteryCard(
                title = stringResource(R.string.card_charging_case),
                percentage = persisted.casePercent,
                chargingState = persisted.caseChargingState,
                statusText = formatComponentStatusLabel(
                    percentage = persisted.casePercent,
                    chargingState = persisted.caseChargingState,
                    freshness = uiState.caseFreshness,
                    chargingText = chargingLabel,
                    notChargingText = notChargingLabel,
                    chargingUnknownText = chargingUnknownLabel,
                    unavailableText = unavailableLabel,
                    presence = persisted.casePresence
                ),
                lastUpdatedText = formatComponentTimestamp(
                    percentageUpdatedAt = persisted.caseUpdatedAt,
                    chargingUpdatedAt = persisted.caseChargingUpdatedAt,
                    nowMillis = uiState.nowMillis,
                    percentageFreshness = uiState.caseFreshness,
                    chargingFreshness = uiState.caseChargingFreshness,
                    chargingState = persisted.caseChargingState,
                    presence = persisted.casePresence
                ),
                testTagName = "charging_case_card",
                onClick = onOpenCaseDetail
            )

            Spacer(modifier = Modifier.height(20.dp))

            // Prominent dark-gray SCAN NOW button
            val scanButtonLabel = when (val state = uiState.scanState) {
                is BleScanState.Starting -> if (state.isRecovering) "RECOVERING SCANNER…" else "STARTING SCANNER…"
                is BleScanState.Stopping -> "STOPPING SCANNER…"
                is BleScanState.Scanning -> "SCANNING (${state.remainingSeconds}S)…"
                else -> stringResource(R.string.action_scan_now)
            }

            NoisePrimaryButton(
                text = scanButtonLabel,
                onClick = onScanNowClick,
                enabled = !uiState.isScannerBusy,
                isLoading = uiState.isScanning || uiState.isScannerBusy,
                testTagName = "scan_now_button"
            )

            Spacer(modifier = Modifier.height(12.dp))

            // Subtle sync footer metadata
            val footerMacText = if (uiState.hasConfiguredDevice || persisted.detectedMacAddress.isNotBlank()) {
                persisted.detectedMacAddress
                    .ifBlank { persisted.targetMacAddress }
                    .ifBlank { stringResource(R.string.dashboard_no_device_selected) }
            } else {
                stringResource(R.string.dashboard_no_device_selected)
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = footerMacText,
                    style = MonoSmallStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = when (uiState.overallFreshness) {
                        ReadingFreshness.LIVE -> "Live · ${formatCompactSyncTime(persisted.lastSyncedAt, uiState.nowMillis)}"
                        ReadingFreshness.STALE -> "Stale · ${formatCompactSyncTime(persisted.lastSyncedAt, uiState.nowMillis)}"
                        ReadingFreshness.UNAVAILABLE -> stringResource(R.string.last_sync_never)
                    },
                    style = MonoSmallStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            val scanFeedbackText = when (val state = uiState.scanState) {
                is BleScanState.Completed -> state.message
                is BleScanState.NoValidPacket -> "${state.message} · ${state.rejectionReason}"
                is BleScanState.Error -> state.message
                else -> if (persisted.lastRefreshStatus == RefreshOutcomeStatus.NO_FRESH_DATA &&
                    persisted.lastRefreshMessage.isNotBlank()
                ) {
                    persisted.lastRefreshMessage
                } else {
                    null
                }
            }

            val isScanFailureFeedback = uiState.scanState is BleScanState.NoValidPacket ||
                uiState.scanState is BleScanState.Error ||
                (uiState.scanState !is BleScanState.Scanning &&
                    uiState.scanState !is BleScanState.Completed &&
                    persisted.lastRefreshStatus == RefreshOutcomeStatus.NO_FRESH_DATA)

            if (!scanFeedbackText.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                if (isScanFailureFeedback) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("scan_error_banner"),
                        shape = RoundedCornerShape(10.dp),
                        color = NoiseColors.SurfaceContainer,
                        border = BorderStroke(1.dp, NoiseColors.Outline)
                    ) {
                        Text(
                            text = scanFeedbackText,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .padding(horizontal = 12.dp, vertical = 10.dp)
                                .testTag("scan_feedback_text")
                        )
                    }
                } else {
                    Text(
                        text = scanFeedbackText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .padding(horizontal = 4.dp)
                            .testTag("scan_feedback_text")
                    )
                }
            }

            if (persisted.hasMacMismatch) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Detected ${persisted.detectedMacAddress} via device name (configured: ${persisted.targetMacAddress}). Update in Settings or BLE Inspector.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .padding(horizontal = 4.dp)
                        .testTag("dashboard_mac_mismatch_note")
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}
