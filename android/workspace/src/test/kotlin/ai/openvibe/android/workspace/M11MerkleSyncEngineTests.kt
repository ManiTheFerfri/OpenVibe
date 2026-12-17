package ai.openvibe.android.workspace

import ai.openvibe.android.core.database.JournalEntryKind
import ai.openvibe.android.core.database.JournalPolicyStatus
import ai.openvibe.android.core.database.SyncMerkleJournalEntity
import ai.openvibe.android.core.time.TestMonotonicClock
import ai.openvibe.android.workspace.sync.ChangeDetectionResult
import ai.openvibe.android.workspace.sync.InternalWorkspaceFileObserver
import ai.openvibe.android.workspace.sync.ReconcileAction
import ai.openvibe.android.workspace.sync.SafContentChangeTracker
import ai.openvibe.android.workspace.sync.SafDocumentNode
import ai.openvibe.android.workspace.sync.ThreeWayMerkleReconciler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class M11MerkleSyncEngineTests {
    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun nineRowMatrixNfcCaseCollisionsAndInboundExecModeAreExact() {
        val shaA = ByteArray(32) { 1 }
        val shaB = ByteArray(32) { 2 }
        val base = SyncMerkleJournalEntity(
            projectUuid = "p1",
            relativePath = "src/App.kt",
            caseFoldedPath = "src/app.kt",
            entryKind = JournalEntryKind.FILE,
            safDocumentId = "doc:1",
            baselineSha256 = shaA,
            internalMtimeEpochMs = 1000L,
            internalSizeBytes = 10L,
            policyStatus = JournalPolicyStatus.SYNCED,
        )

        // Row 1: Both unchanged -> NO_OP
        assertEquals(
            ReconcileAction.NO_OP,
            ThreeWayMerkleReconciler.decideRow("src/App.kt", base, true, true, ChangeDetectionResult(false, false, null, null), false, 1000L).action,
        )
        // Row 2: Internal changed, SAF unchanged -> PUSH
        assertEquals(
            ReconcileAction.PUSH_INTERNAL_TO_SAF,
            ThreeWayMerkleReconciler.decideRow("src/App.kt", base, true, true, ChangeDetectionResult(true, false, shaB, null), false, 1000L).action,
        )
        // Row 3: Internal deleted, SAF unchanged -> DELETE_ON_SAF
        assertEquals(
            ReconcileAction.DELETE_ON_SAF,
            ThreeWayMerkleReconciler.decideRow("src/App.kt", base, false, true, ChangeDetectionResult(true, false, null, null), false, 1000L).action,
        )
        // Row 4: Internal unchanged, SAF changed -> PULL_SAF_TO_INTERNAL
        assertEquals(
            ReconcileAction.PULL_SAF_TO_INTERNAL,
            ThreeWayMerkleReconciler.decideRow("src/App.kt", base, true, true, ChangeDetectionResult(false, true, null, shaB), false, 1000L).action,
        )
        // Row 5: Internal unchanged, SAF deleted -> DELETE_INTERNAL
        assertEquals(
            ReconcileAction.DELETE_INTERNAL,
            ThreeWayMerkleReconciler.decideRow("src/App.kt", base, true, false, ChangeDetectionResult(false, true, null, null), false, 1000L).action,
        )
        // Row 6: Convergent equal SHA-256 -> CONVERGENT_METADATA_UPDATE
        assertEquals(
            ReconcileAction.CONVERGENT_METADATA_UPDATE,
            ThreeWayMerkleReconciler.decideRow("src/App.kt", base, true, true, ChangeDetectionResult(true, true, shaB, shaB), false, 1000L).action,
        )
        // Row 7: Divergent edits -> internal-only .external-conflict-* backup
        val divDecision = ThreeWayMerkleReconciler.decideRow("src/App.kt", base, true, true, ChangeDetectionResult(true, true, shaA, shaB), false, 1_765_900_000_000L)
        assertEquals(ReconcileAction.DIVERGENT_CONFLICT_INTERNAL_BACKUP, divDecision.action)
        assertTrue(divDecision.conflictBackupRelativePath!!.startsWith("src/App.external-conflict-"))
        // Row 8: Internal modified + SAF deleted -> re-create on SAF
        assertEquals(
            ReconcileAction.PUSH_INTERNAL_TO_SAF,
            ThreeWayMerkleReconciler.decideRow("src/App.kt", base, true, false, ChangeDetectionResult(true, true, shaB, null), false, 1000L).action,
        )
        // Row 9: Internal deleted + SAF modified -> restore as .external-restored.<ext>
        val row9 = ThreeWayMerkleReconciler.decideRow("src/App.kt", base, false, true, ChangeDetectionResult(true, true, null, shaB), false, 1000L)
        assertEquals(ReconcileAction.PULL_SAF_TO_INTERNAL_RESTORED, row9.action)
        assertEquals("src/App.external-restored.kt", row9.conflictBackupRelativePath)

        // Unicode NFC case-folding collision detection (case-insensitive SAF)
        val collisions = ThreeWayMerkleReconciler.detectCaseCollisions(listOf("src/App.tsx", "src/app.tsx", "src/Main.kt"), safBackingCaseSensitive = false)
        assertEquals(setOf("src/App.tsx", "src/app.tsx"), collisions)
        assertEquals(
            ReconcileAction.CASE_COLLISION_CONFLICT,
            ThreeWayMerkleReconciler.decideRow("src/App.tsx", base, true, true, ChangeDetectionResult(true, false, shaA, null), isCaseCollision = true, 1000L).action,
        )

        // Inbound #! & gradlew 0755 permission inference
        assertEquals(ThreeWayMerkleReconciler.POSIX_MODE_EXEC, ThreeWayMerkleReconciler.resolveInboundPosixMode(null, "run.sh", "#!/bin/sh\necho hi\n".toByteArray()))
        assertEquals(ThreeWayMerkleReconciler.POSIX_MODE_EXEC, ThreeWayMerkleReconciler.resolveInboundPosixMode(null, "gradlew", "echo".toByteArray()))
        assertEquals(ThreeWayMerkleReconciler.POSIX_MODE_FILE, ThreeWayMerkleReconciler.resolveInboundPosixMode(null, "Notes.txt", "hello".toByteArray()))
    }

    @Test
    fun contentChangeTrackerDetectsLazyProvidersAndObserverCoalescesWithWatchCap(): Unit = runBlocking {
        val dir = tempDir.newFolder("m11_tracker")
        val f = File(dir, "code.kt").apply { writeText("hello") }
        val sha = MessageDigest.getInstance("SHA-256").digest("hello".toByteArray())
        val modifiedSha = MessageDigest.getInstance("SHA-256").digest("world".toByteArray())

        val baseline = SyncMerkleJournalEntity(
            projectUuid = "p1",
            relativePath = "code.kt",
            caseFoldedPath = "code.kt",
            entryKind = JournalEntryKind.FILE,
            safDocumentId = "d1",
            baselineSha256 = sha,
            internalMtimeEpochMs = f.lastModified(),
            internalSizeBytes = f.length(),
            safMtimeEpochMs = 5_000L,
            safSizeBytes = 5L,
            policyStatus = JournalPolicyStatus.SYNCED,
        )

        // Within SAF 2,000ms tolerance -> unchanged without reading stream
        val fastUnchanged = SafContentChangeTracker.detectChanges(
            baseline = baseline,
            internalFile = f,
            safNode = SafDocumentNode("d1", "code.kt", "text/plain", 6_500L, 5L, "code.kt", "root"),
            providerMtimeReliable = true,
        )
        assertFalse(fastUnchanged.internalChanged)
        assertFalse(fastUnchanged.safChanged)
        assertFalse(fastUnchanged.detectedLazySafProvider)

        // Lazy provider (lastModified == 0L) triggers Tier-2 checksum + flags lazyProviderDetected
        val lazyChanged = SafContentChangeTracker.detectChanges(
            baseline = baseline,
            internalFile = f,
            safNode = SafDocumentNode("d1", "code.kt", "text/plain", 0L, 5L, "code.kt", "root"),
            providerMtimeReliable = true,
            safInputStreamOpener = { ByteArrayInputStream("world".toByteArray()) },
        )
        assertTrue(lazyChanged.detectedLazySafProvider)
        assertTrue(lazyChanged.safChanged)
        assertTrue(lazyChanged.safSha256!!.contentEquals(modifiedSha))

        // Observer watch cap (max 2 dirs) + 350ms coalescing + degraded stat walk
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            File(dir, "d1").mkdirs()
            File(dir, "d2").mkdirs()
            File(dir, "d3").mkdirs()
            val batches = CopyOnWriteArrayList<Set<String>>()
            val observer = InternalWorkspaceFileObserver(
                scope = scope,
                clock = TestMonotonicClock(),
                maxWatchDirs = 2,
                coalesceWindowMs = 60L,
                onCoalescedChanges = { batches.add(it) },
            )
            observer.startWatching(dir)
            assertTrue("Exceeding maxWatchDirs=2 must flag degradedWalkRequired", observer.degradedWalkRequired)
            observer.notifyPathEvent("d1/a.kt")
            observer.notifyPathEvent("d1/a.kt")
            observer.notifyPathEvent("node_modules/x.js") // Ignored
            delay(150L)
            assertEquals(1, batches.size)
            assertEquals(setOf("d1/a.kt"), batches.single())

            val degradedChanged = observer.performDegradedPostTurnStatWalk(dir, listOf(baseline))
            assertTrue(degradedChanged.isEmpty())
            f.writeText("changed by shell!!")
            val afterShell = observer.performDegradedPostTurnStatWalk(dir, listOf(baseline))
            assertEquals(setOf("code.kt"), afterShell)
            observer.stopWatching()
        } finally {
            scope.cancel()
        }
    }
}
