// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.system.banners

import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.feature.system.R
import ai.openvibe.android.recovery.LmkdRecoverySnapshot
import ai.openvibe.android.recovery.LmkdRecoveryState
import ai.openvibe.android.ui.state.UiHarnessConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * Zone-1 `lmkd` crash forensics & WAL recovery gate banner (`§5.2`–`§5.4`, `M21`).
 *
 * Enforces `SRV-07` fail-closed approval for interrupted shell/subagent commands
 * (`AWAITING_USER_SHELL_RECOVERY_APPROVAL`), large/secret file review (`NEEDS_USER_FILE_REVIEW`),
 * memory step-down reboot progress, and poison-pill loop halt controls.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LmkdCrashRecoveryBanner(
    snapshot: LmkdRecoverySnapshot,
    onApproveShellRecovery: () -> Unit,
    onApproveFileReview: () -> Unit,
    onManualResume: () -> Unit,
    onAbortRecovery: () -> Unit,
    modifier: Modifier = Modifier,
    onReviewDiffFile: ((String) -> Unit)? = null,
) {
    if (snapshot.state == LmkdRecoveryState.MONITORING_HEALTHY) return

    val colors = OpenCodeTheme.colors
    val isUrgent = snapshot.state == LmkdRecoveryState.AWAITING_USER_SHELL_RECOVERY_APPROVAL ||
        snapshot.state == LmkdRecoveryState.NEEDS_USER_FILE_REVIEW ||
        snapshot.state == LmkdRecoveryState.AWAITING_MANUAL_USER_RESUME_OR_HALTED_LOOP
    val accent = if (isUrgent) colors.destructive else colors.accent

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = accent.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f)),
        modifier = modifier
            .fillMaxWidth()
            .testTag("openvibe_lmkd_recovery_banner"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (snapshot.state) {
                LmkdRecoveryState.MONITORING_HEALTHY -> Unit

                LmkdRecoveryState.COLLECTING_FORENSICS -> {
                    Text(
                        text = stringResource(R.string.openvibe_lmkd_collecting_title),
                        style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.strongText,
                    )
                    Text(
                        text = stringResource(R.string.openvibe_lmkd_collecting_detail),
                        style = OpenCodeTextStyles.footnote,
                        color = colors.text,
                    )
                }

                LmkdRecoveryState.SCRUBBING_WORKSPACE_AND_SQLITE -> {
                    Text(
                        text = stringResource(R.string.openvibe_lmkd_scrubbing_title),
                        style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.strongText,
                    )
                    Text(
                        text = stringResource(R.string.openvibe_lmkd_scrubbing_detail),
                        style = OpenCodeTextStyles.footnote,
                        color = colors.text,
                    )
                }

                LmkdRecoveryState.AWAITING_USER_SHELL_RECOVERY_APPROVAL -> {
                    Text(
                        text = stringResource(R.string.openvibe_lmkd_shell_approval_title),
                        style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.strongText,
                    )
                    Text(
                        text = stringResource(R.string.openvibe_lmkd_shell_approval_detail),
                        style = OpenCodeTextStyles.footnote,
                        color = colors.text,
                    )
                    val shellTools = snapshot.auditResult?.interruptedShellTools.orEmpty()
                    if (shellTools.isNotEmpty()) {
                        Text(
                            text = shellTools.joinToString("\n") { tool ->
                                "• ${tool.toolName}: ${tool.sanitizedArgumentsJson}"
                            },
                            style = OpenCodeTextStyles.footnote.copy(fontFamily = OpenCodeFonts.jetbrainsMono),
                            color = colors.strongText,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("openvibe_lmkd_interrupted_shell_list"),
                        )
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        BannerActionButton(
                            label = stringResource(R.string.openvibe_lmkd_approve_shell),
                            tint = colors.accent,
                            tag = "openvibe_lmkd_approve_shell_btn",
                            onClick = onApproveShellRecovery,
                        )
                        BannerActionButton(
                            label = stringResource(R.string.openvibe_lmkd_abort),
                            tint = colors.destructive,
                            tag = "openvibe_lmkd_abort_btn",
                            onClick = onAbortRecovery,
                        )
                    }
                }

                LmkdRecoveryState.NEEDS_USER_FILE_REVIEW -> {
                    val files = buildList {
                        snapshot.auditResult?.reviewRequiredFiles?.let(::addAll)
                        snapshot.auditResult?.modifiedFilesSinceToolStart?.let(::addAll)
                    }.distinct()
                    Text(
                        text = stringResource(R.string.openvibe_lmkd_file_review_title, files.size),
                        style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.strongText,
                    )
                    Text(
                        text = stringResource(R.string.openvibe_lmkd_file_review_detail),
                        style = OpenCodeTextStyles.footnote,
                        color = colors.text,
                    )
                    files.take(5).forEach { relPath ->
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = colors.groupedCard,
                            border = BorderStroke(1.dp, colors.border),
                            modifier = Modifier
                                .fillMaxWidth()
                                .let { base ->
                                    if (onReviewDiffFile != null) {
                                        base.heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                                            .clickable { onReviewDiffFile(relPath) }
                                    } else {
                                        base
                                    }
                                },
                        ) {
                            Text(
                                text = relPath,
                                style = OpenCodeTextStyles.footnote.copy(fontFamily = OpenCodeFonts.jetbrainsMono),
                                color = colors.strongText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                            )
                        }
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        BannerActionButton(
                            label = stringResource(R.string.openvibe_lmkd_approve_files),
                            tint = colors.accent,
                            tag = "openvibe_lmkd_approve_files_btn",
                            onClick = onApproveFileReview,
                        )
                        BannerActionButton(
                            label = stringResource(R.string.openvibe_lmkd_abort),
                            tint = colors.destructive,
                            tag = "openvibe_lmkd_abort_btn",
                            onClick = onAbortRecovery,
                        )
                    }
                }

                LmkdRecoveryState.REBOOTING_DAEMON_AND_RESUMING -> {
                    val percent = (snapshot.ramStepDownFactor * 100.0).roundToInt()
                    Text(
                        text = stringResource(R.string.openvibe_lmkd_rebooting_title),
                        style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.strongText,
                    )
                    Text(
                        text = stringResource(R.string.openvibe_lmkd_rebooting_detail, percent),
                        style = OpenCodeTextStyles.footnote,
                        color = colors.text,
                    )
                }

                LmkdRecoveryState.AWAITING_MANUAL_USER_RESUME_OR_HALTED_LOOP -> {
                    Text(
                        text = stringResource(
                            R.string.openvibe_lmkd_halted_title,
                            snapshot.attemptsForCause.coerceAtLeast(1),
                        ),
                        style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.strongText,
                    )
                    val reason = snapshot.haltedReason
                        ?: snapshot.poisonCauseDescription
                        ?: ""
                    if (reason.isNotBlank()) {
                        Text(
                            text = reason,
                            style = OpenCodeTextStyles.footnote,
                            color = colors.text,
                            maxLines = 4,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        BannerActionButton(
                            label = stringResource(R.string.openvibe_lmkd_manual_resume),
                            tint = colors.accent,
                            tag = "openvibe_lmkd_manual_resume_btn",
                            onClick = onManualResume,
                        )
                        BannerActionButton(
                            label = stringResource(R.string.openvibe_lmkd_abort),
                            tint = colors.destructive,
                            tag = "openvibe_lmkd_abort_btn",
                            onClick = onAbortRecovery,
                        )
                    }
                }
            }
        }
    }
}
