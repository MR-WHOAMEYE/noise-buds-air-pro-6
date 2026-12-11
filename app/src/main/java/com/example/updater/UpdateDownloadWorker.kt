package com.example.updater

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import androidx.work.workDataOf

/**
 * WorkManager background worker that downloads an update APK into private app storage and
 * emits incremental progress updates for UI / notification observers.
 */
class UpdateDownloadWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val url = inputData.getString(KEY_DOWNLOAD_URL).orEmpty()
        val fileName = inputData.getString(KEY_FILE_NAME).orEmpty()
        val expectedSize = inputData.getLong(KEY_EXPECTED_SIZE, 0L)
        val maxSize = inputData.getLong(
            KEY_MAX_SIZE,
            UpdateSettingsState.DEFAULT_MAX_APK_SIZE_MB.toLong() * 1024L * 1024L
        )

        if (url.isBlank() || fileName.isBlank()) {
            return Result.failure(workDataOf(KEY_ERROR_MESSAGE to "Missing download parameters."))
        }

        val downloader = ApkDownloader(applicationContext)
        return when (
            val outcome = downloader.downloadApk(
                url = url,
                targetFileName = fileName,
                expectedSizeBytes = expectedSize,
                maxSizeBytes = maxSize,
                onProgress = { progress ->
                    setProgress(
                        workDataOf(
                            KEY_BYTES_DOWNLOADED to progress.bytesDownloaded,
                            KEY_TOTAL_BYTES to progress.totalBytes,
                            KEY_PROGRESS_FRACTION to progress.fraction
                        )
                    )
                }
            )
        ) {
            is ApkDownloadResult.Success -> {
                Result.success(
                    workDataOf(
                        KEY_OUTPUT_PATH to outcome.apkFile.absolutePath,
                        KEY_BYTES_DOWNLOADED to outcome.apkFile.length(),
                        KEY_TOTAL_BYTES to outcome.apkFile.length(),
                        KEY_PROGRESS_FRACTION to 1f
                    )
                )
            }
            is ApkDownloadResult.Cancelled -> {
                Result.failure(workDataOf(KEY_ERROR_MESSAGE to outcome.reason))
            }
            is ApkDownloadResult.Failure -> {
                Result.failure(workDataOf(KEY_ERROR_MESSAGE to outcome.message))
            }
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME = "noise_buds_apk_download"

        const val KEY_DOWNLOAD_URL = "download_url"
        const val KEY_FILE_NAME = "file_name"
        const val KEY_EXPECTED_SIZE = "expected_size"
        const val KEY_MAX_SIZE = "max_size"
        const val KEY_BYTES_DOWNLOADED = "bytes_downloaded"
        const val KEY_TOTAL_BYTES = "total_bytes"
        const val KEY_PROGRESS_FRACTION = "progress_fraction"
        const val KEY_OUTPUT_PATH = "output_path"
        const val KEY_ERROR_MESSAGE = "error_message"

        fun buildInputData(
            url: String,
            fileName: String,
            expectedSize: Long,
            maxSize: Long
        ): Data = workDataOf(
            KEY_DOWNLOAD_URL to url,
            KEY_FILE_NAME to fileName,
            KEY_EXPECTED_SIZE to expectedSize,
            KEY_MAX_SIZE to maxSize
        )
    }
}
