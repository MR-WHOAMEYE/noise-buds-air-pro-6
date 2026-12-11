package com.example.updater.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.updater.GitHubAsset
import com.example.updater.GitHubRelease
import com.example.updater.GitHubReleaseRepository
import com.example.updater.ReleaseChannel
import com.example.updater.UpdateManager
import com.example.updater.UpdateSettingsState
import com.example.updater.UpdateStatus
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class UpdateScreenUiState(
    val settings: UpdateSettingsState = UpdateSettingsState(),
    val status: UpdateStatus = UpdateStatus.Idle,
    val currentVersion: String = ""
)

class UpdateViewModel(application: Application) : AndroidViewModel(application) {

    private val manager = UpdateManager.getInstance(application)
    private val preferences = manager.preferences

    val uiState: StateFlow<UpdateScreenUiState> = combine(
        preferences.settingsFlow,
        manager.status
    ) { settings, status ->
        UpdateScreenUiState(
            settings = settings,
            status = status,
            currentVersion = manager.currentVersion
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = UpdateScreenUiState(currentVersion = manager.currentVersion)
    )

    fun checkForUpdates(forceRefresh: Boolean = false) {
        manager.checkForUpdates(forceRefresh = forceRefresh, fromStartup = false)
    }

    fun startDownload(release: GitHubRelease, asset: GitHubAsset) {
        manager.startDownload(release, asset)
    }

    fun cancelDownload() {
        manager.cancelDownload()
    }

    fun retry() {
        manager.retryLastAction()
    }

    fun prepareInstall(): Boolean = manager.prepareForInstall()

    fun onUnknownSourcesReturned() {
        manager.onUnknownSourcesPermissionReturned()
    }

    fun onPackageInstallerReturned(resultCode: Int) {
        manager.onPackageInstallerReturned(resultCode)
    }

    fun onInstallerLaunchFailed(error: Throwable) {
        manager.onInstallerLaunchFailed(error)
    }

    fun saveRepository(owner: String, repo: String): Boolean {
        val cleanOwner = owner.trim()
        val cleanRepo = repo.trim()
        if (!GitHubReleaseRepository.isValidSlugSegment(cleanOwner) ||
            !GitHubReleaseRepository.isValidSlugSegment(cleanRepo)
        ) {
            return false
        }
        viewModelScope.launch {
            preferences.setRepository(cleanOwner, cleanRepo)
            manager.checkForUpdates(forceRefresh = true)
        }
        return true
    }

    fun setReleaseChannel(channel: ReleaseChannel) {
        viewModelScope.launch {
            preferences.setChannel(channel)
            if (uiState.value.settings.isRepoConfigured) {
                manager.checkForUpdates(forceRefresh = false)
            }
        }
    }

    fun setAutoCheckOnStartup(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setAutoCheckOnStartup(enabled)
        }
    }

    fun setNotifyOnUpdate(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setNotifyOnUpdate(enabled)
        }
    }
}
