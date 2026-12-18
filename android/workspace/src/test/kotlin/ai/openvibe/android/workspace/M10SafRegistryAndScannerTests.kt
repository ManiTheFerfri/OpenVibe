// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.workspace

import ai.openvibe.android.core.database.JournalEntryKind
import ai.openvibe.android.core.database.JournalPolicyStatus
import ai.openvibe.android.core.database.SyncMerkleJournalEntity
import ai.openvibe.android.core.time.SystemMonotonicClock
import ai.openvibe.android.core.time.TestMonotonicClock
import ai.openvibe.android.workspace.lock.PauseAndEditReconciler
import ai.openvibe.android.workspace.lock.PersistedLockStore
import ai.openvibe.android.workspace.lock.WorkspaceLockCoordinator
import ai.openvibe.android.workspace.sync.FastDocumentsTreeScanner
import ai.openvibe.android.workspace.sync.HeavyDependencyPolicyController
import ai.openvibe.android.workspace.sync.HeavyDisableOption
import ai.openvibe.android.workspace.sync.HeavyEnableResultStatus
import ai.openvibe.android.workspace.sync.PersistedUriGrantAccess
import ai.openvibe.android.workspace.sync.SafChildrenQueryDelegate
import ai.openvibe.android.workspace.sync.SafDocumentNode
import ai.openvibe.android.workspace.sync.SafProjectRegistry
import ai.openvibe.android.workspace.sync.SafSyncTelemetryState
import ai.openvibe.android.workspace.sync.SafTreeDisconnectedException
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import java.util.zip.ZipFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class M10SafRegistryAndScannerTests {
    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun safRegistryRejectsVolumeRootsTracks512GrantsAndExportsZipOnDisconnect(): Unit = runBlocking {
        val filesDir = tempDir.newFolder("m10_reg")

        // 1. Volume-root URI rejections
        for (bad in listOf(
            Uri.parse("content://com.android.externalstorage.documents/tree/primary%3A"),
            Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AAndroid%2Fdata"),
            Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADownload"),
        )) {
            try {
                SafProjectRegistry.extractAndValidateTreeDocumentId(bad)
                fail("Expected IllegalArgumentException for volume root URI: $bad")
            } catch (_: IllegalArgumentException) {
            }
        }
        assertEquals(
            "primary:Projects/MyApp",
            SafProjectRegistry.extractAndValidateTreeDocumentId(
                Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AProjects%2FMyApp"),
            ),
        )

        // 2. 450 warn threshold & 512 grant reconciliation
        val grantedUris = (1..455).map { idx ->
            Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AP$idx")
        }.toMutableList()
        val fakeGrantAccess = object : PersistedUriGrantAccess {
            override fun listPersistedTreeUris(): List<Uri> = grantedUris.toList()
            override fun takePersistableReadWrite(uri: Uri) {
                if (uri !in grantedUris) grantedUris.add(uri)
            }

            override fun releasePersistableReadWrite(uri: Uri) {
                grantedUris.remove(uri)
            }

            override fun supportsDirectoryCreate(treeUri: Uri): Boolean = true
        }

        val registry = SafProjectRegistry(filesDir, fakeGrantAccess, clock = TestMonotonicClock())
        val report = registry.reconcilePersistedGrants()
        assertEquals(455, report.activePersistedGrants)
        assertTrue(report.approachingCapWarning)
        assertFalse(report.maxCapExceeded)
        assertTrue(registry.approachingGrantCapWarning.value)

        val validTree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADev%2FApp")
        val imported = registry.importOrAttachProject(validTree, explicitDisplayName = "DevApp").getOrThrow()
        assertEquals("DevApp", imported.displayName)

        // 3. Simulated SAF disconnect + internal Export-ZIP rescue (excluding node_modules & .openvibe-tmp-*)
        registry.markSafDisconnectedInternalSafe(FileNotFoundException("Ejected SD"))
        assertEquals(SafSyncTelemetryState.SAF_DISCONNECTED_INTERNAL_SAFE, registry.syncTelemetry.value)

        val wsDir = File(imported.internalWorkspacePath)
        File(wsDir, "src/App.kt").apply { parentFile?.mkdirs(); writeText("fun main() {}\n") }
        File(wsDir, ".env").writeText("API_ENV=keep\n")
        File(wsDir, "node_modules/pkg/index.js").apply { parentFile?.mkdirs(); writeText("heavy\n") }
        File(wsDir, ".openvibe-tmp-123").writeText("scratch")

        val zipOut = File(filesDir, "exports/rescue.zip")
        val rawBytes = registry.exportInternalWorkspaceAsZip(imported.projectUuid, targetZipFile = zipOut).getOrThrow()
        assertTrue(rawBytes > 0L)
        ZipFile(zipOut).use { zf ->
            val names = zf.entries().asSequence().map { it.name }.toSet()
            assertTrue("src/App.kt" in names)
            assertTrue(".env" in names)
            assertFalse(names.any { it.startsWith("node_modules") })
            assertFalse(names.any { it.contains(".openvibe-tmp-") })
        }
    }

    @Test
    fun fastScannerPrunes40kExcludedFilesUnder1200MsAndHeavyPolicyTransitions(): Unit = runBlocking {
        val filesDir = tempDir.newFolder("m10_bench")

        // Build synthetic DocumentsContract hierarchy: 1,500 source files across 15 dirs + 40,000 excluded inside node_modules
        val treeChildren = HashMap<String, List<SafDocumentNode>>()
        val rootChildren = mutableListOf<SafDocumentNode>()
        rootChildren.add(
            SafDocumentNode("doc:node_modules", "node_modules", DocumentsContract.Document.MIME_TYPE_DIR, 1000L, 0L, "", "doc:root"),
        )
        for (d in 0 until 15) {
            val dirId = "doc:src_$d"
            rootChildren.add(SafDocumentNode(dirId, "src_$d", DocumentsContract.Document.MIME_TYPE_DIR, 1000L, 0L, "", "doc:root"))
            val srcFiles = (0 until 100).map { f ->
                SafDocumentNode("doc:src_${d}_$f", "File$f.kt", "text/plain", 1000L + f, 128L, "", dirId)
            }
            treeChildren[dirId] = srcFiles
        }
        treeChildren["doc:root"] = rootChildren

        // Populate 40,000 heavy entries inside node_modules (MUST never be queried when syncHeavy=false!)
        treeChildren["doc:node_modules"] = (0 until 40_000).map { i ->
            SafDocumentNode("doc:nm_$i", "dep_$i.js", "application/javascript", 1000L, 64L, "", "doc:node_modules")
        }

        val treeUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ABench")
        val delegate = SafChildrenQueryDelegate { _, parentDocId ->
            if (parentDocId == "doc:node_modules") {
                fail("0-ms BFS prune failed: node_modules must NEVER be queried when syncHeavyDependencies=false!")
            }
            treeChildren[parentDocId].orEmpty()
        }
        val scanner = FastDocumentsTreeScanner(delegate, clock = SystemMonotonicClock())
        val scanResult = scanner.scanTree(
            projectUuid = "proj-bench",
            treeUri = treeUri,
            rootDocumentId = "doc:root",
            syncHeavyDependencies = false,
        )

        assertEquals(1_500, scanResult.files.size)
        assertEquals(listOf("node_modules"), scanResult.prunedExcludedDirs)
        assertTrue("1,500 source + 40k pruned scan took ${scanResult.durationMs}ms (> 1,200ms target)", scanResult.durationMs <= 1_200L)

        // Verify disconnected SAF provider raises SafTreeDisconnectedException
        val brokenScanner = FastDocumentsTreeScanner({ _, _ -> throw FileNotFoundException("Volume unmounted") })
        try {
            brokenScanner.scanTree("proj-bench", treeUri, "doc:root", false)
            fail("Expected SafTreeDisconnectedException")
        } catch (_: SafTreeDisconnectedException) {
        }

        // Verify HeavyDependencyPolicyController (> 2,500 file confirmation + lock gate + .env protection)
        assertFalse(HeavyDependencyPolicyController.isHeavyDirectoryOrChild(".env"))
        assertTrue(HeavyDependencyPolicyController.isHeavyDirectoryOrChild(".venv/lib/python3.13/site.py"))
        assertTrue(HeavyDependencyPolicyController.isHeavyDirectoryOrChild(".yarn/cache/pkg.tgz"))

        val wsDir = File(filesDir, "workspace/proj-heavy").apply { mkdirs() }
        val nmHeavy = File(wsDir, "node_modules").apply { mkdirs() }
        for (i in 0 until 2_510) {
            File(nmHeavy, "m_$i.js").writeText("x")
        }
        val coord = WorkspaceLockCoordinator(PersistedLockStore(filesDir), PauseAndEditReconciler(filesDir))
        val policy = HeavyDependencyPolicyController(lockCoordinator = coord)

        val confirmReq = policy.setHeavyDependencySyncEnabled("proj-heavy", enabled = true, internalWorkspaceDir = wsDir).getOrThrow()
        assertEquals(HeavyEnableResultStatus.CONFIRMATION_REQUIRED, confirmReq.status)
        assertEquals(2_510, confirmReq.estimatedFileCount)

        // Destructive Option B requires explicit checkbox
        assertTrue(
            policy.setHeavyDependencySyncEnabled(
                "proj-heavy",
                enabled = false,
                disableOption = HeavyDisableOption.STOP_SYNC_AND_DELETE_SAF_COPIES,
                destructiveConfirmChecked = false,
            ).isFailure,
        )

        // Blocked while agent holds exclusive workspace lock
        coord.acquireForAgentTurn("proj-heavy", "s1", "t1").getOrThrow()
        val blockedRes = policy.setHeavyDependencySyncEnabled("proj-heavy", enabled = true, confirmedLargeSubtree = true).getOrThrow()
        assertEquals(HeavyEnableResultStatus.BLOCKED_WORKSPACE_LOCKED, blockedRes.status)
    }

    @Test
    fun hostileSafDisplayNameTraversalRejectedGitObjectsPrunedAndActiveProjectRemovalBlocked(): Unit = runBlocking {
        val filesDir = tempDir.newFolder("m10_sec")
        val treeUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ASecApp")

        val traversalScanner = FastDocumentsTreeScanner(
            SafChildrenQueryDelegate { _, parentDocId ->
                if (parentDocId == "doc:root") {
                    listOf(
                        SafDocumentNode(
                            documentId = "doc:evil",
                            displayName = "../outside.sh",
                            mimeType = "text/plain",
                            lastModifiedEpochMs = 1_000L,
                            sizeBytes = 12L,
                            relativePath = "../outside.sh",
                            parentDocumentId = parentDocId,
                        ),
                    )
                } else {
                    emptyList()
                }
            },
        )
        try {
            traversalScanner.scanTree("proj-sec", treeUri, "doc:root", syncHeavyDependencies = false)
            fail("Expected SecurityException for hostile SAF displayName traversal")
        } catch (_: SecurityException) {
        }

        val gitScanner = FastDocumentsTreeScanner(
            SafChildrenQueryDelegate { _, parentDocId ->
                when (parentDocId) {
                    "doc:root" -> listOf(
                        SafDocumentNode("doc:git", ".git", DocumentsContract.Document.MIME_TYPE_DIR, 1_000L, 0L, ".git", parentDocId),
                        SafDocumentNode("doc:env", ".env", "text/plain", 1_000L, 4L, ".env", parentDocId),
                    )
                    "doc:git" -> listOf(
                        SafDocumentNode("doc:gitobj", "objects", DocumentsContract.Document.MIME_TYPE_DIR, 1_000L, 0L, ".git/objects", parentDocId),
                        SafDocumentNode("doc:githead", "HEAD", "text/plain", 1_000L, 20L, ".git/HEAD", parentDocId),
                    )
                    else -> emptyList()
                }
            },
        )
        val gitScan = gitScanner.scanTree("proj-sec", treeUri, "doc:root", syncHeavyDependencies = false)
        assertTrue(".git/objects must be pruned by default", ".git/objects" in gitScan.prunedExcludedDirs)
        assertTrue(".env must be preserved", gitScan.files.any { it.relativePath == ".env" })

        val coord = WorkspaceLockCoordinator(PersistedLockStore(filesDir), PauseAndEditReconciler(filesDir))
        val registry = SafProjectRegistry(
            filesDir = filesDir,
            grantAccess = object : PersistedUriGrantAccess {
                override fun listPersistedTreeUris(): List<Uri> = emptyList()
                override fun takePersistableReadWrite(uri: Uri) = Unit
                override fun releasePersistableReadWrite(uri: Uri) = Unit
                override fun supportsDirectoryCreate(treeUri: Uri): Boolean = true
            },
            lockCoordinator = coord,
        )
        coord.acquireForAgentTurn("proj-sec", "s1", "t1").getOrThrow()
        try {
            registry.removeProject("proj-sec")
            fail("Expected IllegalStateException when removing a workspace locked by an active turn")
        } catch (_: IllegalStateException) {
        }
    }
}
