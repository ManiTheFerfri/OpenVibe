// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.media.terminal

import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.ui.state.UiHarnessConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Full modal sheet wrapper for OpenVibe's log-scoped virtualized ANSI terminal (`§4.3`, `M18`),
 * offering search filtering, copy-to-clipboard, clear, and idle `stdin` timeout bannering.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EmbeddedTerminalSheet(
    title: String,
    snapshotProvider: () -> TerminalSnapshot,
    stdinTimedOut: Boolean = false,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val clipboard = LocalClipboardManager.current
    var searchQuery by remember { mutableStateOf("") }

    val filteredProvider = remember(snapshotProvider, searchQuery) {
        {
            val base = snapshotProvider()
            if (searchQuery.isBlank()) {
                base
            } else {
                base.copy(
                    lines = base.lines.filter { it.plainText.contains(searchQuery, ignoreCase = true) },
                )
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = OpenCodeTheme.colors.groupedCanvas,
        modifier = modifier.testTag("openvibe_embedded_terminal_sheet"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.88f)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = title,
                    style = OpenCodeTextStyles.headline.copy(fontWeight = FontWeight.SemiBold),
                    color = OpenCodeTheme.colors.strongText,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = {
                        val plain = filteredProvider().lines.joinToString("\n") { it.plainText }
                        clipboard.setText(AnnotatedString(plain))
                    },
                    border = BorderStroke(1.dp, OpenCodeTheme.colors.border),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    modifier = Modifier
                        .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                        .testTag("openvibe_terminal_copy_btn"),
                ) {
                    Text("Copy", style = OpenCodeTextStyles.caption1)
                }
                OutlinedButton(
                    onClick = onClear,
                    border = BorderStroke(1.dp, OpenCodeTheme.colors.border),
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    modifier = Modifier
                        .padding(start = 6.dp)
                        .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                        .testTag("openvibe_terminal_clear_btn"),
                ) {
                    Text("Clear", style = OpenCodeTextStyles.caption1)
                }
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                        .testTag("openvibe_terminal_close_btn"),
                ) {
                    Text("Close", style = OpenCodeTextStyles.caption1)
                }
            }

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                singleLine = true,
                label = { Text("Search logs", style = OpenCodeTextStyles.caption1) },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("openvibe_terminal_search_field"),
            )

            VirtualizedTerminalCanvas(
                snapshotProvider = filteredProvider,
                stdinTimedOut = stdinTimedOut,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            )
        }
    }
}
