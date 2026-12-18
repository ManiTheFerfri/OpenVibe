// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.app

import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.core.database.WorkspaceConflictEntity
import ai.openvibe.android.core.database.WorkspaceLockState
import ai.openvibe.android.feature.drawer.conflict.ExternalConflictResolutionModal
import ai.openvibe.android.feature.drawer.editor.ManualCodeEditorScreen
import ai.openvibe.android.feature.drawer.editor.OpenCodeTabState
import ai.openvibe.android.feature.drawer.tree.WorkspaceFileTreeDrawer
import ai.openvibe.android.feature.drawer.tree.WorkspaceTreeNodeUi
import ai.openvibe.android.feature.transcript.diff.SideBySideAndUnifiedDiffViewer
import ai.openvibe.android.ui.state.FileDrawerBadgeKind
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.printToLog
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class M19EditorDrawerAndDiffInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun lockGatedEditorShowsLockBannerSaveDisabledAndAllowsPauseAndEdit() {
        var lockState by mutableStateOf(WorkspaceLockState.LOCKED_AGENT_EXCLUSIVE)
        composeRule.setContent {
            OpenCodeTheme {
                ManualCodeEditorScreen(
                    openTabs = listOf(
                        OpenCodeTabState(
                            projectUuid = "p1",
                            relativePath = "src/App.kt",
                            content = "fun main() {}",
                            savedDiskContent = "fun main() {}",
                        ),
                    ),
                    activeTabPath = "src/App.kt",
                    lockState = lockState,
                    onSelectTab = {},
                    onCloseTab = {},
                    onContentChanged = { _, _ -> },
                    onSaveTab = {},
                    onFontSizeChanged = { _, _ -> },
                    onPauseAndEdit = { lockState = WorkspaceLockState.PAUSED_USER_EDITING },
                    onResumeAgent = { lockState = WorkspaceLockState.LOCKED_AGENT_EXCLUSIVE },
                    onAbortAndUnlock = { lockState = WorkspaceLockState.UNLOCKED_USER_EDITABLE },
                )
            }
        }

        composeRule.onNodeWithTag("openvibe_lock_state_banner_overlay").assertIsDisplayed()
        composeRule.onNodeWithTag("openvibe_editor_save_btn").assertIsNotEnabled()
        composeRule.onNodeWithTag("openvibe_pause_and_edit_btn").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("openvibe_resume_agent_btn").assertIsDisplayed()
    }

    @Test
    fun fileTreeRendersAllFiveBadgesAndDisablesMutationsWhileLocked() {
        val nodes = listOf(
            WorkspaceTreeNodeUi("src/A.kt", "A.kt", false, 0, FileDrawerBadgeKind.WRITING),
            WorkspaceTreeNodeUi("src/B.kt", "B.kt", false, 0, FileDrawerBadgeKind.READING),
            WorkspaceTreeNodeUi("src/C.kt", "C.kt", false, 0, FileDrawerBadgeKind.MODIFIED),
            WorkspaceTreeNodeUi("src/D.kt", "D.kt", false, 0, FileDrawerBadgeKind.CONFLICT),
            WorkspaceTreeNodeUi("node_modules", "node_modules", true, 0, FileDrawerBadgeKind.INTERNAL_ONLY),
        )
        composeRule.setContent {
            OpenCodeTheme {
                WorkspaceFileTreeDrawer(
                    nodes = nodes,
                    lockState = WorkspaceLockState.LOCKED_AGENT_EXCLUSIVE,
                    onSelectFile = {},
                    onContextAction = { _, _ -> },
                )
            }
        }

        composeRule.onNodeWithTag("openvibe_tree_action_new_file").assertIsNotEnabled()
        composeRule.onNodeWithTag("openvibe_tree_locked_hint").assertIsDisplayed()
        composeRule.onRoot(useUnmergedTree = true).printToLog("M19_TREE")
        composeRule.onNodeWithTag("openvibe_file_badge_writing", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("openvibe_file_badge_reading", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("openvibe_file_badge_modified", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("openvibe_file_badge_conflict", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("openvibe_file_badge_internal_only", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun diffViewerTripsLargeFileCardAndConflictModalInvokesAbortAndUnlock() {
        val singleLongLine = "minified_js_".repeat(500)
        var showConflictModal by mutableStateOf(false)
        var abortTriggered by mutableStateOf(false)
        val conflict = WorkspaceConflictEntity(
            projectUuid = "p1",
            relativePath = "bundle.min.js",
            conflictBackupRelativePath = ".openvibe/conflicts/bundle.min.js.bak",
            detectedAtEpochMs = 1_000L,
            agentSha256 = ByteArray(32) { 1 },
            externalSafSha256 = ByteArray(32) { 2 },
        )

        composeRule.setContent {
            OpenCodeTheme {
                SideBySideAndUnifiedDiffViewer(
                    relativePath = "bundle.min.js",
                    beforeText = "old\n",
                    afterText = "$singleLongLine\n",
                )
                if (showConflictModal) {
                    ExternalConflictResolutionModal(
                        conflicts = listOf(conflict),
                        onResolveConflict = { _, _ -> },
                        onAbortAndUnlock = { abortTriggered = true },
                        onDismiss = { showConflictModal = false },
                    )
                }
            }
        }

        composeRule.onNodeWithTag("openvibe_diff_large_file_card").assertIsDisplayed()
        composeRule.onNodeWithTag("openvibe_diff_preview_200_btn").performClick()
        composeRule.onNodeWithTag("openvibe_diff_lines_list").assertIsDisplayed()

        showConflictModal = true
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("openvibe_conflict_resolution_modal").assertIsDisplayed()
        composeRule.onNodeWithTag("openvibe_conflict_abort_unlock_btn").performClick()
        assertTrue(abortTriggered)
    }
}
