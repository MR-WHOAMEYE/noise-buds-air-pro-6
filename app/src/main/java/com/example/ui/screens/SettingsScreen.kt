package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.R
import com.example.ble.NoiseBleDecoder
import com.example.ui.NoiseBudsUiState
import com.example.ui.components.NoiseHaptics
import com.example.ui.theme.MonoSmallStyle
import com.example.ui.theme.NoiseColors

/**
 * SCREEN 09 — SETTINGS
 * Clean monochrome Android settings organized into DEVICE, CALIBRATION, MONITORING, DEBUGGING, and ABOUT.
 */
@Composable
fun SettingsScreen(
    uiState: NoiseBudsUiState,
    contentPadding: PaddingValues,
    onUpdateMacAddress: (String) -> Boolean,
    onAdoptDetectedMac: () -> Unit,
    onSwapLeftRightChange: (Boolean) -> Unit,
    onBackgroundMonitoringChange: (Boolean) -> Unit,
    onAutoScanChange: (Boolean) -> Unit,
    onScanDurationChange: (Int) -> Unit,
    onOpenBleInspector: () -> Unit,
    onOpenAppUpdates: () -> Unit,
    onClearCachedData: () -> Unit
) {
    val scrollState = rememberScrollState()
    val view = LocalView.current
    val persisted = uiState.persisted

    var showMacDialog by remember { mutableStateOf(false) }
    var showClearDialog by remember { mutableStateOf(false) }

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
                text = stringResource(R.string.settings_title),
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onSurface
            )

            Spacer(modifier = Modifier.height(20.dp))

            // SECTION 1: DEVICE
            SettingsSectionLabel(stringResource(R.string.settings_section_device))
            SettingsGroupCard {
                SettingsInfoRow(
                    title = stringResource(R.string.settings_device_name),
                    subtitle = "Filter UUID 0x4351 · Configured MAC or device name",
                    trailingText = "BLE"
                )
                SettingsDivider()
                SettingsClickableRow(
                    title = stringResource(R.string.settings_device_address),
                    subtitle = when {
                        persisted.hasMacMismatch ->
                            "Configured: ${persisted.targetMacAddress.ifBlank { "None" }} · Detected: ${persisted.detectedMacAddress}"
                        persisted.targetMacAddress.isNotBlank() ->
                            persisted.targetMacAddress
                        else ->
                            "Not configured (tap to enter MAC)"
                    },
                    isMonoSubtitle = persisted.targetMacAddress.isNotBlank(),
                    onClick = { showMacDialog = true },
                    testTag = "settings_edit_mac_row"
                )
                if (persisted.hasMacMismatch) {
                    SettingsDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 12.dp)
                        ) {
                            Text(
                                text = "Rotating BLE address detected",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Earbuds advertised as ${persisted.detectedMacAddress} via 'Noise Air Buds Pro 6' name match.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(10.dp))
                                .background(NoiseColors.SurfaceContainerHigh)
                                .border(1.dp, NoiseColors.Outline, RoundedCornerShape(10.dp))
                                .clickable {
                                    NoiseHaptics.confirm(view)
                                    onAdoptDetectedMac()
                                }
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                                .testTag("adopt_detected_mac_button"),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "USE DETECTED",
                                style = MonoSmallStyle,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // SECTION 2: CALIBRATION
            SettingsSectionLabel(stringResource(R.string.settings_section_calibration))
            SettingsGroupCard {
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_swap_lr),
                    subtitle = stringResource(R.string.settings_swap_lr_desc),
                    checked = persisted.swapLeftRight,
                    onCheckedChange = onSwapLeftRightChange,
                    testTag = "settings_swap_lr_switch"
                )
            }

            Spacer(modifier = Modifier.height(20.dp))

            // SECTION 3: MONITORING
            SettingsSectionLabel(stringResource(R.string.settings_section_monitoring))
            SettingsGroupCard {
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_background_monitoring),
                    subtitle = stringResource(R.string.settings_background_monitoring_desc),
                    checked = persisted.backgroundMonitoringEnabled,
                    onCheckedChange = onBackgroundMonitoringChange,
                    testTag = "settings_background_monitoring_switch"
                )
                SettingsDivider()
                SettingsSwitchRow(
                    title = stringResource(R.string.settings_auto_scan),
                    subtitle = stringResource(R.string.settings_auto_scan_desc),
                    checked = persisted.autoScanEnabled,
                    onCheckedChange = onAutoScanChange,
                    testTag = "settings_auto_scan_switch"
                )
                SettingsDivider()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.settings_scan_duration),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "${persisted.scanDurationSeconds}s burst",
                            style = MonoSmallStyle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(10, 15, 30).forEach { seconds ->
                            val selected = persisted.scanDurationSeconds == seconds
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .minimumInteractiveComponentSize()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(
                                        if (selected) MaterialTheme.colorScheme.primary else NoiseColors.SurfaceContainerLow
                                    )
                                    .border(
                                        width = 1.dp,
                                        color = if (selected) MaterialTheme.colorScheme.onSurface else NoiseColors.Outline,
                                        shape = RoundedCornerShape(10.dp)
                                    )
                                    .clickable {
                                        NoiseHaptics.tap(view)
                                        onScanDurationChange(seconds)
                                    }
                                    .padding(vertical = 10.dp)
                                    .testTag("settings_duration_${seconds}s"),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "${seconds}s",
                                    style = MonoSmallStyle,
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.onSurface
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // SECTION 4: DEBUGGING
            SettingsSectionLabel(stringResource(R.string.settings_section_debugging))
            SettingsGroupCard {
                SettingsClickableRow(
                    title = stringResource(R.string.settings_raw_inspector),
                    subtitle = stringResource(R.string.settings_raw_inspector_desc),
                    onClick = onOpenBleInspector,
                    testTag = "settings_open_inspector_row"
                )
                SettingsDivider()
                SettingsClickableRow(
                    title = stringResource(R.string.settings_clear_cache),
                    subtitle = stringResource(R.string.settings_clear_cache_desc),
                    onClick = { showClearDialog = true },
                    testTag = "settings_clear_cache_row"
                )
            }

            Spacer(modifier = Modifier.height(20.dp))

            // SECTION 5: ABOUT
            SettingsSectionLabel(stringResource(R.string.settings_section_about))
            SettingsGroupCard {
                SettingsClickableRow(
                    title = "App Updates",
                    subtitle = "GitHub Releases · v${BuildConfig.VERSION_NAME}",
                    isMonoSubtitle = true,
                    onClick = onOpenAppUpdates,
                    testTag = "settings_app_updates_row"
                )
                SettingsDivider()
                SettingsInfoRow(
                    title = stringResource(R.string.settings_app_version),
                    subtitle = "Noise Buds Monochrome",
                    trailingText = BuildConfig.VERSION_NAME
                )
                SettingsDivider()
                SettingsInfoRow(
                    title = stringResource(R.string.settings_privacy),
                    subtitle = stringResource(R.string.settings_privacy_desc),
                    trailingText = "LOCAL"
                )
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }

    if (showMacDialog) {
        EditMacAddressDialog(
            currentMac = persisted.targetMacAddress,
            onDismiss = { showMacDialog = false },
            onSave = { newMac ->
                val valid = onUpdateMacAddress(newMac)
                if (valid) {
                    NoiseHaptics.confirm(view)
                    showMacDialog = false
                } else {
                    NoiseHaptics.reject(view)
                }
                valid
            }
        )
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            containerColor = NoiseColors.SurfaceContainer,
            titleContentColor = MaterialTheme.colorScheme.onSurface,
            textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            title = {
                Text(
                    text = "Clear cached telemetry?",
                    style = MaterialTheme.typography.titleMedium
                )
            },
            text = {
                Text(
                    text = "This removes stored Left, Right, and Charging Case percentages, raw hex logs, and local battery history.",
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        NoiseHaptics.confirm(view)
                        onClearCachedData()
                        showClearDialog = false
                    },
                    modifier = Modifier.testTag("confirm_clear_cache_button")
                ) {
                    Text(
                        text = "CLEAR",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) {
                    Text(
                        text = "CANCEL",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        )
    }
}

@Composable
private fun EditMacAddressDialog(
    currentMac: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Boolean
) {
    var input by remember { mutableStateOf(currentMac) }
    var invalidError by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = NoiseColors.SurfaceContainer,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        title = {
            Text(
                text = "Target MAC Address",
                style = MaterialTheme.typography.titleMedium
            )
        },
        text = {
            Column {
                Text(
                    text = "Scans filter on Service UUID 0x4351 and accept either this MAC or the 'Noise Air Buds Pro 6' device name when earbuds rotate addresses.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedTextField(
                    value = input,
                    onValueChange = {
                        input = it.uppercase()
                        invalidError = false
                    },
                    singleLine = true,
                    textStyle = MonoSmallStyle.copy(color = MaterialTheme.colorScheme.onSurface),
                    isError = invalidError,
                    supportingText = if (invalidError) {
                        { Text("Use format XX:XX:XX:XX:XX:XX") }
                    } else {
                        null
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = MaterialTheme.colorScheme.onSurface,
                        unfocusedBorderColor = NoiseColors.Outline,
                        cursorColor = MaterialTheme.colorScheme.onSurface
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("mac_address_input")
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (!onSave(input)) {
                        invalidError = true
                    }
                },
                modifier = Modifier.testTag("save_mac_button")
            ) {
                Text(
                    text = "SAVE",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        },
        dismissButton = {
            Row {
                TextButton(
                    onClick = {
                        input = NoiseBleDecoder.DEFAULT_MAC_ADDRESS
                        invalidError = false
                    }
                ) {
                    Text(
                        text = "DEFAULT",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = onDismiss) {
                    Text(
                        text = "CANCEL",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    )
}

@Composable
private fun SettingsSectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
    )
}

@Composable
private fun SettingsGroupCard(content: @Composable () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            content()
        }
    }
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp),
        color = NoiseColors.OutlineVariant
    )
}

@Composable
private fun SettingsSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    val view = LocalView.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clickable {
                val next = !checked
                NoiseHaptics.toggle(view, next)
                onCheckedChange(next)
            }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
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
        Switch(
            checked = checked,
            onCheckedChange = {
                NoiseHaptics.toggle(view, it)
                onCheckedChange(it)
            },
            colors = SwitchDefaults.colors(
                checkedThumbColor = NoiseColors.OnAccent,
                checkedTrackColor = NoiseColors.Accent,
                checkedBorderColor = Color.Transparent,
                uncheckedThumbColor = NoiseColors.OnSurfaceVariant,
                uncheckedTrackColor = NoiseColors.SurfaceContainerHigh,
                uncheckedBorderColor = NoiseColors.Outline
            ),
            modifier = Modifier.testTag(testTag)
        )
    }
}

@Composable
private fun SettingsClickableRow(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    testTag: String,
    isMonoSubtitle: Boolean = false
) {
    val view = LocalView.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clickable {
                NoiseHaptics.tap(view)
                onClick()
            }
            .padding(horizontal = 16.dp, vertical = 14.dp)
            .testTag(testTag),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = if (isMonoSubtitle) MonoSmallStyle else MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = title,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
private fun SettingsInfoRow(
    title: String,
    subtitle: String,
    trailingText: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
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
        Text(
            text = trailingText,
            style = MonoSmallStyle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
