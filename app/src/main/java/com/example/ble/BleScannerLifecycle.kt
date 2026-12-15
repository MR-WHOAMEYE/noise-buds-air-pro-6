package com.example.ble

/**
 * Explicit lifecycle state machine for the single authoritative BLE scanner registration.
 */
enum class ScannerLifecycleState(val displayLabel: String) {
    IDLE("Idle"),
    STARTING("Starting"),
    SCANNING("Scanning"),
    STOPPING("Stopping"),
    FAILED("Failed")
}

/**
 * Distinct, actionable BLE scan failure categories so the UI and diagnostics never conflate
 * Bluetooth disabled, missing permissions, unavailable scanner, rate limiting, or code-2
 * GATT scanner registration refusal.
 */
enum class ScanFailureCategory(val displayLabel: String) {
    PERMISSION_MISSING("Permission Missing"),
    BLUETOOTH_DISABLED("Bluetooth Disabled"),
    SCANNER_UNAVAILABLE("Scanner Unavailable"),
    ALREADY_STARTED("Already Started (Code 1)"),
    REGISTRATION_FAILED("Registration Failed (Code 2)"),
    INTERNAL_ERROR("Internal Stack Error (Code 3)"),
    FEATURE_UNSUPPORTED("BLE Scan Unsupported (Code 4)"),
    OUT_OF_HARDWARE_RESOURCES("Hardware Resources Exhausted (Code 5)"),
    SCANNING_TOO_FREQUENTLY("Rate Limited (Code 6)"),
    GENERIC("Scan Error")
}

data class ScanErrorDescriptor(
    val errorCode: Int?,
    val category: ScanFailureCategory,
    val userTitle: String,
    val userMessage: String,
    val diagnosticExplanation: String,
    val canRetry: Boolean,
    val allowsBoundedRecovery: Boolean,
    val enforcesCooldown: Boolean
)

/**
 * Structured diagnostic record for a single scanner lifecycle transition.
 * Intentionally excludes sensitive personal data or unrelated nearby device identifiers.
 */
data class ScannerLifecycleEvent(
    val id: Long,
    val timestampMillis: Long,
    val sessionId: Long,
    val caller: ScanCaller,
    val mode: BleScanMode,
    val lifecycleState: ScannerLifecycleState,
    val bluetoothEnabled: Boolean,
    val permissionsGranted: Boolean,
    val scannerAvailable: Boolean,
    val attemptNumber: Int,
    val callbackId: String,
    val registrationResult: String,
    val errorCode: Int?,
    val stopReason: String,
    val cleanupResult: String,
    val recoveryAttempted: Boolean,
    val recoveryResult: String,
    val detail: String
)

/**
 * Current BLE scanner lifecycle snapshot exposed to BLE Inspector and unit tests.
 */
data class BleScannerDiagnosticsSnapshot(
    val lifecycleState: ScannerLifecycleState = ScannerLifecycleState.IDLE,
    val activeSessionId: Long = 0L,
    val activeCaller: ScanCaller? = null,
    val activeMode: BleScanMode? = null,
    val activeCallbackId: String = "",
    val lastAttemptNumber: Int = 0,
    val lastRegistrationResult: String = "IDLE",
    val lastErrorCode: Int? = null,
    val lastFailureCategory: ScanFailureCategory? = null,
    val lastDiagnosticExplanation: String = "",
    val lastStopReason: String = "",
    val lastCleanupResult: String = "NONE",
    val lastRecoveryAttempted: Boolean = false,
    val lastRecoveryResult: String = "NONE",
    val cooldownUntilMillis: Long = 0L,
    val recentTransitions: List<ScannerLifecycleEvent> = emptyList()
) {
    fun cooldownRemainingMs(nowMillis: Long): Long =
        (cooldownUntilMillis - nowMillis).coerceAtLeast(0L)
}

/**
 * Pure-Kotlin catalog mapping Android [android.bluetooth.le.ScanCallback] error codes (1..6)
 * and platform precondition failures to actionable UI copy, recovery rules, and diagnostic
 * root-cause explanations.
 */
object BleScanErrorCatalog {
    // Mirror android.bluetooth.le.ScanCallback constants for pure-JVM testability
    const val SCAN_FAILED_ALREADY_STARTED = 1
    const val SCAN_FAILED_APPLICATION_REGISTRATION_FAILED = 2
    const val SCAN_FAILED_INTERNAL_ERROR = 3
    const val SCAN_FAILED_FEATURE_UNSUPPORTED = 4
    const val SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES = 5
    const val SCAN_FAILED_SCANNING_TOO_FREQUENTLY = 6

    fun describePrecondition(
        category: ScanFailureCategory,
        detail: String = ""
    ): ScanErrorDescriptor = when (category) {
        ScanFailureCategory.PERMISSION_MISSING -> ScanErrorDescriptor(
            errorCode = null,
            category = ScanFailureCategory.PERMISSION_MISSING,
            userTitle = "Bluetooth permission required",
            userMessage = detail.ifBlank { "Grant Nearby Devices / Bluetooth scan permission to discover your earbuds." },
            diagnosticExplanation = "Runtime Bluetooth scan/connect permission is not granted; platform startScan() was not invoked.",
            canRetry = true,
            allowsBoundedRecovery = false,
            enforcesCooldown = false
        )
        ScanFailureCategory.BLUETOOTH_DISABLED -> ScanErrorDescriptor(
            errorCode = null,
            category = ScanFailureCategory.BLUETOOTH_DISABLED,
            userTitle = "Bluetooth is turned off",
            userMessage = detail.ifBlank { "Turn on Bluetooth to scan for nearby Noise Air Buds Pro 6 advertisements." },
            diagnosticExplanation = "BluetoothAdapter is disabled or unavailable; active scan registrations were cleared.",
            canRetry = true,
            allowsBoundedRecovery = false,
            enforcesCooldown = false
        )
        ScanFailureCategory.SCANNER_UNAVAILABLE -> ScanErrorDescriptor(
            errorCode = null,
            category = ScanFailureCategory.SCANNER_UNAVAILABLE,
            userTitle = "BLE scanner unavailable",
            userMessage = detail.ifBlank { "Android returned a null BluetoothLeScanner. Wait a moment after enabling Bluetooth and retry." },
            diagnosticExplanation = "BluetoothAdapter.getBluetoothLeScanner() returned null even though Bluetooth appeared enabled (transient BT service startup or unsupported controller).",
            canRetry = true,
            allowsBoundedRecovery = false,
            enforcesCooldown = false
        )
        else -> ScanErrorDescriptor(
            errorCode = null,
            category = ScanFailureCategory.GENERIC,
            userTitle = "Unable to start BLE scan",
            userMessage = detail.ifBlank { "Unable to initialize BLE scanner." },
            diagnosticExplanation = detail.ifBlank { "Unexpected scanner precondition failure." },
            canRetry = true,
            allowsBoundedRecovery = false,
            enforcesCooldown = false
        )
    }

    fun describeErrorCode(
        errorCode: Int,
        hadPriorActiveSession: Boolean = false,
        cleanupSucceeded: Boolean = true,
        recoveryAttempted: Boolean = false,
        recoveryFailed: Boolean = false
    ): ScanErrorDescriptor = when (errorCode) {
        SCAN_FAILED_ALREADY_STARTED -> ScanErrorDescriptor(
            errorCode = errorCode,
            category = ScanFailureCategory.ALREADY_STARTED,
            userTitle = "Scanner session conflict",
            userMessage = if (recoveryFailed) {
                "Android reported an active BLE scan registration (code 1) that could not be cleared automatically. Tap Retry to try again."
            } else {
                "Duplicate BLE scan registration detected (code 1). Reconciling scanner state…"
            },
            diagnosticExplanation = "SCAN_FAILED_ALREADY_STARTED (1): Android rejected startScan() because this callback was already registered. Coordinator stopped the active handle (cleanupOk=$cleanupSucceeded) and reconciled state.",
            canRetry = true,
            allowsBoundedRecovery = true,
            enforcesCooldown = false
        )

        SCAN_FAILED_APPLICATION_REGISTRATION_FAILED -> {
            val lifecycleDiagnosis = buildString {
                append("SCAN_FAILED_APPLICATION_REGISTRATION_FAILED (2): Android BluetoothGatt.registerScanner() refused app registration. ")
                if (hadPriorActiveSession) {
                    append("A prior in-app session existed and was stopped before starting (cleanupOk=$cleanupSucceeded). ")
                } else {
                    append("No prior in-app scan session was active (clean IDLE start). ")
                }
                if (recoveryAttempted && recoveryFailed) {
                    append("Bounded recovery after callback cleanup and fresh BluetoothLeScanner lookup also received code 2, pointing to Android/OEM Bluetooth service scanner-slot exhaustion or a wedged BT stack rather than an active in-app callback leak.")
                } else if (recoveryAttempted) {
                    append("Cleaned up failed callback and initiated one controlled recovery attempt.")
                } else {
                    append("Likely caused by either a rapid previous callback teardown not yet settled in GATT or system-wide/OEM scanner client limit.")
                }
            }
            ScanErrorDescriptor(
                errorCode = errorCode,
                category = ScanFailureCategory.REGISTRATION_FAILED,
                userTitle = "Scanner registration refused (code 2)",
                userMessage = if (recoveryFailed) {
                    "Android's Bluetooth service refused BLE scanner registration (code 2) even after cleanup and automatic recovery. Wait a few seconds and tap Retry, or restart Bluetooth if other apps hold scanner slots."
                } else {
                    "Android refused BLE scanner registration (code 2). Cleaning up stale registration and recovering…"
                },
                diagnosticExplanation = lifecycleDiagnosis,
                canRetry = true,
                allowsBoundedRecovery = true,
                enforcesCooldown = false
            )
        }

        SCAN_FAILED_INTERNAL_ERROR -> ScanErrorDescriptor(
            errorCode = errorCode,
            category = ScanFailureCategory.INTERNAL_ERROR,
            userTitle = "Bluetooth stack error (code 3)",
            userMessage = "Android reported an internal Bluetooth stack error (code 3). Tap Retry to start a clean scan.",
            diagnosticExplanation = "SCAN_FAILED_INTERNAL_ERROR (3): Internal failure inside Android's Bluetooth service. Active callback cleaned up (cleanupOk=$cleanupSucceeded).",
            canRetry = true,
            allowsBoundedRecovery = false,
            enforcesCooldown = false
        )

        SCAN_FAILED_FEATURE_UNSUPPORTED -> ScanErrorDescriptor(
            errorCode = errorCode,
            category = ScanFailureCategory.FEATURE_UNSUPPORTED,
            userTitle = "BLE scanning unsupported (code 4)",
            userMessage = "This device or Bluetooth controller does not support the required BLE scanning feature (code 4).",
            diagnosticExplanation = "SCAN_FAILED_FEATURE_UNSUPPORTED (4): Controller/OS rejected BLE scan configuration as unsupported.",
            canRetry = false,
            allowsBoundedRecovery = false,
            enforcesCooldown = false
        )

        SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES -> ScanErrorDescriptor(
            errorCode = errorCode,
            category = ScanFailureCategory.OUT_OF_HARDWARE_RESOURCES,
            userTitle = "Bluetooth hardware busy (code 5)",
            userMessage = if (recoveryFailed) {
                "Bluetooth hardware scan slots are exhausted (code 5). Close other Bluetooth scanning apps and tap Retry."
            } else {
                "Bluetooth hardware scan resources exhausted (code 5). Clearing active session and retrying…"
            },
            diagnosticExplanation = "SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES (5): Controller hardware filter/scanner slots exhausted. CleanupOk=$cleanupSucceeded, recoveryAttempted=$recoveryAttempted, recoveryFailed=$recoveryFailed.",
            canRetry = true,
            allowsBoundedRecovery = true,
            enforcesCooldown = false
        )

        SCAN_FAILED_SCANNING_TOO_FREQUENTLY -> ScanErrorDescriptor(
            errorCode = errorCode,
            category = ScanFailureCategory.SCANNING_TOO_FREQUENTLY,
            userTitle = "Scanning temporarily throttled (code 6)",
            userMessage = "Android temporarily paused BLE scanning due to frequent start requests (code 6). Wait a few seconds before retrying.",
            diagnosticExplanation = "SCAN_FAILED_SCANNING_TOO_FREQUENTLY (6): Android 5-starts-per-30s scan throttle triggered. Enforcing cooldown to prevent repeated registration churn.",
            canRetry = true,
            allowsBoundedRecovery = false,
            enforcesCooldown = true
        )

        else -> ScanErrorDescriptor(
            errorCode = errorCode,
            category = ScanFailureCategory.GENERIC,
            userTitle = "BLE scan error (code $errorCode)",
            userMessage = "BLE scanner failed with Android error code $errorCode. Tap Retry to start a new scan.",
            diagnosticExplanation = "Unhandled ScanCallback error code $errorCode. CleanupOk=$cleanupSucceeded.",
            canRetry = true,
            allowsBoundedRecovery = false,
            enforcesCooldown = false
        )
    }
}
