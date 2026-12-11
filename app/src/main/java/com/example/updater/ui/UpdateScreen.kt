package com.example.updater.ui

import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircleOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ui.components.NoiseHaptics
import com.example.ui.components.NoisePrimaryButton
import com.example.ui.components.StatusPillBadge
import com.example.ui.components.formatCompactSyncTime
import com.example.ui.theme.MonoSmallStyle
import com.example.ui.theme.NoiseColors
import com.example.updater.ApkInstaller
import com.example.updater.GitHubRelease
import com.example.updater.ReleaseChannel
import com.example.updater.UpdateStatus
import com.example.updater.VersionComparator
import java.io.File

/**
 * Monochrome OLED App Updates screen integrating GitHub Releases checks, channel selection,
 * WorkManager APK downloads, SHA-256 certificate verification, and native Android installer launch.
 */
@Composable
fun UpdateScreen(
    onBack: () -> Unit,
    updateViewModel: UpdateViewModel = viewModel()
) {
    val uiState by updateViewModel.uiState.collectAsStateWithLifecycle()
    val scrollState = rememberScrollState()
    val context = LocalContext.current
    val view = LocalView.current

    var showRepoDialog by remember { mutableStateOf(false) }

    val installResultLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        updateViewModel.onPackageInstallerReturned(result.resultCode)
    }

    val unknownSourcesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        updateViewModel.onUnknownSourcesReturned()
        val current = updateViewModel.uiState.value.status
        if (current is UpdateStatus.InstallationPending && !current.awaitingPermission) {
            runCatching {
                installResultLauncher.launch(ApkInstaller.createInstallIntent(context, current.apkFile))
            }.onFailure { err ->
                updateViewModel.onInstallerLaunchFailed(err)
            }
        }
    }

    val launchInstallFlow: (File) -> Unit = { apkFile ->
        if (updateViewModel.prepareInstall()) {
            if (ApkInstaller.canRequestPackageInstalls(context)) {
                runCatching {
                    installResultLauncher.launch(ApkInstaller.createInstallIntent(context, apkFile))
                }.onFailure { err ->
                    updateViewModel.onInstallerLaunchFailed(err)
                }
            } else {
                unknownSourcesLauncher.launch(ApkInstaller.createUnknownSourcesSettingsIntent(context))
            }
        }
    }

    LaunchedEffect(uiState.settings.isRepoConfigured) {
        if (uiState.settings.isRepoConfigured && uiState.status is UpdateStatus.Idle) {
            updateViewModel.checkForUpdates(forceRefresh = false)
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
                            .testTag("updates_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Navigate back",
                            tint = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "App Updates",
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                IconButton(
                    onClick = {
                        NoiseHaptics.confirm(view)
                        updateViewModel.checkForUpdates(forceRefresh = true)
                    },
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("updates_refresh_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "Force refresh releases",
                        tint = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Installed Version & Source Repository Card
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
                        Column {
                            Text(
                                text = "INSTALLED VERSION",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = VersionComparator.formatDisplayVersion(uiState.currentVersion),
                                style = MaterialTheme.typography.displayMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }

                        StatusPillBadge(
                            label = statusBadgeText(uiState.status),
                            isActive = uiState.status is UpdateStatus.UpdateAvailable ||
                                uiState.status is UpdateStatus.DownloadCompleted,
                            isPulsing = uiState.status is UpdateStatus.Checking ||
                                uiState.status is UpdateStatus.Downloading
                        )
                    }

                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 12.dp),
                        color = NoiseColors.OutlineVariant
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable {
                                NoiseHaptics.tap(view)
                                showRepoDialog = true
                            }
                            .padding(vertical = 4.dp)
                            .testTag("updates_edit_repo_row"),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "GitHub Repository",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = uiState.settings.fullRepoSlug,
                                style = MonoSmallStyle,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Icon(
                            imageVector = Icons.Rounded.Edit,
                            contentDescription = "Edit GitHub repository",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Dynamic Status Card covering all 9 required states
            UpdateStatePanel(
                status = uiState.status,
                lastCheckedMillis = uiState.settings.lastCheckedAtMillis,
                onCheckNow = { updateViewModel.checkForUpdates(forceRefresh = true) },
                onDownload = { release, asset -> updateViewModel.startDownload(release, asset) },
                onCancelDownload = { updateViewModel.cancelDownload() },
                onRetry = { updateViewModel.retry() },
                onInstall = launchInstallFlow,
                onConfigureRepo = { showRepoDialog = true }
            )

            Spacer(modifier = Modifier.height(18.dp))

            // Release Channel & Automatic Update Check Preferences
            Text(
                text = "UPDATE PREFERENCES",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
            )

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "Release Channel",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ReleaseChannel.entries.forEach { channel ->
                                val selected = uiState.settings.channel == channel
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
                                            updateViewModel.setReleaseChannel(channel)
                                        }
                                        .padding(vertical = 10.dp)
                                        .testTag("channel_${channel.name.lowercase()}"),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = channel.label,
                                        style = MaterialTheme.typography.labelMedium,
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

                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        color = NoiseColors.OutlineVariant
                    )

                    UpdateToggleRow(
                        title = "Check on startup",
                        subtitle = "Respects 15-minute release cache",
                        checked = uiState.settings.autoCheckOnStartup,
                        onCheckedChange = { updateViewModel.setAutoCheckOnStartup(it) },
                        testTag = "update_startup_check_switch"
                    )

                    HorizontalDivider(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        color = NoiseColors.OutlineVariant
                    )

                    UpdateToggleRow(
                        title = "Notify when update available",
                        subtitle = "Low-priority notification on new releases",
                        checked = uiState.settings.notifyOnUpdate,
                        onCheckedChange = { updateViewModel.setNotifyOnUpdate(it) },
                        testTag = "update_notify_switch"
                    )
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }

    if (showRepoDialog) {
        EditRepositoryDialog(
            currentOwner = uiState.settings.githubOwner,
            currentRepo = uiState.settings.githubRepo,
            onDismiss = { showRepoDialog = false },
            onSave = { owner, repo ->
                val saved = updateViewModel.saveRepository(owner, repo)
                if (saved) {
                    NoiseHaptics.confirm(view)
                    showRepoDialog = false
                } else {
                    NoiseHaptics.reject(view)
                }
                saved
            }
        )
    }
}

@Composable
private fun UpdateStatePanel(
    status: UpdateStatus,
    lastCheckedMillis: Long,
    onCheckNow: () -> Unit,
    onDownload: (GitHubRelease, com.example.updater.GitHubAsset) -> Unit,
    onCancelDownload: () -> Unit,
    onRetry: () -> Unit,
    onInstall: (File) -> Unit,
    onConfigureRepo: () -> Unit
) {
    val context = LocalContext.current
    val view = LocalView.current

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("update_status_panel"),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            when (status) {
                is UpdateStatus.Idle -> {
                    Text(
                        text = "Ready to check GitHub Releases",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = if (lastCheckedMillis > 0L) {
                            "Last checked ${formatCompactSyncTime(lastCheckedMillis, System.currentTimeMillis())}"
                        } else {
                            "Public repository releases are cached for 15 minutes."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    NoisePrimaryButton(
                        text = "CHECK FOR UPDATES",
                        onClick = onCheckNow,
                        testTagName = "check_updates_button"
                    )
                }

                is UpdateStatus.Checking -> {
                    Text(
                        text = "Checking for updates…",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(CircleShape),
                        color = MaterialTheme.colorScheme.onSurface,
                        trackColor = NoiseColors.SurfaceContainerHigh
                    )
                }

                is UpdateStatus.NoUpdatesAvailable -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircleOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "You're up to date",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = buildString {
                            append("Current: ${VersionComparator.formatDisplayVersion(status.currentVersion)}")
                            status.latestCheckedVersion?.let {
                                append(" · Latest: ${VersionComparator.formatDisplayVersion(it)}")
                            }
                            if (status.fromCache) append(" (cached)")
                        },
                        style = MonoSmallStyle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    NoisePrimaryButton(
                        text = "CHECK AGAIN",
                        onClick = onCheckNow,
                        testTagName = "recheck_updates_button"
                    )
                }

                is UpdateStatus.UpdateAvailable -> {
                    ReleaseSummaryBlock(release = status.release)
                    Spacer(modifier = Modifier.height(10.dp))
                    val sizeText = Formatter.formatShortFileSize(context, status.selectedAsset.sizeBytes)
                    Text(
                        text = "Package: ${status.selectedAsset.name} ($sizeText)",
                        style = MonoSmallStyle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    NoisePrimaryButton(
                        text = "DOWNLOAD UPDATE",
                        onClick = { onDownload(status.release, status.selectedAsset) },
                        testTagName = "download_update_button"
                    )
                }

                is UpdateStatus.Downloading -> {
                    ReleaseSummaryBlock(release = status.release)
                    Spacer(modifier = Modifier.height(14.dp))
                    LinearProgressIndicator(
                        progress = { status.progressFraction.coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(CircleShape),
                        color = MaterialTheme.colorScheme.onSurface,
                        trackColor = NoiseColors.SurfaceContainerHigh
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    val downloadedTxt = Formatter.formatShortFileSize(context, status.bytesDownloaded)
                    val totalTxt = if (status.totalBytes > 0L) {
                        Formatter.formatShortFileSize(context, status.totalBytes)
                    } else {
                        "..."
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Downloading… ${(status.progressFraction * 100).toInt()}%",
                            style = MonoSmallStyle,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "$downloadedTxt / $totalTxt",
                            style = MonoSmallStyle,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.height(14.dp))
                    TextButton(
                        onClick = {
                            NoiseHaptics.tap(view)
                            onCancelDownload()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .minimumInteractiveComponentSize()
                            .testTag("cancel_download_button")
                    ) {
                        Text(
                            text = "CANCEL DOWNLOAD",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                is UpdateStatus.DownloadCompleted -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.Shield,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Verified & Ready to Install",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Package ID and signing certificate SHA-256 matched.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    NoisePrimaryButton(
                        text = "INSTALL UPDATE",
                        onClick = { onInstall(status.apkFile) },
                        testTagName = "install_update_button"
                    )
                }

                is UpdateStatus.VerificationFailed -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.WarningAmber,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Verification Failed",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = status.reason,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    NoisePrimaryButton(
                        text = "RETRY CHECK",
                        onClick = onCheckNow,
                        testTagName = "verification_retry_button"
                    )
                }

                is UpdateStatus.InstallationPending -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.SystemUpdate,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (status.awaitingPermission) {
                                "Allow App Installations"
                            } else {
                                "Installation Pending"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = if (status.awaitingPermission) {
                            "Enable 'Install unknown apps' for Noise Buds in Android Settings to continue."
                        } else {
                            "Confirm the update prompt in Android's native package installer."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    NoisePrimaryButton(
                        text = if (status.awaitingPermission) "GRANT & INSTALL" else "OPEN INSTALLER",
                        onClick = { onInstall(status.apkFile) },
                        testTagName = "open_installer_button"
                    )
                }

                is UpdateStatus.InstallationCancelled -> {
                    Text(
                        text = "Installation Cancelled",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "The verified APK for ${status.release.tagName} is still cached locally.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    NoisePrimaryButton(
                        text = "INSTALL UPDATE",
                        onClick = { onInstall(status.apkFile) },
                        testTagName = "reinstall_update_button"
                    )
                }

                is UpdateStatus.UpdateFailed -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.WarningAmber,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "Update Failed",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = status.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    if (status.canRetry) {
                        NoisePrimaryButton(
                            text = "RETRY",
                            onClick = onRetry,
                            testTagName = "retry_update_button"
                        )
                    } else {
                        NoisePrimaryButton(
                            text = "CONFIGURE REPOSITORY",
                            onClick = onConfigureRepo,
                            testTagName = "configure_repo_button"
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ReleaseSummaryBlock(release: GitHubRelease) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = release.title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = VersionComparator.formatDisplayVersion(release.tagName),
                style = MonoSmallStyle,
                color = MaterialTheme.colorScheme.onSurface
            )
        }

        if (release.publishedAt.isNotBlank()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Released ${release.publishedAt.take(10)}",
                style = MonoSmallStyle,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (release.changelog.isNotBlank()) {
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
                    text = release.changelog.trim(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun UpdateToggleRow(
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
private fun EditRepositoryDialog(
    currentOwner: String,
    currentRepo: String,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Boolean
) {
    var owner by remember { mutableStateOf(currentOwner) }
    var repo by remember { mutableStateOf(currentRepo.ifBlank { "noise-buds-air-pro-6" }) }
    var errorText by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = NoiseColors.SurfaceContainer,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        title = {
            Text(
                text = "GitHub Repository",
                style = MaterialTheme.typography.titleMedium
            )
        },
        text = {
            Column {
                Text(
                    text = "Set the public GitHub owner and repository name used for release checks.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(12.dp))
                OutlinedTextField(
                    value = owner,
                    onValueChange = {
                        owner = it
                        errorText = null
                    },
                    label = { Text("GitHub Username / Owner") },
                    singleLine = true,
                    textStyle = MonoSmallStyle.copy(color = MaterialTheme.colorScheme.onSurface),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = MaterialTheme.colorScheme.onSurface,
                        unfocusedBorderColor = NoiseColors.Outline,
                        cursorColor = MaterialTheme.colorScheme.onSurface
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("repo_owner_input")
                )
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedTextField(
                    value = repo,
                    onValueChange = {
                        repo = it
                        errorText = null
                    },
                    label = { Text("Repository Name") },
                    singleLine = true,
                    textStyle = MonoSmallStyle.copy(color = MaterialTheme.colorScheme.onSurface),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = MaterialTheme.colorScheme.onSurface,
                        unfocusedBorderColor = NoiseColors.Outline,
                        cursorColor = MaterialTheme.colorScheme.onSurface
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("repo_name_input")
                )
                errorText?.let { msg ->
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (!onSave(owner, repo)) {
                        errorText = "Enter valid GitHub owner and repository slugs."
                    }
                },
                modifier = Modifier.testTag("save_repo_button")
            ) {
                Text(
                    text = "SAVE",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text = "CANCEL",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    )
}

private fun statusBadgeText(status: UpdateStatus): String = when (status) {
    is UpdateStatus.Idle -> "Idle"
    is UpdateStatus.Checking -> "Checking"
    is UpdateStatus.NoUpdatesAvailable -> "Up to date"
    is UpdateStatus.UpdateAvailable -> "Update available"
    is UpdateStatus.Downloading -> "Downloading"
    is UpdateStatus.DownloadCompleted -> "Verified"
    is UpdateStatus.VerificationFailed -> "Rejected"
    is UpdateStatus.InstallationPending -> "Installing"
    is UpdateStatus.InstallationCancelled -> "Cancelled"
    is UpdateStatus.UpdateFailed -> "Error"
}
