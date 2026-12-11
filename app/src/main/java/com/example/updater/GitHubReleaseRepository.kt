package com.example.updater

import com.squareup.moshi.JsonReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import java.io.IOException
import java.util.concurrent.TimeUnit

sealed interface ReleaseFetchResult {
    data class Success(
        val releases: List<GitHubRelease>,
        val fromCache: Boolean,
        val fetchedAtMillis: Long
    ) : ReleaseFetchResult

    data class Failure(
        val message: String,
        val isRateLimited: Boolean = false
    ) : ReleaseFetchResult
}

/**
 * Fetches and caches public GitHub Releases via HTTPS REST API without requiring a token.
 */
class GitHubReleaseRepository(
    private val preferences: ReleaseCacheStore,
    private val client: OkHttpClient = defaultClient()
) {

    suspend fun fetchReleases(
        owner: String,
        repo: String,
        forceRefresh: Boolean = false,
        nowMillis: Long = System.currentTimeMillis()
    ): ReleaseFetchResult = withContext(Dispatchers.IO) {
        val cleanOwner = owner.trim()
        val cleanRepo = repo.trim()
        if (!isValidSlugSegment(cleanOwner) || !isValidSlugSegment(cleanRepo)) {
            return@withContext ReleaseFetchResult.Failure(
                message = "Configure a valid GitHub repository owner and name in Update Settings."
            )
        }

        val currentSettings = preferences.getCurrentSettings()
        val cacheMatchesRepo = currentSettings.cachedOwner.equals(cleanOwner, ignoreCase = true) &&
            currentSettings.cachedRepo.equals(cleanRepo, ignoreCase = true)
        val cacheAge = nowMillis - currentSettings.cachedAtMillis
        val isCacheFresh = !forceRefresh &&
            cacheMatchesRepo &&
            currentSettings.cachedReleasesJson.isNotBlank() &&
            cacheAge in 0 until UpdateSettingsState.CACHE_TTL_MILLIS

        if (isCacheFresh) {
            val cachedReleases = parseReleasesJson(currentSettings.cachedReleasesJson)
            return@withContext ReleaseFetchResult.Success(
                releases = cachedReleases,
                fromCache = true,
                fetchedAtMillis = currentSettings.cachedAtMillis
            )
        }

        val url = "https://api.github.com/repos/$cleanOwner/$cleanRepo/releases?per_page=20"
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "NoiseBuds-Android-Updater")
            .build()

        try {
            client.newCall(request).execute().use { response ->
                val code = response.code
                if (code == 403 || code == 429) {
                    val remaining = response.header("X-RateLimit-Remaining")
                    val resetEpoch = response.header("X-RateLimit-Reset")?.toLongOrNull()
                    val resetText = resetEpoch?.let {
                        val mins = ((it * 1000L - nowMillis) / 60_000L).coerceAtLeast(1L)
                        " Try again in ~$mins min."
                    } ?: ""
                    val msg = if (remaining == "0" || code == 429) {
                        "GitHub API rate limit reached.$resetText"
                    } else {
                        "GitHub API rejected request (HTTP $code)."
                    }
                    return@withContext ReleaseFetchResult.Failure(msg, isRateLimited = true)
                }

                if (code == 404) {
                    return@withContext ReleaseFetchResult.Failure(
                        "Repository $cleanOwner/$cleanRepo not found or has no public releases."
                    )
                }

                if (!response.isSuccessful) {
                    return@withContext ReleaseFetchResult.Failure(
                        "GitHub API error (HTTP $code)."
                    )
                }

                val body = response.body?.string().orEmpty()
                if (body.isBlank()) {
                    return@withContext ReleaseFetchResult.Failure("Empty response from GitHub API.")
                }

                val releases = parseReleasesJson(body)
                preferences.saveCachedReleases(
                    owner = cleanOwner,
                    repo = cleanRepo,
                    rawJson = body,
                    timestampMillis = nowMillis
                )

                ReleaseFetchResult.Success(
                    releases = releases,
                    fromCache = false,
                    fetchedAtMillis = nowMillis
                )
            }
        } catch (e: IOException) {
            if (!forceRefresh && cacheMatchesRepo && currentSettings.cachedReleasesJson.isNotBlank()) {
                return@withContext ReleaseFetchResult.Success(
                    releases = parseReleasesJson(currentSettings.cachedReleasesJson),
                    fromCache = true,
                    fetchedAtMillis = currentSettings.cachedAtMillis
                )
            }
            ReleaseFetchResult.Failure(
                message = "Network error while checking updates: ${e.message ?: "unreachable"}"
            )
        } catch (e: Exception) {
            ReleaseFetchResult.Failure(
                message = "Failed to parse release metadata: ${e.message ?: "unknown error"}"
            )
        }
    }

    companion object {
        private val SLUG_REGEX = Regex("^[A-Za-z0-9._-]+$")

        fun isValidSlugSegment(segment: String): Boolean =
            segment.isNotBlank() && SLUG_REGEX.matches(segment)

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        /**
         * Parses GitHub Releases JSON array via streaming JsonReader, filtering out draft releases
         * and retaining APK assets.
         */
        fun parseReleasesJson(json: String): List<GitHubRelease> {
            val buffer = Buffer().writeUtf8(json)
            val reader = JsonReader.of(buffer)
            val result = mutableListOf<GitHubRelease>()

            reader.beginArray()
            while (reader.hasNext()) {
                val release = readReleaseObject(reader)
                if (release != null && !release.isDraft) {
                    result.add(release)
                }
            }
            reader.endArray()
            return result
        }

        private fun readReleaseObject(reader: JsonReader): GitHubRelease? {
            if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
                reader.skipValue()
                return null
            }

            var id = 0L
            var tagName = ""
            var title = ""
            var changelog = ""
            var publishedAt = ""
            var isDraft = false
            var isPrerelease = false
            var htmlUrl = ""
            val assets = mutableListOf<GitHubAsset>()

            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "id" -> id = reader.nextLongOrDefault(0L)
                    "tag_name" -> tagName = reader.nextStringOrEmpty()
                    "name" -> title = reader.nextStringOrEmpty()
                    "body" -> changelog = reader.nextStringOrEmpty()
                    "published_at" -> publishedAt = reader.nextStringOrEmpty()
                    "draft" -> isDraft = reader.nextBooleanOrFalse()
                    "prerelease" -> isPrerelease = reader.nextBooleanOrFalse()
                    "html_url" -> htmlUrl = reader.nextStringOrEmpty()
                    "assets" -> {
                        if (reader.peek() == JsonReader.Token.BEGIN_ARRAY) {
                            reader.beginArray()
                            while (reader.hasNext()) {
                                readAssetObject(reader)?.let { assets.add(it) }
                            }
                            reader.endArray()
                        } else {
                            reader.skipValue()
                        }
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()

            return GitHubRelease(
                id = id,
                tagName = tagName,
                title = title.ifBlank { tagName },
                changelog = changelog,
                publishedAt = publishedAt,
                isDraft = isDraft,
                isPrerelease = isPrerelease,
                htmlUrl = htmlUrl,
                assets = assets
            )
        }

        private fun readAssetObject(reader: JsonReader): GitHubAsset? {
            if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
                reader.skipValue()
                return null
            }

            var id = 0L
            var name = ""
            var downloadUrl = ""
            var sizeBytes = 0L
            var contentType = "application/vnd.android.package-archive"

            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "id" -> id = reader.nextLongOrDefault(0L)
                    "name" -> name = reader.nextStringOrEmpty()
                    "browser_download_url" -> downloadUrl = reader.nextStringOrEmpty()
                    "size" -> sizeBytes = reader.nextLongOrDefault(0L)
                    "content_type" -> contentType = reader.nextStringOrEmpty()
                        .ifBlank { "application/vnd.android.package-archive" }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()

            if (!name.endsWith(".apk", ignoreCase = true) || downloadUrl.isBlank()) {
                return null
            }
            return GitHubAsset(
                id = id,
                name = name,
                downloadUrl = downloadUrl,
                sizeBytes = sizeBytes,
                contentType = contentType
            )
        }

        private fun JsonReader.nextStringOrEmpty(): String {
            return if (peek() == JsonReader.Token.NULL) {
                nextNull<Unit>()
                ""
            } else {
                nextString()
            }
        }

        private fun JsonReader.nextLongOrDefault(default: Long): Long {
            return if (peek() == JsonReader.Token.NULL) {
                nextNull<Unit>()
                default
            } else {
                nextLong()
            }
        }

        private fun JsonReader.nextBooleanOrFalse(): Boolean {
            return if (peek() == JsonReader.Token.NULL) {
                nextNull<Unit>()
                false
            } else {
                nextBoolean()
            }
        }
    }
}
