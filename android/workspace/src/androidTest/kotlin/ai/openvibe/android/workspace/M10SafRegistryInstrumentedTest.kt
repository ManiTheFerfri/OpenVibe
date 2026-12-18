// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.workspace

import ai.openvibe.android.core.database.JournalEntryKind
import ai.openvibe.android.core.database.JournalPolicyStatus
import ai.openvibe.android.core.database.OpenVibeCoreDatabase
import ai.openvibe.android.core.database.SyncMerkleJournalEntity
import ai.openvibe.android.core.database.WorkspaceProjectEntity
import ai.openvibe.android.workspace.sync.FastDocumentsTreeScanner
import ai.openvibe.android.workspace.sync.HeavyDependencyPolicyController
import ai.openvibe.android.workspace.sync.HeavyEnableResultStatus
import ai.openvibe.android.workspace.sync.PersistedUriGrantAccess
import ai.openvibe.android.workspace.sync.SafDocumentNode
import ai.openvibe.android.workspace.sync.SafProjectRegistry
import ai.openvibe.android.workspace.sync.SafSyncTelemetryState
import android.net.Uri
import android.provider.DocumentsContract
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.zip.ZipFile

@RunWith(AndroidJUnit4::class)
class M10SafRegistryInstrumentedTest {
    @Test
    fun persistedCacheReanchorBatchingAndExportZipWorkOnRealAndroid(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testRoot = File(context.filesDir, "m10_avd_${UUID.randomUUID()}").apply { mkdirs() }
        val db = OpenVibeCoreDatabase.build(context, File(testRoot, "db/openvibe_core.db"))

        try {
            val treeUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FM10App")
            val projectUuid = "proj-m10-avd"
            val wsDir = File(testRoot, "workspace/$projectUuid").apply { mkdirs() }

            db.workspaceProjectDao().upsert(
                WorkspaceProjectEntity(
                    projectUuid = projectUuid,
                    displayName = "M10App",
                    safTreeUri = treeUri.toString(),
                    rootDocumentId = "primary:Documents/M10App",
                    internalWorkspacePath = wsDir.absolutePath,
                    lastOpenedEpochMs = 1_765_900_000_000L,
                ),
            )

            // 1. Scan & persist saf_directory_id_cache rows into BundledSQLiteDriver Room DB
            val scanner = FastDocumentsTreeScanner(
                queryDelegate = { _, parentDoc ->
                    when (parentDoc) {
                        "primary:Documents/M10App" -> listOf(
                            SafDocumentNode("doc:src", "src", DocumentsContract.Document.MIME_TYPE_DIR, 1000L, 0L, "", parentDoc),
                            SafDocumentNode("doc:nm", "node_modules", DocumentsContract.Document.MIME_TYPE_DIR, 1000L, 0L, "", parentDoc),
                        )
                        "doc:src" -> listOf(
                            SafDocumentNode("doc:main", "Main.kt", "text/plain", 1000L, 20L, "", parentDoc),
                        )
                        else -> emptyList()
                    }
                },
                cacheDao = db.syncJournalAndCacheDao(),
            )
            val scan = scanner.scanTree(projectUuid, treeUri, "primary:Documents/M10App", syncHeavyDependencies = false)
            assertEquals(1, scan.files.size)
            assertEquals(listOf("node_modules"), scan.prunedExcludedDirs)
            assertNotNull(db.syncJournalAndCacheDao().getDirCache(projectUuid, "src"))

            // 2. Re-anchor 600 INTERNAL_ONLY_HEAVY rows in 500-entry SQLite batches -> ORPHAN_NEEDS_PUSH
            val initialHeavy = (0 until 600).map { idx ->
                SyncMerkleJournalEntity(
                    projectUuid = projectUuid,
                    relativePath = "node_modules/pkg_$idx.js",
                    caseFoldedPath = "node_modules/pkg_$idx.js",
                    entryKind = JournalEntryKind.FILE,
                    baselineSha256 = ByteArray(32) { idx.toByte() },
                    internalMtimeEpochMs = 1000L,
                    internalSizeBytes = 64L,
                    policyStatus = JournalPolicyStatus.INTERNAL_ONLY_HEAVY,
                )
            }
            db.syncJournalAndCacheDao().upsertJournalEntries(initialHeavy)

            val policy = HeavyDependencyPolicyController(db.workspaceProjectDao(), db.syncJournalAndCacheDao())
            val enableRes = policy.setHeavyDependencySyncEnabled(projectUuid, enabled = true, confirmedLargeSubtree = true).getOrThrow()
            assertEquals(HeavyEnableResultStatus.COMPLETED, enableRes.status)
            assertEquals(600, enableRes.reanchoredCount)
            val rowsAfter = db.syncJournalAndCacheDao().listJournalForProject(projectUuid)
            assertTrue(rowsAfter.all { it.policyStatus == JournalPolicyStatus.ORPHAN_NEEDS_PUSH })

            // 3. Export-ZIP rescue skips escaping symlink + node_modules while preserving .env and src/Main.kt
            File(wsDir, "src/Main.kt").apply { parentFile?.mkdirs(); writeText("fun ok() = true\n") }
            File(wsDir, ".env").writeText("KEEP_ME=1\n")
            File(wsDir, "node_modules/x.js").apply { parentFile?.mkdirs(); writeText("skip\n") }
            val secretOutside = File(testRoot, "outside_secret.bin").apply { writeText("NOPE") }
            Os.symlink(secretOutside.absolutePath, File(wsDir, "leak_sym").absolutePath)

            val grants = object : PersistedUriGrantAccess {
                override fun listPersistedTreeUris(): List<Uri> = listOf(treeUri)
                override fun takePersistableReadWrite(uri: Uri) {}
                override fun releasePersistableReadWrite(uri: Uri) {}
                override fun supportsDirectoryCreate(treeUri: Uri): Boolean = true
            }
            val registry = SafProjectRegistry(testRoot, grants, db.workspaceProjectDao(), context.contentResolver)
            registry.markSafDisconnectedInternalSafe()
            assertEquals(SafSyncTelemetryState.SAF_DISCONNECTED_INTERNAL_SAFE, registry.syncTelemetry.value)

            val zipFile = File(testRoot, "exports/avd_rescue.zip")
            registry.exportInternalWorkspaceAsZip(projectUuid, targetZipFile = zipFile).getOrThrow()
            ZipFile(zipFile).use { zf ->
                val entries = zf.entries().asSequence().map { it.name }.toSet()
                assertTrue("src/Main.kt" in entries)
                assertTrue(".env" in entries)
                assertFalse("leak_sym" in entries)
                assertFalse(entries.any { it.startsWith("node_modules") })
            }
        } finally {
            db.close()
            testRoot.deleteRecursively()
        }
    }
}
