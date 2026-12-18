// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.composer.openvibe

import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.ui.state.UiHarnessConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/**
 * Horizontal developer symbol bar docked above the composer input (`§4.2.3`, `§4.7`, `M20`):
 * - Uses strict `LayoutDirection.Ltr` and `JetBrains Mono`.
 * - Enforces `>= 48.dp` accessible tap targets and consumes horizontal drag deltas via
 *   [NestedScrollConnection] so scrolling symbols never triggers parent workspace tab swipe.
 */
@Composable
fun DeveloperSymbolStrip(
    onInsertSymbol: (String) -> Unit,
    symbols: List<String> = DEFAULT_SYMBOLS,
    modifier: Modifier = Modifier,
) {
    val colors = OpenCodeTheme.colors
    val horizontalIsolation = remember {
        object : NestedScrollConnection {
            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset = Offset(x = available.x, y = 0f)
        }
    }

    LtrCodeSubtree(
        modifier = modifier
            .fillMaxWidth()
            .testTag("openvibe_developer_symbol_strip"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = UiHarnessConstants.SYMBOL_STRIP_HEIGHT_DP)
                .nestedScroll(horizontalIsolation)
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            symbols.forEach { sym ->
                OutlinedButton(
                    onClick = { onInsertSymbol(sym) },
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, colors.border),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier
                        .defaultMinSize(
                            minWidth = UiHarnessConstants.MIN_TOUCH_TARGET_DP,
                            minHeight = UiHarnessConstants.MIN_TOUCH_TARGET_DP,
                        )
                        .testTag("openvibe_symbol_btn_$sym"),
                ) {
                    Text(
                        text = sym,
                        style = OpenCodeTextStyles.caption1.copy(fontFamily = OpenCodeFonts.jetbrainsMono),
                        color = colors.strongText,
                    )
                }
            }
        }
    }
}

val DEFAULT_SYMBOLS = listOf(
    "{", "}", "(", ")", "[", "]", "/", "./", "../", "=>", "&&", "||", "|", "`", "$", "--", "\"", "'",
)
