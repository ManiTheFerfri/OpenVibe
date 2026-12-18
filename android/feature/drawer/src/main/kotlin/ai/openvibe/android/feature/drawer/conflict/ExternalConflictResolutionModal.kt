// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.drawer.conflict

import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeTransport
import ai.openvibe.android.core.database.WorkspaceConflictEntity
import ai.openvibe.android.recovery.OpenCodeSqliteSessionInspector
import ai.openvibe.android.recovery.OrphanedToolSettlementItem
import ai.openvibe.android.ui.state.UiHarnessConstants
import ai.openvibe.android.workspace.lock.TurnEndReason
import ai.openvibe.android.workspace.lock.TurnLockToken
import ai.openvibe.android.workspace.lock.WorkspaceLockCoordinator
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

enum class ConflictResolutionChoice {
    KEEP_INTERNAL,
    KEEP_EXTERNAL,
    MANUAL_MERGE,
}

data class AbortAndUnlockResult(
    val orphanedToolsSettled: Int,
    val haltedOk: Boolean,
)

/**
 * Coordinates orphan-safe `"Abort & Unlock Files"` (`§4.4.3`, `SRV-06`, `M19`):
 * 1. Halts the active/retrying/frozen turn (`POST /api/session/{id}/interrupt` or engine halt).
 * 2. Settles any in-flight orphaned tools strictly via **`POST /api/session/{sessionID}/synthetic`**
 *    using [OpenCodeSqliteSessionInspector.settleOrphanedToolsViaApi] (zero raw SQL writes).
 * 3. Unlocks [WorkspaceLockCoordinator] into `UNLOCKED_USER_EDITABLE` (`releaseAfterAgentTurn`).
 */
class AbortAndUnlockCoordinator(
    private val lockCoordinator: WorkspaceLockCoordinator,
    private val sessionInspector: OpenCodeSqliteSessionInspector = OpenCodeSqliteSessionInspector(),
    private val haltActiveTurn: suspend () -> Boolean = { true },
) {
    suspend fun abortTurnSettleOrphansAndUnlock(
        transport: OpenCodeTransport,
        server: OpenCodeServer,
        sessionId: String,
        turnToken: TurnLockToken,
        inFlightOrphans: List<OrphanedToolSettlementItem>,
    ): Result<AbortAndUnlockResult> = runCatching {
        val haltedOk = haltActiveTurn()
        val settledCount = sessionInspector.settleOrphanedToolsViaApi(
            transport = transport,
            server = server,
            sessionId = sessionId,
            turnUuid = turnToken.turnUuid,
            orphans = inFlightOrphans,
        ).getOrThrow()
        lockCoordinator.releaseAfterAgentTurn(
            token = turnToken,
            terminalReason = TurnEndReason.HALTED_BY_USER,
        )
        AbortAndUnlockResult(
            orphanedToolsSettled = settledCount,
            haltedOk = haltedOk,
        )
    }
}

/**
 * Conflict resolution modal surfacing unresolved `workspace_conflicts` rows with Keep Internal /
 * Keep External / Manual Merge and orphan-safe `Abort & Unlock Files` (`§4.4.3`, `M19`).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExternalConflictResolutionModal(
    conflicts: List<WorkspaceConflictEntity>,
    onResolveConflict: (WorkspaceConflictEntity, ConflictResolutionChoice) -> Unit,
    onAbortAndUnlock: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = OpenCodeTheme.colors
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = colors.groupedCanvas,
        modifier = modifier.testTag("openvibe_conflict_resolution_modal"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "External Workspace Conflicts (${conflicts.size})",
                style = OpenCodeTextStyles.headline.copy(fontWeight = FontWeight.SemiBold),
                color = colors.strongText,
            )

            OutlinedButton(
                onClick = onAbortAndUnlock,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.destructive),
                border = BorderStroke(1.dp, colors.destructive.copy(alpha = 0.5f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                    .testTag("openvibe_conflict_abort_unlock_btn"),
            ) {
                Text("Abort & Unlock Files", style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold))
            }

            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                items(conflicts, key = { "${it.projectUuid}:${it.relativePath}:${it.conflictId}" }) { conflict ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = colors.groupedCard,
                        border = BorderStroke(1.dp, colors.border),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("openvibe_conflict_row_${conflict.relativePath}"),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            LtrCodeSubtree {
                                Text(
                                    text = conflict.relativePath,
                                    style = OpenCodeTextStyles.subheadline.copy(
                                        fontFamily = OpenCodeFonts.jetbrainsMono,
                                        fontWeight = FontWeight.SemiBold,
                                    ),
                                    color = colors.strongText,
                                )
                            }
                            Text(
                                text = "Backup: ${conflict.conflictBackupRelativePath}",
                                style = OpenCodeTextStyles.caption1,
                                color = colors.secondaryText,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                ConflictChoiceButton(
                                    label = "Keep Internal",
                                    tag = "keep_internal_${conflict.relativePath}",
                                    modifier = Modifier.weight(1f),
                                    onClick = { onResolveConflict(conflict, ConflictResolutionChoice.KEEP_INTERNAL) },
                                )
                                ConflictChoiceButton(
                                    label = "Keep External",
                                    tag = "keep_external_${conflict.relativePath}",
                                    modifier = Modifier.weight(1f),
                                    onClick = { onResolveConflict(conflict, ConflictResolutionChoice.KEEP_EXTERNAL) },
                                )
                                ConflictChoiceButton(
                                    label = "Merge",
                                    tag = "manual_merge_${conflict.relativePath}",
                                    modifier = Modifier.weight(1f),
                                    onClick = { onResolveConflict(conflict, ConflictResolutionChoice.MANUAL_MERGE) },
                                )
                            }
                        }
                    }
                }
            }

            TextButton(
                onClick = onDismiss,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP),
            ) {
                Text("Close", style = OpenCodeTextStyles.subheadline)
            }
        }
    }
}

@Composable
private fun ConflictChoiceButton(
    label: String,
    tag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    OutlinedButton(
        onClick = onClick,
        border = BorderStroke(1.dp, OpenCodeTheme.colors.border),
        contentPadding = PaddingValues(horizontal = 6.dp),
        modifier = modifier
            .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
            .testTag("openvibe_conflict_$tag"),
    ) {
        Text(label, style = OpenCodeTextStyles.caption2.copy(fontWeight = FontWeight.Medium), maxLines = 1)
    }
}
