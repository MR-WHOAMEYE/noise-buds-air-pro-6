package com.example.ui.screens

import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.BluetoothDisabled
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.ui.DiscoveryUiState
import com.example.ui.NoiseBudsUiState
import com.example.ui.components.NoiseHaptics
import com.example.ui.components.NoisePrimaryButton
import com.example.ui.components.ParallaxHardwareRender
import com.example.ui.components.StatusPillBadge
import com.example.ui.components.formatCompactSyncTime
import com.example.ui.theme.MonoSmallStyle
import com.example.ui.theme.NoiseColors
import kotlinx.coroutines.delay

/**
 * SCREEN 01 — SPLASH SCREEN
 * Pure-black OLED background, studio-lit open Noise Air Buds Pro 6 charging case with soft
 * reflection on charcoal surface, NOISE BUDS wordmark, and minimal loading bar.
 */
@Composable
fun SplashScreen(
    onFinished: () -> Unit
) {
    var revealed by remember { mutableStateOf(false) }
    val loadingProgress by animateFloatAsState(
        targetValue = if (revealed) 1f else 0f,
        animationSpec = tween(durationMillis = 1250, easing = FastOutSlowInEasing),
        label = "splash_progress"
    )
    val heroScale by animateFloatAsState(
        targetValue = if (revealed) 1f else 0.92f,
        animationSpec = tween(durationMillis = 700, easing = FastOutSlowInEasing),
        label = "splash_scale"
    )
    val heroAlpha by animateFloatAsState(
        targetValue = if (revealed) 1f else 0f,
        animationSpec = tween(durationMillis = 650),
        label = "splash_alpha"
    )

    LaunchedEffect(Unit) {
        revealed = true
        delay(1450L)
        onFinished()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(NoiseColors.Surface)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 24.dp, vertical = 32.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 520.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Spacer(modifier = Modifier.height(24.dp))

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.graphicsLayer {
                    scaleX = heroScale
                    scaleY = heroScale
                    alpha = heroAlpha
                }
            ) {
                // Centered open charging case + soft charcoal floor reflection
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.height(250.dp)
                ) {
                    Canvas(modifier = Modifier.size(250.dp)) {
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    Color(0xFF2B2E36).copy(alpha = 0.65f),
                                    Color(0xFF13151A).copy(alpha = 0.25f),
                                    Color.Transparent
                                ),
                                center = Offset(size.width / 2f, size.height * 0.48f),
                                radius = size.minDimension * 0.50f
                            )
                        )
                        // Subtle charcoal reflection horizon under the case
                        drawOval(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    Color(0xFF3A3D47).copy(alpha = 0.45f),
                                    Color.Transparent
                                ),
                                center = Offset(size.width / 2f, size.height * 0.87f),
                                radius = size.width * 0.42f
                            ),
                            topLeft = Offset(size.width * 0.12f, size.height * 0.80f),
                            size = androidx.compose.ui.geometry.Size(size.width * 0.76f, size.height * 0.14f)
                        )
                    }

                    Image(
                        painter = painterResource(id = R.drawable.img_case_open),
                        contentDescription = "Noise Air Buds Pro 6 open charging case",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.size(205.dp)
                    )
                }

                Spacer(modifier = Modifier.height(28.dp))

                Text(
                    text = stringResource(R.string.app_wordmark),
                    style = MaterialTheme.typography.headlineMedium.copy(
                        letterSpacing = 5.sp,
                        fontWeight = FontWeight.SemiBold
                    ),
                    color = MaterialTheme.colorScheme.onSurface
                )

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = stringResource(R.string.splash_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // Minimal monochrome bottom loading bar
            Box(
                modifier = Modifier
                    .width(120.dp)
                    .height(3.dp)
                    .clip(CircleShape)
                    .background(NoiseColors.SurfaceContainerHigh)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(loadingProgress)
                        .height(3.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.onSurface)
                )
            }
        }
    }
}

/**
 * SCREEN 02 — WELCOME SCREEN
 * Earbuds floating above charging case with scroll-driven graphicsLayer 3D parallax + ambient levitation.
 */
@Composable
fun WelcomeScreen(
    onGetStarted: () -> Unit
) {
    val scrollState = rememberScrollState()
    val infiniteTransition = rememberInfiniteTransition(label = "welcome_float")
    val floatOffsetDp by infiniteTransition.animateFloat(
        initialValue = -5f,
        targetValue = 5f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "float_y"
    )
    val density = LocalDensity.current.density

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
                .padding(horizontal = 20.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Spacer(modifier = Modifier.height(12.dp))

            // Parallax + subtle floating perspective render of earbuds above charging case
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(330.dp),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.size(300.dp)) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                Color(0xFF282B33).copy(alpha = 0.6f),
                                Color(0xFF111318).copy(alpha = 0.25f),
                                Color.Transparent
                            ),
                            radius = size.minDimension * 0.52f
                        )
                    )
                }

                Image(
                    painter = painterResource(id = R.drawable.img_buds_and_case),
                    contentDescription = "Noise Air Buds Pro 6 floating above charging case",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .height(290.dp)
                        .graphicsLayer {
                            val scroll = scrollState.value.toFloat()
                            translationY = floatOffsetDp * density + (scroll * 0.32f)
                            rotationX = (scroll / 28f).coerceIn(-12f, 12f)
                            rotationY = (floatOffsetDp * 0.55f)
                            cameraDistance = 12f * density
                        }
                )
            }

            Spacer(modifier = Modifier.height(24.dp))

            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.Start
            ) {
                Text(
                    text = stringResource(R.string.welcome_title),
                    style = MaterialTheme.typography.displayMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )

                Spacer(modifier = Modifier.height(12.dp))

                Text(
                    text = stringResource(R.string.welcome_description),
                    style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 22.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(modifier = Modifier.height(32.dp))

                NoisePrimaryButton(
                    text = stringResource(R.string.welcome_cta),
                    onClick = onGetStarted,
                    testTagName = "welcome_get_started_button"
                )

                Spacer(modifier = Modifier.height(16.dp))

                Text(
                    text = stringResource(R.string.welcome_secondary),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

/**
 * SCREEN 03 — BLUETOOTH PERMISSIONS
 * Minimal dark permission onboarding with refined monochrome Bluetooth emblem.
 */
@Composable
fun BluetoothPermissionsScreen(
    hasPermissions: Boolean,
    permissionDeniedOnce: Boolean,
    onRequestPermissions: () -> Unit,
    onContinueToDiscovery: () -> Unit
) {
    val context = LocalContext.current
    val view = LocalView.current

    LaunchedEffect(hasPermissions) {
        if (hasPermissions) {
            onContinueToDiscovery()
        }
    }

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
                .padding(horizontal = 20.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Spacer(modifier = Modifier.height(24.dp))

            // Refined monochrome Bluetooth emblem with subtle concentric rings
            Box(
                modifier = Modifier.size(210.dp),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawCircle(
                        color = NoiseColors.OutlineVariant,
                        radius = size.minDimension * 0.48f,
                        style = Stroke(width = 1.dp.toPx())
                    )
                    drawCircle(
                        color = NoiseColors.Outline,
                        radius = size.minDimension * 0.34f,
                        style = Stroke(width = 1.dp.toPx())
                    )
                    drawCircle(
                        color = NoiseColors.SurfaceContainer,
                        radius = size.minDimension * 0.22f
                    )
                }

                Icon(
                    imageVector = Icons.Rounded.Bluetooth,
                    contentDescription = "Bluetooth access icon",
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(44.dp)
                )
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.Start
            ) {
                Text(
                    text = stringResource(R.string.permissions_title),
                    style = MaterialTheme.typography.displayMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )

                Spacer(modifier = Modifier.height(12.dp))

                Text(
                    text = stringResource(R.string.permissions_description),
                    style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 22.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                AnimatedVisibility(
                    visible = permissionDeniedOnce,
                    enter = fadeIn() + slideInVertically()
                ) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 16.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = NoiseColors.SurfaceContainer,
                        border = BorderStroke(1.dp, NoiseColors.Outline)
                    ) {
                        Text(
                            text = stringResource(R.string.permissions_denied_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(14.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(28.dp))

                NoisePrimaryButton(
                    text = if (permissionDeniedOnce) {
                        stringResource(R.string.permissions_open_settings)
                    } else {
                        stringResource(R.string.permissions_cta)
                    },
                    onClick = {
                        if (permissionDeniedOnce) {
                            val intent = Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null)
                            )
                            context.startActivity(intent)
                        } else {
                            onRequestPermissions()
                        }
                    },
                    testTagName = "allow_bluetooth_button"
                )

                Spacer(modifier = Modifier.height(10.dp))

                TextButton(
                    onClick = {
                        NoiseHaptics.tap(view)
                        onContinueToDiscovery()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .testTag("skip_bluetooth_permission_button")
                ) {
                    Text(
                        text = stringResource(R.string.permissions_skip_for_now),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(modifier = Modifier.height(6.dp))

                Text(
                    text = stringResource(R.string.permissions_secondary),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

/**
 * SCREEN 04 — DEVICE DISCOVERY
 * Real-time passive BLE discovery screen with three distinct states:
 * - Searching (animated monochrome radar, zero fake/pre-filled device cards, Connect disabled)
 * - Devices Found (actual BLE name, MAC, RSSI, last-seen, selection highlight, Connect enabled only on valid selection)
 * - Bluetooth Unavailable / Permission Denied / Scan Error (actionable guidance, Connect disabled)
 */
@Composable
fun DeviceDiscoveryScreen(
    uiState: NoiseBudsUiState,
    permissionDeniedOnce: Boolean,
    isDebugBuild: Boolean = false,
    onEnterDiscovery: () -> Unit,
    onSyncDiscoveryConditions: () -> Unit,
    onRescan: () -> Unit,
    onExitDiscovery: () -> Unit,
    onSelectDevice: (String) -> Boolean,
    onRequestPermissions: () -> Unit,
    onConnectSelectedDevice: () -> Unit,
    onSkipFindDeviceForTesting: (() -> Unit)? = null
) {
    val scrollState = rememberScrollState()
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var hasCompletedInitialConditionSync by remember { mutableStateOf(false) }

    // Enter discovery ONCE on mount; pause on ON_STOP, sync on subsequent ON_START, and always stop on dispose
    DisposableEffect(lifecycleOwner) {
        var sawLifecyclePauseOrStart = false
        onEnterDiscovery()
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    if (sawLifecyclePauseOrStart) {
                        onSyncDiscoveryConditions()
                    } else {
                        sawLifecyclePauseOrStart = true
                    }
                }
                Lifecycle.Event.ON_STOP -> {
                    sawLifecyclePauseOrStart = true
                    onExitDiscovery()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            onExitDiscovery()
        }
    }

    // React dynamically ONLY when runtime permissions or Bluetooth state change after initial mount
    LaunchedEffect(uiState.hasBlePermissions, uiState.isBluetoothEnabled) {
        if (hasCompletedInitialConditionSync) {
            onSyncDiscoveryConditions()
        } else {
            hasCompletedInitialConditionSync = true
        }
    }

    val discoveryState = remember(
        uiState.hasBlePermissions,
        uiState.isBluetoothEnabled,
        permissionDeniedOnce,
        uiState.scanState,
        uiState.discoveredDevices,
        uiState.selectedDiscoveryMac,
        uiState.isConnectingDevice,
        uiState.connectErrorMessage
    ) {
        DiscoveryUiState.resolve(
            hasBlePermissions = uiState.hasBlePermissions,
            isBluetoothEnabled = uiState.isBluetoothEnabled,
            permissionDeniedOnce = permissionDeniedOnce,
            scanState = uiState.scanState,
            discoveredDevices = uiState.discoveredDevices,
            selectedDiscoveryMac = uiState.selectedDiscoveryMac,
            isConnecting = uiState.isConnectingDevice,
            connectErrorMessage = uiState.connectErrorMessage
        )
    }

    val showRadarPulse = when (discoveryState) {
        is DiscoveryUiState.Starting -> true
        is DiscoveryUiState.Searching -> discoveryState.isScanning
        is DiscoveryUiState.DevicesFound -> discoveryState.isScanning
        else -> false
    }

    val pillLabel = when (discoveryState) {
        is DiscoveryUiState.PermissionDenied -> stringResource(R.string.status_permission_needed)
        DiscoveryUiState.BluetoothDisabled -> stringResource(R.string.status_bluetooth_off)
        is DiscoveryUiState.Starting -> if (discoveryState.isRecovering) "Recovering" else "Starting"
        is DiscoveryUiState.ScanError -> when (discoveryState.errorCode) {
            2 -> "Code 2 Error"
            6 -> "Throttled"
            4 -> "Unsupported"
            else -> "Scan Error"
        }
        is DiscoveryUiState.Searching -> if (discoveryState.isScanning) {
            stringResource(R.string.discovery_status_scanning)
        } else {
            "Waiting"
        }
        is DiscoveryUiState.DevicesFound -> "${discoveryState.devices.size} Found"
    }

    val infiniteTransition = rememberInfiniteTransition(label = "radar_scan")
    val radarPhase by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2400, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "radar_phase"
    )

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
                .padding(horizontal = 20.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.discovery_title),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                StatusPillBadge(
                    label = pillLabel,
                    isActive = discoveryState is DiscoveryUiState.DevicesFound,
                    isPulsing = showRadarPulse
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            Text(
                text = stringResource(R.string.discovery_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(20.dp))

            // Hardware render layered over subtle concentric circular radar waves
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(240.dp),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.size(240.dp)) {
                    val maxRadius = size.minDimension * 0.49f
                    listOf(0.45f, 0.72f, 0.96f).forEach { fraction ->
                        drawCircle(
                            color = NoiseColors.OutlineVariant.copy(alpha = 0.7f),
                            radius = maxRadius * fraction,
                            style = Stroke(width = 1.dp.toPx())
                        )
                    }
                    if (showRadarPulse) {
                        listOf(0f, 0.5f).forEach { offset ->
                            val p = (radarPhase + offset) % 1f
                            drawCircle(
                                color = NoiseColors.OnSurface.copy(alpha = (1f - p) * 0.35f),
                                radius = maxRadius * (0.28f + p * 0.72f),
                                style = Stroke(width = 1.5.dp.toPx())
                            )
                        }
                    }
                }

                ParallaxHardwareRender(
                    drawableRes = R.drawable.img_case_open,
                    contentDescription = "Noise Air Buds Pro 6 product render",
                    scrollOffsetPx = { scrollState.value.toFloat() },
                    imageHeight = 160.dp,
                    showStudioSpotlight = false
                )
            }

            Spacer(modifier = Modifier.height(20.dp))

            // Distinct Discovery State Panel (never fabricates a fake or saved device)
            when (discoveryState) {
                is DiscoveryUiState.PermissionDenied -> {
                    DiscoveryUnavailableCard(
                        icon = Icons.Rounded.BluetoothDisabled,
                        title = stringResource(R.string.discovery_perm_title),
                        description = if (discoveryState.deniedOnce) {
                            stringResource(R.string.discovery_perm_denied_desc)
                        } else {
                            stringResource(R.string.discovery_perm_desc)
                        },
                        actionLabel = if (discoveryState.deniedOnce) {
                            stringResource(R.string.permissions_open_settings)
                        } else {
                            stringResource(R.string.permissions_cta)
                        },
                        onActionClick = {
                            if (discoveryState.deniedOnce) {
                                runCatching {
                                    context.startActivity(
                                        Intent(
                                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                            Uri.fromParts("package", context.packageName, null)
                                        )
                                    )
                                }
                            } else {
                                onRequestPermissions()
                            }
                        },
                        testTagName = "discovery_permission_denied_card"
                    )
                }

                DiscoveryUiState.BluetoothDisabled -> {
                    DiscoveryUnavailableCard(
                        icon = Icons.Rounded.BluetoothDisabled,
                        title = stringResource(R.string.discovery_bt_off_title),
                        description = stringResource(R.string.discovery_bt_off_desc),
                        actionLabel = stringResource(R.string.discovery_bt_off_cta),
                        onActionClick = {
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
                        },
                        testTagName = "discovery_bluetooth_off_card"
                    )
                }

                is DiscoveryUiState.Starting -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .testTag("discovery_starting_status"),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 1.8.dp,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = discoveryState.statusMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                is DiscoveryUiState.ScanError -> {
                    DiscoveryUnavailableCard(
                        icon = Icons.Rounded.ErrorOutline,
                        title = discoveryState.title.ifBlank {
                            stringResource(R.string.discovery_scan_error_title)
                        },
                        description = discoveryState.message,
                        actionLabel = if (discoveryState.canRetry) {
                            stringResource(R.string.discovery_rescan)
                        } else {
                            null
                        },
                        actionEnabled = discoveryState.canRetry && discoveryState.cooldownRemainingMs == 0L,
                        onActionClick = onRescan,
                        testTagName = "discovery_scan_error_card"
                    )
                }

                is DiscoveryUiState.Searching -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                            .testTag("discovery_searching_status"),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (discoveryState.isScanning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 1.8.dp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text(
                            text = discoveryState.statusMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                is DiscoveryUiState.DevicesFound -> {
                    Text(
                        text = stringResource(R.string.discovery_select_prompt),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 10.dp)
                    )

                    discoveryState.devices.forEachIndexed { index, device ->
                        if (index > 0) {
                            Spacer(modifier = Modifier.height(10.dp))
                        }
                        val effectiveNow = maxOf(uiState.nowMillis, device.lastSeenMillis)
                        val seenText = formatCompactSyncTime(device.lastSeenMillis, effectiveNow)
                        DiscoveredDeviceCard(
                            name = device.name,
                            macAddress = device.macAddress,
                            statusText = "${stringResource(R.string.discovery_status_available)} · ${device.rssi} dBm · $seenText",
                            isSelected = discoveryState.selectedMac.equals(device.macAddress, ignoreCase = true),
                            onClick = {
                                NoiseHaptics.tap(view)
                                onSelectDevice(device.macAddress)
                            },
                            testTagName = "discovered_device_card_${device.macAddress}"
                        )
                    }

                    val inlineNotice = discoveryState.connectErrorMessage ?: discoveryState.scanErrorBanner
                    if (!inlineNotice.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("discovery_inline_error_banner"),
                            shape = RoundedCornerShape(12.dp),
                            color = NoiseColors.SurfaceContainer,
                            border = BorderStroke(1.dp, NoiseColors.Outline)
                        ) {
                            Text(
                                text = inlineNotice,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            val isConnecting = (discoveryState as? DiscoveryUiState.DevicesFound)?.isConnecting == true
            NoisePrimaryButton(
                text = if (isConnecting) {
                    stringResource(R.string.discovery_cta_saving)
                } else {
                    stringResource(R.string.discovery_cta)
                },
                onClick = onConnectSelectedDevice,
                enabled = discoveryState.canSubmitConnect,
                isLoading = isConnecting,
                testTagName = "connect_device_button"
            )

            Spacer(modifier = Modifier.height(10.dp))

            val canRescan = uiState.hasBlePermissions &&
                uiState.isBluetoothEnabled &&
                discoveryState.canRescan
            val rescanButtonLabel = when {
                discoveryState is DiscoveryUiState.Starting && discoveryState.isRecovering ->
                    "Recovering Scanner…"
                discoveryState is DiscoveryUiState.Starting ->
                    "Starting Scanner…"
                else -> stringResource(R.string.discovery_rescan)
            }
            TextButton(
                onClick = {
                    NoiseHaptics.tap(view)
                    onRescan()
                },
                enabled = canRescan,
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("discovery_rescan_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = null,
                    tint = if (canRescan) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                    },
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = rescanButtonLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (canRescan) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                    }
                )
            }

            if (isDebugBuild && onSkipFindDeviceForTesting != null) {
                Spacer(modifier = Modifier.height(4.dp))
                TextButton(
                    onClick = {
                        NoiseHaptics.tap(view)
                        onSkipFindDeviceForTesting()
                    },
                    enabled = !isConnecting,
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .testTag("skip_find_device_button")
                ) {
                    Text(
                        text = stringResource(R.string.discovery_skip_debug),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f)
                    )
                }
            }
        }
    }
}

@Composable
private fun DiscoveryUnavailableCard(
    icon: ImageVector,
    title: String,
    description: String,
    actionLabel: String?,
    actionEnabled: Boolean = true,
    onActionClick: () -> Unit,
    testTagName: String
) {
    val view = LocalView.current
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTagName),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                imageVector = icon,
                contentDescription = title,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(26.dp)
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            if (!actionLabel.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(14.dp))
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            if (actionEnabled) NoiseColors.SurfaceContainerHigh else NoiseColors.SurfaceContainerLow
                        )
                        .border(1.dp, NoiseColors.Outline, RoundedCornerShape(10.dp))
                        .clickable(enabled = actionEnabled) {
                            NoiseHaptics.confirm(view)
                            onActionClick()
                        }
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                        .testTag("${testTagName}_action"),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = actionLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (actionEnabled) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun DiscoveredDeviceCard(
    name: String,
    macAddress: String,
    statusText: String,
    isSelected: Boolean,
    onClick: () -> Unit,
    testTagName: String = "discovered_device_card"
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .testTag(testTagName),
        shape = RoundedCornerShape(16.dp),
        color = if (isSelected) NoiseColors.SurfaceContainerHigh else MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(
            width = if (isSelected) 1.5.dp else 1.dp,
            color = if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = macAddress,
                    style = MonoSmallStyle,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(if (isSelected) MaterialTheme.colorScheme.onSurface else Color.Transparent)
                    .border(
                        width = 1.dp,
                        color = if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outline,
                        shape = CircleShape
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (isSelected) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = "Selected device",
                        tint = NoiseColors.OnAccent,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}
