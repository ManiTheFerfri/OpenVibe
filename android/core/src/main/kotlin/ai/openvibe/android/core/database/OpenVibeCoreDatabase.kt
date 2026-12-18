// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core.database

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.DependencyKey
import ai.opencode.core.dependencies.dependency
import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.File

@Database(
    entities = [
        WorkspaceProjectEntity::class,
        SyncMerkleJournalEntity::class,
        SafDirectoryIdCacheEntity::class,
        DeferredSafDeltaEntity::class,
        WorkspaceConflictEntity::class,
        ActiveWorkspaceLockEntity::class,
        AgentTurnLedgerEntity::class,
        CrashForensicsEntity::class,
        AutonomousUpdateStateEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
@TypeConverters(OpenVibeDatabaseConverters::class)
abstract class OpenVibeCoreDatabase : RoomDatabase() {
    abstract fun workspaceProjectDao(): WorkspaceProjectDao
    abstract fun syncJournalAndCacheDao(): SyncJournalAndCacheDao
    abstract fun workspaceConflictAndLockDao(): WorkspaceConflictAndLockDao
    abstract fun agentTurnLedgerDao(): AgentTurnLedgerDao
    abstract fun crashForensicsDao(): CrashForensicsDao
    abstract fun autonomousUpdateStateDao(): AutonomousUpdateStateDao

    /** Runs `PRAGMA wal_checkpoint(TRUNCATE)` using the bundled SQLite driver. */
    suspend fun walCheckpointTruncate(): CheckpointResult = useWriterConnection { transactor ->
        transactor.usePrepared("PRAGMA wal_checkpoint(TRUNCATE)") { stmt ->
            if (stmt.step()) {
                CheckpointResult(
                    busy = stmt.getInt(0),
                    logPages = stmt.getInt(1),
                    checkpointedPages = stmt.getInt(2),
                )
            } else {
                CheckpointResult(busy = -1, logPages = 0, checkpointedPages = 0)
            }
        }
    }

    /** Queries the bundled SQLite engine version (`sqlite_version()`). */
    suspend fun sqliteVersion(): String = useReaderConnection { transactor ->
        transactor.usePrepared("SELECT sqlite_version()") { stmt ->
            if (stmt.step()) stmt.getText(0) else ""
        }
    }

    companion object Key : DependencyKey<OpenVibeCoreDatabase> {
        const val DATABASE_FILENAME = "openvibe_core.db"

        fun databaseFile(context: Context): File =
            File(File(context.filesDir, "database"), DATABASE_FILENAME)

        fun build(
            context: Context,
            dbFile: File = databaseFile(context),
        ): OpenVibeCoreDatabase {
            dbFile.parentFile?.mkdirs()
            return Room.databaseBuilder<OpenVibeCoreDatabase>(
                context = context.applicationContext,
                name = dbFile.absolutePath,
            )
                .setDriver(BundledSQLiteDriver())
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .addCallback(CheckConstraintsAndForeignKeysCallback)
                .build()
        }

        override val liveValue: OpenVibeCoreDatabase by lazy {
            build(dependency(AppContext).applicationContext)
        }
    }
}

data class CheckpointResult(
    val busy: Int,
    val logPages: Int,
    val checkpointedPages: Int,
)

private object CheckConstraintsAndForeignKeysCallback : RoomDatabase.Callback() {
    override fun onCreate(connection: SQLiteConnection) {
        installAllCheckTriggers(connection)
    }

    override fun onOpen(connection: SQLiteConnection) {
        connection.execSQL("PRAGMA foreign_keys = ON")
        installAllCheckTriggers(connection)
    }

    private fun installAllCheckTriggers(connection: SQLiteConnection) {
        // Table 1: workspace_projects boolean flags IN (0, 1)
        installCheck(
            connection,
            table = "workspace_projects",
            name = "bools",
            invalidCondition = "NEW.sync_heavy_dependencies NOT IN (0, 1) " +
                "OR NEW.auto_resume_idempotent_turns NOT IN (0, 1) " +
                "OR NEW.initial_import_completed NOT IN (0, 1) " +
                "OR NEW.saf_backing_case_sensitive NOT IN (0, 1) " +
                "OR NEW.provider_mtime_reliable NOT IN (0, 1)",
            errorMsg = "CHECK constraint failed: workspace_projects boolean flags",
        )

        // Table 2: sync_merkle_journal entry_kind & policy_status
        installCheck(
            connection,
            table = "sync_merkle_journal",
            name = "enums",
            invalidCondition = "NEW.entry_kind NOT IN ('FILE', 'DIRECTORY', 'SYMLINK_STUB') " +
                "OR NEW.policy_status NOT IN ('SYNCED', 'INTERNAL_ONLY_HEAVY', 'DETACHED_POLICY_EXCLUDED', " +
                "'ORPHAN_NEEDS_PUSH', 'SAF_DISCONNECTED_PENDING_PUSH', 'FAILED_VERIFY', " +
                "'CONFLICT_FLAGGED', 'CASE_COLLISION_CONFLICT')",
            errorMsg = "CHECK constraint failed: sync_merkle_journal",
        )

        // Table 4: deferred_saf_deltas event_kind
        installCheck(
            connection,
            table = "deferred_saf_deltas",
            name = "event_kind",
            invalidCondition = "NEW.event_kind NOT IN ('CONTENT_WRITE', 'CREATE', 'DELETE', 'RENAME_FROM', 'RENAME_TO')",
            errorMsg = "CHECK constraint failed: deferred_saf_deltas.event_kind",
        )

        // Table 5: workspace_conflicts boolean flags
        installCheck(
            connection,
            table = "workspace_conflicts",
            name = "bools",
            invalidCondition = "NEW.exported_to_saf NOT IN (0, 1) OR NEW.resolved NOT IN (0, 1)",
            errorMsg = "CHECK constraint failed: workspace_conflicts",
        )

        // Table 6: active_workspace_locks lock_state & lock_owner
        installCheck(
            connection,
            table = "active_workspace_locks",
            name = "enums",
            invalidCondition = "NEW.lock_state NOT IN ('INITIAL_IMPORT_LOCKED', 'FLUSHING_PRE_TURN_USER_EDITS', " +
                "'LOCKED_AGENT_EXCLUSIVE', 'PAUSED_USER_EDITING', 'FLUSHING_POST_TURN_SAF_SYNC', " +
                "'UPDATE_CONFIRMATION_LEASE') " +
                "OR NEW.lock_owner NOT IN ('AGENT_RUNTIME', 'SAF_IMPORT', 'UPDATER_QUIESCER')",
            errorMsg = "CHECK constraint failed: active_workspace_locks",
        )

        // Table 7: agent_turn_ledger turn_lifecycle_status
        installCheck(
            connection,
            table = "agent_turn_ledger",
            name = "status",
            invalidCondition = "NEW.turn_lifecycle_status NOT IN ('ACTIVE', 'PAUSED_FOR_USER_EDIT', 'FROZEN_NETWORK', " +
                "'RECOVERING_LMKD', 'AWAITING_SHELL_RECOVERY_APPROVAL', 'NEEDS_USER_FILE_REVIEW', " +
                "'COMPLETED', 'HALTED_BY_USER', 'FAILED_CRASH_LOOP')",
            errorMsg = "CHECK constraint failed: agent_turn_ledger.turn_lifecycle_status",
        )

        // Table 8: crash_forensics_log exit_source & recovery_outcome
        installCheck(
            connection,
            table = "crash_forensics_log",
            name = "enums",
            invalidCondition = "NEW.exit_source NOT IN ('APP_EXIT_INFO', 'CHILD_SIGNAL', 'SHELL_STATUS', 'WATCHDOG_TIMEOUT') " +
                "OR NEW.recovery_outcome NOT IN ('AUTO_RESUMED', 'SAF_ONLY_FAST_PATH', " +
                "'AWAITING_USER_APPROVAL', 'MANUAL_PROMPTED', 'CRASH_LOOP_HALTED')",
            errorMsg = "CHECK constraint failed: crash_forensics_log",
        )

        // Table 9: autonomous_update_state singleton, 2-mode rootfs_migration_mode, install_armed_on_idle, 20-state update_status
        installCheck(
            connection,
            table = "autonomous_update_state",
            name = "invariants",
            invalidCondition = "NEW.singleton_id != 1 " +
                "OR (NEW.rootfs_migration_mode IS NOT NULL AND NEW.rootfs_migration_mode NOT IN ('NONE_APK_ONLY', 'FULL_ROOTFS_PRESERVE_USER_DATA')) " +
                "OR NEW.install_armed_on_idle NOT IN (0, 1) " +
                "OR NEW.update_status NOT IN ('IDLE_UP_TO_DATE', 'CHECKING_MANIFEST', 'MANIFEST_VERIFY_FAILED', " +
                "'UPDATE_AVAILABLE', 'DOWNLOADING_PAYLOAD', 'DOWNLOAD_PAUSED_RESUMABLE', 'DOWNLOAD_FAILED', " +
                "'VERIFYING_APK', 'APK_VERIFY_FAILED', 'READY_TO_INSTALL', 'AWAITING_UNKNOWN_SOURCES_PERMISSION', " +
                "'INSTALL_PERMISSION_EXPIRED', 'ARMED_AWAITING_TURN_IDLE', 'PREPARING_INSTALL_SESSION', " +
                "'AWAITING_USER_OS_CONFIRMATION', 'QUIESCED_COMMITTING', 'INSTALL_REJECTED_BY_USER', " +
                "'INSTALL_FAILED_RECOVERABLE', 'MIGRATING_POST_UPDATE', 'MIGRATION_ROLLED_BACK')",
            errorMsg = "CHECK constraint failed: autonomous_update_state",
        )
    }

    private fun installCheck(
        connection: SQLiteConnection,
        table: String,
        name: String,
        invalidCondition: String,
        errorMsg: String,
    ) {
        val escapedMsg = errorMsg.replace("'", "''")
        for (op in listOf("INSERT", "UPDATE")) {
            val triggerName = "chk_${table}_${name}_${op.lowercase()}"
            connection.execSQL(
                """
                CREATE TRIGGER IF NOT EXISTS $triggerName
                BEFORE $op ON $table
                FOR EACH ROW
                WHEN ($invalidCondition)
                BEGIN
                    SELECT RAISE(ABORT, '$escapedMsg');
                END;
                """.trimIndent(),
            )
        }
    }
}
