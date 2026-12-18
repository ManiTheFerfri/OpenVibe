// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.drawer.editor

import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.core.database.WorkspaceLockState
import ai.openvibe.android.ui.state.UiHarnessConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Lock-gated 8-tab manual code editor (`§4.4`, `M19`):
 * - Sets `readOnly = !isManualEditPermitted` dynamically from [lockState].
 * - Supports 1-tap `Pause & Edit` + `Abort & Unlock` via [LockStateBannerOverlay].
 * - Enforces strict `LayoutDirection.Ltr`, `JetBrains Mono`, pinch-zoom `10..22.sp`, and isolates
 *   horizontal code pan from parent tab swipes via [NestedScrollConnection].
 */
@Composable
fun ManualCodeEditorScreen(
    openTabs: List<OpenCodeTabState>,
    activeTabPath: String?,
    lockState: WorkspaceLockState,
    noticeMessage: String? = null,
    onSelectTab: (String) -> Unit,
    onCloseTab: (String) -> Unit,
    onContentChanged: (relativePath: String, content: String) -> Unit,
    onSaveTab: (relativePath: String) -> Unit,
    onFontSizeChanged: (relativePath: String, fontSizeSp: Float) -> Unit,
    onPauseAndEdit: () -> Unit,
    onResumeAgent: () -> Unit,
    onAbortAndUnlock: () -> Unit,
    onDismissNotice: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val colors = OpenCodeTheme.colors
    val isManualEditPermitted =
        lockState == WorkspaceLockState.UNLOCKED_USER_EDITABLE ||
            lockState == WorkspaceLockState.PAUSED_USER_EDITING
    val activeTab = openTabs.firstOrNull { it.relativePath == activeTabPath } ?: openTabs.firstOrNull()

    val horizontalScrollBlocker = remember {
        object : NestedScrollConnection {
            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset = Offset(x = available.x, y = 0f)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.canvas)
            .testTag("openvibe_manual_code_editor_screen"),
    ) {
        if (!noticeMessage.isNullOrBlank()) {
            Surface(
                color = colors.destructive.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, colors.destructive.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 4.dp)
                    .testTag("openvibe_editor_notice_banner"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = noticeMessage,
                        style = OpenCodeTextStyles.caption1,
                        color = colors.destructive,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = onDismissNotice,
                        modifier = Modifier.heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP),
                    ) {
                        Text("OK", style = OpenCodeTextStyles.caption1)
                    }
                }
            }
        }

        LockStateBannerOverlay(
            lockState = lockState,
            onPauseAndEdit = onPauseAndEdit,
            onResumeAgent = onResumeAgent,
            onAbortAndUnlock = onAbortAndUnlock,
        )

        // Strict LTR 8-tab strip with dirty dot indicator
        LtrCodeSubtree {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 8.dp, vertical = 4.dp)
                    .testTag("openvibe_editor_tab_strip"),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                openTabs.forEach { tab ->
                    val selected = tab.relativePath == activeTab?.relativePath
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = if (selected) colors.groupedCard else colors.groupedCanvas,
                        border = BorderStroke(1.dp, if (selected) colors.accent else colors.border),
                        modifier = Modifier
                            .defaultMinSize(minHeight = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                            .clickable { onSelectTab(tab.relativePath) }
                            .testTag("openvibe_editor_tab_${tab.relativePath}"),
                    ) {
                        Row(
                            modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val title = tab.relativePath.substringAfterLast('/')
                            Text(
                                text = if (tab.isDirty) "● $title" else title,
                                style = OpenCodeTextStyles.caption1.copy(
                                    fontFamily = OpenCodeFonts.jetbrainsMono,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                ),
                                color = if (selected) colors.strongText else colors.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            TextButton(
                                onClick = { onCloseTab(tab.relativePath) },
                                contentPadding = PaddingValues(horizontal = 6.dp),
                                modifier = Modifier
                                    .defaultMinSize(
                                        minWidth = UiHarnessConstants.MIN_TOUCH_TARGET_DP,
                                        minHeight = UiHarnessConstants.MIN_TOUCH_TARGET_DP,
                                    )
                                    .testTag("openvibe_editor_close_tab_${tab.relativePath}"),
                            ) {
                                Text("×", style = OpenCodeTextStyles.subheadline)
                            }
                        }
                    }
                }
            }
        }

        if (activeTab == null) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .testTag("openvibe_editor_empty_state"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Select a file from the workspace tree to view or edit.",
                    style = OpenCodeTextStyles.body,
                    color = colors.secondaryText,
                )
            }
        } else {
            // Active file header + manual Save button (`>= 48.dp`)
            LtrCodeSubtree {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = activeTab.relativePath,
                        style = OpenCodeTextStyles.caption1.copy(fontFamily = OpenCodeFonts.jetbrainsMono),
                        color = colors.secondaryText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        onClick = { onSaveTab(activeTab.relativePath) },
                        enabled = isManualEditPermitted && activeTab.isDirty,
                        border = BorderStroke(1.dp, colors.border),
                        contentPadding = PaddingValues(horizontal = 12.dp),
                        modifier = Modifier
                            .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                            .testTag("openvibe_editor_save_btn"),
                    ) {
                        Text("Save", style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium))
                    }
                }
            }

            val latestFontSize by rememberUpdatedState(activeTab.fontSizeSp)
            LtrCodeSubtree(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(colors.codeBand)
                    .pointerInput(activeTab.relativePath) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            do {
                                val event = awaitPointerEvent()
                                val pressedCount = event.changes.count { it.pressed }
                                if (pressedCount >= 2) {
                                    val zoom = event.calculateZoom()
                                    if (zoom != 1.0f) {
                                        onFontSizeChanged(activeTab.relativePath, latestFontSize * zoom)
                                        event.changes.forEach { it.consume() }
                                    }
                                }
                            } while (event.changes.any { it.pressed })
                        }
                    },
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .nestedScroll(horizontalScrollBlocker)
                        .verticalScroll(rememberScrollState())
                        .horizontalScroll(rememberScrollState())
                        .padding(12.dp),
                ) {
                    BasicTextField(
                        value = activeTab.content,
                        onValueChange = { updated ->
                            if (isManualEditPermitted) {
                                onContentChanged(activeTab.relativePath, updated)
                            }
                        },
                        readOnly = !isManualEditPermitted,
                        textStyle = TextStyle(
                            fontFamily = OpenCodeFonts.jetbrainsMono,
                            fontSize = activeTab.fontSizeSp.sp,
                            lineHeight = (activeTab.fontSizeSp * 1.45f).sp,
                            color = colors.text,
                        ),
                        cursorBrush = SolidColor(colors.accent),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("openvibe_editor_text_field"),
                    )
                }
            }
        }
    }
}
