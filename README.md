# Noise Buds — Battery Monitor for Noise Air Buds Pro 6

A pure-black OLED monochrome Android companion app for **Noise Air Buds Pro 6** that passively reads **Left Earbud**, **Right Earbud**, and **Charging Case** battery levels over Bluetooth Low Energy (BLE) — completely on-device, with zero cloud dependency and zero location tracking on Android 12+.

---

## Features

- **Passive BLE Telemetry (`Service UUID 0x4351`)**
  - Decodes real-time battery percentages and charging states for Left Bud, Right Bud, and Charging Case directly from BLE advertising packets without interrupting active A2DP/HFP audio connections.
  - Supports both confirmed protocol header variants (`0x00` and `0x01` flag bytes) while rejecting arbitrary/corrupt frames.
  - Handles rotating or alternate BLE MAC addresses via Service UUID filtering plus application-layer identity verification (configured MAC **or** `"Noise Air Buds Pro 6"` name match) with one-tap MAC adoption.
- **Honest Freshness & Caching**
  - Separates **Live**, **Stale (cached)**, and **Unavailable (`--`)** states per component with individual timestamps.
  - Never fabricates `0%` or placeholder readings when a component is disconnected (`0xFF`) or absent from a scan.
- **Pure-Black OLED Monochrome UI (Jetpack Compose + Material 3)**
  - **Dashboard**: Scroll-driven 3D parallax open-case render, Left/Right/Case battery cards, live scan countdown button, freshness badges, and explicit scan error feedback.
  - **Device Hub & Detail Views**: Dedicated Left Bud, Right Bud, and Charging Case detail screens with a local charging-case battery history chart.
  - **Raw BLE Inspector & 10-Stage Pipeline Diagnostics**: Inspects decoded TLV tag/value pairs, header flag variant, copyable `0x4351` service payload hex, collapsible raw advertisement bytes, a live **10-stage pipeline trace** (`Scan started` → `UI state updated`), exact rejection reasons, and a bounded recent scan attempt log.
  - **Settings**: Editable target MAC address, Left/Right channel swap calibration, configurable scan burst duration (`10s` / `15s` / `30s`), background monitoring notification toggle, automatic scan on Bluetooth connect, and cache reset.
- **Home Screen Widgets (Jetpack Glance)**
  - Responsive **2×1 Compact** and **4×1 Wide** pure-black monochrome widgets sharing the exact same `BatteryRepository` DataStore source as the main app, with one-tap passive BLE refresh.
- **Optional Background Monitoring & Auto-Scan**
  - Optional low-priority foreground service (`connectedDevice`) displaying `L | R | Case` status in the notification shade.
  - Broadcast receiver triggers serialized passive scan bursts on earbud ACL connection or Bluetooth enable events.
- **Built-In GitHub Releases Self-Updater**
  - Checks public GitHub Releases via HTTPS REST API (15-minute local cache, no token required).
  - SemVer 2.0.0 version comparison with **Stable** and **Nightly/Beta** channels and downgrade protection.
  - Architecture-aware APK selection, WorkManager background streaming downloads, HTTPS redirect host allow-listing, SHA-256 signing certificate verification, and native Android `FileProvider` Package Installer handoff.

---

## BLE `0x4351` Protocol Specification

Noise Air Buds Pro 6 broadcast battery telemetry inside **AD Type `0x16` (16-bit Service Data)** for UUID `0x4351` (`00004351-0000-1000-8000-00805F9B34FB`).

### Packet Layout (15-byte Service Data Payload)

| Offset | Length | Field | Validation Rules |
| :--- | :--- | :--- | :--- |
| `0` | 1 byte | State / Flag Byte | Confirmed values: `0x00` or `0x01` (other values rejected) |
| `1..8` | 8 bytes | Protocol Signature | Fixed: `01 00 06 02 00 03 DF FF` |
| `9..14` | 6 bytes | TLV Battery Pairs | Repeating 2-byte `[Tag, Value]` entries |

### TLV Tags & Value Decoding

| Tag | Component |
| :--- | :--- |
| `0x11` | Left Earbud |
| `0x12` or `0x13` | Right Earbud |
| `0x14` | Charging Case |

| Raw Unsigned Value | Interpretation |
| :--- | :--- |
| `0..100` (`0x00..0x64`) | Not charging — `percentage = value` |
| `101..164` (`0x65..0xA4`) | Charging / in case (`+0x40` offset) — `percentage = value - 64` |
| `255` (`0xFF`) | Disconnected / unknown (`null` — keeps previous cached value or shows `--`) |
| `165..254` (`0xA5..0xFE`) | Invalid / corrupt byte (rejected as `null`, never clamped to `100%`) |

### Example Captured Payloads

- **Variant `0x01`**: `01 01 00 06 02 00 03 DF FF 11 33 13 56 14 2B` → Left `51%`, Right `86%`, Case `43%`
- **Variant `0x00`**: `00 01 00 06 02 00 03 DF FF 11 3E 12 5C 14 58` → Left `62%`, Right `92%`, Case `88%`

---

## Architecture & Project Structure

The app follows **MVVM** with unidirectional state flows (`StateFlow` / `DataStore`), constructor injection, and strict separation between platform BLE scanning, pure-Kotlin protocol decoding, persistence, and Compose UI.

```text
app/src/main/java/com/example/
├── MainActivity.kt                     # Edge-to-edge NavHost, bottom bar, runtime permission flow
├── ble/
│   ├── NoiseBleDecoder.kt              # Pure-Kotlin 0x4351 header/TLV parser & device identity validator
│   ├── BleScanCoordinator.kt           # Mutex + monotonic sessionId coordinator (max 1 active BLE scan)
│   ├── BleDiagnosticsTracker.kt        # Thread-safe 10-stage pipeline trace & recent attempt log
│   ├── BlePipelineLogger.kt            # Structured logcat logger (tag: NoiseBlePipeline)
│   ├── NoiseBleScannerManager.kt       # UUID 0x4351 ScanFilter, discovery vs telemetry modes, quick burst
│   ├── BatteryMonitorService.kt        # Optional connectedDevice foreground service
│   └── BluetoothConnectionReceiver.kt  # Auto-scan trigger on ACL_CONNECTED / adapter state change
├── data/
│   └── BatteryRepository.kt            # Preferences DataStore persistence, freshness engine, case history
├── ui/
│   ├── NoiseBudsViewModel.kt           # Combines repository, scanner, diagnostics, and freshness clock
│   ├── components/                     # Monochrome cards, parallax render, haptics, time formatters
│   ├── screens/
│   │   ├── OnboardingScreens.kt        # Splash, Welcome, Permissions, Discovery
│   │   ├── DashboardScreen.kt          # Main battery dashboard
│   │   ├── DetailScreens.kt            # Device hub, Left/Right bud detail, Charging Case + history chart
│   │   ├── BleInspectorScreen.kt       # Raw BLE hex & TLV inspector
│   │   ├── BleInspectorDiagnosticsSection.kt  # 10-stage trace, MAC mismatch card, recent attempt log
│   │   └── SettingsScreen.kt           # MAC config, L/R swap, monitoring, scan duration, updates
│   └── theme/                          # Pure-black OLED color scheme & typography
├── widget/
│   ├── BudsBatteryWidget.kt            # Responsive 2x1 & 4x1 Jetpack Glance widget + refresh ActionCallback
│   └── BudsBatteryWidgetReceiver.kt    # AppWidgetProvider receivers
└── updater/
    ├── GitHubReleaseRepository.kt      # Public GitHub Releases API client & 15-min cache
    ├── VersionComparator.kt            # SemVer 2.0.0 comparator & channel filtering
    ├── ApkAssetSelector.kt             # Device ABI compatibility scorer
    ├── ApkDownloader.kt                # HTTPS-only streaming downloader with redirect allowlist
    ├── UpdateDownloadWorker.kt         # WorkManager background download worker
    ├── ApkVerifier.kt                  # ZIP/Manifest, package ID, downgrade, and SHA-256 signer checks
    ├── ApkInstaller.kt                 # FileProvider URI & native Package Installer intent helper
    ├── UpdateManager.kt                # End-to-end updater coordinator
    ├── UpdatePreferences.kt            # Updater DataStore settings & release cache
    ├── UpdateNotificationHelper.kt     # Update available notifications
    └── ui/                             # UpdateScreen & UpdateViewModel
```

### Scan Concurrency Design

All scan entry points (**Dashboard**, **Widget**, **Discovery**, **BLE Inspector**, **Foreground Service**, and **Auto-Scan Receiver**) route through `BleScanCoordinator`:

- A coroutine `Mutex` guarantees **at most one active BLE scan** at any moment.
- Each scan owns a monotonic `sessionId`; callbacks check `isSessionActive(sessionId)` before processing results, and stale timeouts call `stopSessionIfMatches(sessionId)` so an older burst can never cancel a newer scan.
- Background callers coalesce (`replaceExisting = false`) when a foreground scan is already active, while explicit user actions cleanly tear down the previous callback before starting a new burst.

---

## Tech Stack & Requirements

- **Language**: Kotlin `2.4.21`
- **Build System**: Gradle `9.3.1` (Kotlin DSL) + Android Gradle Plugin `9.1.1`
- **SDK Targets**: `minSdk = 24` (Android 7.0), `compileSdk = 36`, `targetSdk = 36` (Android 16)
- **JDK**: Java 21 (Temurin recommended)
- **Key Libraries**:
  - Jetpack Compose (Material 3, Navigation Compose)
  - Jetpack Glance (`1.1.1`) for home-screen widgets
  - Jetpack DataStore Preferences (`1.1.7`)
  - WorkManager (`2.12.0`)
  - OkHttp (`4.10.0`) & Moshi (`1.15.2`) for GitHub Releases updater
  - Kotlin Coroutines (`1.10.2`)

---

## Permissions & Privacy

All telemetry processing is **100% on-device** with no analytics, no accounts, and no cloud telemetry storage.

| Permission | Android Version | Purpose |
| :--- | :--- | :--- |
| `BLUETOOTH_SCAN` (`neverForLocation`) | Android 12+ (API 31+) | Passive BLE scanning for `0x4351` packets without requesting GPS/location access |
| `BLUETOOTH_CONNECT` | Android 12+ (API 31+) | Reading paired/advertised Bluetooth device name and connection events |
| `ACCESS_FINE_LOCATION` | Android 7–11 (API ≤ 30) | Required by legacy Android BLE scanning APIs only |
| `POST_NOTIFICATIONS` | Android 13+ (API 33+) | Optional persistent battery notification & update-available alerts |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_CONNECTED_DEVICE` | Android 14+ | Optional background battery monitor service |
| `INTERNET` | All | Public GitHub Releases API check & HTTPS APK downloads in the self-updater |
| `REQUEST_INSTALL_PACKAGES` | Android 8+ (API 26+) | User-confirmed APK updates via Android's native Package Installer |

---

## Building Locally

### Prerequisites
- JDK 21
- Android SDK with platform 36 installed (`ANDROID_SDK_ROOT` configured)

### Debug Build

```bash
./gradlew :app:assembleDebug
```

You can optionally inject version metadata and the GitHub updater repository at build time:

```bash
./gradlew :app:assembleDebug \
  -PappVersionName="1.0.5" \
  -PappVersionCode=10005 \
  -PgithubOwner="YOUR_GITHUB_USERNAME" \
  -PgithubRepo="noise-buds-air-pro-6"
```

### Signed Release Build

```bash
export KEYSTORE_PATH="/path/to/my-upload-key.jks"
export STORE_PASSWORD="your-store-password"
export KEY_PASSWORD="your-key-password"

./gradlew :app:assembleRelease \
  -PappVersionName="1.0.5" \
  -PappVersionCode=10005 \
  -PgithubOwner="YOUR_GITHUB_USERNAME" \
  -PgithubRepo="noise-buds-air-pro-6"
```

The generated APK is written to:
- Debug: `app/build/outputs/apk/debug/app-debug.apk`
- Release: `app/build/outputs/apk/release/app-release.apk`

---

## Running Tests

Run the full unit test suite (including Robolectric):

```bash
./gradlew :app:testDebugUnitTest
```

Run pure-JVM unit tests only (no Android SDK download required):

```bash
./gradlew :app:testDebugUnitTest \
  --tests "com.example.NoiseBleDecoderTest" \
  --tests "com.example.BlePipelineVerificationTest" \
  --tests "com.example.BleScanCoordinatorTest" \
  --tests "com.example.UpdaterPhase1Test" \
  --tests "com.example.UpdaterPhase2Test" \
  --tests "com.example.UpdaterPhase3Test" \
  --tests "com.example.UpdaterIntegrationTest" \
  --tests "com.example.ExampleUnitTest"
```

### Test Coverage Highlights
- **`NoiseBleDecoderTest`**: Validates both `0x00` and `0x01` header variants, malformed/truncated headers, charging `+0x40` offset, `0xFF` / out-of-range rejection, raw AD `0x16` extraction, and device identity rules.
- **`BlePipelineVerificationTest`**: Verifies zero default mock values, rotating MAC name-fallback acceptance, one-tap MAC adoption, partial updates preserving cached values, Live/Stale/Unavailable transitions, 10-stage diagnostics trace, and widget status formatting.
- **`BleScanCoordinatorTest`**: Stress-tests 10-way concurrent scan serialization, background coalescing, stale timeout protection, lifecycle cleanup, and failure rollback.
- **`UpdaterPhase1Test` / `UpdaterPhase2Test` / `UpdaterPhase3Test` / `UpdaterIntegrationTest`**: Verifies GitHub JSON parsing, 15-minute cache TTL, SemVer 2.0.0 comparison, ABI asset selection, HTTPS redirect host allowlist, and APK verification rules.

---

## CI/CD & Auto-Versioned GitHub Releases

The workflow at `.github/workflows/android-ci-release.yml` automates testing, versioning, APK builds, and GitHub Releases:

- **Push to `main`**: Automatically inspects existing `vX.Y.Z` tags, increments the patch version (`v1.0.1`, `v1.0.2`, ...), computes `versionCode = major*10000 + minor*100 + patch`, runs unit tests, builds the APK, pushes the new tag, and publishes a GitHub Release with the APK and `checksums.txt`. Include `[skip release]` in a commit message to run CI without creating a release.
- **Push tag `v*`**: Builds and publishes a release for that exact tag (tags containing `-`, e.g., `v1.2.0-beta.1`, are marked as prereleases for the Nightly/Beta channel).
- **Manual Trigger (`workflow_dispatch`)**: Allows specifying an explicit tag and prerelease toggle.

### Configuring Consistent Release Signing (Required for In-App Updates)

For the in-app updater to verify and upgrade smoothly without signing certificate errors, every published APK must be signed with the **same persistent keystore**.

1. Generate a persistent upload keystore once (alias must be `upload` to match `app/build.gradle.kts`):
   ```bash
   keytool -genkeypair -v -keystore my-upload-key.jks -alias upload \
     -keyalg RSA -keysize 2048 -validity 10000
   ```
2. Base64-encode the keystore:
   ```bash
   base64 -w 0 my-upload-key.jks
   ```
3. Add these **Repository Secrets** in GitHub (**Settings → Secrets and variables → Actions**):
   - `KEYSTORE_BASE64`: Base64 string of `my-upload-key.jks`
   - `STORE_PASSWORD`: Keystore password
   - `KEY_PASSWORD`: Key password
4. Ensure your GitHub repository is **public** (or install updates manually if private, as the in-app updater intentionally operates without a GitHub token).

---

## Troubleshooting

- **Dashboard shows `--` / `Unavailable` or `No valid 0x4351 packet received`**:
  - Open the Noise Air Buds Pro 6 charging case lid — earbuds only advertise `0x4351` battery telemetry while actively broadcasting (usually with the lid open or right after connecting).
  - Open **Settings → Raw BLE Inspector** and tap **Refresh** to see which of the **10 pipeline stages** passed or failed, along with the exact rejection reason.
  - On OEM Android skins (such as Vivo OriginOS, Xiaomi HyperOS, or Samsung One UI), ensure **Nearby devices** permission is allowed and set battery usage to **Unrestricted** for background/widget scans.
- **Earbuds advertise on a different / rotating MAC address**:
  - The scanner filters by Service UUID `0x4351` rather than hardware MAC and accepts packets matching `"Noise Air Buds Pro 6"`. Open **Settings → Device** or **BLE Inspector** and tap **USE DETECTED** to adopt the new address without clearing valid telemetry.
- **In-app update says *"APK signing certificate SHA-256 does not match the installed app"***:
  - The currently installed APK was signed with a different key than the GitHub Release APK (e.g., switching from a local/debug build to a signed CI release, or CI ran without `KEYSTORE_BASE64` configured). Configure the GitHub release signing secrets above, uninstall the mismatched build once, and install a signed release APK — subsequent releases signed by the same keystore will update in place.
- **In-app update says *"Enter your GitHub repository owner..."* or *"Repository not found"***:
  - Open **Settings → App Updates**, tap **GitHub Repository**, and enter your public GitHub username and repository name (CI builds inject these automatically via `-PgithubOwner` and `-PgithubRepo`).
- **Debug logging via `adb logcat`**:
  ```bash
  adb logcat -s NoiseBlePipeline:D
  ```
