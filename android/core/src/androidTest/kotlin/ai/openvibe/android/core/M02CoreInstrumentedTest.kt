// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core

import ai.openvibe.android.core.concurrency.LockHierarchyViolationException
import ai.openvibe.android.core.concurrency.LockLevel
import ai.openvibe.android.core.concurrency.LockOrderTracker
import ai.openvibe.android.core.io.AtomicFilePersistence
import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.preferences.ReleaseChannel
import ai.openvibe.android.core.security.AndroidKeyStoreCipherBackend
import ai.openvibe.android.core.security.EncryptedCredentialsVault
import ai.openvibe.android.core.security.VaultHealthState
import ai.openvibe.android.core.time.SystemMonotonicClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class M02CoreInstrumentedTest {
    @Test
    fun realMonotonicClockAndAtomicOsRenameWorkOnAndroid(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val clock = SystemMonotonicClock()
        assertTrue(clock.elapsedRealtime() > 0L)
        assertTrue(clock.currentTimeMillis() > 1_700_000_000_000L)
        // On Android Linux kernel /proc/sys/kernel/random/boot_id is a real UUID
        UUID.fromString(clock.bootId())

        val dir = File(context.filesDir, "m02_atomic_test").apply {
            deleteRecursively()
            mkdirs()
        }
        val target = File(dir, "manifest.json")
        try {
            AtomicFilePersistence.writeUtf8(target, "safe-v1")
            try {
                AtomicFilePersistence.writeStreaming(target) { out ->
                    out.write("partial-v2".toByteArray())
                    throw IOException("Simulated fault")
                }
                fail("Expected IOException")
            } catch (_: IOException) {
                // Expected
            }
            assertEquals("safe-v1", target.readText())
            assertTrue(dir.listFiles()?.none { it.name.contains(".openvibe-tmp-") } == true)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun realLockOrderTrackerThrowsOnViolation(): Unit = runBlocking {
        val m4 = Mutex()
        val m2 = Mutex()
        try {
            LockOrderTracker.withOrderedLock(LockLevel.LEVEL_4_SERIAL_IO_LANE, m4) {
                LockOrderTracker.withOrderedLock(LockLevel.LEVEL_2_DAEMON_BOOTSTRAP, m2) {
                    Unit
                }
            }
            fail("Expected LockHierarchyViolationException")
        } catch (_: LockHierarchyViolationException) {
            // Expected
        }
    }

    @Test
    fun realDataStorePersistsOpenVibePreferencesOnAndroid(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefsFile = File(context.filesDir, "m02_prefs_rt_${UUID.randomUUID()}.preferences_pb")
        try {
            val repo = OpenVibePreferencesRepository(context, prefsFile)
            repo.setApiProfile(ApiProfile.GEMINI_BYOK)
            repo.setActiveModelId("gemini-2.5-pro")
            repo.setUpdaterReleaseChannel(ReleaseChannel.NIGHTLY)
            repo.setEditorPreferences(fontSizeSp = 15.5f, autoSaveIdle = false)

            val loaded = repo.current()
            assertEquals(ApiProfile.GEMINI_BYOK, loaded.apiProfile)
            assertEquals("gemini-2.5-pro", loaded.activeModelId)
            assertEquals(ReleaseChannel.NIGHTLY, loaded.updaterReleaseChannel)
            assertEquals(15.5f, loaded.editorFontSizeSp)
            assertFalse(loaded.editorAutoSaveIdle)
        } finally {
            prefsFile.delete()
        }
    }

    @Test
    fun realAndroidKeyStoreVaultEncryptsDecryptsAndRecoversOnTampering(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testPrefsFile = File(context.filesDir, "m02_test_prefs_${UUID.randomUUID()}.preferences_pb")
        val prefsRepo = OpenVibePreferencesRepository(context, testPrefsFile)
        prefsRepo.setApiProfile(ApiProfile.OPENAI_BYOK)

        val secFile = File(context.filesDir, "security_test_${UUID.randomUUID()}/openvibe_secrets.bin")
        val vault = EncryptedCredentialsVault(
            vaultFile = secFile,
            cipherBackend = AndroidKeyStoreCipherBackend(),
            onKeyInvalidated = { prefsRepo.setApiProfile(ApiProfile.ZEN_FREE_TIER) },
        )

        try {
            val secret = "sk-proj-real-android-keystore-test"
            vault.putSecret(EncryptedCredentialsVault.SLOT_OPENAI_KEY, secret)
            assertEquals(VaultHealthState.HEALTHY, vault.healthState.value)
            assertEquals(0x180, android.system.Os.stat(secFile.absolutePath).st_mode and 0x1FF)
            assertFalse(secFile.readText().contains(secret))
            assertEquals(secret, vault.getSecret(EncryptedCredentialsVault.SLOT_OPENAI_KEY))

            // Corrupt the Base64 ciphertext payload of secret_openai_key -> triggers real AEADBadTagException
            val original = secFile.readText()
            val marker = "\"${EncryptedCredentialsVault.SLOT_OPENAI_KEY}\":\""
            val idx = original.indexOf(marker) + marker.length
            val origChar = original[idx]
            val flippedChar = if (origChar == 'A') 'B' else 'A'
            val corrupted = original.substring(0, idx) + flippedChar + original.substring(idx + 1)
            AtomicFilePersistence.writeUtf8(secFile, corrupted)

            assertNull(vault.getSecret(EncryptedCredentialsVault.SLOT_OPENAI_KEY))
            assertEquals(VaultHealthState.KEY_INVALIDATED_REENTRY_NEEDED, vault.healthState.value)
            assertFalse(secFile.exists())
            assertEquals(ApiProfile.ZEN_FREE_TIER, prefsRepo.current().apiProfile)

            // Also verify missing/deleted AndroidKeyStore key alias fails closed on re-store & delete
            prefsRepo.setApiProfile(ApiProfile.ANTHROPIC_BYOK)
            vault.putSecret(EncryptedCredentialsVault.SLOT_ANTHROPIC_KEY, "sk-ant-key-2")
            assertEquals(VaultHealthState.HEALTHY, vault.healthState.value)
            AndroidKeyStoreCipherBackend().deleteKey(EncryptedCredentialsVault.MASTER_KEY_ALIAS)
            assertNull(vault.getSecret(EncryptedCredentialsVault.SLOT_ANTHROPIC_KEY))
            assertEquals(VaultHealthState.KEY_INVALIDATED_REENTRY_NEEDED, vault.healthState.value)
            assertFalse(secFile.exists())
            assertEquals(ApiProfile.ZEN_FREE_TIER, prefsRepo.current().apiProfile)
        } finally {
            vault.clearAll()
            secFile.parentFile?.deleteRecursively()
            testPrefsFile.delete()
        }
    }
}
