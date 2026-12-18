// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core

import ai.openvibe.android.core.database.ActiveWorkspaceLockEntity
import ai.openvibe.android.core.database.AgentTurnLedgerEntity
import ai.openvibe.android.core.database.AutonomousUpdateStateEntity
import ai.openvibe.android.core.database.CrashExitSource
import ai.openvibe.android.core.database.CrashForensicsEntity
import ai.openvibe.android.core.database.CrashRecoveryOutcome
import ai.openvibe.android.core.database.DeferredSafDeltaEntity
import ai.openvibe.android.core.database.JournalEntryKind
import ai.openvibe.android.core.database.JournalPolicyStatus
import ai.openvibe.android.core.database.OpenVibeCoreDatabase
import ai.openvibe.android.core.database.PersistedLockOwner
import ai.openvibe.android.core.database.PersistedLockState
import ai.openvibe.android.core.database.RootfsMigrationMode
import ai.openvibe.android.core.database.SafDeltaEventKind
import ai.openvibe.android.core.database.SafDirectoryIdCacheEntity
import ai.openvibe.android.core.database.StorageRetentionPruner
import ai.openvibe.android.core.database.SyncMerkleJournalEntity
import ai.openvibe.android.core.database.TurnLifecycleStatus
import ai.openvibe.android.core.database.UpdaterLifecycleState
import ai.openvibe.android.core.database.WorkspaceConflictEntity
import ai.openvibe.android.core.database.WorkspaceProjectEntity
import ai.openvibe.android.core.time.TestMonotonicClock
import androidx.room.useWriterConnection
import androidx.sqlite.SQLiteException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class M03DatabaseTests {
    @get:Rule val tempDir = TemporaryFolder()

    private fun openTestDb(): Pair<OpenVibeCoreDatabase, File> {
        val root = tempDir.newFolder("db-root")
        val dbFile = File(root, "database/openvibe_core.db")
        val db = OpenVibeCoreDatabase.build(RuntimeEnvironment.getApplication(), dbFile)
        return db to root
    }

    private suspend fun assertSqlRejected(db: OpenVibeCoreDatabase, sql: String) {
        try {
            db.useWriterConnection { conn ->
                conn.usePrepared(sql) { it.step() }
            }
            fail("Expected SQLiteException for SQL: $sql")
        } catch (_: SQLiteException) {
            // Expected CHECK / FK constraint rejection
        }
    }

    @Test
    fun bundledSqliteSupportsVersionAndFts5AndAllCheckConstraints() = runBlocking {
        val (db, _) = openTestDb()
        try {
            val version = db.sqliteVersion()
            val parts = version.split('.').mapNotNull { it.toIntOrNull() }
            assertTrue("Expected SQLite >= 3.46, got $version", parts.size >= 2 && (parts[0] > 3 || (parts[0] == 3 && parts[1] >= 46)))

            // Verify FTS5 compiled into BundledSQLiteDriver
            db.useWriterConnection { conn ->
                conn.usePrepared("CREATE VIRTUAL TABLE fts_probe USING fts5(body)") { it.step() }
                conn.usePrepared("INSERT INTO fts_probe(body) VALUES ('openvibe bundled sqlite fts5')") { it.step() }
                conn.usePrepared("DROP TABLE fts_probe") { it.step() }
            }

            // Insert valid parent project
            val project = WorkspaceProjectEntity(
                projectUuid = "proj-1",
                displayName = "Demo",
                safTreeUri = "content://com.android.externalstorage.documents/tree/primary%3ADemo",
                rootDocumentId = "primary:Demo",
                internalWorkspacePath = "/workspace/proj-1",
                lastOpenedEpochMs = 1_000L,
            )
            db.workspaceProjectDao().upsert(project)

            // Valid rows across all tables
            db.syncJournalAndCacheDao().upsertJournalEntries(
                listOf(
                    SyncMerkleJournalEntity(
                        projectUuid = "proj-1",
                        relativePath = "src/Main.kt",
                        caseFoldedPath = "src/main.kt",
                        entryKind = JournalEntryKind.FILE,
                        baselineSha256 = ByteArray(32) { 1 },
                        internalMtimeEpochMs = 100L,
                        internalSizeBytes = 64L,
                        policyStatus = JournalPolicyStatus.SYNCED,
                    ),
                ),
            )
            db.syncJournalAndCacheDao().upsertDirCache(
                SafDirectoryIdCacheEntity("proj-1", "src", "primary:Demo/src", 200L, "boot-1"),
            )
            db.syncJournalAndCacheDao().upsertDeferredDelta(
                DeferredSafDeltaEntity(
                    projectUuid = "proj-1",
                    relativePath = "src/Main.kt",
                    observedUriString = "content://doc/1",
                    eventKind = SafDeltaEventKind.CONTENT_WRITE,
                    eventSeq = 1L,
                    detectedEpochMs = 300L,
                ),
            )
            db.workspaceConflictAndLockDao().upsertLock(
                ActiveWorkspaceLockEntity(
                    projectUuid = "proj-1",
                    turnUuid = "turn-1",
                    lockState = PersistedLockState.LOCKED_AGENT_EXCLUSIVE,
                    lockOwner = PersistedLockOwner.AGENT_RUNTIME,
                    acquiredAtEpochMs = 400L,
                    bootId = "boot-1",
                ),
            )
            db.autonomousUpdateStateDao().upsert(
                AutonomousUpdateStateEntity(
                    rootfsMigrationMode = RootfsMigrationMode.FULL_ROOTFS_PRESERVE_USER_DATA,
                    updateStatus = UpdaterLifecycleState.IDLE_UP_TO_DATE,
                ),
            )

            // Invalid CHECK constraints across tables must reject
            assertSqlRejected(
                db,
                "INSERT INTO workspace_projects(project_uuid,display_name,saf_tree_uri,root_document_id,internal_workspace_path,sync_heavy_dependencies,last_opened_epoch_ms) " +
                    "VALUES ('p2','x','uri2','r2','/w',2,10)",
            )
            assertSqlRejected(
                db,
                "INSERT INTO sync_merkle_journal(project_uuid,relative_path,case_folded_path,entry_kind,baseline_sha256,internal_mtime_epoch_ms,internal_size_bytes,policy_status) " +
                    "VALUES ('proj-1','bad','bad','PIPE',X'00',1,1,'SYNCED')",
            )
            assertSqlRejected(
                db,
                "INSERT INTO sync_merkle_journal(project_uuid,relative_path,case_folded_path,entry_kind,baseline_sha256,internal_mtime_epoch_ms,internal_size_bytes,policy_status) " +
                    "VALUES ('proj-1','bad2','bad2','FILE',X'00',1,1,'INVALID_STATUS')",
            )
            assertSqlRejected(
                db,
                "INSERT INTO deferred_saf_deltas(project_uuid,relative_path,observed_uri_string,event_kind,event_seq,detected_epoch_ms) " +
                    "VALUES ('proj-1','a','u','CHMOD',2,10)",
            )
            assertSqlRejected(
                db,
                "INSERT INTO workspace_conflicts(project_uuid,relative_path,conflict_backup_relative_path,exported_to_saf,agent_sha256,external_saf_sha256,detected_at_epoch_ms,resolved) " +
                    "VALUES ('proj-1','a','b',0,X'01',X'02',10,2)",
            )
            assertSqlRejected(
                db,
                "INSERT INTO active_workspace_locks(project_uuid,turn_uuid,lock_state,lock_owner,acquired_at_epoch_ms,boot_id) " +
                    "VALUES ('proj-1','t','UNLOCKED_USER_EDITABLE','AGENT_RUNTIME',10,'b')",
            )
            assertSqlRejected(
                db,
                "INSERT INTO active_workspace_locks(project_uuid,turn_uuid,lock_state,lock_owner,acquired_at_epoch_ms,boot_id) " +
                    "VALUES ('proj-1','t','LOCKED_AGENT_EXCLUSIVE','USER',10,'b')",
            )
            assertSqlRejected(
                db,
                "INSERT INTO agent_turn_ledger(turn_uuid,project_uuid,opencode_session_id,cause_signature_sha256,turn_lifecycle_status,wal_file_path,started_at_epoch_ms) " +
                    "VALUES ('tbad','proj-1','s','c','ZOMBIE','/wal',10)",
            )
            assertSqlRejected(
                db,
                "INSERT INTO crash_forensics_log(occurred_at_epoch_ms,exit_source,exit_code,process_pss_kb,process_rss_kb,last_trim_memory_level,recovery_outcome) " +
                    "VALUES (10,'OOM_KILLER',9,100,200,10,'AUTO_RESUMED')",
            )
            assertSqlRejected(
                db,
                "INSERT INTO autonomous_update_state(singleton_id,rootfs_migration_mode,update_status) " +
                    "VALUES (2,'NONE_APK_ONLY','IDLE_UP_TO_DATE')",
            )
            assertSqlRejected(
                db,
                "INSERT OR REPLACE INTO autonomous_update_state(singleton_id,rootfs_migration_mode,update_status) " +
                    "VALUES (1,'PARTIAL_OVERWRITE','IDLE_UP_TO_DATE')",
            )
            assertSqlRejected(
                db,
                "INSERT OR REPLACE INTO autonomous_update_state(singleton_id,rootfs_migration_mode,update_status) " +
                    "VALUES (1,'NONE_APK_ONLY','BOGUS_STATE')",
            )

            // Cascade delete removes child rows
            db.workspaceProjectDao().deleteByUuid("proj-1")
            assertTrue(db.syncJournalAndCacheDao().listJournalForProject("proj-1").isEmpty())
            assertNull(db.workspaceConflictAndLockDao().getLock("proj-1"))

            // WAL checkpoint truncates cleanly
            val cp = db.walCheckpointTruncate()
            assertEquals(0, cp.busy)
        } finally {
            db.close()
        }
    }

    @Test
    fun storageRetentionPrunerDeletesDiskFilesBeforeTurn201RowAndPreservesActiveTurn() = runBlocking {
        val (db, root) = openTestDb()
        try {
            val nowMs = 1_800_000_000_000L
            val clock = TestMonotonicClock(epochMs = nowMs)
            db.workspaceProjectDao().upsert(
                WorkspaceProjectEntity(
                    projectUuid = "proj-r",
                    displayName = "Retention",
                    safTreeUri = "content://tree/retention",
                    rootDocumentId = "primary:Retention",
                    internalWorkspacePath = File(root, "workspace/proj-r").absolutePath,
                    lastOpenedEpochMs = nowMs,
                ),
            )

            val turnDao = db.agentTurnLedgerDao()
            for (i in 1..201) {
                val walFile = File(root, "snapshots/proj-r/wal_$i.bin").apply {
                    parentFile?.mkdirs()
                    writeText("wal-$i")
                }
                val snapFile = File(root, "snapshots/proj-r/snap_$i.bin").apply {
                    writeText("snap-$i")
                }
                val undoDir = File(root, "snapshots/proj-r/undo_staging/turn-$i").apply {
                    mkdirs()
                    File(this, "backup.txt").writeText("undo-$i")
                }
                assertTrue(undoDir.exists())
                turnDao.upsert(
                    AgentTurnLedgerEntity(
                        turnUuid = "turn-$i",
                        projectUuid = "proj-r",
                        opencodeSessionId = "ses-1",
                        userPromptPreview = "Task $i",
                        causeSignatureSha256 = "cause",
                        turnLifecycleStatus = if (i % 2 == 0) TurnLifecycleStatus.COMPLETED else TurnLifecycleStatus.HALTED_BY_USER,
                        walFilePath = walFile.absolutePath,
                        frozenSnapshotPath = snapFile.absolutePath,
                        startedAtEpochMs = nowMs - (300 - i) * 1_000L,
                        completedAtEpochMs = nowMs - (300 - i) * 1_000L,
                    ),
                )
            }
            // Active turn must never be pruned
            val activeWal = File(root, "snapshots/proj-r/wal_active.bin").apply { writeText("active") }
            turnDao.upsert(
                AgentTurnLedgerEntity(
                    turnUuid = "turn-active",
                    projectUuid = "proj-r",
                    opencodeSessionId = "ses-1",
                    userPromptPreview = "Running",
                    causeSignatureSha256 = "cause",
                    turnLifecycleStatus = TurnLifecycleStatus.ACTIVE,
                    walFilePath = activeWal.absolutePath,
                    startedAtEpochMs = nowMs - 1_000_000_000L,
                ),
            )

            // 21 resolved conflicts + 1 unresolved conflict
            val conflictDao = db.workspaceConflictAndLockDao()
            for (c in 1..21) {
                val backupRel = "src/file.external-conflict-$c.kt"
                File(root, "workspace/proj-r/$backupRel").apply {
                    parentFile?.mkdirs()
                    writeText("conflict-$c")
                }
                conflictDao.insertConflict(
                    WorkspaceConflictEntity(
                        projectUuid = "proj-r",
                        relativePath = "src/file.kt",
                        conflictBackupRelativePath = backupRel,
                        agentSha256 = ByteArray(32) { 1 },
                        externalSafSha256 = ByteArray(32) { 2 },
                        detectedAtEpochMs = nowMs - (100 - c) * 1_000L,
                        resolved = 1,
                    ),
                )
            }
            val unresolvedRel = "src/file.external-conflict-open.kt"
            val unresolvedFile = File(root, "workspace/proj-r/$unresolvedRel").apply { writeText("open") }
            conflictDao.insertConflict(
                WorkspaceConflictEntity(
                    projectUuid = "proj-r",
                    relativePath = "src/file.kt",
                    conflictBackupRelativePath = unresolvedRel,
                    agentSha256 = ByteArray(32) { 1 },
                    externalSafSha256 = ByteArray(32) { 2 },
                    detectedAtEpochMs = nowMs - 500_000_000L,
                    resolved = 0,
                ),
            )

            // Old opencode log (> 14 days) vs fresh log
            val oldLog = File(root, "rootfs/root/.local/share/opencode/log/old.log").apply {
                parentFile?.mkdirs()
                writeText("old")
                setLastModified(nowMs - 15L * 86_400_000L)
            }
            val freshLog = File(root, "rootfs/root/.local/share/opencode/log/fresh.log").apply {
                writeText("fresh")
                setLastModified(nowMs - 1L * 86_400_000L)
            }

            val deletedBeforeRowEvents = mutableListOf<String>()
            val pruner = StorageRetentionPruner(db, root, clock) { event ->
                // Assert DB row still exists at the exact moment disk deletion completes!
                if (event == "turn:turn-1") {
                    assertFalse(File(root, "snapshots/proj-r/wal_1.bin").exists())
                    assertNotNull(runBlocking { turnDao.getByUuid("turn-1") })
                }
                deletedBeforeRowEvents.add(event)
            }
            val summary = pruner.pruneAll()
            assertEquals(1, summary.prunedTurns)
            assertEquals(1, summary.prunedConflicts)
            assertEquals(1, summary.prunedOpenCodeFiles)
            assertTrue("turn:turn-1" in deletedBeforeRowEvents)

            // Turn 1 evicted; Turns 2..201 + turn-active remain (201 rows)
            assertNull(turnDao.getByUuid("turn-1"))
            assertNotNull(turnDao.getByUuid("turn-2"))
            assertNotNull(turnDao.getByUuid("turn-active"))
            assertTrue(activeWal.exists())
            assertEquals(201, turnDao.countForProject("proj-r"))
            assertFalse(File(root, "snapshots/proj-r/undo_staging/turn-1").exists())

            // Conflict 1 evicted; 20 resolved + 1 unresolved remain
            assertFalse(File(root, "workspace/proj-r/src/file.external-conflict-1.kt").exists())
            assertTrue(unresolvedFile.exists())
            assertEquals(21, conflictDao.listConflictsForProject("proj-r").size)

            assertFalse(oldLog.exists())
            assertTrue(freshLog.exists())
        } finally {
            db.close()
        }
    }

    @Test
    fun storageRetentionPrunerNeverDeletesSharedActiveWalReferencedByRetainedTurn() = runBlocking {
        val (db, root) = openTestDb()
        try {
            val nowMs = 1_800_000_000_000L
            val clock = TestMonotonicClock(epochMs = nowMs)
            db.workspaceProjectDao().upsert(
                WorkspaceProjectEntity(
                    projectUuid = "proj-shared",
                    displayName = "SharedWal",
                    safTreeUri = "content://tree/shared",
                    rootDocumentId = "primary:Shared",
                    internalWorkspacePath = File(root, "workspace/proj-shared").absolutePath,
                    lastOpenedEpochMs = nowMs,
                ),
            )
            val sharedWal = File(root, "snapshots/proj-shared/active_turn.wal").apply {
                parentFile?.mkdirs()
                writeText("live-wal-data")
            }
            val sharedSnapshot = File(root, "snapshots/proj-shared/frozen_request.snapshot").apply {
                writeText("live-snapshot-data")
            }
            val turnDao = db.agentTurnLedgerDao()
            // Old expired terminal turn (> 30 days) sharing the project's active_turn.wal path
            val oldUndo = File(root, "snapshots/proj-shared/undo_staging/turn-old").apply {
                mkdirs()
                File(this, "stale.txt").writeText("old")
            }
            turnDao.upsert(
                AgentTurnLedgerEntity(
                    turnUuid = "turn-old",
                    projectUuid = "proj-shared",
                    opencodeSessionId = "ses-1",
                    causeSignatureSha256 = "cause",
                    turnLifecycleStatus = TurnLifecycleStatus.COMPLETED,
                    walFilePath = sharedWal.absolutePath,
                    frozenSnapshotPath = sharedSnapshot.absolutePath,
                    startedAtEpochMs = nowMs - 40L * 86_400_000L,
                    completedAtEpochMs = nowMs - 40L * 86_400_000L,
                ),
            )
            // Currently active turn referencing the same project WAL and snapshot files
            turnDao.upsert(
                AgentTurnLedgerEntity(
                    turnUuid = "turn-live",
                    projectUuid = "proj-shared",
                    opencodeSessionId = "ses-1",
                    causeSignatureSha256 = "cause",
                    turnLifecycleStatus = TurnLifecycleStatus.ACTIVE,
                    walFilePath = sharedWal.absolutePath,
                    frozenSnapshotPath = sharedSnapshot.absolutePath,
                    startedAtEpochMs = nowMs - 1_000L,
                ),
            )

            val summary = StorageRetentionPruner(db, root, clock).pruneAll()
            assertEquals(1, summary.prunedTurns)
            assertNull(turnDao.getByUuid("turn-old"))
            assertNotNull(turnDao.getByUuid("turn-live"))
            assertFalse("Per-turn undo_staging directory must still be deleted", oldUndo.exists())
            assertTrue("Shared active_turn.wal referenced by live turn must survive", sharedWal.exists())
            assertTrue("Shared frozen_request.snapshot referenced by live turn must survive", sharedSnapshot.exists())
        } finally {
            db.close()
        }
    }

    @Test
    fun prunerCleansOldRuntimeGuestHomeOpenCodeLogsAndToolOutput(): Unit = runBlocking {
        val (db, root) = openTestDb()
        try {
            val nowMs = 1_800_000_000_000L
            val clock = TestMonotonicClock(epochMs = nowMs)
            val oldTime = nowMs - (15L * 86_400_000L)
            val freshTime = nowMs - (2L * 86_400_000L)

            val guestLogDir = File(root, "runtime/guest_home/.local/share/opencode/log").apply { mkdirs() }
            val guestToolDir = File(root, "runtime/guest_home/.local/share/opencode/tool-output").apply { mkdirs() }
            val oldLog = File(guestLogDir, "old.log").apply { writeText("old"); setLastModified(oldTime) }
            val freshLog = File(guestLogDir, "fresh.log").apply { writeText("fresh"); setLastModified(freshTime) }
            val oldTool = File(guestToolDir, "old.out").apply { writeText("old"); setLastModified(oldTime) }

            val summary = StorageRetentionPruner(db, root, clock).pruneAll()
            assertEquals(2, summary.prunedOpenCodeFiles)
            assertFalse(oldLog.exists())
            assertFalse(oldTool.exists())
            assertTrue(freshLog.exists())
        } finally {
            db.close()
        }
    }
}
