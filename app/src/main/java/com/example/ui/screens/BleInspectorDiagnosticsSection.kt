package com.example.ui.screens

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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.ble.BleDiagnosticsSnapshot
import com.example.ble.BleScannerDiagnosticsSnapshot
import com.example.ble.ScannerLifecycleState
import com.example.ble.StageStatus
import com.example.ui.components.NoiseHaptics
import com.example.ui.theme.MonoSmallStyle
import com.example.ui.theme.NoiseColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun InspectorPipelineDiagnosticsSection(
    diagnostics: BleDiagnosticsSnapshot,
    scannerDiagnostics: BleScannerDiagnosticsSnapshot = BleScannerDiagnosticsSnapshot(),
    configuredMac: String,
    detectedMac: String,
    hasMacMismatch: Boolean,
    onAdoptDetectedMac: () -> Unit
) {
    val view = LocalView.current
    var logsExpanded by rememberSaveable { mutableStateOf(false) }
    val logChevronRotation by animateFloatAsState(
        targetValue = if (logsExpanded) 180f else 0f,
        label = "logs_accordion_chevron"
    )

    if (hasMacMismatch) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("inspector_mac_mismatch_card"),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurfaceVariant)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "ROTATING MAC DETECTED",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Configured MAC $configuredMac did not match detected MAC $detectedMac. Telemetry was accepted via 'Noise Air Buds Pro 6' name fallback.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(10.dp))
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
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                        .testTag("inspector_adopt_mac_button"),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "USE DETECTED MAC ($detectedMac)",
                        style = MonoSmallStyle,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(14.dp))
    }

    if (diagnostics.lastRejectionReason.isNotBlank()) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("inspector_rejection_banner"),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, NoiseColors.Outline)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "LAST REJECTION REASON",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = diagnostics.lastRejectionReason,
                    style = MonoSmallStyle,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
        Spacer(modifier = Modifier.height(14.dp))
    }

    if (diagnostics.unknownReadings.isNotEmpty()) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("inspector_unknown_tlv_card"),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, NoiseColors.Outline)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "UNKNOWN / UNVERIFIED TLV VALUES (${diagnostics.unknownReadings.size})",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(10.dp))
                diagnostics.unknownReadings.take(6).forEachIndexed { idx, unknown ->
                    if (idx > 0) {
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 8.dp),
                            color = NoiseColors.OutlineVariant
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${unknown.componentName} · Tag ${unknown.tagHex} = ${unknown.valueHex}",
                            style = MonoSmallStyle,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = formatDiagnosticTime(unknown.packetTimestampMillis),
                            style = MonoSmallStyle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "${unknown.status.name} · ${unknown.note}",
                        style = MonoSmallStyle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(14.dp))
    }

    InspectorScannerLifecycleCard(scannerDiagnostics = scannerDiagnostics)

    Spacer(modifier = Modifier.height(14.dp))

    // 10-Stage Live Pipeline Breakdown
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("inspector_pipeline_stages"),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "10-STAGE BLE PIPELINE TRACE",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(12.dp))

            diagnostics.stages.forEachIndexed { index, entry ->
                if (index > 0) {
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 8.dp),
                        color = NoiseColors.OutlineVariant
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 10.dp)
                    ) {
                        Text(
                            text = "${entry.stage.number}. ${entry.stage.title}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = entry.detail,
                            style = MonoSmallStyle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    StageBadge(status = entry.status)
                }
            }
        }
    }

    Spacer(modifier = Modifier.height(14.dp))

    // Collapsible Recent Scan Attempt Log
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("inspector_recent_logs"),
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
                        logsExpanded = !logsExpanded
                    }
                    .padding(horizontal = 16.dp, vertical = 14.dp)
                    .testTag("recent_logs_accordion_header"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "RECENT SCAN ATTEMPT LOG (${diagnostics.recentLogs.size})",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Icon(
                    imageVector = Icons.Rounded.ExpandMore,
                    contentDescription = if (logsExpanded) "Collapse recent scan logs" else "Expand recent scan logs",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(20.dp)
                        .rotate(logChevronRotation)
                )
            }

            AnimatedVisibility(
                visible = logsExpanded,
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                ) {
                    HorizontalDivider(color = NoiseColors.OutlineVariant)
                    Spacer(modifier = Modifier.height(10.dp))
                    if (diagnostics.recentLogs.isEmpty()) {
                        Text(
                            text = "No scan attempts recorded yet. Tap Refresh to capture live 0x4351 stages.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        diagnostics.recentLogs.forEachIndexed { idx, log ->
                            if (idx > 0) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(vertical = 8.dp),
                                    color = NoiseColors.OutlineVariant
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "${formatDiagnosticTime(log.timestampMillis)} · S${log.stage.number}",
                                    style = MonoSmallStyle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                StageBadge(status = log.status)
                            }
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = log.message,
                                style = MonoSmallStyle,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InspectorScannerLifecycleCard(
    scannerDiagnostics: BleScannerDiagnosticsSnapshot
) {
    val view = LocalView.current
    var traceExpanded by rememberSaveable { mutableStateOf(false) }
    val traceChevronRotation by animateFloatAsState(
        targetValue = if (traceExpanded) 180f else 0f,
        label = "scanner_trace_chevron"
    )

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("inspector_scanner_lifecycle_card"),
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
                    text = "BLE SCANNER LIFECYCLE",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                ScannerStateBadge(state = scannerDiagnostics.lifecycleState)
            }

            Spacer(modifier = Modifier.height(10.dp))

            ScannerDiagRow(
                label = "Active Session",
                value = if (scannerDiagnostics.activeSessionId > 0L) {
                    "#${scannerDiagnostics.activeSessionId} · ${scannerDiagnostics.activeCaller?.label ?: "--"} (${scannerDiagnostics.activeMode?.name ?: "--"})"
                } else {
                    "None"
                }
            )
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 7.dp),
                color = NoiseColors.OutlineVariant
            )
            ScannerDiagRow(
                label = "Callback",
                value = scannerDiagnostics.activeCallbackId.ifBlank { "--" }
            )
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 7.dp),
                color = NoiseColors.OutlineVariant
            )
            ScannerDiagRow(
                label = "Last Registration",
                value = "${scannerDiagnostics.lastRegistrationResult} (attempt #${scannerDiagnostics.lastAttemptNumber})"
            )
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 7.dp),
                color = NoiseColors.OutlineVariant
            )
            ScannerDiagRow(
                label = "Last Error Code",
                value = scannerDiagnostics.lastErrorCode?.let { code ->
                    val cat = scannerDiagnostics.lastFailureCategory?.displayLabel ?: "Error"
                    "$code · $cat"
                } ?: (scannerDiagnostics.lastFailureCategory?.displayLabel ?: "None")
            )
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 7.dp),
                color = NoiseColors.OutlineVariant
            )
            ScannerDiagRow(
                label = "Cleanup / Recovery",
                value = "${scannerDiagnostics.lastCleanupResult} · Recovery=${scannerDiagnostics.lastRecoveryResult}"
            )

            if (scannerDiagnostics.lastDiagnosticExplanation.isNotBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(NoiseColors.SurfaceContainerLow)
                        .border(1.dp, NoiseColors.OutlineVariant, RoundedCornerShape(10.dp))
                        .padding(10.dp)
                        .testTag("inspector_scanner_diagnosis_box")
                ) {
                    Text(
                        text = scannerDiagnostics.lastDiagnosticExplanation,
                        style = MonoSmallStyle,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            if (scannerDiagnostics.recentTransitions.isNotEmpty()) {
                Spacer(modifier = Modifier.height(10.dp))
                HorizontalDivider(color = NoiseColors.OutlineVariant)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .clickable {
                            NoiseHaptics.tap(view)
                            traceExpanded = !traceExpanded
                        }
                        .padding(top = 8.dp)
                        .testTag("scanner_trace_accordion_header"),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "SCANNER TRANSITION TRACE (${scannerDiagnostics.recentTransitions.size})",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Icon(
                        imageVector = Icons.Rounded.ExpandMore,
                        contentDescription = if (traceExpanded) "Collapse scanner trace" else "Expand scanner trace",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .size(18.dp)
                            .rotate(traceChevronRotation)
                    )
                }

                AnimatedVisibility(
                    visible = traceExpanded,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut()
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        scannerDiagnostics.recentTransitions.take(10).forEachIndexed { idx, ev ->
                            if (idx > 0) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(vertical = 6.dp),
                                    color = NoiseColors.OutlineVariant
                                )
                            } else {
                                Spacer(modifier = Modifier.height(6.dp))
                            }
                            val errPart = ev.errorCode?.let { " err=$it" } ?: ""
                            Text(
                                text = "${formatDiagnosticTime(ev.timestampMillis)} · #${ev.sessionId} ${ev.caller.label}/${ev.mode.name} → ${ev.lifecycleState.name}",
                                style = MonoSmallStyle,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "att=${ev.attemptNumber} reg=${ev.registrationResult}$errPart clean=${ev.cleanupResult} rec=${ev.recoveryResult} bt=${ev.bluetoothEnabled} perm=${ev.permissionsGranted} scan=${ev.scannerAvailable}",
                                style = MonoSmallStyle,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (ev.detail.isNotBlank()) {
                                Text(
                                    text = ev.detail,
                                    style = MonoSmallStyle,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ScannerDiagRow(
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
            color = MaterialTheme.colorScheme.onSurfaceVariant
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
private fun ScannerStateBadge(state: ScannerLifecycleState) {
    val borderColor = when (state) {
        ScannerLifecycleState.SCANNING -> MaterialTheme.colorScheme.onSurface
        ScannerLifecycleState.FAILED -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> NoiseColors.OutlineVariant
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(NoiseColors.SurfaceContainerLow)
            .border(1.dp, borderColor, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = state.name,
            style = MonoSmallStyle,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun StageBadge(status: StageStatus) {
    val (label, borderColor, textColor) = when (status) {
        StageStatus.PASSED -> Triple("PASS", MaterialTheme.colorScheme.onSurface, MaterialTheme.colorScheme.onSurface)
        StageStatus.FAILED -> Triple("FAIL", MaterialTheme.colorScheme.onSurfaceVariant, MaterialTheme.colorScheme.onSurface)
        StageStatus.SKIPPED -> Triple("SKIP", NoiseColors.OutlineVariant, MaterialTheme.colorScheme.onSurfaceVariant)
        StageStatus.PENDING -> Triple("WAIT", NoiseColors.OutlineVariant, MaterialTheme.colorScheme.onSurfaceVariant)
    }

    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(NoiseColors.SurfaceContainerLow)
            .border(1.dp, borderColor, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = MonoSmallStyle,
            color = textColor
        )
    }
}

private fun formatDiagnosticTime(timestampMillis: Long): String {
    if (timestampMillis <= 0L) return "--:--:--"
    return SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(timestampMillis))
}
