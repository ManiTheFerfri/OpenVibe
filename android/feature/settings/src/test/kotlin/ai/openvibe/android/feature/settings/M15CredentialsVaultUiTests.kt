// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.settings

import ai.openvibe.android.core.security.AndroidKeyStoreCipherBackend
import ai.openvibe.android.core.security.EncryptedCredentialsVault
import ai.openvibe.android.core.security.VaultCipherBackend
import ai.openvibe.android.core.security.VaultHealthState
import ai.openvibe.android.core.time.TestMonotonicClock
import ai.openvibe.android.credentials.CredentialVaultCatalogStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class M15CredentialsVaultUiTests {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun legacyImportVerifiesSha256IntoVaultBeforeSecureDeleteAndUiStateContainsZeroSecrets() = runBlocking {
        val root = tempDir.newFolder("m15_settings_ui")
        val clock = TestMonotonicClock()
        val vault = EncryptedCredentialsVault(File(root, "security/secrets.bin"), PureKotlinTestCipherBackend())
        val catalog = CredentialVaultCatalogStore(File(root, "security/catalog.json"), vault, clock)

        val pendingDir = LegacyCredentialImportController.legacyPendingDir(root).apply { mkdirs() }
        val gitCredsFile = File(pendingDir, ".git-credentials").apply {
            writeText("https://octocat:ghp_legacySecretToken987@github.com\n")
        }

        val kpg = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val kp = kpg.generateKeyPair()
        val pkcs8B64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(kp.private.encoded)
        val pemText = "-----BEGIN PRIVATE KEY-----\n$pkcs8B64\n-----END PRIVATE KEY-----\n"
        val sshPemFile = File(pendingDir, "id_ecdsa.pem").apply {
            writeText(pemText)
        }

        val scanned = LegacyCredentialImportController.scanPendingFiles(pendingDir)
        assertEquals(2, scanned.size)

        val gitPending = scanned.first { it.file.name == ".git-credentials" }
        val gitOutcome = LegacyCredentialImportController.importAndSecureDelete(gitPending, catalog, vault).getOrThrow()
        assertEquals(1, gitOutcome.importedGitCreds)
        assertTrue(gitOutcome.securelyDeleted)
        assertFalse(gitCredsFile.exists())

        val sshPending = scanned.first { it.file.name == "id_ecdsa.pem" }
        val sshOutcome = LegacyCredentialImportController.importAndSecureDelete(sshPending, catalog, vault).getOrThrow()
        assertEquals(1, sshOutcome.importedSshKeys)
        assertTrue(sshOutcome.securelyDeleted)
        assertFalse(sshPemFile.exists())

        // Verify UI state carries metadata + public fingerprint only, zero raw PAT or private key material
        val uiState = CredentialsVaultUiState.fromCatalog(
            snapshot = catalog.catalog.value,
            brokerServer = null,
            activeGrantsCount = 0,
            vaultHealth = VaultHealthState.HEALTHY,
            legacyPendingFilesCount = LegacyCredentialImportController.scanPendingFiles(pendingDir).size,
        )
        assertEquals(1, uiState.gitCredentials.size)
        assertEquals(1, uiState.sshCredentials.size)
        assertEquals(0, uiState.legacyPendingFilesCount)
        val uiSerialized = uiState.toString()
        assertFalse(uiSerialized.contains("ghp_legacySecretToken987"))
        assertFalse(uiSerialized.contains("PRIVATE KEY"))

        // Oversized binary file in legacy_creds_pending_import/ must be skipped cleanly
        File(pendingDir, "oversized.bin").writeBytes(ByteArray((LegacyCredentialImportController.MAX_LEGACY_FILE_BYTES + 1).toInt()))
        assertEquals(0, LegacyCredentialImportController.scanPendingFiles(pendingDir).size)
    }

    private class PureKotlinTestCipherBackend : VaultCipherBackend {
        override fun encrypt(alias: String, aad: ByteArray, plaintext: ByteArray, requireUserAuth: Boolean): ByteArray {
            val out = ByteArray(1 + AndroidKeyStoreCipherBackend.IV_BYTES + plaintext.size + 16)
            out[0] = AndroidKeyStoreCipherBackend.FORMAT_VERSION
            for (i in plaintext.indices) {
                out[1 + AndroidKeyStoreCipherBackend.IV_BYTES + i] = (plaintext[i].toInt() xor 0x5A).toByte()
            }
            return out
        }

        override fun decrypt(alias: String, aad: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray): ByteArray {
            val payloadLen = ciphertextWithTag.size - 16
            return ByteArray(payloadLen) { i -> (ciphertextWithTag[i].toInt() xor 0x5A).toByte() }
        }

        override fun deleteKey(alias: String) {}
    }
}
