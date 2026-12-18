// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.transcript.openvibe

import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.ui.state.UiHarnessConstants
import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlinx.coroutines.delay

enum class ToolExecutionStatus {
    RUNNING,
    COMPLETED,
    FAILED,
    REJECTED,
}

@Immutable
data class ToolExecutionUiModel(
    val toolCallId: String,
    val toolName: String,
    val status: ToolExecutionStatus,
    val startedElapsedMs: Long,
    val fixedDurationMs: Long? = null,
    val latestStdoutLine: String? = null,
    val detailOutput: String? = null,
)

/**
 * Expandable tool execution card (`§4.1`, `M20`):
 * - Cleanly renders `shell`, `subagent`, `edit`, `read`, etc.
 * - Shows live ticking elapsed timer once running `> 2,000 ms` (`ELAPSED_TIMER_THRESHOLD_MS`) plus
 *   the latest `stdout` line inside a strict LTR code block.
 */
@Composable
fun ToolExecutionAccordionCard(
    tool: ToolExecutionUiModel,
    nowElapsedProvider: () -> Long = { SystemClock.elapsedRealtime() },
    modifier: Modifier = Modifier,
) {
    val colors = OpenCodeTheme.colors
    var expanded by remember(tool.toolCallId) { mutableStateOf(false) }
    var elapsedMs by remember(tool.toolCallId, tool.status, tool.startedElapsedMs, tool.fixedDurationMs) {
        mutableLongStateOf(
            tool.fixedDurationMs ?: (nowElapsedProvider() - tool.startedElapsedMs).coerceAtLeast(0L),
        )
    }

    LaunchedEffect(tool.toolCallId, tool.status, tool.startedElapsedMs) {
        if (tool.status == ToolExecutionStatus.RUNNING) {
            while (true) {
                elapsedMs = (nowElapsedProvider() - tool.startedElapsedMs).coerceAtLeast(0L)
                delay(250L)
            }
        } else if (tool.fixedDurationMs != null) {
            elapsedMs = tool.fixedDurationMs
        }
    }

    val badgeColor = when (tool.status) {
        ToolExecutionStatus.RUNNING -> colors.accent
        ToolExecutionStatus.COMPLETED -> Color(0xFF2E7D32)
        ToolExecutionStatus.FAILED, ToolExecutionStatus.REJECTED -> colors.destructive
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = colors.groupedCard,
        border = BorderStroke(1.dp, colors.border),
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
            .clickable { expanded = !expanded }
            .testTag("openvibe_tool_accordion_${tool.toolCallId}"),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                LtrCodeSubtree(Modifier.weight(1f)) {
                    Text(
                        text = tool.toolName,
                        style = OpenCodeTextStyles.subheadline.copy(
                            fontFamily = OpenCodeFonts.jetbrainsMono,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = colors.strongText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (elapsedMs > ELAPSED_TIMER_THRESHOLD_MS) {
                        LtrCodeSubtree {
                            Text(
                                text = String.format(Locale.US, "%.1fs", elapsedMs / 1000.0),
                                style = OpenCodeTextStyles.caption1.copy(fontFamily = OpenCodeFonts.jetbrainsMono),
                                color = colors.secondaryText,
                                modifier = Modifier.testTag("openvibe_tool_elapsed_${tool.toolCallId}"),
                            )
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = badgeColor.copy(alpha = 0.14f),
                    ) {
                        Text(
                            text = tool.status.name,
                            style = OpenCodeTextStyles.caption2.copy(fontWeight = FontWeight.SemiBold),
                            color = badgeColor,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        )
                    }
                }
            }

            if (!tool.latestStdoutLine.isNullOrBlank()) {
                LtrCodeSubtree {
                    Text(
                        text = tool.latestStdoutLine,
                        style = OpenCodeTextStyles.caption1.copy(fontFamily = OpenCodeFonts.jetbrainsMono),
                        color = colors.secondaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("openvibe_tool_stdout_line_${tool.toolCallId}"),
                    )
                }
            }

            AnimatedVisibility(visible = expanded && !tool.detailOutput.isNullOrBlank()) {
                LtrCodeSubtree {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = colors.codeBand,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = tool.detailOutput.orEmpty(),
                            style = OpenCodeTextStyles.caption1.copy(fontFamily = OpenCodeFonts.jetbrainsMono),
                            color = colors.text,
                            modifier = Modifier
                                .padding(10.dp)
                                .testTag("openvibe_tool_detail_${tool.toolCallId}"),
                        )
                    }
                }
            }
        }
    }
}

const val ELAPSED_TIMER_THRESHOLD_MS: Long = 2_000L
