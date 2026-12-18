// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.media.terminal

import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.core.thermal.ThermalMitigationDirectives
import ai.openvibe.android.core.thermal.ThermalMitigationRegistry
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import ai.openvibe.android.ui.state.UiHarnessConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Tracks idle `stdin`-blocked subprocesses (`§4.3`):
 * flags timeout when zero `stdout`/`stderr` output AND zero CPU delta elapse for `60,000 ms`.
 */
class TerminalStdinIdleWatchdog(
    private val timeoutMs: Long = STDIN_IDLE_TIMEOUT_MS,
    private val clock: MonotonicClock = SystemMonotonicClock(),
) {
    private var lastActivityMs: Long = clock.elapsedRealtime()
    private var lastCpuTicks: Long = 0L

    fun recordOutputActivity(cpuTicks: Long = lastCpuTicks) {
        lastActivityMs = clock.elapsedRealtime()
        lastCpuTicks = cpuTicks
    }

    fun evaluateIdleTimeout(isRunning: Boolean, currentCpuTicks: Long): Boolean {
        if (!isRunning) return false
        if (currentCpuTicks != lastCpuTicks) {
            lastCpuTicks = currentCpuTicks
            lastActivityMs = clock.elapsedRealtime()
            return false
        }
        return (clock.elapsedRealtime() - lastActivityMs) >= timeoutMs
    }

    companion object {
        const val STDIN_IDLE_TIMEOUT_MS: Long = 60_000L
    }
}

/**
 * Virtualized 60-FPS ANSI terminal output surface (`§4.3`, `M18`):
 * - Uses strict `LayoutDirection.Ltr` and `JetBrains Mono`.
 * - Keyed strictly by `absoluteLineId` with `contentType = "terminal_line"` for zero-jank reuse.
 * - Coalesces incoming snapshots at `16 ms` (`60 Hz`) and pauses auto-scroll cleanly when user scrolls up.
 */
@Composable
fun VirtualizedTerminalCanvas(
    snapshotProvider: () -> TerminalSnapshot,
    stdinTimedOut: Boolean = false,
    listState: LazyListState = rememberLazyListState(),
    modifier: Modifier = Modifier,
) {
    val colors = OpenCodeTheme.colors
    val scope = rememberCoroutineScope()
    var coalescedSnapshot by remember { mutableStateOf(snapshotProvider()) }

    LaunchedEffect(snapshotProvider) {
        var lastSeenLineId = coalescedSnapshot.totalLinesCommitted
        var lastCount = coalescedSnapshot.lines.size
        var lastAlt = coalescedSnapshot.alternateScreenActive
        var lastMutation = coalescedSnapshot.mutationEpoch
        while (true) {
            val latest = snapshotProvider()
            if (latest.mutationEpoch != lastMutation ||
                latest.totalLinesCommitted != lastSeenLineId ||
                latest.lines.size != lastCount ||
                latest.alternateScreenActive != lastAlt
            ) {
                coalescedSnapshot = latest
                lastMutation = latest.mutationEpoch
                lastSeenLineId = latest.totalLinesCommitted
                lastCount = latest.lines.size
                lastAlt = latest.alternateScreenActive
            }
            val targetFps = ThermalMitigationRegistry.directives.value.throttleTerminalFps
                .coerceIn(1, ThermalMitigationDirectives.DEFAULT_TERMINAL_FPS)
            val coalesceMs = (1_000L / targetFps).coerceAtLeast(UiHarnessConstants.TERMINAL_FRAME_COALESCE_MS)
            delay(coalesceMs)
        }
    }

    val isAtBottom by remember {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            coalescedSnapshot.lines.isEmpty() || lastVisible >= coalescedSnapshot.lines.lastIndex - 1
        }
    }
    var autoFollow by remember { mutableStateOf(true) }

    LaunchedEffect(listState.isScrollInProgress) {
        if (listState.isScrollInProgress) {
            autoFollow = isAtBottom
        }
    }

    LaunchedEffect(coalescedSnapshot.lines.size, coalescedSnapshot.totalLinesCommitted) {
        if (autoFollow && coalescedSnapshot.lines.isNotEmpty()) {
            listState.scrollToItem(coalescedSnapshot.lines.lastIndex)
        }
    }

    LtrCodeSubtree(
        modifier = modifier
            .fillMaxSize()
            .background(colors.codeBand)
            .testTag("openvibe_virtualized_terminal"),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (coalescedSnapshot.alternateScreenActive) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = Color(0xFFE65100).copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, Color(0xFFE65100).copy(alpha = 0.45f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                        .testTag("openvibe_terminal_alt_screen_advisory"),
                ) {
                    Text(
                        text = "Interactive TUI alternate screen detected (\\x1b[?1049h). Use non-interactive flags inside OpenVibe log terminal.",
                        style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.Medium),
                        color = colors.strongText,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }
            }
            if (stdinTimedOut) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = colors.destructive.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, colors.destructive.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                        .testTag("openvibe_terminal_stdin_timeout_banner"),
                ) {
                    Text(
                        text = "Command timed out after 60s awaiting interactive stdin with zero CPU/output progress.",
                        style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.destructive,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                SelectionContainer {
                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("openvibe_terminal_lazy_column"),
                    ) {
                        items(
                            items = coalescedSnapshot.lines,
                            key = { line -> line.absoluteLineId },
                            contentType = { "terminal_line" },
                        ) { line ->
                            Text(
                                text = line.styledText,
                                style = TextStyle(
                                    fontFamily = OpenCodeFonts.jetbrainsMono,
                                    fontSize = 12.sp,
                                    lineHeight = 16.sp,
                                    color = colors.text,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                }

                if (!autoFollow && coalescedSnapshot.lines.isNotEmpty()) {
                    FilledTonalButton(
                        onClick = {
                            autoFollow = true
                            scope.launch {
                                listState.animateScrollToItem(coalescedSnapshot.lines.lastIndex)
                            }
                        },
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = colors.groupedCard,
                            contentColor = colors.accent,
                        ),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(12.dp)
                            .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                            .testTag("openvibe_terminal_jump_bottom_btn"),
                    ) {
                        Text(
                            text = "Bottom",
                            style = OpenCodeTextStyles.caption1.copy(fontWeight = FontWeight.SemiBold),
                        )
                    }
                }
            }
        }
    }
}
