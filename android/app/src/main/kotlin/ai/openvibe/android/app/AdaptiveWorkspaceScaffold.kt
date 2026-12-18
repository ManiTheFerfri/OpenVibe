// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.app

import ai.opencode.app.R
import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeIcon
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.core.ui.SFSymbol
import ai.openvibe.android.feature.system.EngineTelemetryTopBar
import ai.openvibe.android.feature.system.PriorityStatusBannerStack
import ai.openvibe.android.ui.state.OpenVibeWorkspaceUiState
import ai.openvibe.android.ui.state.TopBannerAction
import ai.openvibe.android.ui.state.TopBannerUiModel
import ai.openvibe.android.ui.state.UiHarnessConstants
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.collections.immutable.ImmutableList

enum class WorkspaceTab {
    TIMELINE,
    CODE_AND_DIFFS,
    TERMINAL,
    PREVIEW,
}

/**
 * Adaptive Material 3 workspace scaffold (`§4.1`, `§4.2`, `M17`):
 * - `Compact` phone posture (`width < 600.dp || height < 480.dp`): bottom `NavigationBar` +
 *   compact `36.dp` IME banner mode.
 * - `Expanded` tablet / unfolded posture (`width >= 600.dp && height >= 480.dp`):
 *   `NavigationRail` + split-pane side workspace inspector beside primary timeline.
 * - Enforces predictive back return from `Code & Diffs` / `Live Terminal` / `Preview` to
 *   `Agent Timeline`.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AdaptiveWorkspaceScaffold(
    workspaceUiState: OpenVibeWorkspaceUiState,
    banners: ImmutableList<TopBannerUiModel>,
    selectedTab: WorkspaceTab,
    onSelectTab: (WorkspaceTab) -> Unit,
    onBannerAction: (TopBannerUiModel, TopBannerAction) -> Unit,
    onBannerDismiss: ((TopBannerUiModel) -> Unit)? = null,
    onOpenDrawer: (() -> Unit)? = null,
    onOpenProjectSwitcher: () -> Unit,
    onOpenSettings: (() -> Unit)? = null,
    isImeVisibleOverride: Boolean? = null,
    sideInspectorPane: (@Composable () -> Unit)? = null,
    timelineContent: @Composable () -> Unit,
    codeDiffsContent: @Composable () -> Unit,
    terminalContent: @Composable () -> Unit,
    previewContent: @Composable () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = OpenCodeTheme.colors
    BackHandler(enabled = selectedTab != WorkspaceTab.TIMELINE) {
        onSelectTab(WorkspaceTab.TIMELINE)
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .testTag("openvibe_adaptive_workspace_scaffold"),
    ) {
        val isExpanded = maxWidth >= 600.dp && maxHeight >= 480.dp
        val imeOpen = isImeVisibleOverride ?: (!isExpanded && WindowInsets.isImeVisible)

        val tabContent: @Composable (Modifier) -> Unit = { contentModifier ->
            Box(modifier = contentModifier) {
                when (selectedTab) {
                    WorkspaceTab.TIMELINE -> timelineContent()
                    WorkspaceTab.CODE_AND_DIFFS -> LtrCodeSubtree(Modifier.fillMaxSize()) {
                        codeDiffsContent()
                    }
                    WorkspaceTab.TERMINAL -> LtrCodeSubtree(Modifier.fillMaxSize()) {
                        terminalContent()
                    }
                    WorkspaceTab.PREVIEW -> LtrCodeSubtree(Modifier.fillMaxSize()) {
                        previewContent()
                    }
                }
            }
        }

        if (isExpanded) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("openvibe_scaffold_expanded_split"),
            ) {
                NavigationRail(
                    containerColor = colors.groupedCanvas,
                    contentColor = colors.text,
                    modifier = Modifier.fillMaxHeight(),
                ) {
                    WorkspaceTab.entries.forEach { tab ->
                        NavigationRailItem(
                            selected = selectedTab == tab,
                            onClick = { onSelectTab(tab) },
                            icon = { TabIcon(tab) },
                            label = {
                                Text(
                                    text = tabLabel(tab),
                                    style = OpenCodeTextStyles.caption2,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("openvibe_nav_tab_${tab.name.lowercase()}"),
                        )
                    }
                }
                VerticalDivider(color = colors.rowDivider)
                Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    EngineTelemetryTopBar(
                        uiState = workspaceUiState,
                        onOpenDrawer = onOpenDrawer,
                        onOpenProjectSwitcher = onOpenProjectSwitcher,
                        onOpenSettings = onOpenSettings,
                    )
                    PriorityStatusBannerStack(
                        banners = banners,
                        isCompactImeOpen = imeOpen,
                        onAction = onBannerAction,
                        onDismiss = onBannerDismiss,
                    )
                    Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        tabContent(Modifier.weight(1f).fillMaxHeight())
                        if (sideInspectorPane != null && selectedTab == WorkspaceTab.TIMELINE) {
                            VerticalDivider(color = colors.rowDivider)
                            Surface(
                                color = colors.groupedCanvas,
                                border = BorderStroke(0.5.dp, colors.rowDivider),
                                modifier = Modifier
                                    .width(300.dp)
                                    .fillMaxHeight()
                                    .testTag("openvibe_expanded_inspector_pane"),
                            ) {
                                LtrCodeSubtree(Modifier.fillMaxSize()) {
                                    sideInspectorPane()
                                }
                            }
                        }
                    }
                }
            }
        } else {
            Scaffold(
                containerColor = colors.canvas,
                topBar = {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        EngineTelemetryTopBar(
                            uiState = workspaceUiState,
                            onOpenDrawer = onOpenDrawer,
                            onOpenProjectSwitcher = onOpenProjectSwitcher,
                            onOpenSettings = onOpenSettings,
                        )
                        PriorityStatusBannerStack(
                            banners = banners,
                            isCompactImeOpen = imeOpen,
                            onAction = onBannerAction,
                            onDismiss = onBannerDismiss,
                        )
                    }
                },
                bottomBar = {
                    NavigationBar(
                        containerColor = colors.groupedCanvas,
                        contentColor = colors.text,
                        modifier = Modifier.testTag("openvibe_compact_bottom_nav"),
                    ) {
                        WorkspaceTab.entries.forEach { tab ->
                            NavigationBarItem(
                                selected = selectedTab == tab,
                                onClick = { onSelectTab(tab) },
                                icon = { TabIcon(tab) },
                                label = {
                                    Text(
                                        text = tabLabel(tab),
                                        style = OpenCodeTextStyles.caption2,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                modifier = Modifier
                                    .defaultMinSize(minHeight = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                                    .testTag("openvibe_nav_tab_${tab.name.lowercase()}"),
                            )
                        }
                    }
                },
                modifier = Modifier
                    .fillMaxSize()
                    .imePadding()
                    .testTag("openvibe_scaffold_compact"),
            ) { innerPadding ->
                tabContent(
                    Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
                )
            }
        }
    }
}

@Composable
private fun TabIcon(tab: WorkspaceTab) {
    val symbol = when (tab) {
        WorkspaceTab.TIMELINE -> SFSymbol.BubbleLeftAndBubbleRight
        WorkspaceTab.CODE_AND_DIFFS -> SFSymbol.ChevronLeftForwardslashChevronRight
        WorkspaceTab.TERMINAL -> SFSymbol.AppleTerminal
        WorkspaceTab.PREVIEW -> SFSymbol.Safari
    }
    OpenCodeIcon(symbol = symbol, contentDescription = tabLabel(tab))
}

@Composable
private fun tabLabel(tab: WorkspaceTab): String = when (tab) {
    WorkspaceTab.TIMELINE -> stringResource(R.string.openvibe_tab_timeline)
    WorkspaceTab.CODE_AND_DIFFS -> stringResource(R.string.openvibe_tab_code_diffs)
    WorkspaceTab.TERMINAL -> stringResource(R.string.openvibe_tab_terminal)
    WorkspaceTab.PREVIEW -> stringResource(R.string.openvibe_tab_preview)
}
