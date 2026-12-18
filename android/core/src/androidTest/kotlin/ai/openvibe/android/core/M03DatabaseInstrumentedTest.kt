// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core

import ai.openvibe.android.core.database.AgentTurnLedgerEntity
import ai.openvibe.android.core.database.AutonomousUpdateStateEntity
import ai.openvibe.android.core.database.OpenVibeCoreDatabase
import ai.openvibe.android.core.database.RootfsMigrationMode
import ai.openvibe.android.core.database.StorageRetentionPruner
import ai.openvibe.android.core.database.TurnLifecycleStatus
import ai.openvibe.android.core.database.UpdaterLifecycleState
import ai.openvibe.android.core.database.WorkspaceProjectEntity
import ai.openvibe.android.core.time.TestMonotonicClock
import androidx.room.useWriterConnection
import androidx.sqlite.SQLiteException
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
class M03DatabaseInstrumentedTest {
    private suspend fun assertSqlRejected(db: OpenVibeCoreDatabase, sql: String) {
        try {
            db.useWriterConnection { conn -> conn.usePrepared(sql) { it.step() } }
            fail("Expected SQLiteException for SQL: $sql")
        } catch (_: SQLiteException) {
            // Expected
        }
    }

    @Test
    fun bundledSqliteCheckConstraintsRetentionAndWalTruncateOnDevice(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testRoot = File(context.filesDir, "m03_db_${UUID.randomUUID()}").apply { mkdirs() }
        val dbFile = File(testRoot, "database/openvibe_core.db")
        val db = OpenVibeCoreDatabase.build(context, dbFile)

        try {
            val version = db.sqliteVersion()
            val parts = version.split('.').mapNotNull { it.toIntOrNull() }
            assertTrue("Expected bundled SQLite >= 3.46, got $version", parts.size >= 2 && (parts[0] > 3 || (parts[0] == 3 && parts[1] >= 46)))

            // FTS5 works on Android 13 (API 33) and Android 15 (API 35) via BundledSQLiteDriver
            db.useWriterConnection { conn ->
                conn.usePrepared("CREATE VIRTUAL TABLE fts_android_probe USING fts5(body)") { it.step() }
                conn.usePrepared("INSERT INTO fts_android_probe(body) VALUES ('hello android fts5')") { it.step() }
                conn.usePrepared("DROP TABLE fts_android_probe") { it.step() }
            }

            val nowMs = 1_800_000_000_000L
            db.workspaceProjectDao().upsert(
                WorkspaceProjectEntity(
                    projectUuid = "proj-avd",
                    displayName = "AVD",
                    safTreeUri = "content://tree/avd",
                    rootDocumentId = "primary:AVD",
                    internalWorkspacePath = File(testRoot, "workspace/proj-avd").absolutePath,
                    lastOpenedEpochMs = nowMs,
                ),
            )
            db.autonomousUpdateStateDao().upsert(
                AutonomousUpdateStateEntity(
                    rootfsMigrationMode = RootfsMigrationMode.NONE_APK_ONLY,
                    updateStatus = UpdaterLifecycleState.IDLE_UP_TO_DATE,
                ),
            )

            // Verify all CHECK constraints reject invalid enum strings on real Android SQLite
            assertSqlRejected(db, "INSERT INTO workspace_projects(project_uuid,display_name,saf_tree_uri,root_document_id,internal_workspace_path,sync_heavy_dependencies,last_opened_epoch_ms) VALUES ('x','x','u','r','w',9,1)")
            assertSqlRejected(db, "INSERT INTO sync_merkle_journal(project_uuid,relative_path,case_folded_path,entry_kind,baseline_sha256,internal_mtime_epoch_ms,internal_size_bytes,policy_status) VALUES ('proj-avd','a','a','BAD',X'00',1,1,'SYNCED')")
            assertSqlRejected(db, "INSERT INTO deferred_saf_deltas(project_uuid,relative_path,observed_uri_string,event_kind,event_seq,detected_epoch_ms) VALUES ('proj-avd','a','u','BAD',1,1)")
            assertSqlRejected(db, "INSERT INTO workspace_conflicts(project_uuid,relative_path,conflict_backup_relative_path,exported_to_saf,agent_sha256,external_saf_sha256,detected_at_epoch_ms,resolved) VALUES ('proj-avd','a','b',2,X'01',X'02',1,0)")
            assertSqlRejected(db, "INSERT INTO active_workspace_locks(project_uuid,turn_uuid,lock_state,lock_owner,acquired_at_epoch_ms,boot_id) VALUES ('proj-avd','t','INVALID_LOCK','AGENT_RUNTIME',1,'b')")
            assertSqlRejected(db, "INSERT INTO agent_turn_ledger(turn_uuid,project_uuid,opencode_session_id,cause_signature_sha256,turn_lifecycle_status,wal_file_path,started_at_epoch_ms) VALUES ('t0','proj-avd','s','c','INVALID_TURN','/w',1)")
            assertSqlRejected(db, "INSERT INTO crash_forensics_log(occurred_at_epoch_ms,exit_source,exit_code,process_pss_kb,process_rss_kb,last_trim_memory_level,recovery_outcome) VALUES (1,'BAD_SRC',1,1,1,1,'AUTO_RESUMED')")
            assertSqlRejected(db, "INSERT OR REPLACE INTO autonomous_update_state(singleton_id,rootfs_migration_mode,update_status) VALUES (1,'BAD_MODE','IDLE_UP_TO_DATE')")
            assertSqlRejected(db, "INSERT OR REPLACE INTO autonomous_update_state(singleton_id,rootfs_migration_mode,update_status) VALUES (1,'NONE_APK_ONLY','BAD_STATUS')")

            // Turn 201 pruner deletes disk file before row removal
            val turnDao = db.agentTurnLedgerDao()
            for (i in 1..201) {
                val walFile = File(testRoot, "snapshots/proj-avd/wal_$i.bin").apply {
                    parentFile?.mkdirs()
                    writeText("wal-$i")
                }
                turnDao.upsert(
                    AgentTurnLedgerEntity(
                        turnUuid = "turn-$i",
                        projectUuid = "proj-avd",
                        opencodeSessionId = "ses-avd",
                        userPromptPreview = "Prompt $i",
                        causeSignatureSha256 = "sig",
                        turnLifecycleStatus = TurnLifecycleStatus.COMPLETED,
                        walFilePath = walFile.absolutePath,
                        startedAtEpochMs = nowMs - (300 - i) * 1_000L,
                        completedAtEpochMs = nowMs - (300 - i) * 1_000L,
                    ),
                )
            }
            val events = mutableListOf<String>()
            val pruner = StorageRetentionPruner(db, testRoot, TestMonotonicClock(epochMs = nowMs)) { evt ->
                if (evt == "turn:turn-1") {
                    assertFalse(File(testRoot, "snapshots/proj-avd/wal_1.bin").exists())
                    assertNotNull(runBlocking { turnDao.getByUuid("turn-1") })
                }
                events.add(evt)
            }
            val summary = pruner.pruneAll()
            assertEquals(1, summary.prunedTurns)
            assertTrue("turn:turn-1" in events)
            assertNull(turnDao.getByUuid("turn-1"))
            assertEquals(200, turnDao.countForProject("proj-avd"))

            // WAL(TRUNCATE) checkpoints cleanly
            val cp = db.walCheckpointTruncate()
            assertEquals(0, cp.busy)
        } finally {
            db.close()
            testRoot.deleteRecursively()
        }
    }
}
