// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.core.database

enum class WorkspaceLockState {
    UNLOCKED_USER_EDITABLE,
    INITIAL_IMPORT_LOCKED,
    FLUSHING_PRE_TURN_USER_EDITS,
    LOCKED_AGENT_EXCLUSIVE,
    PAUSED_USER_EDITING,
    FLUSHING_POST_TURN_SAF_SYNC,
    UPDATE_CONFIRMATION_LEASE,
    ;

    fun toPersistedOrNull(): PersistedLockState? = when (this) {
        UNLOCKED_USER_EDITABLE -> null
        INITIAL_IMPORT_LOCKED -> PersistedLockState.INITIAL_IMPORT_LOCKED
        FLUSHING_PRE_TURN_USER_EDITS -> PersistedLockState.FLUSHING_PRE_TURN_USER_EDITS
        LOCKED_AGENT_EXCLUSIVE -> PersistedLockState.LOCKED_AGENT_EXCLUSIVE
        PAUSED_USER_EDITING -> PersistedLockState.PAUSED_USER_EDITING
        FLUSHING_POST_TURN_SAF_SYNC -> PersistedLockState.FLUSHING_POST_TURN_SAF_SYNC
        UPDATE_CONFIRMATION_LEASE -> PersistedLockState.UPDATE_CONFIRMATION_LEASE
    }

    companion object {
        fun fromPersisted(state: PersistedLockState?): WorkspaceLockState = when (state) {
            null -> UNLOCKED_USER_EDITABLE
            PersistedLockState.INITIAL_IMPORT_LOCKED -> INITIAL_IMPORT_LOCKED
            PersistedLockState.FLUSHING_PRE_TURN_USER_EDITS -> FLUSHING_PRE_TURN_USER_EDITS
            PersistedLockState.LOCKED_AGENT_EXCLUSIVE -> LOCKED_AGENT_EXCLUSIVE
            PersistedLockState.PAUSED_USER_EDITING -> PAUSED_USER_EDITING
            PersistedLockState.FLUSHING_POST_TURN_SAF_SYNC -> FLUSHING_POST_TURN_SAF_SYNC
            PersistedLockState.UPDATE_CONFIRMATION_LEASE -> UPDATE_CONFIRMATION_LEASE
        }
    }
}
