package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Refresh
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ble.NoiseBleDecoder
import com.example.ui.NoiseBudsUiState
import com.example.ui.components.NoiseHaptics
import com.example.ui.theme.MonoMediumStyle
import com.example.ui.theme.MonoSmallStyle
import com.example.ui.theme.NoiseColors

/**
 * SCREEN 08 — RAW BLE INSPECTOR
 * Professional monochrome technical diagnostic tool displaying 0x4351 decoded TLV pairs,
 * compact monospaced hex service payload, and collapsible RAW ADVERTISEMENT DATA section.
 */
@Composable
fun BleInspectorScreen(
    uiState: NoiseBudsUiState,
    onBack: () -> Unit,
    onTriggerScan: () -> Unit,
    onTriggerRfcommQuery: () -> Unit = {},
    onAdoptDetectedMac: () -> Unit = {}
) {
    val scrollState = rememberScrollState()
    val context = LocalContext.current
    val view = LocalView.current
    val persisted = uiState.persisted

    var rawExpanded by rememberSaveable { mutableStateOf(false) }
    var copiedNotice by remember { mutableStateOf(false) }

    val chevronRotation by animateFloatAsState(
        targetValue = if (rawExpanded) 180f else 0f,
        label = "raw_accordion_chevron"
    )

    val activePacket = remember(persisted.lastServicePayloadHex, persisted.lastRawAdvertisementHex) {
        if (persisted.lastServicePayloadHex.isBlank()) {
            null
        } else {
            val bytes = NoiseBleDecoder.hexStringToByteArray(persisted.lastServicePayloadHex)
            NoiseBleDecoder.decodeServiceData(
                serviceData = bytes,
                rawAdvertisementBytes = NoiseBleDecoder.hexStringToByteArray(persisted.lastRawAdvertisementHex)
                    .takeIf { it.isNotEmpty() }
            )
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
                .verticalScroll(scrollState)
                .padding(horizontal = 20.dp, vertical = 12.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = {
                            NoiseHaptics.tap(view)
                            onBack()
                        },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("inspector_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.detail_back_cd),
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.inspector_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                IconButton(
                    onClick = {
                        NoiseHaptics.confirm(view)
                        onTriggerScan()
                    },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("inspector_scan_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "Scan for BLE packet",
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Device & UUID technical metadata panel
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    InspectorMetaRow(
                        label = stringResource(R.string.inspector_device_label),
                        value = (activePacket?.parsedDeviceName ?: persisted.deviceName).ifBlank { "--" }
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 10.dp),
                        color = NoiseColors.OutlineVariant
                    )
                    InspectorMetaRow(
                        label = stringResource(R.string.inspector_service_uuid_label),
                        value = "${NoiseBleDecoder.SERVICE_UUID_SHORT_HEX} (${NoiseBleDecoder.SERVICE_UUID_STRING.take(8)}...)"
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 10.dp),
                        color = NoiseColors.OutlineVariant
                    )
                    InspectorMetaRow(
                        label = "Configured MAC",
                        value = persisted.targetMacAddress.ifBlank { "--" }
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 10.dp),
                        color = NoiseColors.OutlineVariant
                    )
                    InspectorMetaRow(
                        label = "Detected MAC",
                        value = when {
                            persisted.detectedMacAddress.isNotBlank() && persisted.hasMacMismatch ->
                                "${persisted.detectedMacAddress} (Name Match)"
                            persisted.detectedMacAddress.isNotBlank() ->
                                persisted.detectedMacAddress
                            uiState.diagnostics.lastCandidateMac.isNotBlank() ->
                                "${uiState.diagnostics.lastCandidateMac} (Candidate)"
                            else -> "--"
                        }
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 10.dp),
                        color = NoiseColors.OutlineVariant
                    )
                    InspectorMetaRow(
                        label = "Header Validation",
                        value = activePacket?.let {
                            "Valid · Flag 0x%02X".format(it.headerFlagByte)
                        } ?: "--"
                    )
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 10.dp),
                        color = NoiseColors.OutlineVariant
                    )
                    InspectorMetaRow(
                        label = stringResource(R.string.inspector_rssi_label),
                        value = (persisted.lastRssi ?: uiState.diagnostics.lastCandidateRssi)
                            ?.let { "$it dBm" } ?: "--"
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            InspectorUnifiedResultCard(uiState = uiState)

            Spacer(modifier = Modifier.height(14.dp))

            InspectorRfcommDiagnosticsCard(
                rfcomm = uiState.rfcommDiagnostics,
                persisted = persisted,
                isBluetoothEnabled = uiState.isBluetoothEnabled,
                hasBlePermissions = uiState.hasBlePermissions,
                nowMillis = uiState.nowMillis,
                onRunRfcommQuery = onTriggerRfcommQuery
            )

            Spacer(modifier = Modifier.height(14.dp))

            InspectorPipelineDiagnosticsSection(
                diagnostics = uiState.diagnostics,
                scannerDiagnostics = uiState.scannerDiagnostics,
                configuredMac = persisted.targetMacAddress,
                detectedMac = persisted.detectedMacAddress,
                hasMacMismatch = persisted.hasMacMismatch,
                onAdoptDetectedMac = onAdoptDetectedMac
            )

            Spacer(modifier = Modifier.height(14.dp))

            // Decoded TLV Values panel
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.inspector_decoded_section),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    if (activePacket == null) {
                        Text(
                            text = stringResource(R.string.inspector_no_packet),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        activePacket.tlvEntries.forEachIndexed { idx, entry ->
                            if (idx > 0) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(vertical = 9.dp),
                                    color = NoiseColors.OutlineVariant
                                )
                            }
                            val pctDisplay = when (entry.status) {
                                NoiseBleDecoder.DecodeStatus.VALID_READING ->
                                    "${entry.percentage}% · Not Charging · ${entry.presence.displayLabel}"
                                NoiseBleDecoder.DecodeStatus.CHARGING_STATUS_ONLY ->
                                    "--% · Charging (Status Only) · ${entry.presence.displayLabel}"
                                NoiseBleDecoder.DecodeStatus.ABSENT_COMPONENT ->
                                    "Absent · Not Charging"
                                NoiseBleDecoder.DecodeStatus.UNKNOWN_VALUE ->
                                    "UNKNOWN_VALUE (0x%02X)".format(entry.rawValue)
                                NoiseBleDecoder.DecodeStatus.ABSENT ->
                                    "TAG OMITTED"
                            }

                            Column(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "0x%02X → %s: %s".format(entry.tag, entry.componentName, pctDisplay),
                                        style = MonoMediumStyle,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "0x%02X".format(entry.rawValue),
                                        style = MonoSmallStyle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (entry.note.isNotBlank()) {
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = entry.note,
                                        style = MonoSmallStyle,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // 0x4351 Service Data Hex Panel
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
                            text = stringResource(R.string.inspector_payload_section),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        if (activePacket != null) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        NoiseHaptics.confirm(view)
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cm.setPrimaryClip(
                                            ClipData.newPlainText(
                                                "Noise 0x4351 Payload",
                                                activePacket.servicePayloadHex
                                            )
                                        )
                                        copiedNotice = true
                                    }
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                                    .testTag("copy_hex_button"),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentCopy,
                                    contentDescription = "Copy hex payload",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = if (copiedNotice) {
                                        stringResource(R.string.inspector_copied)
                                    } else {
                                        stringResource(R.string.inspector_copy_hex)
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(NoiseColors.SurfaceContainerLow)
                            .border(1.dp, NoiseColors.OutlineVariant, RoundedCornerShape(10.dp))
                            .padding(12.dp)
                    ) {
                        Text(
                            text = activePacket?.servicePayloadHex?.ifBlank { "--" } ?: "--",
                            style = MonoSmallStyle,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Collapsible RAW ADVERTISEMENT DATA section
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .minimumInteractiveComponentSize()
                            .clickable {
                                NoiseHaptics.tap(view)
                                rawExpanded = !rawExpanded
                            }
                            .padding(horizontal = 16.dp, vertical = 14.dp)
                            .testTag("raw_adv_accordion_header"),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.inspector_raw_adv_section),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Icon(
                            imageVector = Icons.Rounded.ExpandMore,
                            contentDescription = if (rawExpanded) "Collapse raw advertisement data" else "Expand raw advertisement data",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .size(20.dp)
                                .rotate(chevronRotation)
                        )
                    }

                    AnimatedVisibility(
                        visible = rawExpanded,
                        enter = expandVertically() + fadeIn(),
                        exit = shrinkVertically() + fadeOut()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                        ) {
                            HorizontalDivider(color = NoiseColors.OutlineVariant)
                            Spacer(modifier = Modifier.height(12.dp))
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(NoiseColors.SurfaceContainerLow)
                                    .border(1.dp, NoiseColors.OutlineVariant, RoundedCornerShape(10.dp))
                                    .padding(12.dp)
                            ) {
                                Text(
                                    text = activePacket?.rawAdvertisementHex?.ifBlank { "No raw frame captured yet." }
                                        ?: "No raw frame captured yet.",
                                    style = MonoSmallStyle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))
        }
    }
}

@Composable
private fun InspectorMetaRow(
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
