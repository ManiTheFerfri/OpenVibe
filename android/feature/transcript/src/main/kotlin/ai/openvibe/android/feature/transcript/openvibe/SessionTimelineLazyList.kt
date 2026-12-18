// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.transcript.openvibe

import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.network.proxy.LiveReasoningPreviewSnapshot
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.StateFlow

@Immutable
sealed interface SessionTimelineEntry {
    val stableId: String
    val contentType: String

    @Immutable
    data class UserPrompt(
        override val stableId: String,
        val text: String,
    ) : SessionTimelineEntry {
        override val contentType: String get() = "user_prompt"
    }

    @Immutable
    data class AssistantMessage(
        override val stableId: String,
        val text: String,
        val codeFenceSample: String? = null,
    ) : SessionTimelineEntry {
        override val contentType: String get() = "assistant_message"
    }

    @Immutable
    data class ToolCall(
        override val stableId: String,
        val tool: ToolExecutionUiModel,
    ) : SessionTimelineEntry {
        override val contentType: String get() = "tool_call"
    }
}

/**
 * Virtualized agent session timeline (`M20`):
 * - Uses stable keys + `contentType` across `UserPrompt`, `AssistantMessage`, and
 *   [ToolExecutionAccordionCard].
 * - Embeds [LiveReasoningStreamingCard] in a leaf item so reasoning updates never recompose messages.
 * - Consumes horizontal drag deltas inside embedded code blocks so wide code scrolling never
 *   triggers parent workspace tab swipes (`§4.2.3`).
 */
@Composable
fun SessionTimelineLazyList(
    entries: List<SessionTimelineEntry>,
    reasoningFlow: StateFlow<LiveReasoningPreviewSnapshot>? = null,
    listState: LazyListState = rememberLazyListState(),
    modifier: Modifier = Modifier,
) {
    val colors = OpenCodeTheme.colors
    val codeHorizontalIsolation = remember {
        object : NestedScrollConnection {
            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset = Offset(x = available.x, y = 0f)
        }
    }

    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = modifier
            .fillMaxSize()
            .testTag("openvibe_session_timeline_lazy_list"),
    ) {
        items(
            items = entries,
            key = { it.stableId },
            contentType = { it.contentType },
        ) { item ->
            when (item) {
                is SessionTimelineEntry.UserPrompt -> {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.End,
                    ) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = colors.userBubble,
                            modifier = Modifier.testTag("openvibe_timeline_user_${item.stableId}"),
                        ) {
                            Text(
                                text = item.text,
                                style = OpenCodeTextStyles.body,
                                color = colors.strongText,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
                is SessionTimelineEntry.AssistantMessage -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("openvibe_timeline_assistant_${item.stableId}"),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (item.text.isNotBlank()) {
                            Text(
                                text = item.text,
                                style = OpenCodeTextStyles.body,
                                color = colors.defaultBodyText,
                            )
                        }
                        if (!item.codeFenceSample.isNullOrBlank()) {
                            LtrCodeSubtree {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = colors.codeBand,
                                    border = BorderStroke(1.dp, colors.border),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .nestedScroll(codeHorizontalIsolation)
                                        .horizontalScroll(rememberScrollState())
                                        .testTag("openvibe_timeline_code_${item.stableId}"),
                                ) {
                                    Text(
                                        text = item.codeFenceSample,
                                        style = OpenCodeTextStyles.footnote.copy(
                                            fontFamily = OpenCodeFonts.jetbrainsMono,
                                        ),
                                        color = colors.text,
                                        modifier = Modifier.padding(10.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                is SessionTimelineEntry.ToolCall -> {
                    ToolExecutionAccordionCard(tool = item.tool)
                }
            }
        }

        if (reasoningFlow != null) {
            item(key = "__live_reasoning_tail__", contentType = "live_reasoning") {
                LiveReasoningStreamingCard(reasoningFlow = reasoningFlow)
            }
        }
    }
}
