// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.system.banners

import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.feature.system.R
import ai.openvibe.android.ui.state.NetworkResilienceUiState
import ai.openvibe.android.ui.state.UiHarnessConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale

/**
 * Network backoff & frozen-turn status banner (`§4.1`, `M21`).
 *
 * Surfaces bounded exponential-backoff retry progress (`RetryingCountdown`) and offline frozen
 * snapshot controls (`FrozenConnectionLost`) with `>= 48.dp` thumb-reachable buttons (`Retry`,
 * `Pause & Edit`, `Abort & Unlock`).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NetworkBackoffAndFreezeBanner(
    state: NetworkResilienceUiState,
    onRetryNow: () -> Unit,
    onPauseAndEdit: () -> Unit,
    onAbortAndUnlock: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (state is NetworkResilienceUiState.Hidden) return

    val colors = OpenCodeTheme.colors
    val isFrozen = state is NetworkResilienceUiState.FrozenConnectionLost
    val accent = if (isFrozen) colors.signal else colors.accent

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = accent.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.42f)),
        modifier = modifier
            .fillMaxWidth()
            .testTag("openvibe_network_resilience_banner"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            when (state) {
                is NetworkResilienceUiState.RetryingCountdown -> {
                    Text(
                        text = stringResource(
                            R.string.openvibe_net_retrying_title,
                            state.attempt,
                            state.maxAttempts,
                            state.secondsRemaining,
                        ),
                        style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.strongText,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val detailText = buildString {
                        append(state.faultReason)
                        if (state.isCaptivePortal) {
                            append(" — ")
                        }
                    }
                    Text(
                        text = if (state.isCaptivePortal) {
                            detailText + stringResource(R.string.openvibe_net_captive_hint)
                        } else {
                            state.faultReason
                        },
                        style = OpenCodeTextStyles.footnote,
                        color = colors.text,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                is NetworkResilienceUiState.FrozenConnectionLost -> {
                    Text(
                        text = stringResource(
                            R.string.openvibe_net_frozen_title,
                            formatByteCount(state.snapshotBytes),
                        ),
                        style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.strongText,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (state.lastErrorSummary.isNotBlank()) {
                        Text(
                            text = state.lastErrorSummary,
                            style = OpenCodeTextStyles.footnote,
                            color = colors.text,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                NetworkResilienceUiState.Hidden -> Unit
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                BannerActionButton(
                    label = stringResource(R.string.openvibe_net_retry_now),
                    tint = colors.accent,
                    tag = "openvibe_network_retry_btn",
                    onClick = onRetryNow,
                )
                if (isFrozen) {
                    BannerActionButton(
                        label = stringResource(R.string.openvibe_net_pause_edit),
                        tint = colors.text,
                        tag = "openvibe_network_pause_edit_btn",
                        onClick = onPauseAndEdit,
                    )
                }
                BannerActionButton(
                    label = stringResource(R.string.openvibe_net_abort_unlock),
                    tint = colors.destructive,
                    tag = "openvibe_network_abort_btn",
                    onClick = onAbortAndUnlock,
                )
            }
        }
    }
}

@Composable
internal fun BannerActionButton(
    label: String,
    tint: androidx.compose.ui.graphics.Color,
    tag: String,
    onClick: () -> Unit,
) {
    val colors = OpenCodeTheme.colors
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier
            .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
            .testTag(tag),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = tint),
        border = BorderStroke(1.dp, colors.border),
        shape = RoundedCornerShape(10.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(
            text = label,
            style = OpenCodeTextStyles.footnote.copy(fontWeight = FontWeight.Medium),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun formatByteCount(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    return String.format(Locale.US, "%.1f MB", mb)
}
