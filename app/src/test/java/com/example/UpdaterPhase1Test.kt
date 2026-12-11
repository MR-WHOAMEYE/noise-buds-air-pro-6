package com.example

import com.example.updater.GitHubAsset
import com.example.updater.GitHubRelease
import com.example.updater.GitHubReleaseRepository
import com.example.updater.ReleaseChannel
import com.example.updater.VersionComparator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterPhase1Test {

    @Test
    fun versionComparator_handlesSemVerAndPrereleasesAndDowngrades() {
        assertTrue(VersionComparator.isNewerVersion("1.0.0", "v1.0.1"))
        assertTrue(VersionComparator.isNewerVersion("v1.0.9", "v1.0.10"))
        assertTrue(VersionComparator.isNewerVersion("1.0.0-beta.1", "1.0.0-beta.2"))
        assertTrue(VersionComparator.isNewerVersion("1.0.0-beta.2", "1.0.0"))
        assertTrue(VersionComparator.isNewerVersion("1.0.0", "1.1.0-nightly.20261211"))

        assertFalse(VersionComparator.isNewerVersion("1.0.2", "1.0.2"))
        assertFalse(VersionComparator.isNewerVersion("1.1.0", "1.0.9"))
        assertTrue(VersionComparator.isDowngrade("1.1.0", "1.0.9"))
        assertFalse(VersionComparator.isDowngrade("1.0.0", "1.0.1"))
    }

    @Test
    fun parseReleasesJson_ignoresDraftsAndExtractsApkAssets() {
        val sampleJson = """
            [
              {
                "id": 100,
                "tag_name": "v1.0.3",
                "name": "Draft v1.0.3",
                "body": "Internal draft",
                "published_at": "2026-12-11T03:00:00Z",
                "draft": true,
                "prerelease": false,
                "html_url": "https://github.com/user/repo/releases/tag/v1.0.3",
                "assets": [
                  {
                    "id": 1,
                    "name": "NoiseBuds-v1.0.3-release.apk",
                    "browser_download_url": "https://github.com/user/repo/releases/download/v1.0.3/NoiseBuds-v1.0.3-release.apk",
                    "size": 12000000,
                    "content_type": "application/vnd.android.package-archive"
                  }
                ]
              },
              {
                "id": 101,
                "tag_name": "v1.0.2",
                "name": "Noise Buds v1.0.2",
                "body": "- Improved 0x4351 scan speed",
                "published_at": "2026-12-11T02:00:00Z",
                "draft": false,
                "prerelease": false,
                "html_url": "https://github.com/user/repo/releases/tag/v1.0.2",
                "assets": [
                  {
                    "id": 2,
                    "name": "NoiseBuds-v1.0.2-release.apk",
                    "browser_download_url": "https://github.com/user/repo/releases/download/v1.0.2/NoiseBuds-v1.0.2-release.apk",
                    "size": 11500000,
                    "content_type": "application/vnd.android.package-archive"
                  },
                  {
                    "id": 3,
                    "name": "checksums.txt",
                    "browser_download_url": "https://github.com/user/repo/releases/download/v1.0.2/checksums.txt",
                    "size": 96,
                    "content_type": "text/plain"
                  }
                ]
              }
            ]
        """.trimIndent()

        val releases = GitHubReleaseRepository.parseReleasesJson(sampleJson)
        assertEquals(1, releases.size)
        val r = releases.first()
        assertEquals("v1.0.2", r.tagName)
        assertEquals("Noise Buds v1.0.2", r.title)
        assertEquals(1, r.assets.size)
        assertEquals("NoiseBuds-v1.0.2-release.apk", r.assets.first().name)
    }

    @Test
    fun selectLatestEligibleRelease_respectsChannelAndPreventsDowngrade() {
        val asset = GitHubAsset(1L, "app.apk", "https://github.com/a/b/releases/download/v1/app.apk", 1024L, "application/vnd.android.package-archive")
        val releases = listOf(
            GitHubRelease(1L, "v0.9.0", "Old", "", "", isDraft = false, isPrerelease = false, htmlUrl = "", assets = listOf(asset)),
            GitHubRelease(2L, "v1.0.1", "Stable", "", "", isDraft = false, isPrerelease = false, htmlUrl = "", assets = listOf(asset)),
            GitHubRelease(3L, "v1.1.0-nightly.1", "Nightly", "", "", isDraft = false, isPrerelease = true, htmlUrl = "", assets = listOf(asset))
        )

        val stablePick = VersionComparator.selectLatestEligibleRelease(releases, "1.0.0", ReleaseChannel.STABLE)
        assertNotNull(stablePick)
        assertEquals("v1.0.1", stablePick?.tagName)

        val nightlyPick = VersionComparator.selectLatestEligibleRelease(releases, "1.0.0", ReleaseChannel.NIGHTLY)
        assertNotNull(nightlyPick)
        assertEquals("v1.1.0-nightly.1", nightlyPick?.tagName)

        val noDowngrade = VersionComparator.selectLatestEligibleRelease(releases, "1.2.0", ReleaseChannel.NIGHTLY)
        assertNull(noDowngrade)
    }
}
