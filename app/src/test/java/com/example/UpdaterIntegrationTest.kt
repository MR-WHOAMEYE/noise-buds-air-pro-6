package com.example

import com.example.updater.ApkDownloadResult
import com.example.updater.ApkDownloader
import com.example.updater.GitHubReleaseRepository
import com.example.updater.ReleaseCacheStore
import com.example.updater.ReleaseFetchResult
import com.example.updater.UpdateSettingsState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Source
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class UpdaterIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeReleaseCacheStore : ReleaseCacheStore {
        var state = UpdateSettingsState(
            githubOwner = "test-owner",
            githubRepo = "noise-buds-air-pro-6"
        )
        var networkCallsRecorded = 0

        override suspend fun getCurrentSettings(): UpdateSettingsState = state

        override suspend fun saveCachedReleases(
            owner: String,
            repo: String,
            rawJson: String,
            timestampMillis: Long
        ) {
            networkCallsRecorded++
            state = state.copy(
                cachedOwner = owner,
                cachedRepo = repo,
                cachedReleasesJson = rawJson,
                cachedAtMillis = timestampMillis,
                lastCheckedAtMillis = timestampMillis
            )
        }
    }

    private val sampleReleasesJson = """
        [
          {
            "id": 1,
            "tag_name": "v1.0.5",
            "name": "Noise Buds v1.0.5",
            "body": "Bug fixes",
            "published_at": "2026-12-11T03:00:00Z",
            "draft": false,
            "prerelease": false,
            "html_url": "https://github.com/test-owner/noise-buds-air-pro-6/releases/tag/v1.0.5",
            "assets": [
              {
                "id": 10,
                "name": "NoiseBuds-v1.0.5-universal-release.apk",
                "browser_download_url": "https://github.com/test-owner/noise-buds-air-pro-6/releases/download/v1.0.5/app.apk",
                "size": 1024,
                "content_type": "application/vnd.android.package-archive"
              }
            ]
          }
        ]
    """.trimIndent()

    @Test
    fun repository_cachesReleasesFor15MinutesAndRefreshesWhenExpired() = runBlocking {
        val cache = FakeReleaseCacheStore()
        var httpHitCount = 0
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                httpHitCount++
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(sampleReleasesJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val repo = GitHubReleaseRepository(cache, client)
        val t0 = 1_700_000_000_000L

        // 1st call hits network
        val first = repo.fetchReleases("test-owner", "noise-buds-air-pro-6", nowMillis = t0)
        assertTrue(first is ReleaseFetchResult.Success)
        assertFalse((first as ReleaseFetchResult.Success).fromCache)
        assertEquals(1, httpHitCount)

        // 2nd call within 15 minutes returns cached response without HTTP request
        val second = repo.fetchReleases("test-owner", "noise-buds-air-pro-6", nowMillis = t0 + 10 * 60_000L)
        assertTrue(second is ReleaseFetchResult.Success)
        assertTrue((second as ReleaseFetchResult.Success).fromCache)
        assertEquals(1, httpHitCount)

        // 3rd call after 15 minutes refreshes from network
        val third = repo.fetchReleases("test-owner", "noise-buds-air-pro-6", nowMillis = t0 + 16 * 60_000L)
        assertTrue(third is ReleaseFetchResult.Success)
        assertFalse((third as ReleaseFetchResult.Success).fromCache)
        assertEquals(2, httpHitCount)
    }

    @Test
    fun repository_handlesRateLimitsAndNetworkFailuresGracefully() = runBlocking {
        val cache = FakeReleaseCacheStore()
        val rateLimitClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(403)
                    .message("Forbidden")
                    .header("X-RateLimit-Remaining", "0")
                    .header("X-RateLimit-Reset", "1700003600")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val rateLimited = GitHubReleaseRepository(cache, rateLimitClient)
            .fetchReleases("test-owner", "noise-buds-air-pro-6", nowMillis = 1_700_000_000_000L)
        assertTrue(rateLimited is ReleaseFetchResult.Failure)
        assertTrue((rateLimited as ReleaseFetchResult.Failure).isRateLimited)

        val offlineClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { throw IOException("No internet") })
            .build()

        val offline = GitHubReleaseRepository(cache, offlineClient)
            .fetchReleases("test-owner", "noise-buds-air-pro-6")
        assertTrue(offline is ReleaseFetchResult.Failure)
        assertTrue((offline as ReleaseFetchResult.Failure).message.contains("Network error"))
    }

    @Test
    fun downloader_blocksUnsafeRedirectsAndEnforcesSizeLimit() = runBlocking {
        val updatesDir = tempFolder.newFolder("updates")

        // Redirect to untrusted non-GitHub host must be blocked
        val evilRedirectClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "https://malicious.example.net/payload.apk")
                    .body(ByteArray(0).toResponseBody(null))
                    .build()
            }
            .build()

        val downloader = ApkDownloader(updatesDir, evilRedirectClient)
        val redirectOutcome = downloader.downloadApk(
            url = "https://github.com/test-owner/noise-buds-air-pro-6/releases/download/v1.0.5/app.apk",
            targetFileName = "app.apk"
        )
        assertTrue(redirectOutcome is ApkDownloadResult.Failure)
        assertTrue((redirectOutcome as ApkDownloadResult.Failure).message.contains("Redirect", ignoreCase = true))

        // Oversized download aborted mid-stream
        val oversizedBytes = ByteArray(2048) { 0x41 }
        val oversizedClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(oversizedBytes.toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            }
            .build()

        val sizeLimitedDownloader = ApkDownloader(updatesDir, oversizedClient)
        val sizeOutcome = sizeLimitedDownloader.downloadApk(
            url = "https://objects.githubusercontent.com/app.apk",
            targetFileName = "oversized.apk",
            maxSizeBytes = 1024L
        )
        assertTrue(sizeOutcome is ApkDownloadResult.Failure)
        assertFalse(File(updatesDir, "oversized.apk").exists())
    }

    @Test
    fun downloader_streamsValidRedirectAndCleansUpOnCancellation() = runBlocking {
        val updatesDir = tempFolder.newFolder("updates_stream")
        val payload = ByteArray(4096) { (it % 127).toByte() }

        // Valid GitHub -> objects.githubusercontent.com redirect succeeds
        val validClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                if (url.startsWith("https://github.com/")) {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(302)
                        .message("Found")
                        .header("Location", "https://objects.githubusercontent.com/valid-app.apk")
                        .body(ByteArray(0).toResponseBody(null))
                        .build()
                } else {
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(payload.toResponseBody("application/octet-stream".toMediaType()))
                        .build()
                }
            }
            .build()

        val downloader = ApkDownloader(updatesDir, validClient)
        val success = downloader.downloadApk(
            url = "https://github.com/test-owner/noise-buds-air-pro-6/releases/download/v1.0.5/app.apk",
            targetFileName = "NoiseBuds-v1.0.5.apk",
            expectedSizeBytes = payload.size.toLong()
        )
        assertTrue(success is ApkDownloadResult.Success)
        val outFile = (success as ApkDownloadResult.Success).apkFile
        assertTrue(outFile.exists())
        assertEquals(payload.size.toLong(), outFile.length())

        // Cancellation cleans up temporary .part file
        val slowClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val slowBody = object : okhttp3.ResponseBody() {
                    override fun contentType() = "application/octet-stream".toMediaType()
                    override fun contentLength() = 1_000_000L
                    override fun source(): BufferedSource {
                        val infiniteZeroSource = object : ForwardingSource(Buffer()) {
                            override fun read(sink: Buffer, byteCount: Long): Long {
                                Thread.sleep(50)
                                sink.write(ByteArray(1024))
                                return 1024L
                            }
                        }
                        return (infiniteZeroSource as Source).buffer()
                    }
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(slowBody)
                    .build()
            }
            .build()

        val slowDownloader = ApkDownloader(updatesDir, slowClient)
        val job = async(Dispatchers.IO) {
            slowDownloader.downloadApk(
                url = "https://objects.githubusercontent.com/slow.apk",
                targetFileName = "cancelled.apk"
            )
        }
        delay(120)
        job.cancel(CancellationException("User cancelled"))
        runCatching { job.await() }

        val pendingDir = File(updatesDir, "pending")
        assertFalse(File(pendingDir, "cancelled.apk.part").exists())
        assertFalse(File(updatesDir, "cancelled.apk").exists())
    }
}
