// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.workspace

import ai.openvibe.android.core.database.OpenVibeCoreDatabase
import ai.openvibe.android.core.database.PersistedLockState
import ai.openvibe.android.core.database.WorkspaceProjectEntity
import ai.openvibe.android.workspace.lock.ManualWorkspaceFileWriter
import ai.openvibe.android.workspace.lock.PauseAndEditReconciler
import ai.openvibe.android.workspace.lock.PersistedLockStore
import ai.openvibe.android.workspace.lock.TurnEndReason
import ai.openvibe.android.workspace.lock.WorkspaceLockCoordinator
import ai.openvibe.android.workspace.lock.WorkspaceLockState
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class M09WorkspaceLockInstrumentedTest {
    @Test
    fun persistedLocksRoundTripRoomAndRejectSymlinkEscapesOnAndroid(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testRoot = File(context.filesDir, "m09_avd_${UUID.randomUUID()}").apply { mkdirs() }
        val dbFile = File(testRoot, "db/openvibe_core.db")
        val db = OpenVibeCoreDatabase.build(context, dbFile)

        try {
            val projectUuid = "proj-m09-avd"
            db.workspaceProjectDao().upsert(
                WorkspaceProjectEntity(
                    projectUuid = projectUuid,
                    displayName = "M09 Avd Project",
                    safTreeUri = "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FM09",
                    rootDocumentId = "primary:Documents/M09",
                    internalWorkspacePath = File(testRoot, "workspace/$projectUuid").apply { mkdirs() }.absolutePath,
                    syncHeavyDependencies = 0,
                    lastOpenedEpochMs = 1_765_900_000_000L,
                ),
            )

            val store = PersistedLockStore(testRoot, lockDao = db.workspaceConflictAndLockDao())
            val reconciler = PauseAndEditReconciler(testRoot)
            val coord = WorkspaceLockCoordinator(store, reconciler)

            // Reject external symlink escape in ManualWorkspaceFileWriter
            val outsideFile = File(testRoot, "secret.txt").apply { writeText("TOP_SECRET") }
            val evilSym = File(testRoot, "workspace/$projectUuid/leak_link")
            Os.symlink(outsideFile.absolutePath, evilSym.absolutePath)
            val writer = ManualWorkspaceFileWriter(testRoot, coord)
            try {
                writer.writeFile(projectUuid, "leak_link", "overwrite".toByteArray())
                fail("Expected SecurityException when writing through symlink pointing outside workspace")
            } catch (_: SecurityException) {
                // Expected
            }

            // Acquire exclusive lock -> verifies both Room active_workspace_locks & active_lock.state
            val token = coord.acquireForAgentTurn(projectUuid, "s-avd", "t-avd").getOrThrow()
            val dbRow = db.workspaceConflictAndLockDao().getLock(projectUuid)
            assertNotNull(dbRow)
            assertEquals(PersistedLockState.LOCKED_AGENT_EXCLUSIVE, dbRow!!.lockState)
            assertTrue(store.activeLockFile.isFile)

            // Cold restart rehydrates LOCKED_AGENT_EXCLUSIVE synchronously
            val coordAfterRestart = WorkspaceLockCoordinator(store, reconciler)
            assertEquals(WorkspaceLockState.LOCKED_AGENT_EXCLUSIVE, coordAfterRestart.lockState.value)

            // Release removes both Room lock row & active_lock.state
            coordAfterRestart.releaseAfterAgentTurn(token, TurnEndReason.COMPLETED)
            assertNull(db.workspaceConflictAndLockDao().getLock(projectUuid))
            assertFalse(store.activeLockFile.exists())
        } finally {
            db.close()
            testRoot.deleteRecursively()
        }
    }
}
