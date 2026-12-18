// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core.database

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "workspace_projects",
    indices = [
        Index(value = ["saf_tree_uri"], name = "idx_workspace_projects_saf_uri", unique = true),
    ],
)
data class WorkspaceProjectEntity(
    @PrimaryKey
    @ColumnInfo(name = "project_uuid")
    val projectUuid: String,
    @ColumnInfo(name = "display_name")
    val displayName: String,
    @ColumnInfo(name = "saf_tree_uri")
    val safTreeUri: String,
    @ColumnInfo(name = "root_document_id")
    val rootDocumentId: String,
    @ColumnInfo(name = "internal_workspace_path")
    val internalWorkspacePath: String,
    @ColumnInfo(name = "sync_heavy_dependencies", defaultValue = "0")
    val syncHeavyDependencies: Int = 0,
    @ColumnInfo(name = "auto_resume_idempotent_turns", defaultValue = "1")
    val autoResumeIdempotentTurns: Int = 1,
    @ColumnInfo(name = "custom_excluded_globs_json", defaultValue = "'[]'")
    val customExcludedGlobsJson: String = "[]",
    @ColumnInfo(name = "initial_import_completed", defaultValue = "0")
    val initialImportCompleted: Int = 0,
    @ColumnInfo(name = "saf_backing_case_sensitive", defaultValue = "0")
    val safBackingCaseSensitive: Int = 0,
    @ColumnInfo(name = "provider_mtime_reliable", defaultValue = "1")
    val providerMtimeReliable: Int = 1,
    @ColumnInfo(name = "cached_opencode_session_id")
    val cachedOpencodeSessionId: String? = null,
    @ColumnInfo(name = "last_opened_epoch_ms")
    val lastOpenedEpochMs: Long,
    @ColumnInfo(name = "last_successful_sync_epoch_ms")
    val lastSuccessfulSyncEpochMs: Long? = null,
)

@Entity(
    tableName = "sync_merkle_journal",
    primaryKeys = ["project_uuid", "relative_path"],
    foreignKeys = [
        ForeignKey(
            entity = WorkspaceProjectEntity::class,
            parentColumns = ["project_uuid"],
            childColumns = ["project_uuid"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["project_uuid", "policy_status"]),
        Index(value = ["project_uuid", "saf_document_id"]),
        Index(value = ["project_uuid", "case_folded_path"]),
    ],
)
data class SyncMerkleJournalEntity(
    @ColumnInfo(name = "project_uuid")
    val projectUuid: String,
    @ColumnInfo(name = "relative_path")
    val relativePath: String,
    @ColumnInfo(name = "case_folded_path")
    val caseFoldedPath: String,
    @ColumnInfo(name = "entry_kind")
    val entryKind: JournalEntryKind,
    @ColumnInfo(name = "saf_document_id")
    val safDocumentId: String? = null,
    @ColumnInfo(name = "parent_saf_document_id")
    val parentSafDocumentId: String? = null,
    @ColumnInfo(name = "baseline_sha256", typeAffinity = ColumnInfo.BLOB)
    val baselineSha256: ByteArray,
    @ColumnInfo(name = "internal_mtime_epoch_ms")
    val internalMtimeEpochMs: Long,
    @ColumnInfo(name = "internal_size_bytes")
    val internalSizeBytes: Long,
    @ColumnInfo(name = "internal_posix_mode", defaultValue = "420")
    val internalPosixMode: Int = 420,
    @ColumnInfo(name = "saf_mtime_epoch_ms")
    val safMtimeEpochMs: Long? = null,
    @ColumnInfo(name = "saf_size_bytes")
    val safSizeBytes: Long? = null,
    @ColumnInfo(name = "policy_status")
    val policyStatus: JournalPolicyStatus,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SyncMerkleJournalEntity) return false
        return projectUuid == other.projectUuid &&
            relativePath == other.relativePath &&
            caseFoldedPath == other.caseFoldedPath &&
            entryKind == other.entryKind &&
            safDocumentId == other.safDocumentId &&
            parentSafDocumentId == other.parentSafDocumentId &&
            baselineSha256.contentEquals(other.baselineSha256) &&
            internalMtimeEpochMs == other.internalMtimeEpochMs &&
            internalSizeBytes == other.internalSizeBytes &&
            internalPosixMode == other.internalPosixMode &&
            safMtimeEpochMs == other.safMtimeEpochMs &&
            safSizeBytes == other.safSizeBytes &&
            policyStatus == other.policyStatus
    }

    override fun hashCode(): Int {
        var result = projectUuid.hashCode()
        result = 31 * result + relativePath.hashCode()
        result = 31 * result + baselineSha256.contentHashCode()
        result = 31 * result + policyStatus.hashCode()
        return result
    }
}

@Entity(
    tableName = "saf_directory_id_cache",
    primaryKeys = ["project_uuid", "relative_dir_path"],
    foreignKeys = [
        ForeignKey(
            entity = WorkspaceProjectEntity::class,
            parentColumns = ["project_uuid"],
            childColumns = ["project_uuid"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class SafDirectoryIdCacheEntity(
    @ColumnInfo(name = "project_uuid")
    val projectUuid: String,
    @ColumnInfo(name = "relative_dir_path")
    val relativeDirPath: String,
    @ColumnInfo(name = "saf_document_id")
    val safDocumentId: String,
    @ColumnInfo(name = "verified_at_epoch_ms")
    val verifiedAtEpochMs: Long,
    @ColumnInfo(name = "verified_boot_id")
    val verifiedBootId: String,
)

@Entity(
    tableName = "deferred_saf_deltas",
    foreignKeys = [
        ForeignKey(
            entity = WorkspaceProjectEntity::class,
            parentColumns = ["project_uuid"],
            childColumns = ["project_uuid"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["project_uuid", "relative_path", "event_kind"], unique = true),
    ],
)
data class DeferredSafDeltaEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "delta_id")
    val deltaId: Long = 0L,
    @ColumnInfo(name = "project_uuid")
    val projectUuid: String,
    @ColumnInfo(name = "relative_path")
    val relativePath: String,
    @ColumnInfo(name = "observed_uri_string")
    val observedUriString: String,
    @ColumnInfo(name = "event_kind")
    val eventKind: SafDeltaEventKind,
    @ColumnInfo(name = "event_seq")
    val eventSeq: Long,
    @ColumnInfo(name = "latest_saf_sha256_nullable", typeAffinity = ColumnInfo.BLOB)
    val latestSafSha256Nullable: ByteArray? = null,
    @ColumnInfo(name = "detected_epoch_ms")
    val detectedEpochMs: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DeferredSafDeltaEntity) return false
        return deltaId == other.deltaId &&
            projectUuid == other.projectUuid &&
            relativePath == other.relativePath &&
            observedUriString == other.observedUriString &&
            eventKind == other.eventKind &&
            eventSeq == other.eventSeq &&
            ((latestSafSha256Nullable == null && other.latestSafSha256Nullable == null) ||
                (latestSafSha256Nullable != null && other.latestSafSha256Nullable != null &&
                    latestSafSha256Nullable.contentEquals(other.latestSafSha256Nullable))) &&
            detectedEpochMs == other.detectedEpochMs
    }

    override fun hashCode(): Int = deltaId.hashCode() * 31 + projectUuid.hashCode()
}

@Entity(
    tableName = "workspace_conflicts",
    foreignKeys = [
        ForeignKey(
            entity = WorkspaceProjectEntity::class,
            parentColumns = ["project_uuid"],
            childColumns = ["project_uuid"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["project_uuid", "conflict_backup_relative_path"], unique = true),
        Index(value = ["project_uuid", "relative_path", "resolved"]),
    ],
)
data class WorkspaceConflictEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "conflict_id")
    val conflictId: Long = 0L,
    @ColumnInfo(name = "project_uuid")
    val projectUuid: String,
    @ColumnInfo(name = "relative_path")
    val relativePath: String,
    @ColumnInfo(name = "conflict_backup_relative_path")
    val conflictBackupRelativePath: String,
    @ColumnInfo(name = "exported_to_saf", defaultValue = "0")
    val exportedToSaf: Int = 0,
    @ColumnInfo(name = "agent_sha256", typeAffinity = ColumnInfo.BLOB)
    val agentSha256: ByteArray,
    @ColumnInfo(name = "external_saf_sha256", typeAffinity = ColumnInfo.BLOB)
    val externalSafSha256: ByteArray,
    @ColumnInfo(name = "detected_at_epoch_ms")
    val detectedAtEpochMs: Long,
    @ColumnInfo(name = "resolved", defaultValue = "0")
    val resolved: Int = 0,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WorkspaceConflictEntity) return false
        return conflictId == other.conflictId &&
            projectUuid == other.projectUuid &&
            relativePath == other.relativePath &&
            conflictBackupRelativePath == other.conflictBackupRelativePath &&
            exportedToSaf == other.exportedToSaf &&
            agentSha256.contentEquals(other.agentSha256) &&
            externalSafSha256.contentEquals(other.externalSafSha256) &&
            detectedAtEpochMs == other.detectedAtEpochMs &&
            resolved == other.resolved
    }

    override fun hashCode(): Int = conflictId.hashCode() * 31 + projectUuid.hashCode()
}

@Entity(
    tableName = "active_workspace_locks",
    foreignKeys = [
        ForeignKey(
            entity = WorkspaceProjectEntity::class,
            parentColumns = ["project_uuid"],
            childColumns = ["project_uuid"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class ActiveWorkspaceLockEntity(
    @PrimaryKey
    @ColumnInfo(name = "project_uuid")
    val projectUuid: String,
    @ColumnInfo(name = "turn_uuid")
    val turnUuid: String,
    @ColumnInfo(name = "lock_state")
    val lockState: PersistedLockState,
    @ColumnInfo(name = "lock_owner")
    val lockOwner: PersistedLockOwner,
    @ColumnInfo(name = "acquired_at_epoch_ms")
    val acquiredAtEpochMs: Long,
    @ColumnInfo(name = "boot_id")
    val bootId: String,
    @ColumnInfo(name = "pre_pause_merkle_path_nullable")
    val prePauseMerklePathNullable: String? = null,
)

@Entity(
    tableName = "agent_turn_ledger",
    foreignKeys = [
        ForeignKey(
            entity = WorkspaceProjectEntity::class,
            parentColumns = ["project_uuid"],
            childColumns = ["project_uuid"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["project_uuid", "turn_lifecycle_status"]),
        Index(value = ["project_uuid", "cause_signature_sha256"]),
    ],
)
data class AgentTurnLedgerEntity(
    @PrimaryKey
    @ColumnInfo(name = "turn_uuid")
    val turnUuid: String,
    @ColumnInfo(name = "project_uuid")
    val projectUuid: String,
    @ColumnInfo(name = "opencode_session_id")
    val opencodeSessionId: String,
    @ColumnInfo(name = "user_prompt_preview", defaultValue = "''")
    val userPromptPreview: String = "",
    @ColumnInfo(name = "cause_signature_sha256")
    val causeSignatureSha256: String,
    @ColumnInfo(name = "turn_lifecycle_status")
    val turnLifecycleStatus: TurnLifecycleStatus,
    @ColumnInfo(name = "wal_file_path")
    val walFilePath: String,
    @ColumnInfo(name = "frozen_snapshot_path")
    val frozenSnapshotPath: String? = null,
    @ColumnInfo(name = "recovery_attempts", defaultValue = "0")
    val recoveryAttempts: Int = 0,
    @ColumnInfo(name = "active_work_accumulated_ms", defaultValue = "0")
    val activeWorkAccumulatedMs: Long = 0L,
    @ColumnInfo(name = "started_at_epoch_ms")
    val startedAtEpochMs: Long,
    @ColumnInfo(name = "completed_at_epoch_ms")
    val completedAtEpochMs: Long? = null,
)

@Entity(tableName = "crash_forensics_log")
data class CrashForensicsEntity(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "incident_id")
    val incidentId: Long = 0L,
    @ColumnInfo(name = "occurred_at_epoch_ms")
    val occurredAtEpochMs: Long,
    @ColumnInfo(name = "exit_source")
    val exitSource: CrashExitSource,
    @ColumnInfo(name = "exit_code")
    val exitCode: Int,
    @ColumnInfo(name = "process_pss_kb")
    val processPssKb: Long,
    @ColumnInfo(name = "process_rss_kb")
    val processRssKb: Long,
    @ColumnInfo(name = "last_trim_memory_level")
    val lastTrimMemoryLevel: Int,
    @ColumnInfo(name = "interrupted_turn_uuid")
    val interruptedTurnUuid: String? = null,
    @ColumnInfo(name = "cause_signature_sha256")
    val causeSignatureSha256: String? = null,
    @ColumnInfo(name = "recovery_outcome")
    val recoveryOutcome: CrashRecoveryOutcome,
)

@Entity(tableName = "autonomous_update_state")
data class AutonomousUpdateStateEntity(
    @PrimaryKey
    @ColumnInfo(name = "singleton_id", defaultValue = "1")
    val singletonId: Int = 1,
    @ColumnInfo(name = "last_manifest_check_epoch_ms")
    val lastManifestCheckEpochMs: Long? = null,
    @ColumnInfo(name = "active_key_id")
    val activeKeyId: String? = null,
    @ColumnInfo(name = "rotated_pubkey_hex_nullable")
    val rotatedPubkeyHexNullable: String? = null,
    @ColumnInfo(name = "revoked_key_ids_json", defaultValue = "'[]'")
    val revokedKeyIdsJson: String = "[]",
    @ColumnInfo(name = "active_kill_switches_json", defaultValue = "'[]'")
    val activeKillSwitchesJson: String = "[]",
    @ColumnInfo(name = "available_version_code")
    val availableVersionCode: Long? = null,
    @ColumnInfo(name = "available_version_name")
    val availableVersionName: String? = null,
    @ColumnInfo(name = "available_rootfs_schema_version")
    val availableRootfsSchemaVersion: Int? = null,
    @ColumnInfo(name = "rootfs_migration_mode")
    val rootfsMigrationMode: RootfsMigrationMode? = null,
    @ColumnInfo(name = "staged_apk_path")
    val stagedApkPath: String? = null,
    @ColumnInfo(name = "expected_size_bytes")
    val expectedSizeBytes: Long? = null,
    @ColumnInfo(name = "expected_sha256_hex")
    val expectedSha256Hex: String? = null,
    @ColumnInfo(name = "http_etag_or_lastmod")
    val httpEtagOrLastmod: String? = null,
    @ColumnInfo(name = "install_armed_on_idle", defaultValue = "0")
    val installArmedOnIdle: Int = 0,
    @ColumnInfo(name = "pending_permission_expires_epoch_ms")
    val pendingPermissionExpiresEpochMs: Long? = null,
    @ColumnInfo(name = "last_permission_prompt_epoch_ms")
    val lastPermissionPromptEpochMs: Long? = null,
    @ColumnInfo(name = "update_status", defaultValue = "'IDLE_UP_TO_DATE'")
    val updateStatus: UpdaterLifecycleState = UpdaterLifecycleState.IDLE_UP_TO_DATE,
)
