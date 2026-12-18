// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.app

import ai.opencode.core.ui.OpenCodeTheme
import ai.opencode.server.model.OpenCodePermissionReply
import ai.opencode.server.model.OpenCodePermissionRequest
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.feature.composer.openvibe.DuplicateToolReplayApprovalCard
import ai.openvibe.android.feature.composer.openvibe.InlinePermissionApprovalCard
import ai.openvibe.android.feature.composer.openvibe.PromptComposerDock
import ai.openvibe.android.feature.transcript.openvibe.SessionTimelineEntry
import ai.openvibe.android.feature.transcript.openvibe.SessionTimelineLazyList
import ai.openvibe.android.feature.transcript.openvibe.ToolExecutionStatus
import ai.openvibe.android.feature.transcript.openvibe.ToolExecutionUiModel
import ai.openvibe.android.network.proxy.DuplicateToolHoldRequest
import ai.openvibe.android.network.proxy.LiveReasoningPreviewRepository
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class M20TranscriptAndComposerInstrumentedTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun timelineRendersLiveReasoningAndElapsedToolAccordion() {
        val repo = LiveReasoningPreviewRepository()
        repo.appendReasoningDelta("turn-1", 1, "Analyzing workspace dependencies...", forceFlush = true)

        val entries = listOf(
            SessionTimelineEntry.UserPrompt("u1", "Run tests"),
            SessionTimelineEntry.ToolCall(
                "t1",
                ToolExecutionUiModel(
                    toolCallId = "call_sh",
                    toolName = "shell",
                    status = ToolExecutionStatus.COMPLETED,
                    startedElapsedMs = 0L,
                    fixedDurationMs = 3_400L,
                    latestStdoutLine = "5 passing",
                    detailOutput = "npm test\n5 passing (3.4s)",
                ),
            ),
        )

        composeRule.setContent {
            OpenCodeTheme {
                SessionTimelineLazyList(
                    entries = entries,
                    reasoningFlow = repo.preview,
                )
            }
        }

        composeRule.onNodeWithTag("openvibe_live_reasoning_card").assertIsDisplayed()
        composeRule.onNodeWithText("Analyzing workspace dependencies...").assertIsDisplayed()
        composeRule.onNodeWithTag("openvibe_tool_elapsed_call_sh", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("openvibe_tool_stdout_line_call_sh", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("openvibe_tool_accordion_call_sh").performClick()
        composeRule.onNodeWithTag("openvibe_tool_detail_call_sh", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun composerDockRespects48DpTargetsOmitsVoiceAndAutoRejectsTimeout() {
        var fakeClockMs = 1_000L
        val clock = object : MonotonicClock {
            override fun elapsedRealtime(): Long = fakeClockMs
            override fun currentTimeMillis(): Long = fakeClockMs
            override fun bootId(): String = "boot-test"
        }
        val req = OpenCodePermissionRequest(
            id = "req_avd",
            sessionID = "sess_avd",
            action = "shell",
            resources = listOf("vitest run"),
        )
        val duplicateHold = DuplicateToolHoldRequest(
            turnUuid = "turn-avd",
            toolCallId = "dup_1",
            toolName = "edit",
            targetRelativePaths = listOf("src/index.ts"),
            sanitizedArgumentsJson = """{"path":"src/index.ts"}""",
        )

        var lastPermissionReply: OpenCodePermissionReply? = null
        var lastDuplicateApproved: Boolean? = null
        var sentPrompt: String? = null

        composeRule.setContent {
            OpenCodeTheme {
                Column(Modifier.fillMaxSize()) {
                    PromptComposerDock(
                        isTurnRunning = false,
                        pendingPermission = req to 1_000L,
                        pendingDuplicateHold = duplicateHold,
                        clock = clock,
                        permissionTimeoutMs = 1_500L,
                        onPermissionDecision = { _, reply -> lastPermissionReply = reply },
                        onDuplicateDecision = { _, _, approved -> lastDuplicateApproved = approved },
                        onSendPrompt = { sentPrompt = it },
                        onHaltTurn = {},
                        voiceAvailableOverride = false,
                    )
                }
            }
        }

        // Zero voice/mic button when VoiceAvailability == false
        composeRule.onNodeWithTag("openvibe_composer_voice_btn").assertDoesNotExist()

        // >= 48.dp touch targets enforced on all interactive buttons
        composeRule.onNodeWithTag("openvibe_permission_deny_btn_req_avd").assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithTag("openvibe_permission_once_btn_req_avd").assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithTag("openvibe_permission_always_btn_req_avd").assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithTag("openvibe_duplicate_skip_btn_dup_1").assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithTag("openvibe_duplicate_approve_btn_dup_1").assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithTag("openvibe_symbol_btn_{").assertHeightIsAtLeast(48.dp)

        // Symbol strip inserts cleanly and Send works
        composeRule.onNodeWithTag("openvibe_symbol_btn_{").performClick()
        composeRule.onNodeWithTag("openvibe_composer_send_btn").performClick()
        assertEquals("{", sentPrompt)

        // Duplicate replay approve fires decision
        composeRule.onNodeWithTag("openvibe_duplicate_approve_btn_dup_1").performClick()
        assertEquals(true, lastDuplicateApproved)

        // Advance monotonic clock past timeout -> auto-Reject fires automatically
        fakeClockMs += 2_000L
        composeRule.waitUntil(timeoutMillis = 5_000L) { lastPermissionReply == OpenCodePermissionReply.Reject }
        assertTrue(lastPermissionReply == OpenCodePermissionReply.Reject)
    }
}
