package com.example.updater

/**
 * SemVer 2.0.0 compliant version parser & comparator supporting tags like:
 * - "1.0.0", "v1.0.1", "v1.2.3-beta.1", "v1.2.0-nightly.20261211", "v1.0.4+build.12"
 */
data class SemanticVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val prerelease: List<String> = emptyList(),
    val buildMetadata: String = "",
    val raw: String = ""
) : Comparable<SemanticVersion> {

    val isPrerelease: Boolean
        get() = prerelease.isNotEmpty()

    override fun compareTo(other: SemanticVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)

        // Per SemVer 2.0.0: normal version has higher precedence than prerelease version
        if (prerelease.isEmpty() && other.prerelease.isEmpty()) return 0
        if (prerelease.isEmpty()) return 1
        if (other.prerelease.isEmpty()) return -1

        val maxLen = maxOf(prerelease.size, other.prerelease.size)
        for (i in 0 until maxLen) {
            if (i >= prerelease.size) return -1
            if (i >= other.prerelease.size) return 1

            val a = prerelease[i]
            val b = other.prerelease[i]
            val aNum = a.toLongOrNull()
            val bNum = b.toLongOrNull()

            val cmp = when {
                aNum != null && bNum != null -> aNum.compareTo(bNum)
                aNum != null -> -1 // Numeric identifiers always have lower precedence than non-numeric
                bNum != null -> 1
                else -> a.compareTo(b, ignoreCase = true)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }

    fun normalizedString(): String {
        val base = "$major.$minor.$patch"
        return if (prerelease.isEmpty()) base else "$base-${prerelease.joinToString(".")}"
    }
}

object VersionComparator {

    private val SEMVER_REGEX = Regex(
        """^[vV]?(\d+)(?:\.(\d+))?(?:\.(\d+))?(?:-([0-9A-Za-z.-]+))?(?:\+([0-9A-Za-z.-]+))?$"""
    )

    fun parse(versionString: String): SemanticVersion? {
        val trimmed = versionString.trim()
        if (trimmed.isEmpty()) return null
        val match = SEMVER_REGEX.matchEntire(trimmed) ?: return null

        val major = match.groupValues[1].toIntOrNull() ?: return null
        val minor = match.groupValues[2].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
        val patch = match.groupValues[3].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: 0
        val prereleaseRaw = match.groupValues[4]
        val buildRaw = match.groupValues[5]

        val prereleaseParts = if (prereleaseRaw.isBlank()) {
            emptyList()
        } else {
            prereleaseRaw.split('.').filter { it.isNotBlank() }
        }

        return SemanticVersion(
            major = major,
            minor = minor,
            patch = patch,
            prerelease = prereleaseParts,
            buildMetadata = buildRaw,
            raw = trimmed
        )
    }

    /**
     * Returns true only when [candidateVersion] is strictly newer than [currentVersion].
     * Prevents downgrades and returns false if either version string is unparseable.
     */
    fun isNewerVersion(currentVersion: String, candidateVersion: String): Boolean {
        val current = parse(currentVersion) ?: return false
        val candidate = parse(candidateVersion) ?: return false
        return candidate > current
    }

    fun isDowngrade(currentVersion: String, candidateVersion: String): Boolean {
        val current = parse(currentVersion) ?: return false
        val candidate = parse(candidateVersion) ?: return false
        return candidate < current
    }

    fun formatDisplayVersion(versionString: String): String {
        val parsed = parse(versionString)
        return parsed?.let { "v${it.normalizedString()}" }
            ?: versionString.trim().let { if (it.startsWith("v", ignoreCase = true)) it else "v$it" }
    }

    /**
     * Filters non-draft releases according to the selected channel and selects the highest
     * semantic version strictly newer than [currentVersion].
     */
    fun selectLatestEligibleRelease(
        releases: List<GitHubRelease>,
        currentVersion: String,
        channel: ReleaseChannel
    ): GitHubRelease? {
        val currentParsed = parse(currentVersion) ?: return null

        return releases
            .asSequence()
            .filter { !it.isDraft }
            .filter { release ->
                when (channel) {
                    ReleaseChannel.STABLE -> {
                        val parsed = parse(release.tagName)
                        !release.isPrerelease && (parsed == null || !parsed.isPrerelease)
                    }
                    ReleaseChannel.NIGHTLY -> true
                }
            }
            .mapNotNull { release ->
                val parsed = parse(release.tagName) ?: return@mapNotNull null
                if (parsed > currentParsed) release to parsed else null
            }
            .maxByOrNull { it.second }
            ?.first
    }
}
