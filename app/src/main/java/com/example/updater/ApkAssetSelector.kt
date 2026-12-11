package com.example.updater

import android.os.Build

/**
 * Selects the best compatible APK asset from a GitHub Release for the current device ABI.
 */
object ApkAssetSelector {

    private val KNOWN_ABI_TOKENS: Map<String, List<String>> = mapOf(
        "arm64-v8a" to listOf("arm64-v8a", "arm64_v8a", "arm64", "aarch64"),
        "armeabi-v7a" to listOf("armeabi-v7a", "armeabi_v7a", "armv7", "armeabi"),
        "x86_64" to listOf("x86_64", "x86-64", "amd64"),
        "x86" to listOf("x86", "i686")
    )

    private val ALL_ABI_TOKENS: List<String> = KNOWN_ABI_TOKENS.values.flatten()

    fun selectCompatibleApk(
        assets: List<GitHubAsset>,
        supportedAbis: List<String> = Build.SUPPORTED_ABIS?.toList().orEmpty()
    ): GitHubAsset? {
        val apkAssets = assets.filter {
            it.name.endsWith(".apk", ignoreCase = true) && it.downloadUrl.isNotBlank()
        }
        if (apkAssets.isEmpty()) return null

        // Score each APK: higher is better; negative means ABI-incompatible
        return apkAssets
            .mapNotNull { asset ->
                val score = scoreAsset(asset, supportedAbis)
                if (score < 0) null else asset to score
            }
            .maxByOrNull { it.second }
            ?.first
    }

    private fun scoreAsset(asset: GitHubAsset, supportedAbis: List<String>): Int {
        val lowerName = asset.name.lowercase()
        var score = 0

        // Penalize debug / unsigned APKs relative to signed release APKs
        if (lowerName.contains("unsigned")) score -= 200
        if (lowerName.contains("debug")) score -= 50
        if (lowerName.contains("release")) score += 40

        val detectedAbi = detectAbiInFilename(lowerName)
        if (detectedAbi == null || lowerName.contains("universal")) {
            // Universal / ABI-neutral APK is compatible with all devices
            return score + 100
        }

        val abiIndex = supportedAbis.indexOfFirst { it.equals(detectedAbi, ignoreCase = true) }
        if (abiIndex < 0) {
            // Explicitly compiled for a different CPU architecture -> reject
            return -1
        }

        // Prefer primary device ABI (e.g. index 0 -> +300) over secondary ABI
        return score + 300 - (abiIndex * 40)
    }

    private fun detectAbiInFilename(lowerName: String): String? {
        // Check x86_64 before x86 so "x86_64" doesn't match "x86"
        val orderedAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
        for (abi in orderedAbis) {
            val tokens = KNOWN_ABI_TOKENS[abi].orEmpty()
            if (tokens.any { token -> hasAbiToken(lowerName, token) }) {
                return abi
            }
        }
        return null
    }

    private fun hasAbiToken(lowerName: String, token: String): Boolean {
        val escaped = Regex.escape(token)
        val regex = Regex("""(^|[-_. ])$escaped([-_. ]|\.apk$)""")
        return regex.containsMatchIn(lowerName)
    }

    fun isUniversalAssetName(name: String): Boolean {
        val lower = name.lowercase()
        return lower.contains("universal") || ALL_ABI_TOKENS.none { hasAbiToken(lower, it) }
    }
}
