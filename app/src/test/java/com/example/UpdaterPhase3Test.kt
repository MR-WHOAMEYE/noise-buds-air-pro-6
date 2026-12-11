package com.example

import com.example.updater.ApkVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterPhase3Test {

    @Test
    fun verifyPackageNameMatch_enforcesExactApplicationId() {
        assertTrue(
            ApkVerifier.verifyPackageNameMatch(
                "com.aistudio.noisebuds.k7v9qm",
                "com.aistudio.noisebuds.k7v9qm"
            )
        )
        assertFalse(
            ApkVerifier.verifyPackageNameMatch(
                "com.aistudio.noisebuds.k7v9qm",
                "com.example.spoofed"
            )
        )
        assertFalse(ApkVerifier.verifyPackageNameMatch("", "com.aistudio.noisebuds.k7v9qm"))
    }

    @Test
    fun verifySigningCertificateMatch_handlesExactMatchMismatchAndKeyRotation() {
        val keyA = "AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99"
        val keyB = "11:22:33:44:55:66:77:88:99:00:AA:BB:CC:DD:EE:FF:11:22:33:44:55:66:77:88:99:00:AA:BB:CC:DD:EE:FF"
        val keyEvil = "FF:FF:FF:FF:FF:FF:FF:FF:FF:FF:FF:FF:FF:FF:FF:FF:FF:FF:FF:FF:FF:FF:FF:FF:FF:FF:FF:FF:FF:FF:FF:FF"

        val installed = ApkVerifier.SignerDigests(
            activeSignersSha256 = setOf(keyA),
            historySignersSha256 = setOf(keyA)
        )

        // Direct match
        val sameSigner = ApkVerifier.SignerDigests(
            activeSignersSha256 = setOf(keyA),
            historySignersSha256 = setOf(keyA)
        )
        assertTrue(ApkVerifier.verifySigningCertificateMatch(installed, sameSigner))

        // Valid Android P+ rotated signer carrying lineage from keyA -> keyB
        val rotatedSigner = ApkVerifier.SignerDigests(
            activeSignersSha256 = setOf(keyB),
            historySignersSha256 = setOf(keyA, keyB)
        )
        assertTrue(ApkVerifier.verifySigningCertificateMatch(installed, rotatedSigner))

        // Untrusted signer without matching lineage
        val untrustedSigner = ApkVerifier.SignerDigests(
            activeSignersSha256 = setOf(keyEvil),
            historySignersSha256 = setOf(keyEvil)
        )
        assertFalse(ApkVerifier.verifySigningCertificateMatch(installed, untrustedSigner))
    }

    @Test
    fun isUpgradeCompatible_preventsVersionCodeAndSemverDowngrades() {
        assertTrue(
            ApkVerifier.isUpgradeCompatible(
                installedVersionCode = 1L,
                candidateVersionCode = 2L,
                installedVersionName = "1.0.0",
                candidateVersionName = "1.0.1"
            )
        )
        assertFalse(
            ApkVerifier.isUpgradeCompatible(
                installedVersionCode = 5L,
                candidateVersionCode = 4L,
                installedVersionName = "1.0.4",
                candidateVersionName = "1.0.3"
            )
        )
        assertFalse(
            ApkVerifier.isUpgradeCompatible(
                installedVersionCode = 2L,
                candidateVersionCode = 3L,
                installedVersionName = "1.1.0",
                candidateVersionName = "1.0.9"
            )
        )
    }

    @Test
    fun sha256Hex_producesUpperColonSeparatedDigest() {
        val hex = ApkVerifier.sha256Hex("noise-buds-cert".toByteArray())
        assertEquals(32 * 2 + 31, hex.length)
        assertTrue(hex.contains(":"))
    }
}
