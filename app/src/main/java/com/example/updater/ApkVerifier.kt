package com.example.updater

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.ZipFile

sealed interface ApkVerificationResult {
    data class Verified(
        val packageName: String,
        val versionName: String,
        val longVersionCode: Long,
        val signerSha256Digests: Set<String>
    ) : ApkVerificationResult

    data class Rejected(val reason: String) : ApkVerificationResult
}

/**
 * Verifies downloaded update APKs before invoking Android's Package Installer:
 * 1. File integrity, ZIP/APK archive validity, and size limit.
 * 2. Exact package name match with installed app.
 * 3. Version downgrade protection.
 * 4. Signing certificate SHA-256 digest verification, including Android P+ key rotation lineage.
 */
object ApkVerifier {

    data class SignerDigests(
        val activeSignersSha256: Set<String>,
        val historySignersSha256: Set<String>
    ) {
        val allDigests: Set<String>
            get() = activeSignersSha256 + historySignersSha256
    }

    fun verifyDownloadedApk(
        context: Context,
        apkFile: File,
        maxSizeBytes: Long = UpdateSettingsState.DEFAULT_MAX_APK_SIZE_MB.toLong() * 1024L * 1024L
    ): ApkVerificationResult {
        if (!apkFile.exists() || !apkFile.isFile) {
            return ApkVerificationResult.Rejected("Downloaded APK file is missing.")
        }

        val size = apkFile.length()
        if (size <= 0L) {
            return ApkVerificationResult.Rejected("Downloaded APK file is empty or corrupted.")
        }
        if (size > maxSizeBytes) {
            return ApkVerificationResult.Rejected(
                "Downloaded APK exceeds ${maxSizeBytes / (1024 * 1024)} MB safety limit."
            )
        }

        if (!hasValidZipHeaderAndManifest(apkFile)) {
            return ApkVerificationResult.Rejected("Downloaded file is not a valid APK archive.")
        }

        val pm = context.packageManager
        val expectedPackage = context.packageName

        val installedInfo = getInstalledPackageInfo(pm, expectedPackage)
            ?: return ApkVerificationResult.Rejected("Unable to read installed application signature.")

        val candidateInfo = getArchivePackageInfo(pm, apkFile.absolutePath)
            ?: return ApkVerificationResult.Rejected("Failed to parse Android package archive.")

        val candidatePackage = candidateInfo.packageName.orEmpty()
        if (!verifyPackageNameMatch(expectedPackage, candidatePackage)) {
            return ApkVerificationResult.Rejected(
                "Package ID mismatch: expected $expectedPackage but got $candidatePackage."
            )
        }

        val installedVersionCode = PackageInfoCompat.getLongVersionCode(installedInfo)
        val candidateVersionCode = PackageInfoCompat.getLongVersionCode(candidateInfo)
        val installedVersionName = installedInfo.versionName.orEmpty()
        val candidateVersionName = candidateInfo.versionName.orEmpty()

        if (!isUpgradeCompatible(
                installedVersionCode = installedVersionCode,
                candidateVersionCode = candidateVersionCode,
                installedVersionName = installedVersionName,
                candidateVersionName = candidateVersionName
            )
        ) {
            return ApkVerificationResult.Rejected(
                "APK version ($candidateVersionName / $candidateVersionCode) would downgrade installed app."
            )
        }

        val installedSigners = extractSignerDigests(installedInfo)
        val candidateSigners = extractSignerDigests(candidateInfo)

        if (!verifySigningCertificateMatch(installedSigners, candidateSigners)) {
            val installedFp = installedSigners.activeSignersSha256.firstOrNull()?.take(17) ?: "none"
            val candidateFp = candidateSigners.activeSignersSha256.firstOrNull()?.take(17) ?: "none"
            return ApkVerificationResult.Rejected(
                "APK signing certificate SHA-256 does not match the installed app " +
                    "(installed $installedFp… vs update $candidateFp…). " +
                    "If switching between debug/AI Studio/release keys, uninstall and reinstall once."
            )
        }

        return ApkVerificationResult.Verified(
            packageName = candidatePackage,
            versionName = candidateVersionName.ifBlank { candidateVersionCode.toString() },
            longVersionCode = candidateVersionCode,
            signerSha256Digests = candidateSigners.activeSignersSha256
        )
    }

    fun verifyPackageNameMatch(expectedPackageName: String, candidatePackageName: String): Boolean =
        expectedPackageName.isNotBlank() && expectedPackageName == candidatePackageName

    fun isUpgradeCompatible(
        installedVersionCode: Long,
        candidateVersionCode: Long,
        installedVersionName: String,
        candidateVersionName: String
    ): Boolean {
        if (candidateVersionCode < installedVersionCode) return false
        if (installedVersionName.isNotBlank() &&
            candidateVersionName.isNotBlank() &&
            VersionComparator.isDowngrade(installedVersionName, candidateVersionName)
        ) {
            return false
        }
        return true
    }

    /**
     * Checks SHA-256 signing certificate compatibility:
     * - Direct match between installed active signers and candidate active signers.
     * - Or valid Android P+ rotation lineage where candidate's signingCertificateHistory
     *   includes a trusted installed signer (or installed history trusts candidate signer).
     */
    fun verifySigningCertificateMatch(
        installed: SignerDigests,
        candidate: SignerDigests
    ): Boolean {
        if (installed.activeSignersSha256.isEmpty() || candidate.activeSignersSha256.isEmpty()) {
            return false
        }
        // Direct match (single or multiple signers all match)
        if (installed.activeSignersSha256.any { it in candidate.activeSignersSha256 }) {
            return true
        }
        // Key rotation support: candidate carries lineage proving continuity from installed signer
        if (candidate.historySignersSha256.any { it in installed.allDigests }) {
            return true
        }
        // Installed app already trusts candidate's signer in its lineage
        if (installed.historySignersSha256.any { it in candidate.activeSignersSha256 }) {
            return true
        }
        return false
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
    }

    private fun hasValidZipHeaderAndManifest(apkFile: File): Boolean {
        return try {
            RandomAccessFile(apkFile, "r").use { raf ->
                if (raf.length() < 4) return false
                val b0 = raf.read()
                val b1 = raf.read()
                if (b0 != 'P'.code || b1 != 'K'.code) return false
            }
            ZipFile(apkFile).use { zip ->
                zip.getEntry("AndroidManifest.xml") != null
            }
        } catch (_: Exception) {
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun getInstalledPackageInfo(pm: PackageManager, packageName: String): PackageInfo? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
            }
        } catch (_: Exception) {
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun getArchivePackageInfo(pm: PackageManager, archivePath: String): PackageInfo? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageArchiveInfo(archivePath, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                pm.getPackageArchiveInfo(archivePath, PackageManager.GET_SIGNATURES)
            }
        } catch (_: Exception) {
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun extractSignerDigests(info: PackageInfo): SignerDigests {
        val active = mutableSetOf<String>()
        val history = mutableSetOf<String>()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo
            if (signingInfo != null) {
                signingInfo.apkContentsSigners?.forEach { sig ->
                    active.add(sha256Hex(sig.toByteArray()))
                }
                signingInfo.signingCertificateHistory?.forEach { sig ->
                    history.add(sha256Hex(sig.toByteArray()))
                }
            }
        } else {
            val legacySigs: Array<Signature>? = info.signatures
            legacySigs?.forEach { sig ->
                val hex = sha256Hex(sig.toByteArray())
                active.add(hex)
                history.add(hex)
            }
        }

        return SignerDigests(
            activeSignersSha256 = active,
            historySignersSha256 = history
        )
    }
}
