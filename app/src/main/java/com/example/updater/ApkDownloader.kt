package com.example.updater

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

data class DownloadProgress(
    val bytesDownloaded: Long,
    val totalBytes: Long,
    val fraction: Float
)

sealed interface ApkDownloadResult {
    data class Success(val apkFile: File) : ApkDownloadResult
    data class Cancelled(val reason: String = "Download cancelled") : ApkDownloadResult
    data class Failure(val message: String) : ApkDownloadResult
}

/**
 * Streams APK downloads to private app storage with HTTPS-only enforcement, redirect host
 * validation, configurable max size limits, cancellation support, and atomic file completion.
 */
class ApkDownloader internal constructor(
    private val updatesRootDir: File,
    private val client: OkHttpClient = defaultDownloadClient()
) {
    constructor(
        context: Context,
        client: OkHttpClient = defaultDownloadClient()
    ) : this(
        updatesRootDir = getUpdatesDir(context),
        client = client
    )

    suspend fun downloadApk(
        url: String,
        targetFileName: String,
        expectedSizeBytes: Long = 0L,
        maxSizeBytes: Long = UpdateSettingsState.DEFAULT_MAX_APK_SIZE_MB.toLong() * 1024L * 1024L,
        onProgress: suspend (DownloadProgress) -> Unit = {}
    ): ApkDownloadResult = withContext(Dispatchers.IO) {
        if (!isAllowedDownloadUrl(url)) {
            return@withContext ApkDownloadResult.Failure(
                "Blocked untrusted or non-HTTPS download URL."
            )
        }

        if (expectedSizeBytes > maxSizeBytes) {
            return@withContext ApkDownloadResult.Failure(
                "APK exceeds maximum allowed size (${maxSizeBytes / (1024 * 1024)} MB)."
            )
        }

        val updatesDir = updatesRootDir.apply { mkdirs() }
        val pendingDir = File(updatesDir, "pending").apply { mkdirs() }
        val safeName = sanitizeApkFileName(targetFileName)
        val tempFile = File(pendingDir, "$safeName.part")
        val finalFile = File(updatesDir, safeName)

        if (tempFile.exists()) tempFile.delete()
        if (finalFile.exists()) finalFile.delete()

        var response: Response? = null
        try {
            response = executeValidatedRedirectChain(url)
            val contentLength = response.body?.contentLength()?.takeIf { it > 0L } ?: expectedSizeBytes
            if (contentLength > maxSizeBytes) {
                return@withContext ApkDownloadResult.Failure(
                    "APK size ($contentLength bytes) exceeds maximum limit."
                )
            }

            val body = response.body
                ?: return@withContext ApkDownloadResult.Failure("Empty download response body.")

            var downloaded = 0L
            val buffer = ByteArray(16 * 1024)
            var lastEmittedBytes = 0L

            body.byteStream().use { input ->
                FileOutputStream(tempFile).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break

                        downloaded += read
                        if (downloaded > maxSizeBytes) {
                            throw IOException("Download aborted: APK exceeded ${maxSizeBytes / (1024 * 1024)} MB limit.")
                        }
                        output.write(buffer, 0, read)

                        val shouldEmit = (downloaded - lastEmittedBytes) >= 64 * 1024 ||
                            (contentLength > 0L && downloaded >= contentLength)
                        if (shouldEmit) {
                            lastEmittedBytes = downloaded
                            val fraction = if (contentLength > 0L) {
                                (downloaded.toFloat() / contentLength.toFloat()).coerceIn(0f, 1f)
                            } else {
                                0f
                            }
                            onProgress(DownloadProgress(downloaded, contentLength, fraction))
                        }
                    }
                    output.fd.sync()
                }
            }

            if (downloaded <= 0L) {
                tempFile.delete()
                return@withContext ApkDownloadResult.Failure("Downloaded APK is empty.")
            }

            // Atomic completion move into final updates directory
            if (!tempFile.renameTo(finalFile)) {
                tempFile.copyTo(finalFile, overwrite = true)
                tempFile.delete()
            }

            onProgress(DownloadProgress(downloaded, downloaded, 1f))
            ApkDownloadResult.Success(finalFile)
        } catch (e: CancellationException) {
            tempFile.delete()
            throw e
        } catch (e: SecurityException) {
            tempFile.delete()
            ApkDownloadResult.Failure(e.message ?: "Blocked unsafe redirect destination.")
        } catch (e: IOException) {
            tempFile.delete()
            ApkDownloadResult.Failure("Download failed: ${e.message ?: "network error"}")
        } catch (e: Exception) {
            tempFile.delete()
            ApkDownloadResult.Failure("Download failed: ${e.message ?: "unexpected error"}")
        } finally {
            response?.close()
        }
    }

    private fun executeValidatedRedirectChain(initialUrl: String): Response {
        var currentUrl = initialUrl
        for (hop in 0..MAX_REDIRECTS) {
            if (!isAllowedDownloadUrl(currentUrl)) {
                throw SecurityException("Rejected non-HTTPS or untrusted redirect URL: $currentUrl")
            }

            val request = Request.Builder()
                .url(currentUrl)
                .get()
                .header("Accept", "application/octet-stream, application/vnd.android.package-archive")
                .header("User-Agent", "NoiseBuds-Android-Updater")
                .build()

            val response = client.newCall(request).execute()
            if (response.code in listOf(301, 302, 303, 307, 308)) {
                val location = response.header("Location")
                response.close()
                if (location.isNullOrBlank()) {
                    throw IOException("Redirect response missing Location header.")
                }
                val resolved = currentUrl.toHttpUrlOrNull()?.resolve(location)?.toString()
                    ?: throw SecurityException("Invalid redirect target URL.")
                if (!isAllowedDownloadUrl(resolved)) {
                    throw SecurityException("Redirect destination blocked: $resolved")
                }
                currentUrl = resolved
                continue
            }

            if (!response.isSuccessful) {
                val code = response.code
                response.close()
                throw IOException("HTTP $code while downloading APK.")
            }
            return response
        }
        throw IOException("Too many redirects while downloading APK.")
    }

    companion object {
        private const val MAX_REDIRECTS = 5

        private val ALLOWED_HOSTS = setOf(
            "github.com",
            "api.github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "github-releases.githubusercontent.com",
            "codeload.github.com"
        )

        fun defaultDownloadClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        fun isAllowedDownloadUrl(url: String): Boolean {
            val parsed = url.toHttpUrlOrNull() ?: return false
            if (!parsed.isHttps) return false
            val host = parsed.host.lowercase()
            if (host == "localhost" || host.startsWith("127.") || host.startsWith("10.") || host.startsWith("192.168.")) {
                return false
            }
            return ALLOWED_HOSTS.any { allowed ->
                host == allowed || host.endsWith(".$allowed")
            }
        }

        fun sanitizeApkFileName(rawName: String): String {
            val base = rawName.substringAfterLast('/')
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .ifBlank { "noise_buds_update.apk" }
            return if (base.endsWith(".apk", ignoreCase = true)) base else "$base.apk"
        }

        fun getUpdatesDir(context: Context): File =
            File(context.applicationContext.filesDir, "updates").apply { mkdirs() }

        fun clearPendingAndDownloadedUpdates(context: Context) {
            val dir = getUpdatesDir(context)
            dir.deleteRecursively()
        }
    }
}
