package com.example

import com.example.updater.ApkAssetSelector
import com.example.updater.ApkDownloader
import com.example.updater.GitHubAsset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterPhase2Test {

    @Test
    fun apkAssetSelector_picksMatchingAbiOrUniversalAndRejectsMismatchedAbi() {
        val arm64 = GitHubAsset(1L, "NoiseBuds-v1.0.2-arm64-v8a-release.apk", "https://github.com/a/b/releases/download/v1.0.2/arm64.apk", 10_000_000L, "application/vnd.android.package-archive")
        val armeabi = GitHubAsset(2L, "NoiseBuds-v1.0.2-armeabi-v7a-release.apk", "https://github.com/a/b/releases/download/v1.0.2/armeabi.apk", 9_000_000L, "application/vnd.android.package-archive")
        val x86 = GitHubAsset(3L, "NoiseBuds-v1.0.2-x86_64-release.apk", "https://github.com/a/b/releases/download/v1.0.2/x86_64.apk", 11_000_000L, "application/vnd.android.package-archive")
        val universal = GitHubAsset(4L, "NoiseBuds-v1.0.2-release.apk", "https://github.com/a/b/releases/download/v1.0.2/universal.apk", 15_000_000L, "application/vnd.android.package-archive")

        val pickedArm64 = ApkAssetSelector.selectCompatibleApk(
            assets = listOf(armeabi, x86, universal, arm64),
            supportedAbis = listOf("arm64-v8a", "armeabi-v7a")
        )
        assertNotNull(pickedArm64)
        assertEquals(arm64.name, pickedArm64?.name)

        val pickedFallbackUniversal = ApkAssetSelector.selectCompatibleApk(
            assets = listOf(x86, universal),
            supportedAbis = listOf("arm64-v8a")
        )
        assertEquals(universal.name, pickedFallbackUniversal?.name)

        val pickedIncompatible = ApkAssetSelector.selectCompatibleApk(
            assets = listOf(x86),
            supportedAbis = listOf("arm64-v8a")
        )
        assertNull(pickedIncompatible)
    }

    @Test
    fun apkDownloader_allowsOnlyTrustedHttpsGithubUrls() {
        assertTrue(
            ApkDownloader.isAllowedDownloadUrl(
                "https://github.com/owner/noise-buds-air-pro-6/releases/download/v1.0.2/app.apk"
            )
        )
        assertTrue(
            ApkDownloader.isAllowedDownloadUrl(
                "https://objects.githubusercontent.com/github-production-release-asset-2e65be/app.apk"
            )
        )
        assertTrue(
            ApkDownloader.isAllowedDownloadUrl(
                "https://release-assets.githubusercontent.com/app.apk"
            )
        )

        // Reject HTTP, untrusted hosts, and local addresses
        assertFalse(
            ApkDownloader.isAllowedDownloadUrl(
                "http://github.com/owner/repo/releases/download/v1.0.2/app.apk"
            )
        )
        assertFalse(
            ApkDownloader.isAllowedDownloadUrl(
                "https://evil-mirror.example.com/app.apk"
            )
        )
        assertFalse(
            ApkDownloader.isAllowedDownloadUrl(
                "https://127.0.0.1/app.apk"
            )
        )
        assertFalse(ApkDownloader.isAllowedDownloadUrl("not-a-url"))
    }
}
