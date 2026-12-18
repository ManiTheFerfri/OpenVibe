// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.updater

import ai.openvibe.android.core.database.OpenVibeCoreDatabase
import ai.openvibe.android.core.database.RootfsMigrationMode
import ai.openvibe.android.core.database.UpdaterLifecycleState
import ai.openvibe.android.core.time.TestMonotonicClock
import ai.openvibe.android.workspace.lock.PauseAndEditReconciler
import ai.openvibe.android.workspace.lock.PersistedLockStore
import ai.openvibe.android.workspace.lock.WorkspaceLockCoordinator
import ai.openvibe.android.workspace.lock.WorkspaceLockState
import android.app.Application
import android.content.Intent
import android.content.pm.PackageInstaller
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class M16UpdaterRoomAndLeaseTests {

    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun updateConfirmationLeaseBlocksAgentTurnsAndReleasesCleanlyOnCancelTc25() = runBlocking {
        UpdaterStatusBridge.resetForTest()
        val app = RuntimeEnvironment.getApplication()
        val root = tempDir.newFolder("m16_lease")
        val db = OpenVibeCoreDatabase.build(app, File(root, "db/openvibe_core.db"))
        val clock = TestMonotonicClock()

        try {
            val lockCoord = WorkspaceLockCoordinator(
                lockStore = PersistedLockStore(root, db.workspaceConflictAndLockDao(), clock),
                pauseReconciler = PauseAndEditReconciler(root),
                clock = clock,
            )
            val quiescer = PreUpdateEngineQuiescer(
                filesDir = root,
                lockCoordinator = lockCoord,
                coreDatabase = db,
                updateStateDao = db.autonomousUpdateStateDao(),
                clock = clock,
            )
            val verifier = UpdateSignatureVerifier(
                pinnedPublicKeyB64 = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA==",
            )
            val signer = byteArrayOf(1, 2, 3, 4)
            val fakeApk = File(root, "update.apk").apply { writeBytes(byteArrayOf(10, 20, 30)) }
            var committedSessionId = -1

            val executor = PackageInstallerSessionExecutor(
                context = app,
                verifier = verifier,
                quiescer = quiescer,
                updateStateDao = db.autonomousUpdateStateDao(),
                archiveInspector = PackageArchiveInspector {
                    PackageArchiveSnapshot(
                        packageName = app.packageName,
                        longVersionCode = 2L,
                        apkContentsSigners = listOf(signer),
                    )
                },
                installedSignersProvider = { listOf(signer) },
                installerDriver = object : PackageInstallerDriver {
                    override fun createAndCommitSession(apkFile: File, statusSender: android.content.IntentSender): Int {
                        committedSessionId = 77
                        return 77
                    }
                },
            )

            // Reject mismatched signer before quiescing
            val badSignerExecutor = PackageInstallerSessionExecutor(
                context = app,
                verifier = verifier,
                quiescer = quiescer,
                updateStateDao = db.autonomousUpdateStateDao(),
                archiveInspector = PackageArchiveInspector {
                    PackageArchiveSnapshot(app.packageName, 2L, listOf(byteArrayOf(9, 9, 9)))
                },
                installedSignersProvider = { listOf(signer) },
                installerDriver = object : PackageInstallerDriver {
                    override fun createAndCommitSession(apkFile: File, statusSender: android.content.IntentSender) = 99
                },
            )
            assertTrue(
                badSignerExecutor.quiesceAndCommitInstallSession(
                    verifiedApk = fakeApk,
                    targetVersionCode = 2L,
                    targetVersionName = "0.2.0",
                    targetRootfsSchemaVersion = 1,
                    migrationMode = RootfsMigrationMode.NONE_APK_ONLY,
                ).isFailure,
            )

            // Valid commit acquires UPDATE_CONFIRMATION_LEASE and blocks SubmitUserPrompt (acquireForAgentTurn)
            val sessionId = executor.quiesceAndCommitInstallSession(
                verifiedApk = fakeApk,
                targetVersionCode = 2L,
                targetVersionName = "0.2.0",
                targetRootfsSchemaVersion = 1,
                migrationMode = RootfsMigrationMode.NONE_APK_ONLY,
            ).getOrThrow()
            assertEquals(77, sessionId)
            assertEquals(77, committedSessionId)
            assertEquals(WorkspaceLockState.UPDATE_CONFIRMATION_LEASE, lockCoord.lockState.value)
            assertTrue(quiescer.pendingMarkerFile.isFile)
            assertEquals(
                UpdaterLifecycleState.AWAITING_USER_OS_CONFIRMATION,
                db.autonomousUpdateStateDao().get()?.updateStatus,
            )

            val blockedTurn = lockCoord.acquireForAgentTurn("proj-1", "sess-1", "turn-1")
            assertTrue("UPDATE_CONFIRMATION_LEASE must block agent turn dispatch", blockedTurn.isFailure)

            // Simulate user tapping Cancel -> STATUS_FAILURE_ABORTED -> releases lease cleanly
            val receiver = UpdateInstallStatusReceiver()
            receiver.releaseLeaseAndMark(UpdaterLifecycleState.INSTALL_REJECTED_BY_USER)
            assertEquals(WorkspaceLockState.UNLOCKED_USER_EDITABLE, lockCoord.lockState.value)
            assertFalse(quiescer.pendingMarkerFile.exists())
            assertEquals(UpdaterLifecycleState.INSTALL_REJECTED_BY_USER, db.autonomousUpdateStateDao().get()?.updateStatus)

            // Verify PackageReplacedReceiver delegates MY_PACKAGE_REPLACED to EngineForegroundService
            val appMarker = File(app.filesDir, "runtime/pending_migration.marker").apply {
                parentFile?.mkdirs()
                writeText("{}")
            }
            try {
                val pkgReplaced = PackageReplacedReceiver()
                pkgReplaced.onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
                val startedIntent = Shadows.shadowOf(app).nextStartedService
                assertEquals(
                    ai.openvibe.android.engine.service.EngineControlBridge.ACTION_RUN_POST_UPDATE_MIGRATION,
                    startedIntent?.action,
                )
            } finally {
                appMarker.delete()
            }
            val statusReceiver = UpdateInstallStatusReceiver()
            val confirmIntent = Intent("CONFIRM")
            var capturedSessionId = -1
            UpdaterStatusBridge.onPendingUserActionIntent = { id, _ -> capturedSessionId = id }
            statusReceiver.onReceive(
                app,
                Intent().apply {
                    putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, 77)
                    putExtra(Intent.EXTRA_INTENT, confirmIntent)
                },
            )
            assertEquals(77, capturedSessionId)

            // Verify NONE_APK_ONLY post-update migration releases persisted UPDATE_CONFIRMATION_LEASE in memory across process restart
            executor.quiesceAndCommitInstallSession(
                verifiedApk = fakeApk,
                targetVersionCode = 2L,
                targetVersionName = "0.2.0",
                targetRootfsSchemaVersion = 1,
                migrationMode = RootfsMigrationMode.NONE_APK_ONLY,
            ).getOrThrow()
            val coordAfterProcessRestart = WorkspaceLockCoordinator(
                lockStore = PersistedLockStore(root, db.workspaceConflictAndLockDao(), clock),
                pauseReconciler = PauseAndEditReconciler(root),
                clock = clock,
            )
            assertEquals(WorkspaceLockState.UPDATE_CONFIRMATION_LEASE, coordAfterProcessRestart.lockState.value)
            UpdaterStatusBridge.activeLease = null
            val postRestartOutcome = PostUpdateMigrationOrchestrator(
                context = app,
                filesDir = root,
                updateStateDao = db.autonomousUpdateStateDao(),
                lockCoordinator = coordAfterProcessRestart,
                clock = clock,
            ).reconcileOrRunMigrationInFgs().getOrThrow()
            assertEquals(MigrationOutcomeStatus.NONE_APK_ONLY_COMPLETED, postRestartOutcome.status)
            assertEquals(WorkspaceLockState.UNLOCKED_USER_EDITABLE, coordAfterProcessRestart.lockState.value)
        } finally {
            UpdaterStatusBridge.resetForTest()
            db.close()
        }
    }
}
