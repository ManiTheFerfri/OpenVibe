// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.workspace

import ai.openvibe.android.core.database.OpenVibeCoreDatabase
import ai.openvibe.android.core.database.SafDeltaEventKind
import ai.openvibe.android.core.database.WorkspaceProjectEntity
import ai.openvibe.android.core.thermal.ThermalMitigationDirectives
import ai.openvibe.android.core.thermal.ThermalMitigationRegistry
import ai.openvibe.android.workspace.lock.PauseAndEditReconciler
import ai.openvibe.android.workspace.lock.PersistedLockStore
import ai.openvibe.android.workspace.lock.WorkspaceLockCoordinator
import ai.openvibe.android.workspace.sync.DeferredSafDeltaQueue
import ai.openvibe.android.workspace.sync.FastDocumentsTreeScanner
import ai.openvibe.android.workspace.sync.InternalWorkspaceFileObserver
import ai.openvibe.android.workspace.sync.SafBidirectionalSyncEngine
import ai.openvibe.android.workspace.sync.SafDocumentIoDelegate
import ai.openvibe.android.workspace.sync.SafDocumentNode
import ai.openvibe.android.workspace.sync.SymlinkEscapeException
import android.net.Uri
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
class M11MerkleSyncInstrumentedTest {
    @Test
    fun bidirectionalVerifyAfterWriteConflictStagingAndFileObserverAndSymlinkEscapeWorkOnAndroid(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testRoot = File(context.filesDir, "m11_avd_${UUID.randomUUID()}").apply { mkdirs() }
        val db = OpenVibeCoreDatabase.build(context, File(testRoot, "db/openvibe_core.db"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        try {
            val projectUuid = "proj-m11-avd"
            val wsDir = File(testRoot, "workspace/$projectUuid").apply { mkdirs() }
            val safMirrorDir = File(testRoot, "mock_saf_root").apply { mkdirs() }
            val treeUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FM11")

            val project = WorkspaceProjectEntity(
                projectUuid = projectUuid,
                displayName = "M11Proj",
                safTreeUri = treeUri.toString(),
                rootDocumentId = "doc:root",
                internalWorkspacePath = wsDir.absolutePath,
                lastOpenedEpochMs = 1_765_900_000_000L,
            )
            db.workspaceProjectDao().upsert(project)

            // Real FileObserver(File, Int) watches live internal writes on Android storage
            val observedEvents = CopyOnWriteArrayList<Set<String>>()
            val observer = InternalWorkspaceFileObserver(
                scope = scope,
                coalesceWindowMs = 80L,
                onCoalescedChanges = { observedEvents.add(it) },
            )
            observer.startWatching(wsDir)
            assertTrue(observer.activeWatchDescriptorCount >= 1)

            val appFile = File(wsDir, "App.kt").apply { writeText("A".repeat(1024)) }
            delay(250L)
            assertTrue("Real FileObserver(File, Int) must detect Android file creation", observedEvents.flatten().any { it.contains("App.kt") })
            observer.stopWatching()

            // DeferredSafDeltaQueue monotonic event_seq in real BundledSQLiteDriver Room DB
            val deferredQueue = DeferredSafDeltaQueue(db.syncJournalAndCacheDao())
            deferredQueue.enqueueDelta(projectUuid, "App.kt", "content://saf/1", SafDeltaEventKind.CONTENT_WRITE, ByteArray(32))
            deferredQueue.enqueueDelta(projectUuid, "Main.kt", "content://saf/2", SafDeltaEventKind.CREATE, ByteArray(32))
            val queued = deferredQueue.peekAll(projectUuid)
            assertEquals(2, queued.size)
            assertTrue(queued[1].eventSeq > queued[0].eventSeq)

            // Backing SAF store backed by real files in safMirrorDir (simulates "wt" truncate + verify)
            val ioDelegate = object : SafDocumentIoDelegate {
                override fun openInputStream(treeUri: Uri, documentId: String): InputStream =
                    ByteArrayInputStream(File(safMirrorDir, documentId).readBytes())

                override fun writeDocumentWtAndVerify(treeUri: Uri, documentId: String, bytes: ByteArray): Boolean {
                    val f = File(safMirrorDir, documentId).apply { parentFile?.mkdirs(); writeBytes(bytes) }
                    return f.length() == bytes.size.toLong()
                }

                override fun createDocument(treeUri: Uri, parentDocumentId: String, mimeType: String, displayName: String): SafDocumentNode {
                    File(safMirrorDir, displayName).apply { parentFile?.mkdirs(); writeBytes(ByteArray(0)) }
                    return SafDocumentNode(displayName, displayName, mimeType, System.currentTimeMillis(), 0L, displayName, parentDocumentId)
                }

                override fun ensureDirectory(treeUri: Uri, rootDocumentId: String, relativeDirPath: String): String = rootDocumentId

                override fun deleteDocument(treeUri: Uri, documentId: String): Boolean =
                    File(safMirrorDir, documentId).delete()
            }

            val scanner = FastDocumentsTreeScanner(
                queryDelegate = { _, parentDoc ->
                    if (parentDoc == "doc:root") {
                        safMirrorDir.listFiles()?.map { f ->
                            SafDocumentNode(f.name, f.name, "text/plain", f.lastModified(), f.length(), f.name, parentDoc)
                        }.orEmpty()
                    } else {
                        emptyList()
                    }
                },
                cacheDao = db.syncJournalAndCacheDao(),
            )

            val lockCoord = WorkspaceLockCoordinator(PersistedLockStore(testRoot, db.workspaceConflictAndLockDao()), PauseAndEditReconciler(testRoot))
            val engine = SafBidirectionalSyncEngine(
                filesDir = testRoot,
                scanner = scanner,
                ioDelegate = ioDelegate,
                journalDao = db.syncJournalAndCacheDao(),
                conflictDao = db.workspaceConflictAndLockDao(),
                lockCoordinator = lockCoord,
                deferredQueue = deferredQueue,
                writeRetryDelaysMs = listOf(10L),
            )

            // 1. Push internal App.kt (1024 B) -> shrink to 12 B ("wt" truncation) -> verify clean push
            val res1 = engine.reconcileProject(project).getOrThrow()
            assertEquals(1, res1.pushedCount)
            assertEquals(1024L, File(safMirrorDir, "App.kt").length())

            appFile.writeText("fun ok()=1\n")
            val res2 = engine.reconcileProject(project).getOrThrow()
            assertEquals(1, res2.pushedCount)
            assertEquals(11L, File(safMirrorDir, "App.kt").length())
            assertEquals(0, deferredQueue.peekAll(projectUuid).size)

            // M14 Critical thermal mitigation pauses background inbound SAF sync
            try {
                ThermalMitigationRegistry.update(ThermalMitigationDirectives.CRITICAL)
                val pausedRes = engine.reconcileProject(project, isBackgroundInbound = true).getOrThrow()
                assertTrue(pausedRes.pausedByThermalMitigation)
            } finally {
                ThermalMitigationRegistry.reset()
            }

            // 2. Divergent conflict: both internal & SAF modify App.kt differently -> internal .external-conflict-* created + Room row inserted
            appFile.writeText("agent change\n")
            File(safMirrorDir, "App.kt").writeText("external saf change\n")
            val res3 = engine.reconcileProject(project).getOrThrow()
            assertEquals(1, res3.conflictCount)
            assertEquals("agent change\n", appFile.readText())
            val conflicts = db.workspaceConflictAndLockDao().listConflictsForProject(projectUuid)
            assertEquals(1, conflicts.size)
            assertTrue(File(wsDir, conflicts.single().conflictBackupRelativePath).readText() == "external saf change\n")

            // 3. TC-33 Symlink Escape Rejection via Os.symlink -> zero bytes leaked!
            val secretOutside = File(testRoot, "security/openvibe_secrets.bin").apply { parentFile?.mkdirs(); writeText("SECRET_KEY") }
            Os.symlink(secretOutside.absolutePath, File(wsDir, "leak").absolutePath)
            val escapeRes = engine.reconcileProject(project)
            assertTrue("Escaping symlink must abort reconcile", escapeRes.isFailure)
            assertTrue(escapeRes.exceptionOrNull() is SymlinkEscapeException)
        } finally {
            scope.cancel()
            db.close()
            testRoot.deleteRecursively()
        }
    }
}
