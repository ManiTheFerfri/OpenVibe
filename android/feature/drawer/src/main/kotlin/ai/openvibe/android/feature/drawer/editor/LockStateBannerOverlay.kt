// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.drawer.editor

import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.core.database.WorkspaceLockState
import ai.openvibe.android.ui.state.UiHarnessConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Displays lock status in the manual code editor & file drawer (`§4.4`, `M19`):
 * - During `LOCKED_AGENT_EXCLUSIVE`: renders 1-tap `Pause & Edit` + `Abort & Unlock` buttons.
 * - During `PAUSED_USER_EDITING`: reminds the user agent turn is paused and offers `Resume Agent`.
 */
@Composable
fun LockStateBannerOverlay(
    lockState: WorkspaceLockState,
    onPauseAndEdit: () -> Unit,
    onResumeAgent: () -> Unit,
    onAbortAndUnlock: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (lockState == WorkspaceLockState.UNLOCKED_USER_EDITABLE) return

    val colors = OpenCodeTheme.colors
    val isPaused = lockState == WorkspaceLockState.PAUSED_USER_EDITING
    val bgColor = if (isPaused) colors.signal.copy(alpha = 0.14f) else Color(0xFFE65100).copy(alpha = 0.14f)
    val borderColor = if (isPaused) colors.signal.copy(alpha = 0.45f) else Color(0xFFE65100).copy(alpha = 0.45f)

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = bgColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .testTag("openvibe_lock_state_banner_overlay"),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = when (lockState) {
                    WorkspaceLockState.PAUSED_USER_EDITING ->
                        "Paused for Manual Editing — Agent turn suspended cleanly"
                    WorkspaceLockState.LOCKED_AGENT_EXCLUSIVE ->
                        "Read-Only: Workspace locked while agent is executing"
                    WorkspaceLockState.FLUSHING_PRE_TURN_USER_EDITS,
                    WorkspaceLockState.FLUSHING_POST_TURN_SAF_SYNC,
                    -> "Workspace syncing SAF deltas (${lockState.name}) — Edits temporarily paused"
                    else -> "Workspace locked (${lockState.name})"
                },
                style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                color = colors.strongText,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (lockState == WorkspaceLockState.LOCKED_AGENT_EXCLUSIVE) {
                    OutlinedButton(
                        onClick = onPauseAndEdit,
                        border = BorderStroke(1.dp, colors.border),
                        contentPadding = PaddingValues(horizontal = 12.dp),
                        modifier = Modifier
                            .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                            .testTag("openvibe_pause_and_edit_btn"),
                    ) {
                        Text("Pause & Edit", style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium))
                    }
                    OutlinedButton(
                        onClick = onAbortAndUnlock,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.destructive),
                        border = BorderStroke(1.dp, colors.destructive.copy(alpha = 0.5f)),
                        contentPadding = PaddingValues(horizontal = 12.dp),
                        modifier = Modifier
                            .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                            .testTag("openvibe_abort_and_unlock_btn"),
                    ) {
                        Text("Abort & Unlock", style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium))
                    }
                } else if (lockState == WorkspaceLockState.PAUSED_USER_EDITING) {
                    OutlinedButton(
                        onClick = onResumeAgent,
                        border = BorderStroke(1.dp, colors.border),
                        contentPadding = PaddingValues(horizontal = 12.dp),
                        modifier = Modifier
                            .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                            .testTag("openvibe_resume_agent_btn"),
                    ) {
                        Text("Resume Agent", style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium))
                    }
                }
            }
        }
    }
}
