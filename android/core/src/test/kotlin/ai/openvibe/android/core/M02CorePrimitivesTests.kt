// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core

import ai.openvibe.android.core.concurrency.LockHierarchyViolationException
import ai.openvibe.android.core.concurrency.LockLevel
import ai.openvibe.android.core.concurrency.LockOrderTracker
import ai.openvibe.android.core.io.AtomicFilePersistence
import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.preferences.ReleaseChannel
import ai.openvibe.android.core.security.EncryptedCredentialsVault
import ai.openvibe.android.core.security.InMemoryTestCipherBackend
import ai.openvibe.android.core.security.VaultHealthState
import ai.openvibe.android.core.time.SystemMonotonicClock
import ai.openvibe.android.core.time.TestMonotonicClock
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class M02CorePrimitivesTests {
    @get:Rule val tempDir = TemporaryFolder()

    @Test
    fun monotonicAndTestClocksReportValidValues() {
        val sysClock = SystemMonotonicClock()
        assertTrue(sysClock.bootId().isNotBlank())
        assertTrue(sysClock.currentTimeMillis() > 1_700_000_000_000L)

        val testClock = TestMonotonicClock(elapsedMs = 500L, epochMs = 1_800_000_000_000L)
        testClock.advanceBy(250L)
        assertEquals(750L, testClock.elapsedRealtime())
        assertEquals(1_800_000_000_250L, testClock.currentTimeMillis())
    }

    @Test
    fun atomicFilePersistencePreservesExistingFileOnMidWriteFault() = runBlocking {
        val dir = tempDir.newFolder("atomic-fault")
        val target = File(dir, "state.json")
        AtomicFilePersistence.writeUtf8(target, """{"version":1,"status":"ok"}""")

        try {
            AtomicFilePersistence.writeStreaming(target) { out ->
                out.write("""{"version":2,"partial":""".toByteArray(Charsets.UTF_8))
                out.flush()
                throw IOException("Simulated power loss mid-write")
            }
            fail("Expected IOException")
        } catch (_: IOException) {
            // Expected
        }

        assertEquals("""{"version":1,"status":"ok"}""", target.readText(Charsets.UTF_8))
        val leftoverTemps = dir.listFiles()?.filter { it.name.contains(".openvibe-tmp-") }.orEmpty()
        assertTrue("Expected zero leftover temp files, found $leftoverTemps", leftoverTemps.isEmpty())
    }

    @Test
    fun atomicFilePersistenceSurvivesConcurrentWriters() = runBlocking {
        val dir = tempDir.newFolder("atomic-concurrent")
        val target = File(dir, "concurrent.txt")
        val jobs = (1..20).map { i ->
            async(Dispatchers.IO) {
                AtomicFilePersistence.writeUtf8(target, "payload-$i")
            }
        }
        jobs.awaitAll()
        val finalContent = target.readText(Charsets.UTF_8)
        assertTrue(finalContent.startsWith("payload-"))
    }

    @Test
    fun lockOrderTrackerEnforcesSixLevelHierarchy() = runBlocking {
        val m0 = Mutex()
        val m1 = Mutex()
        val m2 = Mutex()
        val m3 = Mutex()
        val m4 = Mutex()
        val m5 = Mutex()

        // Valid strictly increasing chain: 0 -> 1 -> 2 -> 3 -> 4 -> 5
        val result = LockOrderTracker.withOrderedLock(LockLevel.LEVEL_0_LIFECYCLE_ORCHESTRATION_GATE, m0) {
            LockOrderTracker.withOrderedLock(LockLevel.LEVEL_1_ORCHESTRATOR_MUTEX, m1) {
                LockOrderTracker.withOrderedLock(LockLevel.LEVEL_2_DAEMON_BOOTSTRAP, m2) {
                    LockOrderTracker.withOrderedLock(LockLevel.LEVEL_3_WORKSPACE_LOCK, m3) {
                        LockOrderTracker.withOrderedLock(LockLevel.LEVEL_4_SERIAL_IO_LANE, m4) {
                            LockOrderTracker.withOrderedLock(LockLevel.LEVEL_5_LEAF_STORE, m5) {
                                "ok"
                            }
                        }
                    }
                }
            }
        }
        assertEquals("ok", result)

        // Reverse order: Level 3 -> Level 1 must throw LockHierarchyViolationException
        try {
            LockOrderTracker.withOrderedLock(LockLevel.LEVEL_3_WORKSPACE_LOCK, m3) {
                LockOrderTracker.withOrderedLock(LockLevel.LEVEL_1_ORCHESTRATOR_MUTEX, m1) {
                    Unit
                }
            }
            fail("Expected LockHierarchyViolationException for 3 -> 1")
        } catch (_: LockHierarchyViolationException) {
            // Expected
        }

        // Same-level acquisition: Level 2 -> Level 2 must throw LockHierarchyViolationException
        try {
            LockOrderTracker.withOrderedLock(LockLevel.LEVEL_2_DAEMON_BOOTSTRAP, m2) {
                LockOrderTracker.withOrderedLock(LockLevel.LEVEL_2_DAEMON_BOOTSTRAP, Mutex()) {
                    Unit
                }
            }
            fail("Expected LockHierarchyViolationException for 2 -> 2")
        } catch (_: LockHierarchyViolationException) {
            // Expected
        }
    }

    private class InMemoryPreferencesDataStore : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        private val writeMutex = Mutex()
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            writeMutex.withLock {
                val next = transform(state.value)
                state.value = next
                next
            }
    }

    @Test
    fun preferencesRepositoryEnforcesRamGateAndClampsValues() = runBlocking {
        val lowRamRepo = OpenVibePreferencesRepository(InMemoryPreferencesDataStore()) {
            6L * 1024L * 1024L * 1024L
        }

        assertFalse(lowRamRepo.isHighRamDevice)
        val defaults = lowRamRepo.current()
        assertEquals(ApiProfile.ZEN_FREE_TIER, defaults.apiProfile)
        assertEquals(ReleaseChannel.STABLE, defaults.updaterReleaseChannel)

        lowRamRepo.setExperimentalLspHighRam(true)
        lowRamRepo.setApiProfile(ApiProfile.ANTHROPIC_BYOK)
        lowRamRepo.setUpdaterReleaseChannel(ReleaseChannel.BETA)
        lowRamRepo.setEditorPreferences(fontSizeSp = 40.0f, autoSaveIdle = false)

        val afterLowRam = lowRamRepo.current()
        assertFalse(afterLowRam.enableExperimentalLspHighRam)
        assertEquals(ApiProfile.ANTHROPIC_BYOK, afterLowRam.apiProfile)
        assertEquals(ReleaseChannel.BETA, afterLowRam.updaterReleaseChannel)
        assertEquals(22.0f, afterLowRam.editorFontSizeSp)
        assertFalse(afterLowRam.editorAutoSaveIdle)

        // High-RAM device (> 8 GiB) allows experimental LSP toggle
        val highRamRepo = OpenVibePreferencesRepository(InMemoryPreferencesDataStore()) {
            12L * 1024L * 1024L * 1024L
        }
        assertTrue(highRamRepo.isHighRamDevice)
        highRamRepo.setExperimentalLspHighRam(true)
        assertTrue(highRamRepo.current().enableExperimentalLspHighRam)
    }

    @Test
    fun encryptedVaultProtectsPlaintextAndFailsClosedOnKeyInvalidation() = runBlocking {
        val secDir = tempDir.newFolder("security")
        val vaultFile = File(secDir, EncryptedCredentialsVault.VAULT_FILENAME)
        val prefsRepo = OpenVibePreferencesRepository(InMemoryPreferencesDataStore()) {
            8L * 1024L * 1024L * 1024L
        }
        prefsRepo.setApiProfile(ApiProfile.ANTHROPIC_BYOK)

        val backend = InMemoryTestCipherBackend()
        val vault = EncryptedCredentialsVault(
            vaultFile = vaultFile,
            cipherBackend = backend,
            onKeyInvalidated = { prefsRepo.setApiProfile(ApiProfile.ZEN_FREE_TIER) },
        )

        val secret = "sk-ant-api03-super-secret-token"
        vault.putSecret(EncryptedCredentialsVault.SLOT_ANTHROPIC_KEY, secret)
        assertEquals(VaultHealthState.HEALTHY, vault.healthState.value)
        assertTrue(vaultFile.exists())
        val rawOnDisk = vaultFile.readText(Charsets.UTF_8)
        assertFalse("Plaintext secret must never appear on disk", rawOnDisk.contains(secret))
        assertEquals(secret, vault.getSecret(EncryptedCredentialsVault.SLOT_ANTHROPIC_KEY))

        // Simulate Keystore key permanent invalidation (e.g. biometric enrollment reset)
        backend.failNextDecryptWithInvalidation = true
        val recovered = vault.getSecret(EncryptedCredentialsVault.SLOT_ANTHROPIC_KEY)
        assertNull(recovered)
        assertFalse("Unreadable secrets file must be deleted on invalidation", vaultFile.exists())
        assertEquals(VaultHealthState.KEY_INVALIDATED_REENTRY_NEEDED, vault.healthState.value)
        assertEquals(ApiProfile.ZEN_FREE_TIER, prefsRepo.current().apiProfile)

        // Re-entering a new secret restores healthy state & uses fresh random IVs per encryption
        vault.putSecret(EncryptedCredentialsVault.SLOT_OPENAI_KEY, "sk-new-openai")
        val firstDisk = vaultFile.readText(Charsets.UTF_8)
        vault.putSecret(EncryptedCredentialsVault.SLOT_OPENAI_KEY, "sk-new-openai")
        val secondDisk = vaultFile.readText(Charsets.UTF_8)
        assertFalse("Fresh GCM IV must yield distinct ciphertexts", firstDisk == secondDisk)
        assertEquals(VaultHealthState.HEALTHY, vault.healthState.value)
        assertNotNull(vault.getSecret(EncryptedCredentialsVault.SLOT_OPENAI_KEY))

        // Slot-swap AAD mismatch must fail closed with AEADBadTagException
        val swappedDisk = secondDisk.replace(
            EncryptedCredentialsVault.SLOT_OPENAI_KEY,
            EncryptedCredentialsVault.SLOT_ANTHROPIC_KEY,
        )
        AtomicFilePersistence.writeUtf8(vaultFile, swappedDisk)
        assertNull(vault.getSecret(EncryptedCredentialsVault.SLOT_ANTHROPIC_KEY))
        assertEquals(VaultHealthState.KEY_INVALIDATED_REENTRY_NEEDED, vault.healthState.value)
        assertFalse(vaultFile.exists())
        assertEquals(ApiProfile.ZEN_FREE_TIER, prefsRepo.current().apiProfile)
    }
}
