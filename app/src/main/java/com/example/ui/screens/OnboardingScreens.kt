package com.example.ui.screens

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
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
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
import com.example.R
import com.example.ble.DiscoveredNoiseDevice
import com.example.ble.NoiseBleDecoder
import com.example.ui.NoiseBudsUiState
import com.example.ui.components.NoiseHaptics
import com.example.ui.components.NoisePrimaryButton
import com.example.ui.components.ParallaxHardwareRender
import com.example.ui.components.StatusPillBadge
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
 * Noise Air Buds Pro 6 hardware render, subtle circular monochrome radar animation,
 * discovered device card, and CONNECT DEVICE primary CTA.
 */
@Composable
fun DeviceDiscoveryScreen(
    uiState: NoiseBudsUiState,
    onStartScan: () -> Unit,
    onConnectDevice: (String) -> Unit
) {
    val scrollState = rememberScrollState()
    val view = LocalView.current

    // Trigger an initial passive BLE scan burst on entering Discovery if permissions are granted
    LaunchedEffect(uiState.hasBlePermissions, uiState.isBluetoothEnabled) {
        if (uiState.hasBlePermissions && uiState.isBluetoothEnabled) {
            onStartScan()
        }
    }

    val liveCandidate: DiscoveredNoiseDevice? = uiState.discoveredDevices.firstOrNull()
    val displayName = liveCandidate?.name ?: NoiseBleDecoder.DEFAULT_DEVICE_NAME
    val displayMac = liveCandidate?.macAddress ?: uiState.persisted.targetMacAddress
    var selectedMac by remember(displayMac) { mutableStateOf(displayMac) }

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
                    label = if (uiState.isScanning) {
                        stringResource(R.string.status_scanning)
                    } else {
                        stringResource(R.string.discovery_status_available)
                    },
                    isActive = liveCandidate != null,
                    isPulsing = uiState.isScanning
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
                    .height(250.dp),
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.size(250.dp)) {
                    val maxRadius = size.minDimension * 0.49f
                    // Static calibration rings
                    listOf(0.45f, 0.72f, 0.96f).forEach { fraction ->
                        drawCircle(
                            color = NoiseColors.OutlineVariant.copy(alpha = 0.7f),
                            radius = maxRadius * fraction,
                            style = Stroke(width = 1.dp.toPx())
                        )
                    }
                    // Expanding monochrome radar wave pulses
                    if (uiState.isScanning) {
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
                    imageHeight = 165.dp,
                    showStudioSpotlight = false
                )
            }

            Spacer(modifier = Modifier.height(20.dp))

            // Primary discovered/configured Noise Air Buds Pro 6 device card
            DiscoveredDeviceCard(
                name = displayName,
                macAddress = displayMac,
                statusText = when {
                    liveCandidate != null -> "Available · ${liveCandidate.rssi} dBm"
                    uiState.isScanning -> stringResource(R.string.discovery_status_scanning)
                    else -> stringResource(R.string.discovery_status_available)
                },
                isSelected = selectedMac.equals(displayMac, ignoreCase = true),
                onClick = {
                    NoiseHaptics.tap(view)
                    selectedMac = displayMac
                }
            )

            // Additional discovered devices if any other 0x4351 packet appears
            uiState.discoveredDevices.drop(1).forEach { extra ->
                Spacer(modifier = Modifier.height(10.dp))
                DiscoveredDeviceCard(
                    name = extra.name,
                    macAddress = extra.macAddress,
                    statusText = "Available · ${extra.rssi} dBm",
                    isSelected = selectedMac.equals(extra.macAddress, ignoreCase = true),
                    onClick = {
                        NoiseHaptics.tap(view)
                        selectedMac = extra.macAddress
                    }
                )
            }

            Spacer(modifier = Modifier.height(28.dp))

            NoisePrimaryButton(
                text = stringResource(R.string.discovery_cta),
                onClick = { onConnectDevice(selectedMac) },
                testTagName = "connect_device_button"
            )

            Spacer(modifier = Modifier.height(10.dp))

            TextButton(
                onClick = {
                    NoiseHaptics.tap(view)
                    onStartScan()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("discovery_rescan_button")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.discovery_rescan),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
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
    onClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .testTag("discovered_device_card"),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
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
