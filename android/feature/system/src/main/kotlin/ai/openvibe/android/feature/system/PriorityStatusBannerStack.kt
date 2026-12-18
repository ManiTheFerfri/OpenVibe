// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.system

import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.feature.system.R
import ai.openvibe.android.ui.state.OpenVibeBannerPrioritizer
import ai.openvibe.android.ui.state.TopBannerAction
import ai.openvibe.android.ui.state.TopBannerActionStyle
import ai.openvibe.android.ui.state.TopBannerSeverity
import ai.openvibe.android.ui.state.TopBannerUiModel
import ai.openvibe.android.ui.state.UiHarnessConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.collections.immutable.ImmutableList

/**
 * Priority-capped 2-banner stack (`§4.1`, `M17`):
 * - Orders banners strictly by 5-tier severity (`LMKD` -> `NETWORK_OR_CONTEXT` -> `PENDING_APPROVAL`
 *   -> `THERMAL` -> `SAF_CONFLICT_OR_EXPORT`).
 * - Renders at most `MAX_VISIBLE_TOP_BANNERS` (`2`) banners simultaneously.
 * - Collapses 3rd+ notices into a `28.dp` summary pill (`"+N more system notices — Tap to view"`).
 * - Compacts all banners into a single `36.dp` strip when `isCompactImeOpen == true`.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PriorityStatusBannerStack(
    banners: ImmutableList<TopBannerUiModel>,
    isCompactImeOpen: Boolean,
    onAction: (TopBannerUiModel, TopBannerAction) -> Unit,
    onDismiss: ((TopBannerUiModel) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val partition = remember(banners) {
        OpenVibeBannerPrioritizer.partition(banners, UiHarnessConstants.MAX_VISIBLE_TOP_BANNERS)
    }
    if (partition.allSortedBanners.isEmpty()) return

    var showOverflowSheet by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .testTag("openvibe_priority_banner_stack"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (isCompactImeOpen) {
            val highest = partition.visibleBanners.first()
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = bannerBackground(highest.severity),
                border = BorderStroke(1.dp, bannerBorder(highest.severity)),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 36.dp)
                    .clickable { showOverflowSheet = true }
                    .testTag("openvibe_ime_compact_banner_strip"),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "${highest.title} (${partition.allSortedBanners.size})",
                        style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.SemiBold),
                        color = OpenCodeTheme.colors.strongText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = stringResource(R.string.openvibe_banners_ime_compact_strip, partition.allSortedBanners.size),
                        style = OpenCodeTextStyles.caption2,
                        color = OpenCodeTheme.colors.secondaryText,
                        maxLines = 1,
                    )
                }
            }
        } else {
            partition.visibleBanners.forEach { banner ->
                StatusBannerCard(
                    banner = banner,
                    onAction = { action -> onAction(banner, action) },
                    onDismiss = onDismiss?.let { dismiss -> { dismiss(banner) } },
                )
            }
            if (partition.collapsedBannerCount > 0) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = OpenCodeTheme.colors.groupedCard,
                    border = BorderStroke(1.dp, OpenCodeTheme.colors.border),
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 28.dp)
                        .heightIn(min = 28.dp)
                        .clickable { showOverflowSheet = true }
                        .testTag("openvibe_banner_overflow_pill"),
                ) {
                    Text(
                        text = stringResource(
                            R.string.openvibe_banners_overflow_pill,
                            partition.collapsedBannerCount,
                        ),
                        style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium),
                        color = OpenCodeTheme.colors.link,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }

    if (showOverflowSheet) {
        ModalBottomSheet(
            onDismissRequest = { showOverflowSheet = false },
            containerColor = OpenCodeTheme.colors.groupedCanvas,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(
                        R.string.openvibe_banners_overflow_title,
                        partition.allSortedBanners.size,
                    ),
                    style = OpenCodeTextStyles.headline.copy(fontWeight = FontWeight.SemiBold),
                    color = OpenCodeTheme.colors.strongText,
                )
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                ) {
                    items(partition.allSortedBanners, key = { it.id }) { banner ->
                        StatusBannerCard(
                            banner = banner,
                            onAction = { action ->
                                showOverflowSheet = false
                                onAction(banner, action)
                            },
                            onDismiss = onDismiss?.let { dismiss -> { dismiss(banner) } },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusBannerCard(
    banner: TopBannerUiModel,
    onAction: (TopBannerAction) -> Unit,
    onDismiss: (() -> Unit)?,
) {
    val colors = OpenCodeTheme.colors
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = bannerBackground(banner.severity),
        border = BorderStroke(1.dp, bannerBorder(banner.severity)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("openvibe_top_banner_${banner.id}"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = banner.title,
                style = OpenCodeTextStyles.subheadline.copy(fontWeight = FontWeight.SemiBold),
                color = colors.strongText,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (banner.detail.isNotBlank()) {
                Text(
                    text = banner.detail,
                    style = OpenCodeTextStyles.footnote,
                    color = colors.text,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (banner.actions.isNotEmpty() || onDismiss != null) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    banner.actions.forEach { action ->
                        val tint = when (action.style) {
                            TopBannerActionStyle.DESTRUCTIVE -> colors.destructive
                            TopBannerActionStyle.PRIMARY -> colors.accent
                            TopBannerActionStyle.SECONDARY -> colors.text
                        }
                        OutlinedButton(
                            onClick = { onAction(action) },
                            modifier = Modifier
                                .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                                .testTag("openvibe_banner_action_${banner.id}_${action.id}"),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = tint),
                            border = BorderStroke(1.dp, colors.border),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        ) {
                            Text(
                                text = action.label,
                                style = OpenCodeTextStyles.footnote.copy(fontWeight = FontWeight.Medium),
                                maxLines = 1,
                            )
                        }
                    }
                    if (onDismiss != null) {
                        TextButton(
                            onClick = onDismiss,
                            modifier = Modifier
                                .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                                .testTag("openvibe_banner_dismiss_${banner.id}"),
                        ) {
                            Text(
                                text = stringResource(R.string.openvibe_banners_dismiss),
                                style = OpenCodeTextStyles.footnote,
                                color = colors.secondaryText,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun bannerBackground(severity: TopBannerSeverity): Color {
    val colors = OpenCodeTheme.colors
    return when (severity) {
        TopBannerSeverity.LMKD_CRASH_RECOVERY -> colors.destructive.copy(alpha = 0.14f)
        TopBannerSeverity.NETWORK_OR_CONTEXT -> colors.signal.copy(alpha = 0.12f)
        TopBannerSeverity.PENDING_APPROVAL -> colors.accent.copy(alpha = 0.12f)
        TopBannerSeverity.THERMAL_WARNING -> Color(0xFFE65100).copy(alpha = 0.12f)
        TopBannerSeverity.SAF_CONFLICT_OR_EXPORT -> colors.groupedCard
    }
}

@Composable
private fun bannerBorder(severity: TopBannerSeverity): Color {
    val colors = OpenCodeTheme.colors
    return when (severity) {
        TopBannerSeverity.LMKD_CRASH_RECOVERY -> colors.destructive.copy(alpha = 0.45f)
        TopBannerSeverity.NETWORK_OR_CONTEXT -> colors.signal.copy(alpha = 0.40f)
        TopBannerSeverity.PENDING_APPROVAL -> colors.accent.copy(alpha = 0.40f)
        TopBannerSeverity.THERMAL_WARNING -> Color(0xFFE65100).copy(alpha = 0.40f)
        TopBannerSeverity.SAF_CONFLICT_OR_EXPORT -> colors.border
    }
}
