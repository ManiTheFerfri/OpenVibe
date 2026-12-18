// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.updater

import ai.openvibe.android.core.database.AutonomousUpdateStateEntity
import ai.openvibe.android.core.database.OpenVibeCoreDatabase
import ai.openvibe.android.core.database.RootfsMigrationMode
import ai.openvibe.android.core.database.UpdaterLifecycleState
import ai.openvibe.android.core.time.TestMonotonicClock
import ai.openvibe.android.engine.bootstrap.RootfsArchiveSource
import ai.openvibe.android.engine.bootstrap.RootfsPackageMeta
import ai.openvibe.android.workspace.lock.PauseAndEditReconciler
import ai.openvibe.android.workspace.lock.PersistedLockStore
import ai.openvibe.android.workspace.lock.WorkspaceLockCoordinator
import ai.openvibe.android.workspace.lock.WorkspaceLockState
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.github.luben.zstd.ZstdOutputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

@RunWith(AndroidJUnit4::class)
class M16UpdaterInstrumentedTest {

    @Test
    fun conscryptEcdsaP256Gate34SelfApkAnd20StateRoomPersistenceWorkOnApi33And35() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testRoot = File(context.filesDir, "m16_avd").apply {
            deleteRecursively()
            mkdirs()
        }
        val db = OpenVibeCoreDatabase.build(context, File(testRoot, "db/openvibe_core.db"))

        try {
            // 1. Verify native Android Conscrypt ECDSA P-256 (RT-01) on API 33+ without third-party crypto libs
            val kp = KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()
            val pubB64 = Base64.getEncoder().encodeToString(kp.public.encoded)
            val verifier = UpdateSignatureVerifier(pinnedPublicKeyB64 = pubB64)
            val payload = """{"v":3,"msg":"m16-conscrypt-p256"}""".toByteArray(Charsets.UTF_8)
            val sig = Signature.getInstance("SHA256withECDSA").run {
                initSign(kp.private)
                update(payload)
                sign()
            }
            assertTrue(verifier.verifyDetachedEcdsaP256(payload, sig, "k1").isSuccess)
            val tampered = payload.copyOf().apply { this[0] = 'X'.code.toByte() }
            assertTrue(verifier.verifyDetachedEcdsaP256(tampered, sig, "k1").isFailure)

            // 2. Verify Gate 3 & 4 real API 33+ PackageManager.getPackageArchiveInfo on installed APK
            val selfApk = File(context.applicationInfo.sourceDir)
            val inspector = AndroidPackageArchiveInspector(context)
            val installedSigners = inspector.installedSigners()
            val selfArchive = inspector.inspect(selfApk)!!
            assertTrue(
                verifier.verifyArchiveSignatureAndMetadata(
                    apkFile = selfApk,
                    expectedPackageName = context.packageName,
                    expectedVersionCode = selfArchive.longVersionCode,
                    installedSigners = installedSigners,
                    inspector = inspector,
                ).isSuccess,
            )

            // 3. Verify all 20 UpdaterLifecycleState enum values persist cleanly in Room autonomous_update_state
            val dao = db.autonomousUpdateStateDao()
            for (state in UpdaterLifecycleState.entries) {
                dao.upsert(
                    AutonomousUpdateStateEntity(
                        availableVersionCode = 2L,
                        rootfsMigrationMode = RootfsMigrationMode.FULL_ROOTFS_PRESERVE_USER_DATA,
                        updateStatus = state,
                    ),
                )
                assertEquals(state, dao.get()?.updateStatus)
            }

            // 4. Verify PreUpdateEngineQuiescer checkpoints opencode.db + core DB and holds UPDATE_CONFIRMATION_LEASE
            val lockCoord = WorkspaceLockCoordinator(
                lockStore = PersistedLockStore(testRoot, db.workspaceConflictAndLockDao()),
                pauseReconciler = PauseAndEditReconciler(testRoot),
            )
            val quiescer = PreUpdateEngineQuiescer(
                filesDir = testRoot,
                lockCoordinator = lockCoord,
                coreDatabase = db,
                updateStateDao = dao,
            )
            val lease = quiescer.quiesceForInstall(
                targetVersionCode = 2L,
                targetVersionName = "0.2.0",
                targetRootfsSchemaVersion = 2,
                migrationMode = RootfsMigrationMode.FULL_ROOTFS_PRESERVE_USER_DATA,
            ).getOrThrow()
            assertEquals(WorkspaceLockState.UPDATE_CONFIRMATION_LEASE, lockCoord.lockState.value)
            assertTrue(lockCoord.acquireForAgentTurn("p1", "s1", "t1").isFailure)
            lease.releaseOnAbortOrFailure()
            assertEquals(WorkspaceLockState.UNLOCKED_USER_EDITABLE, lockCoord.lockState.value)
        } finally {
            db.close()
        }
    }

    @Test
    fun journaledRootfsSwapAndRollbackPreserveOpencodeDbGitconfigAndNpmCacheOnAndroid() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testRoot = File(context.filesDir, "m16_swap").apply {
            deleteRecursively()
            mkdirs()
        }
        File(testRoot, "rootfs/opt/opencode/bin").mkdirs()
        File(testRoot, "rootfs/opt/opencode/bin/opencode").writeText("OLD_BIN")
        File(testRoot, "rootfs/root/.local/share/opencode").mkdirs()
        File(testRoot, "rootfs/root/.local/share/opencode/opencode.db").writeText("AVD_OPENCODE_DB")
        File(testRoot, "rootfs/root/.gitconfig").writeText("[user]\n\tname = AVD\n")
        File(testRoot, "rootfs/home/openvibe").mkdirs()
        File(testRoot, "rootfs/home/openvibe/state.txt").writeText("user-home-ok")
        File(testRoot, "cache/npm_persistent").mkdirs()
        File(testRoot, "cache/npm_persistent/cache.tgz").writeText("npm-ok")

        File(testRoot, "runtime").mkdirs()
        val marker = PendingMigrationMarker(
            targetVersionCode = 2L,
            targetVersionName = "0.2.0",
            targetRootfsSchemaVersion = 2,
            migrationMode = RootfsMigrationMode.FULL_ROOTFS_PRESERVE_USER_DATA,
            createdAtEpochMs = 1_765_900_000_000L,
        )
        File(testRoot, "runtime/pending_migration.marker").writeText(Json.encodeToString(marker))

        val baos = ByteArrayOutputStream()
        ZstdOutputStream(baos).use { zstd ->
            TarArchiveOutputStream(zstd).use { tar ->
                val data = "NEW_BIN".toByteArray()
                tar.putArchiveEntry(TarArchiveEntry("opt/opencode/bin/opencode").apply { size = data.size.toLong(); mode = 493 })
                tar.write(data)
                tar.closeArchiveEntry()
                tar.finish()
            }
        }
        val archiveBytes = baos.toByteArray()
        val shaHex = MessageDigest.getInstance("SHA-256").digest(archiveBytes).joinToString("") { "%02x".format(it) }
        val source = RootfsArchiveSource(
            meta = RootfsPackageMeta(
                rootfsSchemaVersion = 2,
                abi = "x86_64",
                opencodeBundledVersion = "2.5.2",
                nodeBundledVersion = "24.24.0",
                uncompressedBytes = 2048L,
                inodeCount = 1L,
                compressedSha256Hex = shaHex,
                shimCount = 27,
            ),
            totalCompressedBytes = archiveBytes.size.toLong(),
            openStream = { archiveBytes.inputStream() },
        )

        // Forced smoke failure -> lossless rollback
        val orchFail = PostUpdateMigrationOrchestrator(
            context = context,
            filesDir = testRoot,
            clock = TestMonotonicClock(),
            archiveSourceProvider = { source },
            deepSmokeRunner = PostSwapDeepSmokeRunner { _, _ -> Result.failure(IllegalStateException("forced fail")) },
        )
        val failRes = orchFail.reconcileOrRunMigrationInFgs().getOrThrow()
        assertEquals(MigrationOutcomeStatus.ROLLED_BACK_LOSSLESS, failRes.status)
        assertEquals("OLD_BIN", File(testRoot, "rootfs/opt/opencode/bin/opencode").readText())
        assertEquals("AVD_OPENCODE_DB", File(testRoot, "rootfs/root/.local/share/opencode/opencode.db").readText())
        assertEquals("[user]\n\tname = AVD\n", File(testRoot, "rootfs/root/.gitconfig").readText())
        assertEquals("user-home-ok", File(testRoot, "rootfs/home/openvibe/state.txt").readText())
        assertEquals("npm-ok", File(testRoot, "cache/npm_persistent/cache.tgz").readText())

        // Re-write marker and verify happy-path upgrade
        File(testRoot, "runtime/pending_migration.marker").writeText(Json.encodeToString(marker))
        val orchOk = PostUpdateMigrationOrchestrator(
            context = context,
            filesDir = testRoot,
            clock = TestMonotonicClock(),
            archiveSourceProvider = { source },
            deepSmokeRunner = PostSwapDeepSmokeRunner { _, _ -> Result.success(1) },
        )
        val okRes = orchOk.reconcileOrRunMigrationInFgs().getOrThrow()
        assertEquals(MigrationOutcomeStatus.FULL_ROOTFS_UPGRADED, okRes.status)
        assertEquals("NEW_BIN", File(testRoot, "rootfs/opt/opencode/bin/opencode").readText())
        assertEquals("AVD_OPENCODE_DB", File(testRoot, "rootfs/root/.local/share/opencode/opencode.db").readText())
        assertEquals("[user]\n\tname = AVD\n", File(testRoot, "rootfs/root/.gitconfig").readText())
        assertEquals("user-home-ok", File(testRoot, "rootfs/home/openvibe/state.txt").readText())
        assertEquals("npm-ok", File(testRoot, "cache/npm_persistent/cache.tgz").readText())
        assertFalse(orchOk.journalFile.exists())
    }
}
