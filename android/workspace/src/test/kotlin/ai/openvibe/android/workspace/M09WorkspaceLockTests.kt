// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.workspace

import ai.openvibe.android.core.time.TestMonotonicClock
import ai.openvibe.android.workspace.lock.DirtyTabBufferWrite
import ai.openvibe.android.workspace.lock.DirtyTabFlushSource
import ai.openvibe.android.workspace.lock.EditorBufferPreTurnGate
import ai.openvibe.android.workspace.lock.FileAccessKind
import ai.openvibe.android.workspace.lock.ManualWorkspaceFileWriter
import ai.openvibe.android.workspace.lock.PauseAndEditReconciler
import ai.openvibe.android.workspace.lock.PauseEditDivergentConflictException
import ai.openvibe.android.workspace.lock.PauseReconcileChoice
import ai.openvibe.android.workspace.lock.PersistedLockStore
import ai.openvibe.android.workspace.lock.PreTurnFlushFailedException
import ai.openvibe.android.workspace.lock.TurnEndReason
import ai.openvibe.android.workspace.lock.WorkspaceLockCoordinator
import ai.openvibe.android.workspace.lock.WorkspaceLockState
import ai.openvibe.android.workspace.lock.WorkspaceLockedException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class M09WorkspaceLockTests {
    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun coldRestartRestoresExclusiveLockSynchronouslyAndBlocksManualWrites(): Unit = runBlocking {
        val filesDir = tempDir.newFolder("m09_cold")
        val clock = TestMonotonicClock()
        val store1 = PersistedLockStore(filesDir, lockDao = null, clock = clock)
        val reconciler1 = PauseAndEditReconciler(filesDir, clock)
        val coord1 = WorkspaceLockCoordinator(store1, reconciler1, clock = clock)

        assertEquals(WorkspaceLockState.UNLOCKED_USER_EDITABLE, coord1.lockState.value)
        assertTrue(coord1.isManualEditPermitted)

        val token = coord1.acquireForAgentTurn("proj-1", "sess-1", "turn-1").getOrThrow()
        coord1.registerTargetFileActivity(token, "src/Main.kt", FileAccessKind.EDIT)
        assertEquals(WorkspaceLockState.LOCKED_AGENT_EXCLUSIVE, coord1.lockState.value)
        assertEquals(FileAccessKind.EDIT, coord1.targetFileLocks.value["src/Main.kt"]?.accessKind)
        assertFalse(coord1.isManualEditPermitted)

        // Simulate JVM restart by instantiating a brand new coordinator from same filesDir
        val store2 = PersistedLockStore(filesDir, lockDao = null, clock = clock)
        val coord2 = WorkspaceLockCoordinator(store2, PauseAndEditReconciler(filesDir, clock), clock = clock)
        assertEquals(WorkspaceLockState.LOCKED_AGENT_EXCLUSIVE, coord2.lockState.value)
        assertEquals("proj-1", coord2.activeLockedProjectUuid.value)

        val writer = ManualWorkspaceFileWriter(filesDir, coord2)
        try {
            writer.writeFile("proj-1", "src/Main.kt", "user hack".toByteArray())
            fail("Expected WorkspaceLockedException on manual write while LOCKED_AGENT_EXCLUSIVE")
        } catch (expected: WorkspaceLockedException) {
            assertEquals(WorkspaceLockState.LOCKED_AGENT_EXCLUSIVE, expected.currentLockState)
        }

        // Release clears lock atomically & triggers post-turn SAF sync hook
        var syncedProject: String? = null
        val coord3 = WorkspaceLockCoordinator(
            lockStore = store2,
            pauseReconciler = PauseAndEditReconciler(filesDir, clock),
            clock = clock,
            onFlushPostTurnSafSync = { p -> syncedProject = p },
        )
        coord3.releaseAfterAgentTurn(token, TurnEndReason.COMPLETED)
        assertEquals("proj-1", syncedProject)
        assertEquals(WorkspaceLockState.UNLOCKED_USER_EDITABLE, coord3.lockState.value)
        assertFalse(store2.activeLockFile.exists())
    }

    @Test
    fun preTurn500MsAndEnospcFlushFailuresAbortTurnNamingBlockingFile(): Unit = runBlocking {
        val filesDir = tempDir.newFolder("m09_gate")
        val clock = TestMonotonicClock()
        val store = PersistedLockStore(filesDir, clock = clock)
        val reconciler = PauseAndEditReconciler(filesDir, clock)

        // 1. Timeout breach (> 500 ms)
        val slowGate = EditorBufferPreTurnGate(
            clock = clock,
            flushSource = DirtyTabFlushSource {
                listOf(
                    DirtyTabBufferWrite("src/Fast.kt") { clock.advanceBy(100L) },
                    DirtyTabBufferWrite("src/VerySlow.kt") { clock.advanceBy(500L) },
                )
            },
        )
        val slowCoord = WorkspaceLockCoordinator(store, reconciler, slowGate, clock)
        val slowRes = slowCoord.acquireForAgentTurn("proj-g", "s-1", "t-1")
        assertTrue(slowRes.isFailure)
        val timeoutErr = slowRes.exceptionOrNull() as PreTurnFlushFailedException
        assertTrue(timeoutErr.timedOut)
        assertEquals("src/VerySlow.kt", timeoutErr.blockingRelativePath)
        assertEquals(WorkspaceLockState.UNLOCKED_USER_EDITABLE, slowCoord.lockState.value)

        // 2. IOException / ENOSPC during flush
        val ioGate = EditorBufferPreTurnGate(
            clock = clock,
            flushSource = DirtyTabFlushSource {
                listOf(DirtyTabBufferWrite("assets/huge.json") { throw IOException("ENOSPC: No space left on device") })
            },
        )
        val ioCoord = WorkspaceLockCoordinator(store, reconciler, ioGate, clock)
        val ioRes = ioCoord.acquireForAgentTurn("proj-g", "s-1", "t-2")
        assertTrue(ioRes.isFailure)
        val ioErr = ioRes.exceptionOrNull() as PreTurnFlushFailedException
        assertFalse(ioErr.timedOut)
        assertEquals("assets/huge.json", ioErr.blockingRelativePath)
        assertEquals(WorkspaceLockState.UNLOCKED_USER_EDITABLE, ioCoord.lockState.value)
    }

    @Test
    fun pauseAndEditReconcilesDivergentManualEditsAndPreventsPathEscapes(): Unit = runBlocking {
        val filesDir = tempDir.newFolder("m09_pause")
        val wsDir = File(filesDir, "workspace/proj-p/src").apply { mkdirs() }
        val appKt = File(wsDir, "App.kt").apply { writeText("val v = 1\n") }

        val clock = TestMonotonicClock()
        val store = PersistedLockStore(filesDir, clock = clock)
        val reconciler = PauseAndEditReconciler(filesDir, clock)
        val coord = WorkspaceLockCoordinator(store, reconciler, clock = clock)
        val writer = ManualWorkspaceFileWriter(filesDir, coord)

        // Security check: path traversal escape rejected
        try {
            writer.writeFile("proj-p", "../../security/openvibe_secrets.bin", "pwn".toByteArray())
            fail("Expected SecurityException / IllegalStateException on traversal")
        } catch (_: Exception) {
        }

        // Start turn -> pause -> manual edit -> resume with REQUIRE_DECISION catches conflict (TC-36)
        coord.acquireForAgentTurn("proj-p", "sess-p", "turn-p").getOrThrow()
        coord.pauseTurnForManualEdit("proj-p", "turn-p").getOrThrow()
        assertEquals(WorkspaceLockState.PAUSED_USER_EDITING, coord.lockState.value)

        writer.writeFile("proj-p", "src/App.kt", "val v = 2 // user edit\n".toByteArray())
        val requireRes = coord.resumeFromPausedEdit("proj-p", "turn-p", PauseReconcileChoice.REQUIRE_DECISION)
        assertTrue(requireRes.isFailure)
        val conflict = requireRes.exceptionOrNull() as PauseEditDivergentConflictException
        assertEquals(listOf("src/App.kt"), conflict.report.modifiedPaths)

        // Revert restores exact pre-pause bytes
        coord.resumeFromPausedEdit("proj-p", "turn-p", PauseReconcileChoice.REVERT_TO_PRE_PAUSE).getOrThrow()
        assertEquals("val v = 1\n", appKt.readText())
        assertEquals(WorkspaceLockState.LOCKED_AGENT_EXCLUSIVE, coord.lockState.value)

        // Pause again -> apply manual edits keeps new contents
        coord.pauseTurnForManualEdit("proj-p", "turn-p").getOrThrow()
        writer.writeFile("proj-p", "src/NewScript.sh", "#!/bin/sh\necho ok\n".toByteArray())
        coord.resumeFromPausedEdit("proj-p", "turn-p", PauseReconcileChoice.APPLY_MANUAL_EDITS).getOrThrow()
        assertTrue(File(wsDir, "NewScript.sh").isFile)

        // Update confirmation lease blocks concurrent manual writes
        coord.releaseAfterAgentTurn(
            ai.openvibe.android.workspace.lock.TurnLockToken("proj-p", "sess-p", "turn-p", 1L),
            TurnEndReason.COMPLETED,
        )
        val lease = coord.acquireUpdateInstallLease().getOrThrow()
        assertEquals(WorkspaceLockState.UPDATE_CONFIRMATION_LEASE, coord.lockState.value)
        assertFalse(coord.isManualEditPermitted)
        // Cold restart while UPDATE_CONFIRMATION_LEASE is active preserves lease and clears project UUID
        val rehydratedUnderLease = WorkspaceLockCoordinator(store, reconciler, clock = clock)
        assertEquals(WorkspaceLockState.UPDATE_CONFIRMATION_LEASE, rehydratedUnderLease.lockState.value)
        assertEquals(null, rehydratedUnderLease.activeLockedProjectUuid.value)
        coord.releaseUpdateInstallLease(lease)
        assertEquals(WorkspaceLockState.UNLOCKED_USER_EDITABLE, coord.lockState.value)
    }
}
