package com.example.updater

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.BuildConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.updatePrefsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "noise_buds_updater"
)

data class UpdateSettingsState(
    val githubOwner: String = BuildConfig.GITHUB_OWNER,
    val githubRepo: String = BuildConfig.GITHUB_REPO,
    val channel: ReleaseChannel = ReleaseChannel.STABLE,
    val autoCheckOnStartup: Boolean = true,
    val notifyOnUpdate: Boolean = true,
    val maxApkSizeMb: Int = DEFAULT_MAX_APK_SIZE_MB,
    val lastCheckedAtMillis: Long = 0L,
    val cachedReleasesJson: String = "",
    val cachedAtMillis: Long = 0L,
    val cachedOwner: String = "",
    val cachedRepo: String = ""
) {
    val isRepoConfigured: Boolean
        get() = githubOwner.isNotBlank() && githubRepo.isNotBlank()

    val maxApkSizeBytes: Long
        get() = maxApkSizeMb.coerceIn(10, 500).toLong() * 1024L * 1024L

    val fullRepoSlug: String
        get() = if (isRepoConfigured) "${githubOwner.trim()}/${githubRepo.trim()}" else "Not configured"

    companion object {
        const val DEFAULT_MAX_APK_SIZE_MB = 250
        const val CACHE_TTL_MILLIS = 15 * 60 * 1000L
    }
}

interface ReleaseCacheStore {
    suspend fun getCurrentSettings(): UpdateSettingsState
    suspend fun saveCachedReleases(
        owner: String,
        repo: String,
        rawJson: String,
        timestampMillis: Long = System.currentTimeMillis()
    )
}

class UpdatePreferences(context: Context) : ReleaseCacheStore {

    private val dataStore = context.applicationContext.updatePrefsDataStore

    private object Keys {
        val GITHUB_OWNER = stringPreferencesKey("github_owner")
        val GITHUB_REPO = stringPreferencesKey("github_repo")
        val RELEASE_CHANNEL = stringPreferencesKey("release_channel")
        val AUTO_CHECK_STARTUP = booleanPreferencesKey("auto_check_startup")
        val NOTIFY_ON_UPDATE = booleanPreferencesKey("notify_on_update")
        val MAX_APK_SIZE_MB = intPreferencesKey("max_apk_size_mb")
        val LAST_CHECKED_AT = longPreferencesKey("last_checked_at")
        val CACHED_RELEASES_JSON = stringPreferencesKey("cached_releases_json")
        val CACHED_AT = longPreferencesKey("cached_at")
        val CACHED_OWNER = stringPreferencesKey("cached_owner")
        val CACHED_REPO = stringPreferencesKey("cached_repo")
    }

    val settingsFlow: Flow<UpdateSettingsState> = dataStore.data.map { prefs ->
        val channelName = prefs[Keys.RELEASE_CHANNEL] ?: ReleaseChannel.STABLE.name
        val channel = ReleaseChannel.entries.firstOrNull { it.name == channelName }
            ?: ReleaseChannel.STABLE

        UpdateSettingsState(
            githubOwner = prefs[Keys.GITHUB_OWNER] ?: BuildConfig.GITHUB_OWNER,
            githubRepo = prefs[Keys.GITHUB_REPO] ?: BuildConfig.GITHUB_REPO,
            channel = channel,
            autoCheckOnStartup = prefs[Keys.AUTO_CHECK_STARTUP] ?: true,
            notifyOnUpdate = prefs[Keys.NOTIFY_ON_UPDATE] ?: true,
            maxApkSizeMb = prefs[Keys.MAX_APK_SIZE_MB] ?: UpdateSettingsState.DEFAULT_MAX_APK_SIZE_MB,
            lastCheckedAtMillis = prefs[Keys.LAST_CHECKED_AT] ?: 0L,
            cachedReleasesJson = prefs[Keys.CACHED_RELEASES_JSON] ?: "",
            cachedAtMillis = prefs[Keys.CACHED_AT] ?: 0L,
            cachedOwner = prefs[Keys.CACHED_OWNER] ?: "",
            cachedRepo = prefs[Keys.CACHED_REPO] ?: ""
        )
    }

    override suspend fun getCurrentSettings(): UpdateSettingsState = settingsFlow.first()

    suspend fun setRepository(owner: String, repo: String) {
        dataStore.edit { prefs ->
            prefs[Keys.GITHUB_OWNER] = owner.trim()
            prefs[Keys.GITHUB_REPO] = repo.trim()
            // Invalidate cache when repository changes
            prefs.remove(Keys.CACHED_RELEASES_JSON)
            prefs.remove(Keys.CACHED_AT)
            prefs.remove(Keys.CACHED_OWNER)
            prefs.remove(Keys.CACHED_REPO)
        }
    }

    suspend fun setChannel(channel: ReleaseChannel) {
        dataStore.edit { it[Keys.RELEASE_CHANNEL] = channel.name }
    }

    suspend fun setAutoCheckOnStartup(enabled: Boolean) {
        dataStore.edit { it[Keys.AUTO_CHECK_STARTUP] = enabled }
    }

    suspend fun setNotifyOnUpdate(enabled: Boolean) {
        dataStore.edit { it[Keys.NOTIFY_ON_UPDATE] = enabled }
    }

    override suspend fun saveCachedReleases(
        owner: String,
        repo: String,
        rawJson: String,
        timestampMillis: Long
    ) {
        dataStore.edit { prefs ->
            prefs[Keys.CACHED_RELEASES_JSON] = rawJson
            prefs[Keys.CACHED_AT] = timestampMillis
            prefs[Keys.CACHED_OWNER] = owner.trim()
            prefs[Keys.CACHED_REPO] = repo.trim()
            prefs[Keys.LAST_CHECKED_AT] = timestampMillis
        }
    }

    suspend fun recordCheckTimestamp(timestampMillis: Long = System.currentTimeMillis()) {
        dataStore.edit { it[Keys.LAST_CHECKED_AT] = timestampMillis }
    }

    suspend fun clearReleaseCache() {
        dataStore.edit { prefs ->
            prefs.remove(Keys.CACHED_RELEASES_JSON)
            prefs.remove(Keys.CACHED_AT)
            prefs.remove(Keys.CACHED_OWNER)
            prefs.remove(Keys.CACHED_REPO)
        }
    }

    companion object {
        @Volatile
        private var instance: UpdatePreferences? = null

        fun getInstance(context: Context): UpdatePreferences =
            instance ?: synchronized(this) {
                instance ?: UpdatePreferences(context.applicationContext).also { instance = it }
            }
    }
}
