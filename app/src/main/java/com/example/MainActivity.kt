package com.example

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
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
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Headphones
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.ble.ScanCaller
import com.example.ui.NoiseBudsViewModel
import com.example.ui.components.NoiseHaptics
import com.example.ui.screens.BleInspectorScreen
import com.example.ui.screens.BluetoothPermissionsScreen
import com.example.ui.screens.ChargingCaseDetailScreen
import com.example.ui.screens.DashboardScreen
import com.example.ui.screens.DeviceDiscoveryScreen
import com.example.ui.screens.DeviceHubScreen
import com.example.ui.screens.EarbudDetailScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.SplashScreen
import com.example.ui.screens.WelcomeScreen
import com.example.ui.theme.NoiseBudsTheme
import com.example.ui.theme.NoiseColors
import com.example.updater.UpdateManager
import com.example.updater.UpdateNotificationHelper
import com.example.updater.ui.UpdateScreen

object NoiseRoutes {
    const val SPLASH = "splash"
    const val WELCOME = "welcome"
    const val PERMISSIONS = "permissions"
    const val DISCOVERY = "discovery"
    const val HOME = "home"
    const val DEVICE = "device"
    const val SETTINGS = "settings"
    const val EARBUD_DETAIL = "earbud_detail/{side}"
    const val CASE_DETAIL = "case_detail"
    const val BLE_INSPECTOR = "ble_inspector"
    const val UPDATES = "updates"

    fun earbudDetail(side: String) = "earbud_detail/$side"
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.BLACK),
            navigationBarStyle = SystemBarStyle.dark(Color.BLACK)
        )
        UpdateManager.getInstance(applicationContext).scheduleStartupCheckIfEnabled()
        val openUpdatesFromIntent = intent?.getBooleanExtra(
            UpdateNotificationHelper.EXTRA_OPEN_UPDATES,
            false
        ) ?: false
        setContent {
            NoiseBudsTheme {
                NoiseBudsApp(openUpdatesOnLaunch = openUpdatesFromIntent)
            }
        }
    }
}

@Composable
fun NoiseBudsApp(
    openUpdatesOnLaunch: Boolean = false,
    viewModel: NoiseBudsViewModel = viewModel()
) {
    val navController = rememberNavController()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current

    var permissionDeniedOnce by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        viewModel.refreshSystemStatus()
        val allGranted = result.values.all { it }
        if (!allGranted && !viewModel.uiState.value.hasBlePermissions) {
            permissionDeniedOnce = true
        }
    }

    // Refresh Bluetooth state & permissions whenever returning to foreground (e.g. from Settings)
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshSystemStatus()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route

    val showBottomBar = currentRoute in setOf(
        NoiseRoutes.HOME,
        NoiseRoutes.DEVICE,
        NoiseRoutes.SETTINGS
    )

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .background(NoiseColors.Surface),
        containerColor = NoiseColors.Surface,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            if (showBottomBar) {
                NoiseMonochromeBottomBar(
                    currentRoute = currentRoute,
                    onSelectTab = { route ->
                        navController.navigate(route) {
                            popUpTo(navController.graph.findStartDestination().id) {
                                saveState = true
                            }
                            launchSingleTop = true
                            restoreState = true
                        }
                    }
                )
            }
        }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = NoiseRoutes.SPLASH,
            modifier = Modifier
                .fillMaxSize()
                .background(NoiseColors.Surface),
            enterTransition = {
                fadeIn(animationSpec = tween(220, easing = FastOutSlowInEasing)) +
                    slideInHorizontally(animationSpec = tween(240, easing = FastOutSlowInEasing)) { it / 12 }
            },
            exitTransition = {
                fadeOut(animationSpec = tween(180))
            },
            popEnterTransition = {
                fadeIn(animationSpec = tween(220, easing = FastOutSlowInEasing)) +
                    slideInHorizontally(animationSpec = tween(240, easing = FastOutSlowInEasing)) { -it / 12 }
            },
            popExitTransition = {
                fadeOut(animationSpec = tween(180)) +
                    slideOutHorizontally(animationSpec = tween(220, easing = FastOutSlowInEasing)) { it / 12 }
            }
        ) {
            // SCREEN 01 — SPLASH
            composable(NoiseRoutes.SPLASH) {
                SplashScreen(
                    onFinished = {
                        val nextRoute = when {
                            openUpdatesOnLaunch -> NoiseRoutes.UPDATES
                            uiState.persisted.onboardingCompleted -> NoiseRoutes.HOME
                            else -> NoiseRoutes.WELCOME
                        }
                        navController.navigate(nextRoute) {
                            popUpTo(NoiseRoutes.SPLASH) { inclusive = true }
                        }
                    }
                )
            }

            // SCREEN 02 — WELCOME
            composable(NoiseRoutes.WELCOME) {
                WelcomeScreen(
                    onGetStarted = {
                        val next = if (uiState.hasBlePermissions) {
                            NoiseRoutes.DISCOVERY
                        } else {
                            NoiseRoutes.PERMISSIONS
                        }
                        navController.navigate(next)
                    }
                )
            }

            // SCREEN 03 — BLUETOOTH PERMISSIONS
            composable(NoiseRoutes.PERMISSIONS) {
                BluetoothPermissionsScreen(
                    hasPermissions = uiState.hasBlePermissions,
                    permissionDeniedOnce = permissionDeniedOnce,
                    onRequestPermissions = {
                        permissionLauncher.launch(viewModel.requiredRuntimePermissions())
                    },
                    onContinueToDiscovery = {
                        navController.navigate(NoiseRoutes.DISCOVERY) {
                            popUpTo(NoiseRoutes.PERMISSIONS) { inclusive = true }
                        }
                    }
                )
            }

            // SCREEN 04 — DEVICE DISCOVERY
            composable(NoiseRoutes.DISCOVERY) {
                DeviceDiscoveryScreen(
                    uiState = uiState,
                    permissionDeniedOnce = permissionDeniedOnce,
                    isDebugBuild = BuildConfig.DEBUG,
                    onEnterDiscovery = { viewModel.enterDiscovery() },
                    onSyncDiscoveryConditions = { viewModel.syncDiscoveryConditions() },
                    onRescan = { viewModel.rescanDiscovery() },
                    onExitDiscovery = { viewModel.exitDiscovery() },
                    onSelectDevice = { mac -> viewModel.selectDiscoveredDevice(mac) },
                    onRequestPermissions = {
                        permissionLauncher.launch(viewModel.requiredRuntimePermissions())
                    },
                    onConnectSelectedDevice = {
                        viewModel.connectSelectedDevice {
                            navController.navigate(NoiseRoutes.HOME) {
                                popUpTo(navController.graph.id) { inclusive = true }
                                launchSingleTop = true
                            }
                        }
                    },
                    onSkipFindDeviceForTesting = if (BuildConfig.DEBUG) {
                        {
                            viewModel.skipFindDeviceForTesting(isDebugBuild = BuildConfig.DEBUG) {
                                navController.navigate(NoiseRoutes.HOME) {
                                    popUpTo(navController.graph.id) { inclusive = true }
                                    launchSingleTop = true
                                }
                            }
                        }
                    } else {
                        null
                    }
                )
            }

            // SCREEN 05 — MAIN BATTERY DASHBOARD (HOME TAB)
            composable(NoiseRoutes.HOME) {
                DashboardScreen(
                    uiState = uiState,
                    contentPadding = innerPadding,
                    onDashboardStarted = { viewModel.onDashboardEntered() },
                    onDashboardStopped = { viewModel.onDashboardStopped() },
                    onScanNowClick = {
                        if (uiState.isScanning) {
                            viewModel.stopScan()
                        } else if (!uiState.hasBlePermissions) {
                            permissionLauncher.launch(viewModel.requiredRuntimePermissions())
                        } else {
                            viewModel.startScanBurst()
                        }
                    },
                    onRequestPermissionsClick = {
                        permissionLauncher.launch(viewModel.requiredRuntimePermissions())
                    },
                    onOpenLeftBudDetail = {
                        navController.navigate(NoiseRoutes.earbudDetail("left"))
                    },
                    onOpenRightBudDetail = {
                        navController.navigate(NoiseRoutes.earbudDetail("right"))
                    },
                    onOpenCaseDetail = {
                        navController.navigate(NoiseRoutes.CASE_DETAIL)
                    }
                )
            }

            // DEVICE TAB HUB
            composable(NoiseRoutes.DEVICE) {
                DeviceHubScreen(
                    uiState = uiState,
                    contentPadding = innerPadding,
                    onOpenLeftBudDetail = {
                        navController.navigate(NoiseRoutes.earbudDetail("left"))
                    },
                    onOpenRightBudDetail = {
                        navController.navigate(NoiseRoutes.earbudDetail("right"))
                    },
                    onOpenCaseDetail = {
                        navController.navigate(NoiseRoutes.CASE_DETAIL)
                    },
                    onOpenInspector = {
                        navController.navigate(NoiseRoutes.BLE_INSPECTOR)
                    },
                    onOpenDiscovery = {
                        navController.navigate(NoiseRoutes.DISCOVERY)
                    }
                )
            }

            // SCREEN 09 — SETTINGS TAB
            composable(NoiseRoutes.SETTINGS) {
                SettingsScreen(
                    uiState = uiState,
                    contentPadding = innerPadding,
                    onUpdateMacAddress = { mac -> viewModel.updateTargetMacAddress(mac) },
                    onAdoptDetectedMac = { viewModel.adoptDetectedMacAddress() },
                    onSwapLeftRightChange = { viewModel.setSwapLeftRight(it) },
                    onBackgroundMonitoringChange = { enabled ->
                        if (enabled && !uiState.hasBlePermissions) {
                            permissionLauncher.launch(viewModel.requiredRuntimePermissions())
                        } else {
                            viewModel.setBackgroundMonitoring(enabled)
                        }
                    },
                    onAutoScanChange = { viewModel.setAutoScanEnabled(it) },
                    onScanDurationChange = { viewModel.setScanDurationSeconds(it) },
                    onOpenBleInspector = { navController.navigate(NoiseRoutes.BLE_INSPECTOR) },
                    onOpenAppUpdates = { navController.navigate(NoiseRoutes.UPDATES) },
                    onClearCachedData = { viewModel.clearCachedTelemetry() }
                )
            }

            // APP UPDATES SCREEN (GitHub Releases Self-Updater)
            composable(NoiseRoutes.UPDATES) {
                UpdateScreen(
                    onBack = { navController.popBackStack() }
                )
            }

            // SCREEN 06 — EARBUD DETAILS
            composable(
                route = NoiseRoutes.EARBUD_DETAIL,
                arguments = listOf(navArgument("side") { type = NavType.StringType })
            ) { entry ->
                val side = entry.arguments?.getString("side") ?: "left"
                EarbudDetailScreen(
                    initialSide = side,
                    uiState = uiState,
                    onBack = { navController.popBackStack() }
                )
            }

            // SCREEN 07 — CHARGING CASE DETAILS
            composable(NoiseRoutes.CASE_DETAIL) {
                ChargingCaseDetailScreen(
                    uiState = uiState,
                    onBack = { navController.popBackStack() }
                )
            }

            // SCREEN 08 — RAW BLE INSPECTOR
            composable(NoiseRoutes.BLE_INSPECTOR) {
                BleInspectorScreen(
                    uiState = uiState,
                    onBack = { navController.popBackStack() },
                    onTriggerScan = {
                        if (!uiState.hasBlePermissions) {
                            permissionLauncher.launch(viewModel.requiredRuntimePermissions())
                        } else {
                            viewModel.startScanBurst(caller = ScanCaller.INSPECTOR)
                        }
                    },
                    onTriggerRfcommQuery = {
                        if (!uiState.hasBlePermissions) {
                            permissionLauncher.launch(viewModel.requiredRuntimePermissions())
                        } else {
                            viewModel.triggerManualRfcommQuery()
                        }
                    },
                    onAdoptDetectedMac = { viewModel.adoptDetectedMacAddress() }
                )
            }
        }
    }
}

private data class BottomTabItem(
    val route: String,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String
)

@Composable
private fun NoiseMonochromeBottomBar(
    currentRoute: String?,
    onSelectTab: (String) -> Unit
) {
    val view = LocalView.current
    val items = listOf(
        BottomTabItem(
            route = NoiseRoutes.HOME,
            labelRes = R.string.nav_home,
            selectedIcon = Icons.Rounded.Home,
            unselectedIcon = Icons.Outlined.Home,
            testTag = "nav_home_tab"
        ),
        BottomTabItem(
            route = NoiseRoutes.DEVICE,
            labelRes = R.string.nav_device,
            selectedIcon = Icons.Rounded.Headphones,
            unselectedIcon = Icons.Outlined.Headphones,
            testTag = "nav_device_tab"
        ),
        BottomTabItem(
            route = NoiseRoutes.SETTINGS,
            labelRes = R.string.nav_settings,
            selectedIcon = Icons.Rounded.Settings,
            unselectedIcon = Icons.Outlined.Settings,
            testTag = "nav_settings_tab"
        )
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(NoiseColors.Surface)
            .windowInsetsPadding(WindowInsets.navigationBars)
    ) {
        HorizontalDivider(color = NoiseColors.OutlineVariant, thickness = 1.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            items.forEach { item ->
                val selected = currentRoute == item.route
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .minimumInteractiveComponentSize()
                        .clip(CircleShape)
                        .clickable {
                            if (!selected) {
                                NoiseHaptics.tap(view)
                                onSelectTab(item.route)
                            }
                        }
                        .padding(vertical = 6.dp)
                        .testTag(item.testTag),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(
                                if (selected) NoiseColors.SurfaceContainerHigh else androidx.compose.ui.graphics.Color.Transparent
                            )
                            .border(
                                width = if (selected) 1.dp else 0.dp,
                                color = if (selected) NoiseColors.Outline else androidx.compose.ui.graphics.Color.Transparent,
                                shape = CircleShape
                            )
                            .padding(horizontal = 18.dp, vertical = 4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                            contentDescription = stringResource(item.labelRes),
                            tint = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(item.labelRes),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
