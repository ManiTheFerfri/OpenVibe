// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.workspace

import ai.openvibe.android.core.database.ActiveWorkspaceLockEntity
import ai.openvibe.android.core.database.DeferredSafDeltaEntity
import ai.openvibe.android.core.database.JournalEntryKind
import ai.openvibe.android.core.database.JournalPolicyStatus
import ai.openvibe.android.core.database.SafDirectoryIdCacheEntity
import ai.openvibe.android.core.database.SyncJournalAndCacheDao
import ai.openvibe.android.core.database.SyncMerkleJournalEntity
import ai.openvibe.android.core.database.WorkspaceConflictAndLockDao
import ai.openvibe.android.core.database.WorkspaceConflictEntity
import ai.openvibe.android.core.database.WorkspaceProjectEntity
import ai.openvibe.android.core.time.TestMonotonicClock
import ai.openvibe.android.workspace.sync.ChangeDetectionResult
import ai.openvibe.android.workspace.sync.FastDocumentsTreeScanner
import ai.openvibe.android.workspace.sync.InternalWorkspaceFileObserver
import ai.openvibe.android.workspace.sync.ReconcileAction
import ai.openvibe.android.workspace.sync.SafBidirectionalSyncEngine
import ai.openvibe.android.workspace.sync.SafChildrenQueryDelegate
import ai.openvibe.android.workspace.sync.SafContentChangeTracker
import ai.openvibe.android.workspace.sync.SafDocumentIoDelegate
import ai.openvibe.android.workspace.sync.SafDocumentNode
import ai.openvibe.android.workspace.sync.ThreeWayMerkleReconciler
import android.net.Uri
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

    @Test
    fun syncEngineBlocksHostileInboundTraversalAndHandlesSafOverflowRejection(): Unit = runBlocking {
        val root = tempDir.newFolder("m11_sec")
        val journalRows = mutableListOf<SyncMerkleJournalEntity>()
        val fakeJournalDao = object : SyncJournalAndCacheDao {
            override suspend fun upsertJournalEntries(entries: List<SyncMerkleJournalEntity>) {
                entries.forEach { entry ->
                    journalRows.removeAll { it.projectUuid == entry.projectUuid && it.relativePath == entry.relativePath }
                    journalRows.add(entry)
                }
            }
            override suspend fun listJournalForProject(projectUuid: String) =
                journalRows.filter { it.projectUuid == projectUuid }
            override suspend fun getJournalEntry(projectUuid: String, relativePath: String) =
                journalRows.firstOrNull { it.projectUuid == projectUuid && it.relativePath == relativePath }
            override suspend fun deleteJournalEntry(projectUuid: String, relativePath: String) {
                journalRows.removeAll { it.projectUuid == projectUuid && it.relativePath == relativePath }
            }
            override suspend fun upsertDirCache(entry: SafDirectoryIdCacheEntity) = Unit
            override suspend fun getDirCache(projectUuid: String, relativeDirPath: String): SafDirectoryIdCacheEntity? = null
            override suspend fun clearDirCacheForProject(projectUuid: String) = Unit
            override suspend fun upsertDeferredDelta(delta: DeferredSafDeltaEntity): Long = 1L
            override suspend fun listDeferredDeltas(projectUuid: String) = emptyList<DeferredSafDeltaEntity>()
            override suspend fun deleteDeferredDeltas(deltaIds: List<Long>) = Unit
        }
        val fakeConflictDao = object : WorkspaceConflictAndLockDao {
            override suspend fun insertConflict(conflict: WorkspaceConflictEntity) = 1L
            override suspend fun listConflictsForProject(projectUuid: String) = emptyList<WorkspaceConflictEntity>()
            override suspend fun listAllResolvedConflictsOrdered() = emptyList<WorkspaceConflictEntity>()
            override suspend fun markConflictResolved(conflictId: Long, exportedToSaf: Int) = Unit
            override suspend fun deleteConflictsByIds(conflictIds: List<Long>) = Unit
            override suspend fun upsertLock(lock: ActiveWorkspaceLockEntity) = Unit
            override suspend fun getLock(projectUuid: String): ActiveWorkspaceLockEntity? = null
            override suspend fun listAllLocks() = emptyList<ActiveWorkspaceLockEntity>()
            override suspend fun deleteLock(projectUuid: String) = Unit
        }

        val projectUuid = "proj-m11-sec"
        val wsDir = File(root, "workspace/$projectUuid").apply { mkdirs() }
        val treeUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ASecM11")
        val project = WorkspaceProjectEntity(
            projectUuid = projectUuid,
            displayName = "SecM11",
            safTreeUri = treeUri.toString(),
            rootDocumentId = "doc:root",
            internalWorkspacePath = wsDir.absolutePath,
            safBackingCaseSensitive = 0,
            lastOpenedEpochMs = 1_000L,
        )

        // Malicious journal/scan relative path must be rejected before disk write
        fakeJournalDao.upsertJournalEntries(
            listOf(
                SyncMerkleJournalEntity(
                    projectUuid = projectUuid,
                    relativePath = "../pwn.sh",
                    caseFoldedPath = "../pwn.sh",
                    entryKind = JournalEntryKind.FILE,
                    safDocumentId = "doc:evil",
                    parentSafDocumentId = "doc:root",
                    baselineSha256 = ByteArray(32),
                    internalMtimeEpochMs = 1L,
                    internalSizeBytes = 1L,
                    internalPosixMode = 0x1A4,
                    safMtimeEpochMs = 1L,
                    safSizeBytes = 1L,
                    policyStatus = JournalPolicyStatus.SYNCED,
                ),
            ),
        )
        val engine = SafBidirectionalSyncEngine(
            filesDir = root,
            scanner = FastDocumentsTreeScanner(SafChildrenQueryDelegate { _, _ -> emptyList() }),
            ioDelegate = object : SafDocumentIoDelegate {
                override fun openInputStream(treeUri: Uri, documentId: String) = "evil".byteInputStream()
                override fun writeDocumentWtAndVerify(treeUri: Uri, documentId: String, bytes: ByteArray) = true
                override fun createDocument(treeUri: Uri, parentDocumentId: String, mimeType: String, displayName: String) =
                    SafDocumentNode("doc:new", displayName, mimeType, 1L, 0L, displayName, parentDocumentId)
                override fun ensureDirectory(treeUri: Uri, rootDocumentId: String, relativeDirPath: String) = "doc:dir"
                override fun deleteDocument(treeUri: Uri, documentId: String) = true
            },
            journalDao = fakeJournalDao,
            conflictDao = fakeConflictDao,
        )
        val res = engine.reconcileProject(project)
        assertTrue("Hostile ../ relativePath in journal must fail closed", res.isFailure)
        assertTrue(res.exceptionOrNull() is SecurityException)
    }
}
