package com.example.ble

import android.util.Log

/**
 * Structured logger for each stage (1..10) of the BLE-to-UI telemetry pipeline.
 * Safely falls back to customSink / no-op in pure JVM unit tests where android.util.Log is unmocked.
 */
object BlePipelineLogger {
    const val TAG: String = "NoiseBlePipeline"

    @Volatile
    var customSink: ((level: String, message: String) -> Unit)? = null

    fun logStage(
        stage: PipelineStage,
        passed: Boolean,
        detail: String
    ) {
        val outcome = if (passed) "OK" else "FAIL"
        val message = "stage=${stage.number}_${stage.name} outcome=$outcome detail=\"$detail\""
        if (passed) {
            info(message)
        } else {
            warn(message)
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
            "stage=9_REPOSITORY_PERSISTENCE outcome=OK mac=$macAddress parsed=(L=$leftSummary, R=$rightSummary, Case=$caseSummary) repoUpdatedAt=$updatedAtMs"
        )
    }

    fun logUiUpdated(
        leftPercent: Int?,
        rightPercent: Int?,
        casePercent: Int?,
        freshness: String,
        updatedAtMs: Long
    ) {
        info(
            "stage=10_UI_STATE_UPDATED outcome=OK L=${leftPercent ?: "--"} R=${rightPercent ?: "--"} Case=${casePercent ?: "--"} freshness=$freshness ts=$updatedAtMs"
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
