package com.example.updater

import android.app.Activity
import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.example.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File

/**
 * Coordinates GitHub release checks, 15-minute caching, WorkManager APK downloads,
 * cryptographic verification, and native Package Installer handoff.
 */
class UpdateManager private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val preferences: UpdatePreferences = UpdatePreferences.getInstance(appContext)
    private val releaseRepository = GitHubReleaseRepository(preferences)
    private val workManager: WorkManager = WorkManager.getInstance(appContext)

    private val _status = MutableStateFlow<UpdateStatus>(UpdateStatus.Idle)
    val status: StateFlow<UpdateStatus> = _status.asStateFlow()

    private var activeRelease: GitHubRelease? = null
    private var activeAsset: GitHubAsset? = null
    private var activeApkFile: File? = null
    private var workObserverJob: Job? = null
    private var startupCheckLaunched = false

    val currentVersion: String
        get() = BuildConfig.VERSION_NAME

    fun scheduleStartupCheckIfEnabled() {
        if (startupCheckLaunched) return
        startupCheckLaunched = true

        scope.launch {
            delay(STARTUP_CHECK_DELAY_MS)
            val settings = preferences.getCurrentSettings()
            if (settings.autoCheckOnStartup && settings.isRepoConfigured) {
                checkForUpdates(forceRefresh = false, fromStartup = true)
            }
        }
    }

    fun checkForUpdates(forceRefresh: Boolean = false, fromStartup: Boolean = false) {
        scope.launch {
            val settings = preferences.getCurrentSettings()
            if (!settings.isRepoConfigured) {
                if (!fromStartup) {
                    _status.value = UpdateStatus.UpdateFailed(
                        currentVersion = currentVersion,
                        message = "Enter your GitHub repository owner and name below to check for releases.",
                        canRetry = false
                    )
                }
                return@launch
            }

            if (_status.value is UpdateStatus.Downloading) return@launch
            _status.value = UpdateStatus.Checking

            when (
                val result = releaseRepository.fetchReleases(
                    owner = settings.githubOwner,
                    repo = settings.githubRepo,
                    forceRefresh = forceRefresh
                )
            ) {
                is ReleaseFetchResult.Failure -> {
                    _status.value = UpdateStatus.UpdateFailed(
                        currentVersion = currentVersion,
                        message = result.message,
                        canRetry = true
                    )
                }
                is ReleaseFetchResult.Success -> {
                    val eligible = VersionComparator.selectLatestEligibleRelease(
                        releases = result.releases,
                        currentVersion = currentVersion,
                        channel = settings.channel
                    )

                    if (eligible == null) {
                        val newestVisible = result.releases
                            .filter { !it.isDraft }
                            .filter { settings.channel == ReleaseChannel.NIGHTLY || !it.isPrerelease }
                            .maxByOrNull { VersionComparator.parse(it.tagName) ?: SemanticVersion(0, 0, 0) }

                        _status.value = UpdateStatus.NoUpdatesAvailable(
                            currentVersion = currentVersion,
                            latestCheckedVersion = newestVisible?.tagName,
                            fromCache = result.fromCache,
                            checkedAtMillis = result.fetchedAtMillis
                        )
                        return@launch
                    }

                    val asset = ApkAssetSelector.selectCompatibleApk(eligible.assets)
                    if (asset == null) {
                        _status.value = UpdateStatus.UpdateFailed(
                            currentVersion = currentVersion,
                            message = "Release ${eligible.tagName} has no APK compatible with this device architecture.",
                            canRetry = false,
                            release = eligible
                        )
                        return@launch
                    }

                    activeRelease = eligible
                    activeAsset = asset

                    _status.value = UpdateStatus.UpdateAvailable(
                        currentVersion = currentVersion,
                        release = eligible,
                        selectedAsset = asset,
                        fromCache = result.fromCache
                    )

                    if (fromStartup && settings.notifyOnUpdate) {
                        UpdateNotificationHelper.notifyUpdateAvailable(appContext, eligible)
                    }
                }
            }
        }
    }

    fun startDownload(release: GitHubRelease, asset: GitHubAsset) {
        scope.launch {
            val settings = preferences.getCurrentSettings()
            if (!ApkDownloader.isAllowedDownloadUrl(asset.downloadUrl)) {
                _status.value = UpdateStatus.UpdateFailed(
                    currentVersion = currentVersion,
                    message = "Blocked non-HTTPS or untrusted APK download URL.",
                    canRetry = false,
                    release = release
                )
                return@launch
            }

            if (asset.sizeBytes > settings.maxApkSizeBytes) {
                _status.value = UpdateStatus.UpdateFailed(
                    currentVersion = currentVersion,
                    message = "APK size exceeds ${settings.maxApkSizeMb} MB limit.",
                    canRetry = false,
                    release = release
                )
                return@launch
            }

            activeRelease = release
            activeAsset = asset
            activeApkFile = null

            _status.value = UpdateStatus.Downloading(
                currentVersion = currentVersion,
                release = release,
                asset = asset,
                bytesDownloaded = 0L,
                totalBytes = asset.sizeBytes,
                progressFraction = 0f
            )

            val inputData = UpdateDownloadWorker.buildInputData(
                url = asset.downloadUrl,
                fileName = asset.name,
                expectedSize = asset.sizeBytes,
                maxSize = settings.maxApkSizeBytes
            )

            val request = OneTimeWorkRequestBuilder<UpdateDownloadWorker>()
                .setInputData(inputData)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .build()

            workManager.enqueueUniqueWork(
                UpdateDownloadWorker.UNIQUE_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                request
            )

            observeDownloadWork(release, asset, settings.maxApkSizeBytes)
        }
    }

    private fun observeDownloadWork(
        release: GitHubRelease,
        asset: GitHubAsset,
        maxApkSizeBytes: Long
    ) {
        workObserverJob?.cancel()
        workObserverJob = scope.launch {
            workManager.getWorkInfosForUniqueWorkFlow(UpdateDownloadWorker.UNIQUE_WORK_NAME)
                .collectLatest { infos ->
                    val info = infos.firstOrNull() ?: return@collectLatest
                    when (info.state) {
                        WorkInfo.State.ENQUEUED,
                        WorkInfo.State.BLOCKED -> {
                            _status.value = UpdateStatus.Downloading(
                                currentVersion = currentVersion,
                                release = release,
                                asset = asset,
                                bytesDownloaded = 0L,
                                totalBytes = asset.sizeBytes,
                                progressFraction = 0f
                            )
                        }
                        WorkInfo.State.RUNNING -> {
                            val bytes = info.progress.getLong(UpdateDownloadWorker.KEY_BYTES_DOWNLOADED, 0L)
                            val total = info.progress.getLong(UpdateDownloadWorker.KEY_TOTAL_BYTES, asset.sizeBytes)
                            val fraction = info.progress.getFloat(UpdateDownloadWorker.KEY_PROGRESS_FRACTION, 0f)
                            _status.value = UpdateStatus.Downloading(
                                currentVersion = currentVersion,
                                release = release,
                                asset = asset,
                                bytesDownloaded = bytes,
                                totalBytes = total,
                                progressFraction = fraction
                            )
                        }
                        WorkInfo.State.SUCCEEDED -> {
                            val outputPath = info.outputData.getString(UpdateDownloadWorker.KEY_OUTPUT_PATH)
                            if (outputPath.isNullOrBlank()) {
                                _status.value = UpdateStatus.UpdateFailed(
                                    currentVersion = currentVersion,
                                    message = "Download finished without an APK path.",
                                    canRetry = true,
                                    release = release
                                )
                                return@collectLatest
                            }

                            val file = File(outputPath)
                            when (val verification = ApkVerifier.verifyDownloadedApk(appContext, file, maxApkSizeBytes)) {
                                is ApkVerificationResult.Verified -> {
                                    activeApkFile = file
                                    _status.value = UpdateStatus.DownloadCompleted(
                                        currentVersion = currentVersion,
                                        release = release,
                                        asset = asset,
                                        apkFile = file
                                    )
                                }
                                is ApkVerificationResult.Rejected -> {
                                    file.delete()
                                    _status.value = UpdateStatus.VerificationFailed(
                                        currentVersion = currentVersion,
                                        release = release,
                                        reason = verification.reason
                                    )
                                }
                            }
                        }
                        WorkInfo.State.CANCELLED -> {
                            _status.value = UpdateStatus.UpdateAvailable(
                                currentVersion = currentVersion,
                                release = release,
                                selectedAsset = asset,
                                fromCache = true
                            )
                        }
                        WorkInfo.State.FAILED -> {
                            val msg = info.outputData.getString(UpdateDownloadWorker.KEY_ERROR_MESSAGE)
                                ?: "APK download failed."
                            _status.value = UpdateStatus.UpdateFailed(
                                currentVersion = currentVersion,
                                message = msg,
                                canRetry = true,
                                release = release
                            )
                        }
                    }
                }
        }
    }

    fun cancelDownload() {
        workObserverJob?.cancel()
        workManager.cancelUniqueWork(UpdateDownloadWorker.UNIQUE_WORK_NAME)
        val release = activeRelease
        val asset = activeAsset
        if (release != null && asset != null) {
            _status.value = UpdateStatus.UpdateAvailable(
                currentVersion = currentVersion,
                release = release,
                selectedAsset = asset,
                fromCache = true
            )
        } else {
            _status.value = UpdateStatus.Idle
        }
    }

    fun retryLastAction() {
        val release = activeRelease
        val asset = activeAsset
        if (release != null && asset != null) {
            startDownload(release, asset)
        } else {
            checkForUpdates(forceRefresh = true)
        }
    }

    /**
     * Re-verifies the downloaded APK immediately prior to installation and determines whether
     * unknown-source install permission is required or if the native installer can launch.
     */
    fun prepareForInstall(): Boolean {
        val release = activeRelease ?: return false
        val file = activeApkFile ?: return false

        val maxBytes = UpdateSettingsState.DEFAULT_MAX_APK_SIZE_MB.toLong() * 1024L * 1024L
        when (val check = ApkVerifier.verifyDownloadedApk(appContext, file, maxBytes)) {
            is ApkVerificationResult.Rejected -> {
                file.delete()
                _status.value = UpdateStatus.VerificationFailed(
                    currentVersion = currentVersion,
                    release = release,
                    reason = check.reason
                )
                return false
            }
            is ApkVerificationResult.Verified -> {
                val canInstall = ApkInstaller.canRequestPackageInstalls(appContext)
                _status.value = UpdateStatus.InstallationPending(
                    currentVersion = currentVersion,
                    release = release,
                    apkFile = file,
                    awaitingPermission = !canInstall
                )
                return true
            }
        }
    }

    fun onUnknownSourcesPermissionReturned() {
        val current = _status.value
        if (current is UpdateStatus.InstallationPending) {
            val canInstall = ApkInstaller.canRequestPackageInstalls(appContext)
            _status.value = current.copy(awaitingPermission = !canInstall)
        }
    }

    fun onPackageInstallerReturned(resultCode: Int) {
        val release = activeRelease ?: return
        val file = activeApkFile ?: return
        if (resultCode == Activity.RESULT_CANCELED) {
            _status.value = UpdateStatus.InstallationCancelled(
                currentVersion = currentVersion,
                release = release,
                apkFile = file
            )
        } else if (resultCode != Activity.RESULT_OK) {
            _status.value = UpdateStatus.UpdateFailed(
                currentVersion = currentVersion,
                message = "Package installer did not complete (result $resultCode).",
                canRetry = true,
                release = release
            )
        }
    }

    fun onInstallerLaunchFailed(error: Throwable) {
        _status.value = UpdateStatus.UpdateFailed(
            currentVersion = currentVersion,
            message = "Unable to open Android package installer: ${error.message ?: "unknown error"}",
            canRetry = true,
            release = activeRelease
        )
    }

    companion object {
        private const val STARTUP_CHECK_DELAY_MS = 2_500L

        @Volatile
        private var instance: UpdateManager? = null

        fun getInstance(context: Context): UpdateManager =
            instance ?: synchronized(this) {
                instance ?: UpdateManager(context.applicationContext).also { instance = it }
            }
    }
}
