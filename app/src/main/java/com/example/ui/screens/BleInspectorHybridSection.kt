package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.BluetoothSearching
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.ble.NoiseBleDecoder.ChargingState
import com.example.ble.RfcommBatteryProtocol
import com.example.ble.RfcommConnectionStatus
import com.example.ble.RfcommDiagnosticsSnapshot
import com.example.data.ComponentBatteryState
import com.example.data.ComponentPresence
import com.example.data.PersistedBudsState
import com.example.data.ReadingFreshness
import com.example.ui.NoiseBudsUiState
import com.example.ui.components.NoiseHaptics
import com.example.ui.theme.MonoMediumStyle
import com.example.ui.theme.MonoSmallStyle
import com.example.ui.theme.NoiseColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Displays the unified BLE + Classic Bluetooth RFCOMM hybrid battery result per component
 * (final percentage, charging state, presence, independent sources, freshness, and timestamps).
 */
@Composable
internal fun InspectorUnifiedResultCard(
    uiState: NoiseBudsUiState
) {
    val persisted = uiState.persisted

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("inspector_unified_result_card"),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "UNIFIED HYBRID RESULT",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(12.dp))

            UnifiedComponentRow(
                title = "Left Earbud",
                component = persisted.leftComponent,
                percentageFreshness = uiState.leftFreshness,
                chargingFreshness = uiState.leftChargingFreshness
            )
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 10.dp),
                color = NoiseColors.OutlineVariant
            )
            UnifiedComponentRow(
                title = "Right Earbud",
                component = persisted.rightComponent,
                percentageFreshness = uiState.rightFreshness,
                chargingFreshness = uiState.rightChargingFreshness
            )
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 10.dp),
                color = NoiseColors.OutlineVariant
            )
            UnifiedComponentRow(
                title = "Charging Case",
                component = persisted.caseComponent,
                percentageFreshness = uiState.caseFreshness,
                chargingFreshness = uiState.caseChargingFreshness
            )
        }
    }
}

@Composable
private fun UnifiedComponentRow(
    title: String,
    component: ComponentBatteryState,
    percentageFreshness: ReadingFreshness,
    chargingFreshness: ReadingFreshness
) {
    val pctDisplay = if (component.presence == ComponentPresence.ABSENT) {
        "Unavailable"
    } else {
        component.percentage?.let { "$it%" } ?: "--%"
    }
    val chargingDisplay = when {
        component.presence == ComponentPresence.ABSENT -> "Absent"
        component.chargingState == ChargingState.CHARGING -> "Charging"
        component.chargingState == ChargingState.NOT_CHARGING -> "Not Charging"
        else -> "Unknown"
    }
    val rawByteHex = component.rawBleValue?.let { "0x%02X".format(it and 0xFF) } ?: "--"

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "$title · $pctDisplay · $chargingDisplay",
                style = MonoMediumStyle,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(8.dp))
            PresenceChip(label = component.presence.displayLabel.uppercase())
        }

        Spacer(modifier = Modifier.height(6.dp))

        Text(
            text = "Pct: ${component.percentageSource.displayLabel} · ${percentageFreshness.name} · ${formatInspectorClock(component.percentageUpdatedAt)}",
            style = MonoSmallStyle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = "Chg: ${component.chargingSource.displayLabel} · ${chargingFreshness.name} · ${formatInspectorClock(component.chargingUpdatedAt)}",
            style = MonoSmallStyle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = "Raw BLE byte: $rawByteHex · Presence: ${formatInspectorClock(component.presenceUpdatedAt)}",
            style = MonoSmallStyle,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/**
 * Displays complete Classic Bluetooth RFCOMM & SDP diagnostic telemetry:
 * - Bluetooth Device readiness (Target MAC, BT enabled, BLUETOOTH_CONNECT, bonded state)
 * - SDP discovery state, expected vendor UUID, expected Channel 17 (DLCI 0x23), discovered UUIDs
 * - RFCOMM connection status, secure/insecure method, configured UUID, timestamps, errors
 * - Query lifecycle, raw hex frames (query / status / identification / battery), parsed telemetry
 * - Manual RFCOMM diagnostic query trigger button
 */
@Composable
internal fun InspectorRfcommDiagnosticsCard(
    rfcomm: RfcommDiagnosticsSnapshot,
    persisted: PersistedBudsState,
    isBluetoothEnabled: Boolean,
    hasBlePermissions: Boolean,
    nowMillis: Long,
    onRunRfcommQuery: () -> Unit
) {
    val view = LocalView.current
    val effectiveTargetMac = rfcomm.targetMacAddress.ifBlank { persisted.targetMacAddress }.ifBlank { "--" }
    val effectiveLastQueryAt = maxOf(rfcomm.lastQueryTimestamp, persisted.lastRfcommQueryAt)
    val effectiveLastSuccessAt = maxOf(rfcomm.lastSuccessfulQueryTimestamp, persisted.lastRfcommSuccessAt)
    val effectiveBtEnabled = if (rfcomm.lastQueryTimestamp > 0L) rfcomm.isBluetoothEnabled else isBluetoothEnabled
    val effectiveConnectPerm = if (rfcomm.lastQueryTimestamp > 0L) rfcomm.hasConnectPermission else hasBlePermissions
    val cooldownRemainingMs = rfcomm.cooldownRemainingMs(nowMillis)
    val isQueryBusy = rfcomm.connectionStatus == RfcommConnectionStatus.CONNECTING ||
        rfcomm.connectionStatus == RfcommConnectionStatus.CONNECTED ||
        rfcomm.connectionStatus == RfcommConnectionStatus.QUERYING

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("inspector_rfcomm_diagnostics_card"),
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
                    text = "CLASSIC BLUETOOTH RFCOMM",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                PresenceChip(label = rfcomm.connectionStatus.displayLabel.uppercase())
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Manual RFCOMM diagnostic query trigger
            Button(
                onClick = {
                    NoiseHaptics.confirm(view)
                    onRunRfcommQuery()
                },
                enabled = !isQueryBusy,
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("inspector_rfcomm_query_button"),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.onSurface,
                    contentColor = MaterialTheme.colorScheme.surface,
                    disabledContainerColor = NoiseColors.SurfaceContainerHigh,
                    disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.BluetoothSearching,
                    contentDescription = "Run RFCOMM battery query",
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (isQueryBusy) "QUERYING RFCOMM..." else "RUN RFCOMM QUERY",
                    style = MaterialTheme.typography.labelLarge
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            // --- BLUETOOTH DEVICE SECTION ---
            SectionSubheader(text = "BLUETOOTH DEVICE")
            RfcommKeyValueRow(label = "Target MAC", value = effectiveTargetMac)
            RfcommDivider()
            RfcommKeyValueRow(label = "Bluetooth Enabled", value = if (effectiveBtEnabled) "Yes" else "No")
            RfcommDivider()
            RfcommKeyValueRow(
                label = "BLUETOOTH_CONNECT",
                value = if (effectiveConnectPerm) "Granted" else "Denied"
            )
            RfcommDivider()
            RfcommKeyValueRow(label = "Target Bonded", value = if (rfcomm.isTargetBonded) "Yes" else "No")

            Spacer(modifier = Modifier.height(14.dp))

            // --- SDP DISCOVERY SECTION ---
            SectionSubheader(text = "SDP DISCOVERY")
            RfcommKeyValueRow(label = "Discovery Status", value = rfcomm.sdpStatus.displayLabel)
            RfcommDivider()
            RfcommKeyValueRow(
                label = "Expected UUID Found",
                value = if (rfcomm.expectedUuidFound) "Yes" else "No"
            )
            RfcommDivider()
            RfcommKeyValueRow(
                label = "Expected Channel",
                value = "${rfcomm.expectedChannel} (DLCI 0x%02X)".format(RfcommBatteryProtocol.EXPECTED_DLCI)
            )
            RfcommDivider()
            RfcommKeyValueRow(
                label = "Channel Mapping Verified",
                value = if (rfcomm.channelMappingVerified) "Yes" else "No (OS SDP resolved)"
            )
            RfcommDivider()
            RfcommKeyValueRow(
                label = "Last SDP Discovery",
                value = formatInspectorClock(rfcomm.lastDiscoveryTimestamp.takeIf { it > 0L })
            )
            Spacer(modifier = Modifier.height(8.dp))
            MonospaceDiagnosticBox(
                title = "Expected Vendor UUID",
                content = rfcomm.expectedVendorUuid
            )
            Spacer(modifier = Modifier.height(8.dp))
            MonospaceDiagnosticBox(
                title = "Discovered SDP UUIDs (${rfcomm.discoveredUuids.size})",
                content = if (rfcomm.discoveredUuids.isEmpty()) {
                    "None discovered yet"
                } else {
                    rfcomm.discoveredUuids.joinToString(separator = "\n")
                }
            )

            Spacer(modifier = Modifier.height(14.dp))

            // --- RFCOMM CONNECTION SECTION ---
            SectionSubheader(text = "RFCOMM CONNECTION")
            RfcommKeyValueRow(label = "Connection Status", value = rfcomm.connectionStatus.displayLabel)
            RfcommDivider()
            RfcommKeyValueRow(label = "Connection Method", value = rfcomm.connectionMethod.displayLabel)
            RfcommDivider()
            RfcommKeyValueRow(
                label = "Last Connection Attempt",
                value = formatInspectorClock(rfcomm.lastConnectionAttemptAt.takeIf { it > 0L })
            )
            Spacer(modifier = Modifier.height(8.dp))
            MonospaceDiagnosticBox(
                title = "Configured Service UUID",
                content = rfcomm.configuredServiceUuid
            )

            if (rfcomm.lastConnectionError.isNotBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                MonospaceDiagnosticBox(
                    title = "Last Connection Error",
                    content = rfcomm.lastConnectionError
                )
            }

            Spacer(modifier = Modifier.height(14.dp))

            // --- QUERY & FRAMES SECTION ---
            SectionSubheader(text = "QUERY & RAW FRAMES")
            RfcommKeyValueRow(
                label = "Last Query",
                value = formatInspectorClock(effectiveLastQueryAt.takeIf { it > 0L })
            )
            RfcommDivider()
            RfcommKeyValueRow(
                label = "Last Successful Query",
                value = formatInspectorClock(effectiveLastSuccessAt.takeIf { it > 0L })
            )
            RfcommDivider()
            RfcommKeyValueRow(
                label = "Query Duration",
                value = if (rfcomm.queryDurationMs > 0L) "${rfcomm.queryDurationMs} ms" else "--"
            )
            RfcommDivider()
            RfcommKeyValueRow(
                label = "Cooldown Remaining",
                value = if (cooldownRemainingMs > 0L) "${(cooldownRemainingMs + 999L) / 1000L}s" else "Ready"
            )
            RfcommDivider()
            RfcommKeyValueRow(
                label = "Consecutive Failures",
                value = rfcomm.consecutiveFailures.toString()
            )
            Spacer(modifier = Modifier.height(8.dp))
            MonospaceDiagnosticBox(
                title = "Raw Query Frame",
                content = rfcomm.rawQueryFrameHex.ifBlank { RfcommBatteryProtocol.QUERY_COMMAND_HEX }
            )
            Spacer(modifier = Modifier.height(6.dp))
            MonospaceDiagnosticBox(
                title = "Raw Status Frame",
                content = rfcomm.rawStatusFrameHex.ifBlank { "--" }
            )
            Spacer(modifier = Modifier.height(6.dp))
            MonospaceDiagnosticBox(
                title = "Raw Identification Frame",
                content = rfcomm.rawIdentificationFrameHex.ifBlank { "--" }
            )
            Spacer(modifier = Modifier.height(6.dp))
            MonospaceDiagnosticBox(
                title = "Raw Battery Response",
                content = rfcomm.rawBatteryResponseHex.ifBlank { "--" }
            )

            Spacer(modifier = Modifier.height(14.dp))

            // --- PARSED RFCOMM TELEMETRY SECTION ---
            SectionSubheader(text = "PARSED RFCOMM TELEMETRY")
            val snap = rfcomm.lastSnapshot
            RfcommKeyValueRow(
                label = "MAC Identity Validated",
                value = when {
                    snap == null -> "--"
                    snap.identityValidated -> "Yes (${snap.targetMacAddress})"
                    else -> "No"
                }
            )
            RfcommDivider()
            RfcommKeyValueRow(
                label = "RFCOMM L / R / Case %",
                value = "${formatPct(snap?.leftPercentage)} / ${formatPct(snap?.rightPercentage)} / ${formatPct(snap?.casePercentage)}"
            )
        }
    }
}

@Composable
private fun SectionSubheader(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(modifier = Modifier.height(8.dp))
}

@Composable
private fun RfcommDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(vertical = 8.dp),
        color = NoiseColors.OutlineVariant
    )
}

@Composable
private fun MonospaceDiagnosticBox(
    title: String,
    content: String
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(NoiseColors.SurfaceContainerLow)
            .border(1.dp, NoiseColors.OutlineVariant, RoundedCornerShape(10.dp))
            .padding(10.dp)
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = content,
            style = MonoSmallStyle,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun RfcommKeyValueRow(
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
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = value,
            style = MonoSmallStyle,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun PresenceChip(label: String) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(NoiseColors.SurfaceContainerLow)
            .border(1.dp, NoiseColors.Outline, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = MonoSmallStyle,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

private fun formatPct(value: Int?): String = value?.let { "$it%" } ?: "--"

private fun formatInspectorClock(timestampMillis: Long?): String {
    if (timestampMillis == null || timestampMillis <= 0L) return "--:--:--"
    return SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(timestampMillis))
}
