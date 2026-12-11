package com.example.ble

import android.util.Log

/**
 * Structured logger for the BLE-to-UI telemetry pipeline.
 * Safely falls back to no-op in pure JVM unit tests where android.util.Log is unmocked.
 */
object BlePipelineLogger {
    const val TAG: String = "NoiseBlePipeline"

    @Volatile
    var customSink: ((level: String, message: String) -> Unit)? = null

    fun logAdvertisement(
        macAddress: String,
        advertisementTimestampMs: Long,
        serviceUuid: String,
        rawServiceDataHex: String,
        accepted: Boolean,
        reason: String,
        leftSummary: String,
        rightSummary: String,
        caseSummary: String,
        repositoryUpdatedAtMs: Long?
    ) {
        val status = if (accepted) "ACCEPTED" else "REJECTED"
        val repoTs = repositoryUpdatedAtMs?.toString() ?: "NONE"
        val message = buildString {
            append("adv_pipeline ")
            append("mac=").append(macAddress.ifBlank { "UNKNOWN" })
            append(" advTs=").append(advertisementTimestampMs)
            append(" uuid=").append(serviceUuid)
            append(" serviceDataHex=[").append(rawServiceDataHex.ifBlank { "NONE" }).append("]")
            append(" status=").append(status)
            append(" reason=\"").append(reason).append("\"")
            append(" parsed=(L=").append(leftSummary)
            append(", R=").append(rightSummary)
            append(", Case=").append(caseSummary).append(")")
            append(" repoUpdatedAt=").append(repoTs)
        }
        if (accepted) {
            info(message)
        } else {
            debug(message)
        }
    }

    fun logRepositoryUpdate(
        macAddress: String,
        leftSummary: String,
        rightSummary: String,
        caseSummary: String,
        updatedAtMs: Long
    ) {
        info(
            "repo_commit mac=$macAddress parsed=(L=$leftSummary, R=$rightSummary, Case=$caseSummary) repoUpdatedAt=$updatedAtMs"
        )
    }

    fun debug(message: String) {
        customSink?.invoke("D", message)
        runCatching { Log.d(TAG, message) }
    }

    fun info(message: String) {
        customSink?.invoke("I", message)
        runCatching { Log.i(TAG, message) }
    }

    fun warn(message: String) {
        customSink?.invoke("W", message)
        runCatching { Log.w(TAG, message) }
    }
}
