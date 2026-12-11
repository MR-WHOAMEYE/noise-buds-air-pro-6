package com.example.ble

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

enum class PipelineStage(val number: Int, val title: String) {
    SCAN_STARTED(1, "Scan started"),
    ADVERTISEMENT_RECEIVED(2, "Advertisement received"),
    DEVICE_ADDRESS_RSSI(3, "Device address & RSSI"),
    SERVICE_UUID_0X4351(4, "Service UUID 0x4351"),
    RAW_SERVICE_DATA(5, "Raw service-data bytes"),
    HEADER_VALIDATION(6, "Header validation"),
    TLV_DECODING(7, "TLV decoding"),
    IDENTITY_VALIDATION(8, "MAC / identity validation"),
    REPOSITORY_PERSISTENCE(9, "Repository persistence"),
    UI_STATE_UPDATED(10, "UI state updated")
}

enum class StageStatus {
    PENDING,
    PASSED,
    FAILED,
    SKIPPED
}

data class StageDiagnosticEntry(
    val stage: PipelineStage,
    val status: StageStatus = StageStatus.PENDING,
    val detail: String = "Waiting…",
    val updatedAtMillis: Long = 0L
)

data class DiagnosticAttemptLog(
    val id: Long,
    val timestampMillis: Long,
    val stage: PipelineStage,
    val status: StageStatus,
    val message: String
)

data class BleDiagnosticsSnapshot(
    val stages: List<StageDiagnosticEntry> = PipelineStage.entries.map { StageDiagnosticEntry(it) },
    val recentLogs: List<DiagnosticAttemptLog> = emptyList(),
    val lastRejectionReason: String = "",
    val lastCandidateMac: String = "",
    val lastCandidateRssi: Int? = null,
    val lastMatchedBy: String = "",
    val macMismatchDetected: Boolean = false,
    val lastAttemptAtMillis: Long = 0L
)

/**
 * Thread-safe end-to-end 10-stage diagnostics tracker consumed by BLE Inspector and unit tests.
 */
class BleDiagnosticsTracker {

    private val lock = Any()
    private val nextLogId = AtomicLong(1L)
    private val stageMap = LinkedHashMap<PipelineStage, StageDiagnosticEntry>().apply {
        PipelineStage.entries.forEach { put(it, StageDiagnosticEntry(it)) }
    }
    private val logBuffer = ArrayDeque<DiagnosticAttemptLog>()

    private val _snapshot = MutableStateFlow(BleDiagnosticsSnapshot())
    val snapshot: StateFlow<BleDiagnosticsSnapshot> = _snapshot.asStateFlow()

    fun beginScanSession(
        modeLabel: String,
        filterSummary: String,
        timestampMillis: Long = System.currentTimeMillis()
    ) {
        synchronized(lock) {
            PipelineStage.entries.forEach { stage ->
                stageMap[stage] = StageDiagnosticEntry(stage = stage, status = StageStatus.PENDING, detail = "Waiting…")
            }
            updateStageLocked(
                stage = PipelineStage.SCAN_STARTED,
                status = StageStatus.PASSED,
                detail = "$modeLabel · Filter: $filterSummary",
                timestampMillis = timestampMillis,
                appendLog = true
            )
            emitSnapshotLocked(timestampMillis = timestampMillis)
        }
        BlePipelineLogger.logStage(PipelineStage.SCAN_STARTED, true, "$modeLabel ($filterSummary)")
    }

    fun failScanStart(
        reason: String,
        timestampMillis: Long = System.currentTimeMillis()
    ) {
        synchronized(lock) {
            updateStageLocked(
                stage = PipelineStage.SCAN_STARTED,
                status = StageStatus.FAILED,
                detail = reason,
                timestampMillis = timestampMillis,
                appendLog = true
            )
            emitSnapshotLocked(
                rejectionReason = reason,
                timestampMillis = timestampMillis
            )
        }
        BlePipelineLogger.logStage(PipelineStage.SCAN_STARTED, false, reason)
    }

    fun recordAdvertisementStages(
        macAddress: String,
        rssi: Int,
        hasServiceUuid0x4351: Boolean,
        rawServiceDataHex: String,
        headerResult: NoiseBleDecoder.HeaderValidationResult?,
        decodeResult: NoiseBleDecoder.DecodeResult,
        identityResult: NoiseBleDecoder.IdentityValidationResult?,
        timestampMillis: Long = System.currentTimeMillis()
    ) {
        val maskedMac = macAddress.ifBlank { "UNKNOWN" }
        synchronized(lock) {
            // Stage 2: Advertisement received
            updateStageLocked(
                stage = PipelineStage.ADVERTISEMENT_RECEIVED,
                status = StageStatus.PASSED,
                detail = "BLE packet captured",
                timestampMillis = timestampMillis,
                appendLog = false
            )

            // Stage 3: Device address & RSSI
            updateStageLocked(
                stage = PipelineStage.DEVICE_ADDRESS_RSSI,
                status = StageStatus.PASSED,
                detail = "$maskedMac · $rssi dBm",
                timestampMillis = timestampMillis,
                appendLog = true
            )

            // Stage 4: Service UUID 0x4351
            if (!hasServiceUuid0x4351) {
                val reason = "Service UUID 0x4351 missing (unrelated advertisement omitted)"
                updateStageLocked(
                    stage = PipelineStage.SERVICE_UUID_0X4351,
                    status = StageStatus.FAILED,
                    detail = reason,
                    timestampMillis = timestampMillis,
                    appendLog = true
                )
                markRemainingSkippedLocked(fromStageNumber = 5, timestampMillis = timestampMillis)
                emitSnapshotLocked(
                    rejectionReason = reason,
                    candidateMac = maskedMac,
                    candidateRssi = rssi,
                    timestampMillis = timestampMillis
                )
                BlePipelineLogger.logStage(PipelineStage.SERVICE_UUID_0X4351, false, reason)
                return
            }

            updateStageLocked(
                stage = PipelineStage.SERVICE_UUID_0X4351,
                status = StageStatus.PASSED,
                detail = "UUID 0x4351 found",
                timestampMillis = timestampMillis,
                appendLog = true
            )

            // Stage 5: Raw service-data bytes
            val hexDetail = rawServiceDataHex.ifBlank { "EMPTY" }
            if (rawServiceDataHex.isBlank()) {
                val reason = "Empty 0x4351 service-data payload"
                updateStageLocked(
                    stage = PipelineStage.RAW_SERVICE_DATA,
                    status = StageStatus.FAILED,
                    detail = reason,
                    timestampMillis = timestampMillis,
                    appendLog = true
                )
                markRemainingSkippedLocked(fromStageNumber = 6, timestampMillis = timestampMillis)
                emitSnapshotLocked(
                    rejectionReason = reason,
                    candidateMac = maskedMac,
                    candidateRssi = rssi,
                    timestampMillis = timestampMillis
                )
                BlePipelineLogger.logStage(PipelineStage.RAW_SERVICE_DATA, false, reason)
                return
            }

            updateStageLocked(
                stage = PipelineStage.RAW_SERVICE_DATA,
                status = StageStatus.PASSED,
                detail = hexDetail,
                timestampMillis = timestampMillis,
                appendLog = true
            )

            // Stage 6: Header validation
            if (headerResult == null || !headerResult.isValid) {
                val reason = headerResult?.reason ?: "Header validation failed"
                updateStageLocked(
                    stage = PipelineStage.HEADER_VALIDATION,
                    status = StageStatus.FAILED,
                    detail = reason,
                    timestampMillis = timestampMillis,
                    appendLog = true
                )
                markRemainingSkippedLocked(fromStageNumber = 7, timestampMillis = timestampMillis)
                emitSnapshotLocked(
                    rejectionReason = reason,
                    candidateMac = maskedMac,
                    candidateRssi = rssi,
                    timestampMillis = timestampMillis
                )
                BlePipelineLogger.logStage(PipelineStage.HEADER_VALIDATION, false, reason)
                return
            }

            updateStageLocked(
                stage = PipelineStage.HEADER_VALIDATION,
                status = StageStatus.PASSED,
                detail = headerResult.reason,
                timestampMillis = timestampMillis,
                appendLog = true
            )

            // Stage 7: TLV decoding
            if (decodeResult !is NoiseBleDecoder.DecodeResult.Accepted) {
                val reason = (decodeResult as NoiseBleDecoder.DecodeResult.Rejected).reason
                updateStageLocked(
                    stage = PipelineStage.TLV_DECODING,
                    status = StageStatus.FAILED,
                    detail = reason,
                    timestampMillis = timestampMillis,
                    appendLog = true
                )
                markRemainingSkippedLocked(fromStageNumber = 8, timestampMillis = timestampMillis)
                emitSnapshotLocked(
                    rejectionReason = reason,
                    candidateMac = maskedMac,
                    candidateRssi = rssi,
                    timestampMillis = timestampMillis
                )
                BlePipelineLogger.logStage(PipelineStage.TLV_DECODING, false, reason)
                return
            }

            val packet = decodeResult.packet
            val tlvSummary = "L=${packet.left?.toLogSummary() ?: "--"}, " +
                "R=${packet.right?.toLogSummary() ?: "--"}, " +
                "Case=${packet.chargingCase?.toLogSummary() ?: "--"}"
            updateStageLocked(
                stage = PipelineStage.TLV_DECODING,
                status = StageStatus.PASSED,
                detail = tlvSummary,
                timestampMillis = timestampMillis,
                appendLog = true
            )

            // Stage 8: Identity / MAC validation
            when (identityResult) {
                null -> {
                    // Discovery-only mode (no telemetry commit)
                    updateStageLocked(
                        stage = PipelineStage.IDENTITY_VALIDATION,
                        status = StageStatus.SKIPPED,
                        detail = "Discovery mode (candidate listed without telemetry commit)",
                        timestampMillis = timestampMillis,
                        appendLog = true
                    )
                    markRemainingSkippedLocked(fromStageNumber = 9, timestampMillis = timestampMillis)
                    emitSnapshotLocked(
                        rejectionReason = "",
                        candidateMac = maskedMac,
                        candidateRssi = rssi,
                        timestampMillis = timestampMillis
                    )
                }
                is NoiseBleDecoder.IdentityValidationResult.Rejected -> {
                    updateStageLocked(
                        stage = PipelineStage.IDENTITY_VALIDATION,
                        status = StageStatus.FAILED,
                        detail = identityResult.reason,
                        timestampMillis = timestampMillis,
                        appendLog = true
                    )
                    markRemainingSkippedLocked(fromStageNumber = 9, timestampMillis = timestampMillis)
                    emitSnapshotLocked(
                        rejectionReason = identityResult.reason,
                        candidateMac = maskedMac,
                        candidateRssi = rssi,
                        timestampMillis = timestampMillis
                    )
                    BlePipelineLogger.logStage(PipelineStage.IDENTITY_VALIDATION, false, identityResult.reason)
                }
                is NoiseBleDecoder.IdentityValidationResult.Accepted -> {
                    updateStageLocked(
                        stage = PipelineStage.IDENTITY_VALIDATION,
                        status = StageStatus.PASSED,
                        detail = identityResult.explanation,
                        timestampMillis = timestampMillis,
                        appendLog = true
                    )
                    emitSnapshotLocked(
                        rejectionReason = "",
                        candidateMac = identityResult.normalizedMac,
                        candidateRssi = rssi,
                        matchedBy = identityResult.matchType.name,
                        macMismatch = identityResult.macMismatchWithConfigured,
                        timestampMillis = timestampMillis
                    )
                    BlePipelineLogger.logStage(PipelineStage.IDENTITY_VALIDATION, true, identityResult.explanation)
                }
            }
        }

        // Emit structured stage logs outside lock
        BlePipelineLogger.logStage(PipelineStage.ADVERTISEMENT_RECEIVED, true, "mac=$maskedMac")
        BlePipelineLogger.logStage(PipelineStage.DEVICE_ADDRESS_RSSI, true, "$maskedMac RSSI=$rssi dBm")
        if (hasServiceUuid0x4351) {
            BlePipelineLogger.logStage(PipelineStage.SERVICE_UUID_0X4351, true, "0x4351 present")
            BlePipelineLogger.logStage(PipelineStage.RAW_SERVICE_DATA, true, rawServiceDataHex)
        }
        if (headerResult?.isValid == true) {
            BlePipelineLogger.logStage(PipelineStage.HEADER_VALIDATION, true, headerResult.reason)
        }
        if (decodeResult is NoiseBleDecoder.DecodeResult.Accepted) {
            val pkt = decodeResult.packet
            BlePipelineLogger.logStage(
                PipelineStage.TLV_DECODING,
                true,
                "L=${pkt.left?.percentage ?: "--"} R=${pkt.right?.percentage ?: "--"} Case=${pkt.chargingCase?.percentage ?: "--"}"
            )
        }
    }

    fun recordRepositoryPersistence(
        committed: Boolean,
        detail: String,
        timestampMillis: Long = System.currentTimeMillis()
    ) {
        synchronized(lock) {
            updateStageLocked(
                stage = PipelineStage.REPOSITORY_PERSISTENCE,
                status = if (committed) StageStatus.PASSED else StageStatus.FAILED,
                detail = detail,
                timestampMillis = timestampMillis,
                appendLog = true
            )
            emitSnapshotLocked(
                rejectionReason = if (committed) null else detail,
                timestampMillis = timestampMillis
            )
        }
        BlePipelineLogger.logStage(PipelineStage.REPOSITORY_PERSISTENCE, committed, detail)
    }

    fun recordUiStateUpdated(
        detail: String,
        timestampMillis: Long = System.currentTimeMillis()
    ) {
        synchronized(lock) {
            updateStageLocked(
                stage = PipelineStage.UI_STATE_UPDATED,
                status = StageStatus.PASSED,
                detail = detail,
                timestampMillis = timestampMillis,
                appendLog = true
            )
            emitSnapshotLocked(timestampMillis = timestampMillis)
        }
    }

    fun recordScanCompletedWithoutValidPacket(
        reason: String,
        timestampMillis: Long = System.currentTimeMillis()
    ) {
        synchronized(lock) {
            val advStatus = stageMap[PipelineStage.ADVERTISEMENT_RECEIVED]?.status
            if (advStatus == StageStatus.PENDING) {
                updateStageLocked(
                    stage = PipelineStage.ADVERTISEMENT_RECEIVED,
                    status = StageStatus.FAILED,
                    detail = reason,
                    timestampMillis = timestampMillis,
                    appendLog = true
                )
            }
            emitSnapshotLocked(
                rejectionReason = reason,
                timestampMillis = timestampMillis
            )
        }
        BlePipelineLogger.warn("scan_timeout reason=\"$reason\"")
    }

    fun clear() {
        synchronized(lock) {
            PipelineStage.entries.forEach { stage ->
                stageMap[stage] = StageDiagnosticEntry(stage)
            }
            logBuffer.clear()
            _snapshot.value = BleDiagnosticsSnapshot()
        }
    }

    private fun updateStageLocked(
        stage: PipelineStage,
        status: StageStatus,
        detail: String,
        timestampMillis: Long,
        appendLog: Boolean
    ) {
        stageMap[stage] = StageDiagnosticEntry(
            stage = stage,
            status = status,
            detail = detail,
            updatedAtMillis = timestampMillis
        )
        if (appendLog) {
            logBuffer.addFirst(
                DiagnosticAttemptLog(
                    id = nextLogId.getAndIncrement(),
                    timestampMillis = timestampMillis,
                    stage = stage,
                    status = status,
                    message = detail
                )
            )
            while (logBuffer.size > MAX_LOG_ENTRIES) {
                logBuffer.removeLast()
            }
        }
    }

    private fun markRemainingSkippedLocked(fromStageNumber: Int, timestampMillis: Long) {
        PipelineStage.entries
            .filter { it.number >= fromStageNumber }
            .forEach { stage ->
                stageMap[stage] = StageDiagnosticEntry(
                    stage = stage,
                    status = StageStatus.SKIPPED,
                    detail = "Skipped after Stage ${fromStageNumber - 1}",
                    updatedAtMillis = timestampMillis
                )
            }
    }

    private fun emitSnapshotLocked(
        rejectionReason: String? = null,
        candidateMac: String? = null,
        candidateRssi: Int? = null,
        matchedBy: String? = null,
        macMismatch: Boolean? = null,
        timestampMillis: Long
    ) {
        val current = _snapshot.value
        _snapshot.value = current.copy(
            stages = PipelineStage.entries.map { stageMap[it] ?: StageDiagnosticEntry(it) },
            recentLogs = logBuffer.toList(),
            lastRejectionReason = rejectionReason ?: current.lastRejectionReason,
            lastCandidateMac = candidateMac ?: current.lastCandidateMac,
            lastCandidateRssi = candidateRssi ?: current.lastCandidateRssi,
            lastMatchedBy = matchedBy ?: current.lastMatchedBy,
            macMismatchDetected = macMismatch ?: current.macMismatchDetected,
            lastAttemptAtMillis = timestampMillis
        )
    }

    companion object {
        private const val MAX_LOG_ENTRIES = 30
        val shared: BleDiagnosticsTracker = BleDiagnosticsTracker()
    }
}
