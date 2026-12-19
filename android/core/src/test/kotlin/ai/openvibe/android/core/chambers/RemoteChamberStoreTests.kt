// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core.chambers

import ai.openvibe.android.core.security.EncryptedCredentialsVault
import ai.openvibe.android.core.security.InMemoryTestCipherBackend
import ai.openvibe.android.core.security.VaultCipherBackend
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class RemoteChamberStoreTests {
    @get:Rule
    val tempDir = TemporaryFolder()

    private class FaultingCipherBackend(
        private val delegate: VaultCipherBackend = InMemoryTestCipherBackend(),
    ) : VaultCipherBackend {
        var failSlotPrefix: String? = null

        override fun encrypt(
            alias: String,
            aad: ByteArray,
            plaintext: ByteArray,
            requireUserAuth: Boolean,
        ): ByteArray {
            val slot = String(aad, Charsets.UTF_8)
            val prefix = failSlotPrefix
            if (prefix != null && slot.startsWith(prefix)) {
                throw IOException("Simulated vault write failure for $slot")
            }
            return delegate.encrypt(alias, aad, plaintext, requireUserAuth)
        }

        override fun decrypt(
            alias: String,
            aad: ByteArray,
            iv: ByteArray,
            ciphertextWithTag: ByteArray,
        ): ByteArray = delegate.decrypt(alias, aad, iv, ciphertextWithTag)

        override fun deleteKey(alias: String) = delegate.deleteKey(alias)
    }

    @Test
    fun urlValidationEnforcesHttpsBlocksMetadataAndZone1PortsAndNormalizesIpv6() {
        assertEquals(
            "https://dev.example.com:8443",
            RemoteChamberStore.normalizeAndValidateUrl("dev.example.com:8443/", allowInsecureHttp = false).getOrThrow(),
        )
        assertEquals(
            "https://dev.example.com",
            RemoteChamberStore.normalizeAndValidateUrl("https://dev.example.com:443/", allowInsecureHttp = false).getOrThrow(),
        )
        // Legitimate user loopback SSH-forward ports remain allowed.
        assertEquals(
            "http://127.0.0.1:3000",
            RemoteChamberStore.normalizeAndValidateUrl("http://127.0.0.1:3000/", allowInsecureHttp = false).getOrThrow(),
        )
        assertEquals(
            "http://127.0.0.1:4096",
            RemoteChamberStore.normalizeAndValidateUrl("http://127.0.0.1:4096/", allowInsecureHttp = false).getOrThrow(),
        )
        assertEquals(
            "http://localhost:8080",
            RemoteChamberStore.normalizeAndValidateUrl("http://localhost:8080", allowInsecureHttp = false).getOrThrow(),
        )
        assertEquals(
            "http://[::1]:3000",
            RemoteChamberStore.normalizeAndValidateUrl("http://[0:0:0:0:0:0:0:1]:3000/", allowInsecureHttp = false).getOrThrow(),
        )
        assertTrue(
            RemoteChamberStore.normalizeAndValidateUrl("http://192.168.1.20:3000", allowInsecureHttp = false).isFailure,
        )
        assertEquals(
            "http://192.168.1.20:3000",
            RemoteChamberStore.normalizeAndValidateUrl("http://192.168.1.20:3000/", allowInsecureHttp = true).getOrThrow(),
        )

        // Credentials embedded in URL
        assertTrue(
            RemoteChamberStore.normalizeAndValidateUrl("https://user:pass@dev.example.com", allowInsecureHttp = false).isFailure,
        )
        assertTrue(
            RemoteChamberStore.normalizeAndValidateUrl("https://@dev.example.com", allowInsecureHttp = false).isFailure,
        )

        // Non-http/https schemes
        assertTrue(RemoteChamberStore.normalizeAndValidateUrl("javascript:alert(1)", allowInsecureHttp = true).isFailure)
        assertTrue(RemoteChamberStore.normalizeAndValidateUrl("file:///etc/passwd", allowInsecureHttp = true).isFailure)
        assertTrue(RemoteChamberStore.normalizeAndValidateUrl("data:text/html,hi", allowInsecureHttp = true).isFailure)
        assertTrue(RemoteChamberStore.normalizeAndValidateUrl("ftp://example.com", allowInsecureHttp = true).isFailure)

        // Cloud metadata & unspecified bind-all addresses
        assertTrue(RemoteChamberStore.normalizeAndValidateUrl("http://169.254.169.254", allowInsecureHttp = true).isFailure)
        assertTrue(RemoteChamberStore.normalizeAndValidateUrl("http://0.0.0.0:3000", allowInsecureHttp = true).isFailure)
        assertTrue(RemoteChamberStore.normalizeAndValidateUrl("http://[::]:3000", allowInsecureHttp = true).isFailure)
        assertTrue(RemoteChamberStore.normalizeAndValidateUrl("http://metadata.google.internal", allowInsecureHttp = true).isFailure)

        // OpenVibe's own Zone-1 proxy and local OpenChamber engine ports on loopback
        for (reservedPort in listOf(4097, 4098, 4099, 4197)) {
            assertTrue(
                "Port $reservedPort on 127.0.0.1 must be rejected",
                RemoteChamberStore.normalizeAndValidateUrl("http://127.0.0.1:$reservedPort", allowInsecureHttp = false).isFailure,
            )
            assertTrue(
                "Port $reservedPort on localhost must be rejected",
                RemoteChamberStore.normalizeAndValidateUrl("http://localhost:$reservedPort", allowInsecureHttp = false).isFailure,
            )
            assertTrue(
                "Port $reservedPort on [::1] must be rejected",
                RemoteChamberStore.normalizeAndValidateUrl("http://[::1]:$reservedPort", allowInsecureHttp = false).isFailure,
            )
            assertTrue(
                "Port $reservedPort on 127.0.0.2 must be rejected",
                RemoteChamberStore.normalizeAndValidateUrl("http://127.0.0.2:$reservedPort", allowInsecureHttp = false).isFailure,
            )
        }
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

        val storeB = RemoteChamberStore(EncryptedCredentialsVault(vaultFile, backend))
        val loaded = storeB.load()
        assertEquals(1, loaded.size)
        assertEquals("Home Rig", loaded[0].name)
        assertEquals("https://rig.ts.net", loaded[0].baseUrl)
        assertEquals("/home/mani/repo", loaded[0].defaultDirectory)
        assertEquals("super-secret-password", storeB.getPassword(created.id))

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

        storeB.deleteChamber(created.id)
        assertTrue(storeB.load().isEmpty())
    }

    @Test
    fun upsertRollsBackPasswordWhenCatalogWriteFails() = runBlocking {
        val vaultFile = File(tempDir.newFolder("rollback"), "secrets.bin")
        val backend = FaultingCipherBackend()
        val vault = EncryptedCredentialsVault(vaultFile, backend)
        val store = RemoteChamberStore(vault)

        // New chamber fails on catalog write -> password must not be orphaned
        backend.failSlotPrefix = RemoteChamberStore.CATALOG_SLOT_ID
        val createResult = store.upsertChamber(
            id = "remote-new",
            name = "New Box",
            rawBaseUrl = "https://box.example.com",
            password = "orphan-password",
        )
        assertTrue(createResult.isFailure)
        assertNull(store.getPassword("remote-new"))

        // Existing chamber update fails on catalog write -> old password must be restored
        backend.failSlotPrefix = null
        val saved = store.upsertChamber(
            id = "remote-existing",
            name = "Existing Box",
            rawBaseUrl = "https://existing.example.com",
            password = "original-password",
        ).getOrThrow()
        assertEquals("original-password", store.getPassword(saved.id))

        backend.failSlotPrefix = RemoteChamberStore.CATALOG_SLOT_ID
        val updateFail = store.upsertChamber(
            id = saved.id,
            name = "Existing Box v2",
            rawBaseUrl = "https://existing.example.com",
            password = "new-password",
        )
        assertTrue(updateFail.isFailure)
        assertEquals("original-password", store.getPassword(saved.id))

        // Clearing password must NOT remove secret when catalog write fails
        val clearFail = store.upsertChamber(
            id = saved.id,
            name = "Existing Box v2",
            rawBaseUrl = "https://existing.example.com",
            clearExistingPassword = true,
        )
        assertTrue(clearFail.isFailure)
        assertEquals("original-password", store.getPassword(saved.id))
    }

    @Test
    fun corruptCatalogIsQuarantinedInsteadOfSilentlyWiped() = runBlocking {
        val vaultFile = File(tempDir.newFolder("corrupt"), "secrets.bin")
        val vault = EncryptedCredentialsVault(vaultFile, InMemoryTestCipherBackend())
        val corruptRaw = "{not-valid-json"
        vault.putSecret(RemoteChamberStore.CATALOG_SLOT_ID, corruptRaw)

        val store = RemoteChamberStore(vault)
        val loaded = store.load()
        assertTrue(loaded.isEmpty())
        assertNotNull(store.catalogError.value)

        // Corrupt original slot is still preserved and backed up to a .corrupt.<ts> slot
        assertEquals(corruptRaw, vault.getSecret(RemoteChamberStore.CATALOG_SLOT_ID))
        val quarantineSlots = vault.listSlots().filter { it.startsWith("${RemoteChamberStore.CATALOG_SLOT_ID}.corrupt.") }
        assertEquals(1, quarantineSlots.size)
        assertEquals(corruptRaw, vault.getSecret(quarantineSlots.first()))

        // Upsert refuses to silently wipe the corrupt catalog
        val upsertAttempt = store.upsertChamber(
            id = "remote-quarantine-new",
            name = "Should Fail",
            rawBaseUrl = "https://safe.example.com",
            password = "pw",
        )
        assertTrue(upsertAttempt.isFailure)
        assertEquals(corruptRaw, vault.getSecret(RemoteChamberStore.CATALOG_SLOT_ID))
        assertNull(store.getPassword("remote-quarantine-new"))
    }
}
