// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core.chambers

import ai.openvibe.android.core.security.EncryptedCredentialsVault
import ai.openvibe.android.core.security.InMemoryTestCipherBackend
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RemoteChamberStoreTests {
    @get:Rule
    val tempDir = TemporaryFolder()

    private fun newStore(): Pair<RemoteChamberStore, EncryptedCredentialsVault> {
        val vault = EncryptedCredentialsVault(
            vaultFile = File(tempDir.newFolder("vault"), "secrets.bin"),
            cipherBackend = InMemoryTestCipherBackend(),
        )
        return RemoteChamberStore(vault) to vault
    }

    @Test
    fun urlValidationEnforcesHttpsUnlessLoopbackOrExplicitHttpOptIn() {
        assertEquals(
            "https://dev.example.com:8443",
            RemoteChamberStore.normalizeAndValidateUrl("dev.example.com:8443/", allowInsecureHttp = false).getOrThrow(),
        )
        assertEquals(
            "http://127.0.0.1:4097",
            RemoteChamberStore.normalizeAndValidateUrl("http://127.0.0.1:4097/", allowInsecureHttp = false).getOrThrow(),
        )
        assertEquals(
            "http://localhost:3000",
            RemoteChamberStore.normalizeAndValidateUrl("http://localhost:3000", allowInsecureHttp = false).getOrThrow(),
        )
        assertTrue(
            RemoteChamberStore.normalizeAndValidateUrl("http://192.168.1.20:3000", allowInsecureHttp = false).isFailure,
        )
        assertEquals(
            "http://192.168.1.20:3000",
            RemoteChamberStore.normalizeAndValidateUrl("http://192.168.1.20:3000/", allowInsecureHttp = true).getOrThrow(),
        )
        assertTrue(
            RemoteChamberStore.normalizeAndValidateUrl("https://user:pass@dev.example.com", allowInsecureHttp = false).isFailure,
        )
    }

    @Test
    fun crudPersistsEncryptedPasswordsOutsideCatalogAndCleansUpOnDelete() = runBlocking {
        val vaultFile = File(tempDir.newFolder("shared"), "secrets.bin")
        val backend = InMemoryTestCipherBackend()
        val storeA = RemoteChamberStore(EncryptedCredentialsVault(vaultFile, backend))

        val created = storeA.upsertChamber(
            name = "Home Rig",
            rawBaseUrl = "https://rig.ts.net/",
            username = "mani",
            password = "super-secret-password",
            allowInsecureHttp = false,
            defaultDirectory = "/home/mani/repo",
            nowEpochMs = 1000L,
        ).getOrThrow()

        assertTrue(created.hasPassword)
        assertEquals("super-secret-password", storeA.getPassword(created.id))

        // Reload via fresh store instance backed by the same Keystore vault file
        val storeB = RemoteChamberStore(EncryptedCredentialsVault(vaultFile, backend))
        val loaded = storeB.load()
        assertEquals(1, loaded.size)
        assertEquals("Home Rig", loaded[0].name)
        assertEquals("https://rig.ts.net", loaded[0].baseUrl)
        assertEquals("/home/mani/repo", loaded[0].defaultDirectory)
        assertEquals("super-secret-password", storeB.getPassword(created.id))

        // Update clearing password
        val updated = storeB.upsertChamber(
            id = created.id,
            name = "Home Rig Updated",
            rawBaseUrl = "https://rig.ts.net",
            username = "mani",
            password = null,
            clearExistingPassword = true,
            allowInsecureHttp = false,
            defaultDirectory = "/home/mani/repo",
        ).getOrThrow()
        assertFalse(updated.hasPassword)
        assertNull(storeB.getPassword(created.id))

        // Delete removes chamber & secrets completely
        storeB.deleteChamber(created.id)
        assertTrue(storeB.load().isEmpty())
    }
}
