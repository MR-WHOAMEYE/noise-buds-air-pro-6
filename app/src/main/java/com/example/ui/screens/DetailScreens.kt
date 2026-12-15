package com.example.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.BluetoothSearching
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.BatteryStd
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.ble.NoiseBleDecoder
import com.example.data.BatteryHistoryPoint
import com.example.data.ComponentPresence
import com.example.data.ReadingFreshness
import com.example.ui.NoiseBudsUiState
import com.example.ui.components.MonochromeBatteryIcon
import com.example.ui.components.MonochromeBatteryProgressBar
import com.example.ui.components.NoiseHaptics
import com.example.ui.components.ParallaxHardwareRender
import com.example.ui.components.formatComponentStatusLabel
import com.example.ui.components.formatComponentTimestamp
import com.example.ui.theme.MonoSmallStyle
import com.example.ui.theme.NoiseColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * SCREEN 06 — EARBUD DETAILS
 * Large isolated three-quarter earbud render on pure-black OLED stage with scroll parallax,
 * horizontal swipe Left/Right navigation, charging-state icon, progress bar, and last-seen metadata.
 */
@Composable
fun EarbudDetailScreen(
    initialSide: String,
    uiState: NoiseBudsUiState,
    onBack: () -> Unit
) {
    val scrollState = rememberScrollState()
    val view = LocalView.current
    val density = LocalDensity.current

    var selectedSide by rememberSaveable(initialSide) {
        mutableStateOf(EarbudSide.fromRouteArg(initialSide))
    }
    val currentSide by rememberUpdatedState(selectedSide)

    val swipeThresholdPx = with(density) { EarbudSwipeDetector.MIN_SWIPE_DISTANCE_DP.dp.toPx() }
    val swipeTracker = remember(swipeThresholdPx) { EarbudSwipeSessionTracker(swipeThresholdPx) }

    val switchToLeftLabel = stringResource(R.string.detail_switch_to_left_cd)
    val switchToRightLabel = stringResource(R.string.detail_switch_to_right_cd)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(NoiseColors.Surface)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .pointerInput(swipeTracker) {
                detectHorizontalDragGestures(
                    onDragStart = { swipeTracker.onGestureStart() },
                    onDragEnd = { swipeTracker.onGestureEnd() },
                    onDragCancel = { swipeTracker.onGestureCancel() },
                    onHorizontalDrag = { change, dragAmount ->
                        val dragY = change.positionChange().y
                        val nextSide = swipeTracker.onHorizontalDrag(
                            currentSide = currentSide,
                            dragAmountX = dragAmount,
                            dragAmountY = dragY
                        )
                        change.consume()
                        if (nextSide != null && nextSide != currentSide) {
                            NoiseHaptics.tap(view)
                            selectedSide = nextSide
                        }
                    }
                )
            }
            .semantics {
                val actionLabel = if (selectedSide == EarbudSide.LEFT) {
                    switchToRightLabel
                } else {
                    switchToLeftLabel
                }
                customActions = listOf(
                    CustomAccessibilityAction(actionLabel) {
                        selectedSide = selectedSide.opposite()
                        true
                    }
                )
            }
            .testTag("earbud_detail_root"),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 600.dp)
                .verticalScroll(scrollState)
                .padding(horizontal = 20.dp, vertical = 12.dp)
        ) {
            // Minimal top navigation bar: Back button on the left only
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Start,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = {
                        NoiseHaptics.tap(view)
                        onBack()
                    },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("earbud_detail_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.detail_back_cd),
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Synchronized horizontal slide transition for earbud visual and side-specific battery data
            AnimatedContent(
                targetState = selectedSide,
                modifier = Modifier
                    .fillMaxWidth()
                    .clipToBounds(),
                transitionSpec = {
                    val direction = if (targetState == EarbudSide.RIGHT) 1 else -1
                    (slideInHorizontally(
                        animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing)
                    ) { fullWidth -> fullWidth * direction } + fadeIn(
                        animationSpec = tween(durationMillis = 220)
                    )) togetherWith (slideOutHorizontally(
                        animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing)
                    ) { fullWidth -> -fullWidth * direction } + fadeOut(
                        animationSpec = tween(durationMillis = 180)
                    )) using SizeTransform(clip = false)
                },
                label = "earbud_swipe_transition"
            ) { showingSide ->
                val isLeft = showingSide == EarbudSide.LEFT
                val display = resolveEarbudTelemetry(showingSide, uiState)

                Column(modifier = Modifier.fillMaxWidth()) {
                    ParallaxHardwareRender(
                        drawableRes = if (isLeft) R.drawable.img_earbud_left else R.drawable.img_earbud_right,
                        contentDescription = if (isLeft) {
                            "Left Noise Air Buds Pro 6 earbud"
                        } else {
                            "Right Noise Air Buds Pro 6 earbud"
                        },
                        scrollOffsetPx = { scrollState.value.toFloat() },
                        imageHeight = 260.dp,
                        parallaxFactor = 0.38f,
                        maxTiltDegrees = 16f,
                        showStudioSpotlight = true
                    )

                    Spacer(modifier = Modifier.height(20.dp))

                    Text(
                        text = if (isLeft) {
                            stringResource(R.string.detail_left_earbud)
                        } else {
                            stringResource(R.string.detail_right_earbud)
                        },
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.testTag("earbud_detail_title")
                    )

                    Spacer(modifier = Modifier.height(14.dp))

                    // Primary telemetry readout card
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                    ) {
                        Column(modifier = Modifier.padding(18.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = display.percentage?.let { "$it%" } ?: "--%",
                                    style = MaterialTheme.typography.displayLarge.copy(fontSize = 48.sp, lineHeight = 52.sp),
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.testTag("earbud_detail_percentage")
                                )
                                MonochromeBatteryIcon(
                                    percentage = display.percentage,
                                    chargingState = display.chargingState
                                )
                            }

                            Spacer(modifier = Modifier.height(10.dp))

                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (display.chargingState == NoiseBleDecoder.ChargingState.CHARGING) {
                                    Icon(
                                        imageVector = Icons.Rounded.Bolt,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                }
                                Text(
                                    text = formatComponentStatusLabel(
                                        percentage = display.percentage,
                                        chargingState = display.chargingState,
                                        freshness = display.freshness,
                                        chargingText = stringResource(R.string.charge_state_charging),
                                        notChargingText = stringResource(R.string.charge_state_not_charging),
                                        chargingUnknownText = stringResource(R.string.charge_state_charging_unknown),
                                        unavailableText = stringResource(R.string.charge_state_unknown),
                                        presence = display.presence
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            Spacer(modifier = Modifier.height(14.dp))

                            MonochromeBatteryProgressBar(percentage = display.percentage, height = 8.dp)

                            Spacer(modifier = Modifier.height(12.dp))

                            Text(
                                text = formatComponentTimestamp(
                                    percentageUpdatedAt = display.updatedAtMillis,
                                    chargingUpdatedAt = display.chargingUpdatedAtMillis,
                                    nowMillis = uiState.nowMillis,
                                    percentageFreshness = display.freshness,
                                    chargingFreshness = display.chargingFreshness,
                                    chargingState = display.chargingState,
                                    presence = display.presence
                                ),
                                style = MonoSmallStyle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    // Telemetry specifications panel
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            TelemetryMetaRow(label = "TLV Channel", value = display.tlvChannelLabel)
                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 10.dp),
                                color = NoiseColors.OutlineVariant
                            )
                            TelemetryMetaRow(
                                label = "Telemetry Source",
                                value = display.percentageSource.displayLabel
                            )
                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 10.dp),
                                color = NoiseColors.OutlineVariant
                            )
                            TelemetryMetaRow(
                                label = "Presence",
                                value = display.presence.displayLabel
                            )
                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 10.dp),
                                color = NoiseColors.OutlineVariant
                            )
                            TelemetryMetaRow(
                                label = "Device Address",
                                value = display.deviceAddressLabel
                            )
                            HorizontalDivider(
                                modifier = Modifier.padding(vertical = 10.dp),
                                color = NoiseColors.OutlineVariant
                            )
                            TelemetryMetaRow(
                                label = "Last Signal (RSSI)",
                                value = display.rssiLabel
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

/**
 * SCREEN 07 — CHARGING CASE DETAILS
 * Displays both closed and open charging case perspectives with parallax depth, large percentage,
 * last detected timestamp, and local monochrome battery history chart.
 */
@Composable
fun ChargingCaseDetailScreen(
    uiState: NoiseBudsUiState,
    onBack: () -> Unit
) {
    val scrollState = rememberScrollState()
    val view = LocalView.current
    val persisted = uiState.persisted

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(NoiseColors.Surface)
            .windowInsetsPadding(WindowInsets.safeDrawing),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 600.dp)
                .verticalScroll(scrollState)
                .padding(horizontal = 20.dp, vertical = 12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = {
                        NoiseHaptics.tap(view)
                        onBack()
                    },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("case_detail_back_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                        contentDescription = stringResource(R.string.detail_back_cd),
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.detail_charging_case),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Dual hardware perspectives: Closed Case (Noise emblem) + Open Case with subtle parallax
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                CasePerspectiveCard(
                    label = stringResource(R.string.detail_case_closed_label),
                    drawableRes = R.drawable.img_case_closed,
                    contentDescription = "Closed Noise Air Buds Pro 6 charging case",
                    scrollOffsetPx = { scrollState.value.toFloat() },
                    parallaxFactor = 0.24f,
                    modifier = Modifier.weight(1f)
                )
                CasePerspectiveCard(
                    label = stringResource(R.string.detail_case_open_label),
                    drawableRes = R.drawable.img_case_open,
                    contentDescription = "Open Noise Air Buds Pro 6 charging case",
                    scrollOffsetPx = { scrollState.value.toFloat() },
                    parallaxFactor = 0.34f,
                    modifier = Modifier.weight(1f)
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Primary percentage & last detected status card
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = persisted.casePercent?.let { "$it%" } ?: "--%",
                                style = MaterialTheme.typography.displayLarge.copy(fontSize = 48.sp, lineHeight = 52.sp),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = formatComponentStatusLabel(
                                    percentage = persisted.casePercent,
                                    chargingState = persisted.caseChargingState,
                                    freshness = uiState.caseFreshness,
                                    chargingText = stringResource(R.string.charge_state_charging),
                                    notChargingText = stringResource(R.string.charge_state_not_charging),
                                    chargingUnknownText = stringResource(R.string.charge_state_charging_unknown),
                                    unavailableText = stringResource(R.string.charge_state_unknown),
                                    presence = persisted.casePresence
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        MonochromeBatteryIcon(
                            percentage = persisted.casePercent,
                            chargingState = persisted.caseChargingState
                        )
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    MonochromeBatteryProgressBar(percentage = persisted.casePercent, height = 8.dp)

                    Spacer(modifier = Modifier.height(12.dp))

                    Text(
                        text = formatComponentTimestamp(
                            percentageUpdatedAt = persisted.caseUpdatedAt,
                            chargingUpdatedAt = persisted.caseChargingUpdatedAt,
                            nowMillis = uiState.nowMillis,
                            percentageFreshness = uiState.caseFreshness,
                            chargingFreshness = uiState.caseChargingFreshness,
                            chargingState = persisted.caseChargingState,
                            presence = persisted.casePresence
                        ),
                        style = MonoSmallStyle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Monochrome Battery History visualization card
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.detail_battery_history),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "${persisted.caseHistory.size} samples",
                            style = MonoSmallStyle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    if (persisted.caseHistory.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(132.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(NoiseColors.SurfaceContainerLow)
                                .border(1.dp, NoiseColors.OutlineVariant, RoundedCornerShape(12.dp))
                                .padding(16.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.detail_history_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    } else {
                        MonochromeHistoryChart(
                            points = persisted.caseHistory,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(148.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

/**
 * DEVICE TAB HUB — Central device hardware overview linking to Earbud Details, Case Details,
 * Raw BLE Inspector, and Device Discovery.
 */
@Composable
fun DeviceHubScreen(
    uiState: NoiseBudsUiState,
    contentPadding: PaddingValues,
    onOpenLeftBudDetail: () -> Unit,
    onOpenRightBudDetail: () -> Unit,
    onOpenCaseDetail: () -> Unit,
    onOpenInspector: () -> Unit,
    onOpenDiscovery: () -> Unit
) {
    val scrollState = rememberScrollState()
    val persisted = uiState.persisted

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
            Text(
                text = "Device",
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(4.dp))
            val deviceIdentityLine = listOf(
                persisted.deviceName.takeIf { it.isNotBlank() },
                persisted.targetMacAddress.takeIf { it.isNotBlank() }
            ).joinToString(" · ").ifBlank { stringResource(R.string.dashboard_no_device_selected) }
            Text(
                text = deviceIdentityLine,
                style = MonoSmallStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(14.dp))

            ParallaxHardwareRender(
                drawableRes = R.drawable.img_earbuds_pair,
                contentDescription = "Noise Air Buds Pro 6 pair",
                scrollOffsetPx = { scrollState.value.toFloat() },
                imageHeight = 180.dp,
                parallaxFactor = 0.30f,
                maxTiltDegrees = 12f
            )

            Spacer(modifier = Modifier.height(16.dp))

            val chargingLabel = stringResource(R.string.charge_state_charging)
            val notChargingLabel = stringResource(R.string.charge_state_not_charging)
            val chargingUnknownLabel = stringResource(R.string.charge_state_charging_unknown)
            val unavailableLabel = stringResource(R.string.charge_state_unknown)

            DeviceActionCard(
                icon = Icons.Rounded.Headphones,
                title = "Left Earbud",
                subtitle = formatHubSubtitle(
                    percentage = persisted.leftPercent,
                    chargingState = persisted.leftChargingState,
                    presence = persisted.leftPresence,
                    freshness = uiState.leftFreshness,
                    chargingLabel = chargingLabel,
                    notChargingLabel = notChargingLabel,
                    chargingUnknownLabel = chargingUnknownLabel,
                    unavailableLabel = unavailableLabel
                ),
                onClick = onOpenLeftBudDetail,
                testTag = "device_tab_left_bud"
            )
            Spacer(modifier = Modifier.height(10.dp))

            DeviceActionCard(
                icon = Icons.Rounded.Headphones,
                title = "Right Earbud",
                subtitle = formatHubSubtitle(
                    percentage = persisted.rightPercent,
                    chargingState = persisted.rightChargingState,
                    presence = persisted.rightPresence,
                    freshness = uiState.rightFreshness,
                    chargingLabel = chargingLabel,
                    notChargingLabel = notChargingLabel,
                    chargingUnknownLabel = chargingUnknownLabel,
                    unavailableLabel = unavailableLabel
                ),
                onClick = onOpenRightBudDetail,
                testTag = "device_tab_right_bud"
            )
            Spacer(modifier = Modifier.height(10.dp))

            DeviceActionCard(
                icon = Icons.Rounded.BatteryStd,
                title = "Charging Case",
                subtitle = formatHubSubtitle(
                    percentage = persisted.casePercent,
                    chargingState = persisted.caseChargingState,
                    presence = persisted.casePresence,
                    freshness = uiState.caseFreshness,
                    chargingLabel = chargingLabel,
                    notChargingLabel = notChargingLabel,
                    chargingUnknownLabel = chargingUnknownLabel,
                    unavailableLabel = unavailableLabel
                ),
                onClick = onOpenCaseDetail,
                testTag = "device_tab_case"
            )
            Spacer(modifier = Modifier.height(10.dp))

            DeviceActionCard(
                icon = Icons.Rounded.Code,
                title = "Raw BLE Inspector",
                subtitle = "Service UUID 0x4351 TLV & raw hex frames",
                onClick = onOpenInspector,
                testTag = "device_tab_inspector"
            )
            Spacer(modifier = Modifier.height(10.dp))

            DeviceActionCard(
                icon = Icons.AutoMirrored.Rounded.BluetoothSearching,
                title = "Find Device",
                subtitle = "Run radar scan to re-discover earbuds",
                onClick = onOpenDiscovery,
                testTag = "device_tab_discovery"
            )

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun CasePerspectiveCard(
    label: String,
    drawableRes: Int,
    contentDescription: String,
    scrollOffsetPx: () -> Float,
    parallaxFactor: Float,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = NoiseColors.SurfaceContainerLow,
        border = BorderStroke(1.dp, NoiseColors.Outline)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            ParallaxHardwareRender(
                drawableRes = drawableRes,
                contentDescription = contentDescription,
                scrollOffsetPx = scrollOffsetPx,
                imageHeight = 122.dp,
                parallaxFactor = parallaxFactor,
                maxTiltDegrees = 10f,
                showStudioSpotlight = true
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun MonochromeHistoryChart(
    points: List<BatteryHistoryPoint>,
    modifier: Modifier = Modifier
) {
    val lineColor = MaterialTheme.colorScheme.onSurface
    val gridColor = NoiseColors.OutlineVariant
    val timeFormatter = SimpleDateFormat("HH:mm", Locale.getDefault())

    Column(modifier = modifier) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            val padH = 12.dp.toPx()
            val padV = 12.dp.toPx()
            val chartW = (size.width - padH * 2).coerceAtLeast(1f)
            val chartH = (size.height - padV * 2).coerceAtLeast(1f)

            // Horizontal reference lines (0%, 50%, 100%)
            listOf(0f, 0.5f, 1f).forEach { level ->
                val y = padV + chartH * (1f - level)
                drawLine(
                    color = gridColor,
                    start = Offset(padH, y),
                    end = Offset(padH + chartW, y),
                    strokeWidth = 1.dp.toPx()
                )
            }

            if (points.size == 1) {
                val y = padV + chartH * (1f - points.first().percentage / 100f)
                val x = padH + chartW / 2f
                drawCircle(color = lineColor, radius = 4.dp.toPx(), center = Offset(x, y))
            } else {
                val coords = points.mapIndexed { idx, pt ->
                    val x = padH + chartW * (idx.toFloat() / (points.size - 1).coerceAtLeast(1))
                    val y = padV + chartH * (1f - pt.percentage.coerceIn(0, 100) / 100f)
                    Offset(x, y)
                }

                val areaPath = Path().apply {
                    moveTo(coords.first().x, padV + chartH)
                    coords.forEach { lineTo(it.x, it.y) }
                    lineTo(coords.last().x, padV + chartH)
                    close()
                }
                drawPath(
                    path = areaPath,
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            lineColor.copy(alpha = 0.20f),
                            Color.Transparent
                        ),
                        startY = padV,
                        endY = padV + chartH
                    )
                )

                val linePath = Path().apply {
                    moveTo(coords.first().x, coords.first().y)
                    coords.drop(1).forEach { lineTo(it.x, it.y) }
                }
                drawPath(
                    path = linePath,
                    color = lineColor,
                    style = Stroke(
                        width = 2.dp.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round
                    )
                )

                coords.forEach { pt ->
                    drawCircle(color = NoiseColors.SurfaceContainer, radius = 4.dp.toPx(), center = pt)
                    drawCircle(color = lineColor, radius = 2.5.dp.toPx(), center = pt)
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = timeFormatter.format(Date(points.first().timestampMillis)),
                style = MonoSmallStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = timeFormatter.format(Date(points.last().timestampMillis)),
                style = MonoSmallStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun DeviceActionCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    testTag: String
) {
    val view = LocalView.current

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable {
                NoiseHaptics.tap(view)
                onClick()
            }
            .testTag(testTag),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(NoiseColors.SurfaceContainerHigh),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = "Open $title",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun TelemetryMetaRow(
    label: String,
    value: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MonoSmallStyle,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

private fun formatHubSubtitle(
    percentage: Int?,
    chargingState: NoiseBleDecoder.ChargingState,
    presence: ComponentPresence,
    freshness: ReadingFreshness,
    chargingLabel: String,
    notChargingLabel: String,
    chargingUnknownLabel: String,
    unavailableLabel: String
): String {
    if (presence == ComponentPresence.ABSENT) return unavailableLabel
    val stateLabel = formatComponentStatusLabel(
        percentage = percentage,
        chargingState = chargingState,
        freshness = freshness,
        chargingText = chargingLabel,
        notChargingText = notChargingLabel,
        chargingUnknownText = chargingUnknownLabel,
        unavailableText = unavailableLabel,
        presence = presence
    )
    return when {
        percentage != null -> "$percentage% · $stateLabel"
        chargingState == NoiseBleDecoder.ChargingState.CHARGING -> "--% · $stateLabel"
        else -> unavailableLabel
    }
}
