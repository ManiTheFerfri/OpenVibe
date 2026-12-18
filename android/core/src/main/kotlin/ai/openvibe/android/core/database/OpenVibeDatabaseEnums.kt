// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core.database

import androidx.room.TypeConverter

enum class JournalEntryKind {
    FILE,
    DIRECTORY,
    SYMLINK_STUB,
}

enum class JournalPolicyStatus {
    SYNCED,
    INTERNAL_ONLY_HEAVY,
    DETACHED_POLICY_EXCLUDED,
    ORPHAN_NEEDS_PUSH,
    SAF_DISCONNECTED_PENDING_PUSH,
    FAILED_VERIFY,
    CONFLICT_FLAGGED,
    CASE_COLLISION_CONFLICT,
}

enum class SafDeltaEventKind {
    CONTENT_WRITE,
    CREATE,
    DELETE,
    RENAME_FROM,
    RENAME_TO,
}

enum class PersistedLockState {
    INITIAL_IMPORT_LOCKED,
    FLUSHING_PRE_TURN_USER_EDITS,
    LOCKED_AGENT_EXCLUSIVE,
    PAUSED_USER_EDITING,
    FLUSHING_POST_TURN_SAF_SYNC,
    UPDATE_CONFIRMATION_LEASE,
}

enum class PersistedLockOwner {
    AGENT_RUNTIME,
    SAF_IMPORT,
    UPDATER_QUIESCER,
}

enum class TurnLifecycleStatus {
    ACTIVE,
    PAUSED_FOR_USER_EDIT,
    FROZEN_NETWORK,
    RECOVERING_LMKD,
    AWAITING_SHELL_RECOVERY_APPROVAL,
    NEEDS_USER_FILE_REVIEW,
    COMPLETED,
    HALTED_BY_USER,
    FAILED_CRASH_LOOP,
    ;

    val isTerminalForRetention: Boolean
        get() = this == COMPLETED || this == HALTED_BY_USER
}

enum class CrashExitSource {
    APP_EXIT_INFO,
    CHILD_SIGNAL,
    SHELL_STATUS,
    WATCHDOG_TIMEOUT,
}

enum class CrashRecoveryOutcome {
    AUTO_RESUMED,
    SAF_ONLY_FAST_PATH,
    AWAITING_USER_APPROVAL,
    MANUAL_PROMPTED,
    CRASH_LOOP_HALTED,
}

enum class RootfsMigrationMode {
    NONE_APK_ONLY,
    FULL_ROOTFS_PRESERVE_USER_DATA,
}

enum class UpdaterLifecycleState {
    IDLE_UP_TO_DATE,
    CHECKING_MANIFEST,
    MANIFEST_VERIFY_FAILED,
    UPDATE_AVAILABLE,
    DOWNLOADING_PAYLOAD,
    DOWNLOAD_PAUSED_RESUMABLE,
    DOWNLOAD_FAILED,
    VERIFYING_APK,
    APK_VERIFY_FAILED,
    READY_TO_INSTALL,
    AWAITING_UNKNOWN_SOURCES_PERMISSION,
    INSTALL_PERMISSION_EXPIRED,
    ARMED_AWAITING_TURN_IDLE,
    PREPARING_INSTALL_SESSION,
    AWAITING_USER_OS_CONFIRMATION,
    QUIESCED_COMMITTING,
    INSTALL_REJECTED_BY_USER,
    INSTALL_FAILED_RECOVERABLE,
    MIGRATING_POST_UPDATE,
    MIGRATION_ROLLED_BACK,
}

class OpenVibeDatabaseConverters {
    @TypeConverter fun fromJournalEntryKind(value: JournalEntryKind): String = value.name
    @TypeConverter fun toJournalEntryKind(value: String): JournalEntryKind = JournalEntryKind.valueOf(value)

    @TypeConverter fun fromJournalPolicyStatus(value: JournalPolicyStatus): String = value.name
    @TypeConverter fun toJournalPolicyStatus(value: String): JournalPolicyStatus = JournalPolicyStatus.valueOf(value)

    @TypeConverter fun fromSafDeltaEventKind(value: SafDeltaEventKind): String = value.name
    @TypeConverter fun toSafDeltaEventKind(value: String): SafDeltaEventKind = SafDeltaEventKind.valueOf(value)

    @TypeConverter fun fromPersistedLockState(value: PersistedLockState): String = value.name
    @TypeConverter fun toPersistedLockState(value: String): PersistedLockState = PersistedLockState.valueOf(value)

    @TypeConverter fun fromPersistedLockOwner(value: PersistedLockOwner): String = value.name
    @TypeConverter fun toPersistedLockOwner(value: String): PersistedLockOwner = PersistedLockOwner.valueOf(value)

    @TypeConverter fun fromTurnLifecycleStatus(value: TurnLifecycleStatus): String = value.name
    @TypeConverter fun toTurnLifecycleStatus(value: String): TurnLifecycleStatus = TurnLifecycleStatus.valueOf(value)

    @TypeConverter fun fromCrashExitSource(value: CrashExitSource): String = value.name
    @TypeConverter fun toCrashExitSource(value: String): CrashExitSource = CrashExitSource.valueOf(value)

    @TypeConverter fun fromCrashRecoveryOutcome(value: CrashRecoveryOutcome): String = value.name
    @TypeConverter fun toCrashRecoveryOutcome(value: String): CrashRecoveryOutcome = CrashRecoveryOutcome.valueOf(value)

    @TypeConverter fun fromRootfsMigrationMode(value: RootfsMigrationMode?): String? = value?.name
    @TypeConverter fun toRootfsMigrationMode(value: String?): RootfsMigrationMode? =
        value?.let { RootfsMigrationMode.valueOf(it) }

    @TypeConverter fun fromUpdaterLifecycleState(value: UpdaterLifecycleState): String = value.name
    @TypeConverter fun toUpdaterLifecycleState(value: String): UpdaterLifecycleState =
        UpdaterLifecycleState.valueOf(value)
}
