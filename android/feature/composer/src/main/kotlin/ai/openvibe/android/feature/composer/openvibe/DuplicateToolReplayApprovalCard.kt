// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.composer.openvibe

import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.network.proxy.DuplicateToolHoldRequest
import ai.openvibe.android.network.proxy.HostResilienceInterceptor
import ai.openvibe.android.ui.state.UiHarnessConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.focusable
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Thumb-zone duplicate mutating tool replay guard wired directly to
 * [HostResilienceInterceptor.resolveDuplicateToolHold] (`§4.2.4`, `M20`).
 */
@Composable
fun DuplicateToolReplayApprovalCard(
    hold: DuplicateToolHoldRequest,
    interceptor: HostResilienceInterceptor? = null,
    onDecision: (turnUuid: String, toolCallId: String, approved: Boolean) -> Unit = { _, _, _ -> },
    modifier: Modifier = Modifier,
) {
    val colors = OpenCodeTheme.colors
    val skipFocusRequester = remember(hold.toolCallId) { FocusRequester() }

    LaunchedEffect(hold.toolCallId) {
        runCatching { skipFocusRequester.requestFocus() }
    }

    fun dispatchDecision(approved: Boolean) {
        interceptor?.resolveDuplicateToolHold(hold.turnUuid, hold.toolCallId, approved)
        onDecision(hold.turnUuid, hold.toolCallId, approved)
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = colors.groupedCard,
        border = BorderStroke(1.5.dp, colors.destructive.copy(alpha = 0.55f)),
        modifier = modifier
            .fillMaxWidth()
            .testTag("openvibe_duplicate_tool_card_${hold.toolCallId}"),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Duplicate Mutating Tool Detected · ${hold.toolName}",
                style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                color = colors.strongText,
            )
            LtrCodeSubtree {
                val targetLine = hold.targetRelativePaths.joinToString(", ").ifBlank { hold.sanitizedArgumentsJson }
                Text(
                    text = targetLine,
                    style = OpenCodeTextStyles.caption1.copy(fontFamily = OpenCodeFonts.jetbrainsMono),
                    color = colors.secondaryText,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { dispatchDecision(approved = false) },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.destructive),
                    border = BorderStroke(1.5.dp, colors.destructive.copy(alpha = 0.65f)),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                        .focusRequester(skipFocusRequester)
                        .focusable()
                        .testTag("openvibe_duplicate_skip_btn_${hold.toolCallId}"),
                ) {
                    Text("Skip Replay", style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.SemiBold))
                }
                OutlinedButton(
                    onClick = { dispatchDecision(approved = true) },
                    border = BorderStroke(1.dp, colors.border),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                        .testTag("openvibe_duplicate_approve_btn_${hold.toolCallId}"),
                ) {
                    Text("Approve Replay", style = OpenCodeTextStyles.caption1)
                }
            }
        }
    }
}
