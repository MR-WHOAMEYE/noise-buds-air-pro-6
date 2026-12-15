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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.ble.HfpTelemetrySnapshot
import com.example.ble.NoiseBleDecoder.ChargingState
import com.example.data.ComponentBatteryState
import com.example.data.ComponentPresence
import com.example.data.ReadingFreshness
import com.example.ui.NoiseBudsUiState
import com.example.ui.theme.MonoMediumStyle
import com.example.ui.theme.MonoSmallStyle
import com.example.ui.theme.NoiseColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Displays the unified BLE + Classic Bluetooth HFP hybrid battery result per component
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
 * Displays optional Classic Bluetooth HFP status, bonded/connected state, overall & component
 * metadata values, and explicit Android SDK API restriction details.
 */
@Composable
internal fun InspectorHfpDiagnosticsCard(
    hfpSnapshot: HfpTelemetrySnapshot
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("inspector_hfp_diagnostics_card"),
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
                    text = "CLASSIC BLUETOOTH HFP (OPTIONAL)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                PresenceChip(label = hfpSnapshot.status.displayLabel.uppercase())
            }

            Spacer(modifier = Modifier.height(12.dp))

            HfpKeyValueRow(
                label = "Target Bonded",
                value = if (hfpSnapshot.isTargetBonded) "Yes" else "No"
            )
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 8.dp),
                color = NoiseColors.OutlineVariant
            )
            HfpKeyValueRow(
                label = "Headset HFP Connected",
                value = when (hfpSnapshot.isTargetConnected) {
                    true -> "Connected"
                    false -> "Disconnected"
                    null -> "Unknown"
                }
            )
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 8.dp),
                color = NoiseColors.OutlineVariant
            )
            HfpKeyValueRow(
                label = "Overall HFP Battery",
                value = hfpSnapshot.overallBatteryPercent?.let { "$it%" } ?: "--"
            )
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 8.dp),
                color = NoiseColors.OutlineVariant
            )
            HfpKeyValueRow(
                label = "Metadata L / R / Case %",
                value = "${formatPct(hfpSnapshot.leftBatteryPercent)} / ${formatPct(hfpSnapshot.rightBatteryPercent)} / ${formatPct(hfpSnapshot.caseBatteryPercent)}"
            )
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 8.dp),
                color = NoiseColors.OutlineVariant
            )
            HfpKeyValueRow(
                label = "Metadata L / R / Case Chg",
                value = "${formatChargeBool(hfpSnapshot.leftCharging)} / ${formatChargeBool(hfpSnapshot.rightCharging)} / ${formatChargeBool(hfpSnapshot.caseCharging)}"
            )
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 8.dp),
                color = NoiseColors.OutlineVariant
            )
            HfpKeyValueRow(
                label = "Battery Broadcast API",
                value = hfpSnapshot.batteryBroadcastAccess.displayLabel
            )
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 8.dp),
                color = NoiseColors.OutlineVariant
            )
            HfpKeyValueRow(
                label = "getBatteryLevel() API",
                value = hfpSnapshot.getBatteryLevelAccess.displayLabel
            )
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 8.dp),
                color = NoiseColors.OutlineVariant
            )
            HfpKeyValueRow(
                label = "getMetadata(10..15) API",
                value = hfpSnapshot.metadataApiAccess.displayLabel
            )
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 8.dp),
                color = NoiseColors.OutlineVariant
            )
            HfpKeyValueRow(
                label = "Vendor AT Events API",
                value = hfpSnapshot.vendorAtEventAccess.displayLabel
            )
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 8.dp),
                color = NoiseColors.OutlineVariant
            )
            HfpKeyValueRow(
                label = "Last HFP Check",
                value = formatInspectorClock(hfpSnapshot.lastPolledAt.takeIf { it > 0L })
            )

            if (hfpSnapshot.lastError.isNotBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(NoiseColors.SurfaceContainerLow)
                        .border(1.dp, NoiseColors.OutlineVariant, RoundedCornerShape(10.dp))
                        .padding(10.dp)
                ) {
                    Text(
                        text = hfpSnapshot.lastError,
                        style = MonoSmallStyle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun HfpKeyValueRow(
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

private fun formatChargeBool(value: Boolean?): String = when (value) {
    true -> "Chg"
    false -> "No"
    null -> "--"
}

private fun formatInspectorClock(timestampMillis: Long?): String {
    if (timestampMillis == null || timestampMillis <= 0L) return "--:--:--"
    return SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(timestampMillis))
}
