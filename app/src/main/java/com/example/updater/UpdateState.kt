package com.example.updater

import java.io.File

enum class ReleaseChannel(val label: String) {
    STABLE("Stable"),
    NIGHTLY("Nightly / Beta")
}

data class GitHubAsset(
    val id: Long,
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val contentType: String
)

data class GitHubRelease(
    val id: Long,
    val tagName: String,
    val title: String,
    val changelog: String,
    val publishedAt: String,
    val isDraft: Boolean,
    val isPrerelease: Boolean,
    val htmlUrl: String,
    val assets: List<GitHubAsset>
)

data class UpdateCheckMetadata(
    val currentVersion: String,
    val availableVersion: String?,
    val release: GitHubRelease?,
    val selectedAsset: GitHubAsset?,
    val fromCache: Boolean,
    val checkedAtMillis: Long
)

sealed interface UpdateStatus {
    data object Idle : UpdateStatus
    data object Checking : UpdateStatus

    data class NoUpdatesAvailable(
        val currentVersion: String,
        val latestCheckedVersion: String?,
        val fromCache: Boolean,
        val checkedAtMillis: Long
    ) : UpdateStatus

    data class UpdateAvailable(
        val currentVersion: String,
        val release: GitHubRelease,
        val selectedAsset: GitHubAsset,
        val fromCache: Boolean
    ) : UpdateStatus

    data class Downloading(
        val currentVersion: String,
        val release: GitHubRelease,
        val asset: GitHubAsset,
        val bytesDownloaded: Long,
        val totalBytes: Long,
        val progressFraction: Float
    ) : UpdateStatus

    data class DownloadCompleted(
        val currentVersion: String,
        val release: GitHubRelease,
        val asset: GitHubAsset,
        val apkFile: File
    ) : UpdateStatus

    data class VerificationFailed(
        val currentVersion: String,
        val release: GitHubRelease?,
        val reason: String
    ) : UpdateStatus

    data class InstallationPending(
        val currentVersion: String,
        val release: GitHubRelease,
        val apkFile: File,
        val awaitingPermission: Boolean = false
    ) : UpdateStatus

    data class InstallationCancelled(
        val currentVersion: String,
        val release: GitHubRelease,
        val apkFile: File
    ) : UpdateStatus

    data class UpdateFailed(
        val currentVersion: String,
        val message: String,
        val canRetry: Boolean = true,
        val release: GitHubRelease? = null
    ) : UpdateStatus
}
