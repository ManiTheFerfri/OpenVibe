// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.transcript.openvibe

import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.network.proxy.LiveReasoningPreviewRepository
import ai.openvibe.android.network.proxy.LiveReasoningPreviewSnapshot
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow

/**
 * Leaf-isolated streaming reasoning card (`§4.1`, `§4.6`, `M20`):
 * Observes [LiveReasoningPreviewRepository.preview] (`32 ms` conflated flow) strictly inside its
 * own scope so outer transcript [LazyColumn] items never recompose per delta.
 */
@Composable
fun LiveReasoningStreamingCard(
    reasoningFlow: StateFlow<LiveReasoningPreviewSnapshot>,
    modifier: Modifier = Modifier,
) {
    val snapshot by reasoningFlow.collectAsStateWithLifecycle()
    val colors = OpenCodeTheme.colors

    AnimatedVisibility(visible = snapshot.previewText.isNotBlank()) {
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = colors.groupedCard,
            border = BorderStroke(1.dp, colors.signal.copy(alpha = 0.4f)),
            modifier = modifier
                .fillMaxWidth()
                .testTag("openvibe_live_reasoning_card"),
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
                    Text(
                        text = "Reasoning · Step ${snapshot.stepIndex}",
                        style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.signal,
                    )
                }
                LtrCodeSubtree {
                    Text(
                        text = snapshot.previewText,
                        style = OpenCodeTextStyles.footnote.copy(fontFamily = OpenCodeFonts.jetbrainsMono),
                        color = colors.secondaryText,
                        modifier = Modifier.testTag("openvibe_live_reasoning_text"),
                    )
                }
            }
        }
    }
}
