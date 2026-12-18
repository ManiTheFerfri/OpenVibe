// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.transcript.diff

import ai.opencode.core.ui.LtrCodeSubtree
import ai.opencode.core.ui.OpenCodeFonts
import ai.opencode.core.ui.OpenCodeTextStyles
import ai.opencode.core.ui.OpenCodeTheme
import ai.openvibe.android.ui.state.UiHarnessConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

enum class DiffDisplayMode {
    UNIFIED,
    SIDE_BY_SIDE,
}

enum class DiffBreakerTrigger {
    LINE_COUNT_EXCEEDED,
    BYTE_SIZE_EXCEEDED,
    SINGLE_LINE_CHARS_EXCEEDED,
}

@Immutable
data class DiffCircuitBreakerResult(
    val tripped: Boolean,
    val trigger: DiffBreakerTrigger? = null,
    val totalLines: Int = 0,
    val beforeLines: Int = 0,
    val afterLines: Int = 0,
    val totalBytes: Long = 0L,
    val maxLineChars: Int = 0,
)

enum class DiffLineKind {
    CONTEXT,
    ADDED,
    REMOVED,
}

@Immutable
data class DiffLineRow(
    val lineNumberBefore: Int?,
    val lineNumberAfter: Int?,
    val text: String,
    val kind: DiffLineKind,
)

/**
 * Three-trigger diff circuit breaker (`§4.4.2`, `M19`):
 * Scans line counts, total UTF-8 bytes, and max single-line char width in `O(1)` extra heap
 * memory BEFORE building diff rows or styled spans.
 */
object DiffCircuitBreaker {
    private data class ScanMetrics(
        val lineCount: Int,
        val maxLineChars: Int,
        val utf8Bytes: Long,
    )

    fun evaluate(beforeText: String, afterText: String): DiffCircuitBreakerResult {
        val b = scan(beforeText)
        val a = scan(afterText)
        val totalLines = b.lineCount + a.lineCount
        val totalBytes = b.utf8Bytes + a.utf8Bytes
        val maxChars = maxOf(b.maxLineChars, a.maxLineChars)

        val trigger = when {
            totalLines > UiHarnessConstants.MAX_DIFF_RENDER_LINES -> DiffBreakerTrigger.LINE_COUNT_EXCEEDED
            totalBytes > UiHarnessConstants.MAX_DIFF_RENDER_BYTES -> DiffBreakerTrigger.BYTE_SIZE_EXCEEDED
            maxChars > UiHarnessConstants.MAX_DIFF_SINGLE_LINE_CHARS -> DiffBreakerTrigger.SINGLE_LINE_CHARS_EXCEEDED
            else -> null
        }
        return DiffCircuitBreakerResult(
            tripped = trigger != null,
            trigger = trigger,
            totalLines = totalLines,
            beforeLines = b.lineCount,
            afterLines = a.lineCount,
            totalBytes = totalBytes,
            maxLineChars = maxChars,
        )
    }

    fun extractBoundedLines(text: String, offsetLines: Int = 0, maxLines: Int = UiHarnessConstants.DIFF_TRUNCATED_PREVIEW_LINES): List<String> {
        val out = ArrayList<String>(minOf(maxLines, 64))
        var currentLine = 0
        var start = 0
        val len = text.length
        for (i in 0..len) {
            if (i == len || text[i] == '\n') {
                if (currentLine >= offsetLines && out.size < maxLines) {
                    val raw = text.substring(start, i)
                    out.add(
                        if (raw.length > UiHarnessConstants.MAX_DIFF_SINGLE_LINE_CHARS) {
                            raw.take(UiHarnessConstants.MAX_DIFF_SINGLE_LINE_CHARS) + "… [truncated]"
                        } else {
                            raw
                        },
                    )
                }
                currentLine++
                start = i + 1
                if (out.size >= maxLines) break
            }
        }
        return out
    }

    fun buildSimpleLineDiff(beforeLines: List<String>, afterLines: List<String>): List<DiffLineRow> {
        val rows = ArrayList<DiffLineRow>(beforeLines.size + afterLines.size)
        val commonPrefix = run {
            var k = 0
            val min = minOf(beforeLines.size, afterLines.size)
            while (k < min && beforeLines[k] == afterLines[k]) k++
            k
        }
        val commonSuffix = run {
            var k = 0
            val max = minOf(beforeLines.size - commonPrefix, afterLines.size - commonPrefix)
            while (k < max &&
                beforeLines[beforeLines.lastIndex - k] == afterLines[afterLines.lastIndex - k]
            ) {
                k++
            }
            k
        }

        for (i in 0 until commonPrefix) {
            rows += DiffLineRow(i + 1, i + 1, beforeLines[i], DiffLineKind.CONTEXT)
        }
        for (i in commonPrefix until (beforeLines.size - commonSuffix)) {
            rows += DiffLineRow(i + 1, null, beforeLines[i], DiffLineKind.REMOVED)
        }
        for (i in commonPrefix until (afterLines.size - commonSuffix)) {
            rows += DiffLineRow(null, i + 1, afterLines[i], DiffLineKind.ADDED)
        }
        for (k in 0 until commonSuffix) {
            val bIdx = beforeLines.size - commonSuffix + k
            val aIdx = afterLines.size - commonSuffix + k
            rows += DiffLineRow(bIdx + 1, aIdx + 1, beforeLines[bIdx], DiffLineKind.CONTEXT)
        }
        return rows
    }

    private fun scan(text: String): ScanMetrics {
        if (text.isEmpty()) return ScanMetrics(lineCount = 0, maxLineChars = 0, utf8Bytes = 0L)
        var lines = 1
        var curLen = 0
        var maxLen = 0
        var utf8Bytes = 0L
        var i = 0
        val len = text.length
        while (i < len) {
            val ch = text[i]
            if (ch == '\n') {
                if (curLen > maxLen) maxLen = curLen
                curLen = 0
                lines++
                utf8Bytes += 1L
            } else if (ch != '\r') {
                curLen++
                val code = ch.code
                utf8Bytes += when {
                    code < 0x80 -> 1L
                    code < 0x800 -> 2L
                    Character.isHighSurrogate(ch) && i + 1 < len && Character.isLowSurrogate(text[i + 1]) -> {
                        curLen++
                        i++
                        4L
                    }
                    else -> 3L
                }
            } else {
                utf8Bytes += 1L
            }
            i++
        }
        if (curLen > maxLen) maxLen = curLen
        return ScanMetrics(lineCount = lines, maxLineChars = maxLen, utf8Bytes = utf8Bytes)
    }
}

/**
 * Lock-safe, memory-bounded Side-by-Side & Unified diff viewer (`§4.4.2`, `M19`):
 * - Trips `Large File Modified` summary card on `> 2,500` lines, `> 512,000 B` (`500 KiB`), or
 *   `> 4,096` chars on any line, offering `Preview First 200 Lines` and `Open in Chunk Viewer`.
 * - Enforces strict `LayoutDirection.Ltr`, `JetBrains Mono`, and horizontal scroll isolation.
 */
@Composable
fun SideBySideAndUnifiedDiffViewer(
    relativePath: String,
    beforeText: String,
    afterText: String,
    modifier: Modifier = Modifier,
) {
    val colors = OpenCodeTheme.colors
    var mode by remember { mutableStateOf(DiffDisplayMode.UNIFIED) }
    var chunkOffset by remember(relativePath, beforeText, afterText) { mutableIntStateOf(0) }
    var forceChunkPreview by remember(relativePath, beforeText, afterText) { mutableStateOf(false) }

    val breaker = remember(beforeText, afterText) {
        DiffCircuitBreaker.evaluate(beforeText, afterText)
    }

    val horizontalScrollBlocker = remember {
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
            .fillMaxSize()
            .background(colors.canvas)
            .testTag("openvibe_diff_viewer_root"),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top bar: file path + Unified/Side-by-Side chips (`>= 48.dp`)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = relativePath,
                    style = OpenCodeTextStyles.caption1.copy(
                        fontFamily = OpenCodeFonts.jetbrainsMono,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = colors.strongText,
                    modifier = Modifier.weight(1f),
                )
                FilterChip(
                    selected = mode == DiffDisplayMode.UNIFIED,
                    onClick = { mode = DiffDisplayMode.UNIFIED },
                    label = { Text("Unified", style = OpenCodeTextStyles.caption2) },
                    modifier = Modifier
                        .defaultMinSize(minHeight = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                        .testTag("openvibe_diff_mode_unified"),
                )
                FilterChip(
                    selected = mode == DiffDisplayMode.SIDE_BY_SIDE,
                    onClick = { mode = DiffDisplayMode.SIDE_BY_SIDE },
                    label = { Text("Split", style = OpenCodeTextStyles.caption2) },
                    modifier = Modifier
                        .defaultMinSize(minHeight = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                        .testTag("openvibe_diff_mode_split"),
                )
            }

            if (breaker.tripped && !forceChunkPreview) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = colors.groupedCard,
                    border = BorderStroke(1.dp, colors.border),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp)
                        .testTag("openvibe_diff_large_file_card"),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "Large File Modified",
                            style = OpenCodeTextStyles.headline.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.strongText,
                        )
                        Text(
                            text = "Full diff rendering bypassed (> 2,500 lines, > 500 KiB, or line > 4,096 chars) to prevent memory exhaustion. Trigger: ${breaker.trigger?.name}",
                            style = OpenCodeTextStyles.footnote,
                            color = colors.secondaryText,
                        )
                        Text(
                            text = "Metrics: ${breaker.totalLines} lines · ${breaker.totalBytes} B · maxLine=${breaker.maxLineChars} chars",
                            style = OpenCodeTextStyles.caption1.copy(fontFamily = OpenCodeFonts.jetbrainsMono),
                            color = colors.text,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = {
                                    chunkOffset = 0
                                    forceChunkPreview = true
                                },
                                border = BorderStroke(1.dp, colors.border),
                                contentPadding = PaddingValues(horizontal = 12.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                                    .testTag("openvibe_diff_preview_200_btn"),
                            ) {
                                Text("Preview First 200 Lines", style = OpenCodeTextStyles.caption1)
                            }
                            OutlinedButton(
                                onClick = { forceChunkPreview = true },
                                border = BorderStroke(1.dp, colors.border),
                                contentPadding = PaddingValues(horizontal = 12.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP)
                                    .testTag("openvibe_diff_chunk_viewer_btn"),
                            ) {
                                Text("Open in Chunk Viewer", style = OpenCodeTextStyles.caption1)
                            }
                        }
                    }
                }
            } else {
                val rows = remember(beforeText, afterText, breaker.tripped, chunkOffset) {
                    val bLines = if (breaker.tripped) {
                        DiffCircuitBreaker.extractBoundedLines(beforeText, chunkOffset, UiHarnessConstants.DIFF_TRUNCATED_PREVIEW_LINES)
                    } else {
                        DiffCircuitBreaker.extractBoundedLines(beforeText, 0, UiHarnessConstants.MAX_DIFF_RENDER_LINES)
                    }
                    val aLines = if (breaker.tripped) {
                        DiffCircuitBreaker.extractBoundedLines(afterText, chunkOffset, UiHarnessConstants.DIFF_TRUNCATED_PREVIEW_LINES)
                    } else {
                        DiffCircuitBreaker.extractBoundedLines(afterText, 0, UiHarnessConstants.MAX_DIFF_RENDER_LINES)
                    }
                    DiffCircuitBreaker.buildSimpleLineDiff(bLines, aLines)
                }

                if (breaker.tripped) {
                    val maxFileLines = maxOf(breaker.beforeLines, breaker.afterLines)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { chunkOffset = (chunkOffset - UiHarnessConstants.DIFF_TRUNCATED_PREVIEW_LINES).coerceAtLeast(0) },
                            enabled = chunkOffset > 0,
                            modifier = Modifier.heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP),
                        ) { Text("Prev 200", style = OpenCodeTextStyles.caption2) }
                        OutlinedButton(
                            onClick = { chunkOffset += UiHarnessConstants.DIFF_TRUNCATED_PREVIEW_LINES },
                            enabled = chunkOffset + UiHarnessConstants.DIFF_TRUNCATED_PREVIEW_LINES < maxFileLines,
                            modifier = Modifier.heightIn(min = UiHarnessConstants.MIN_TOUCH_TARGET_DP),
                        ) { Text("Next 200", style = OpenCodeTextStyles.caption2) }
                    }
                }

                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .nestedScroll(horizontalScrollBlocker)
                        .horizontalScroll(rememberScrollState())
                        .background(colors.codeBand)
                        .padding(8.dp)
                        .testTag("openvibe_diff_lines_list"),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    itemsIndexed(rows) { _, row ->
                        val (bg, fg, prefix) = when (row.kind) {
                            DiffLineKind.ADDED -> Triple(colors.diffAddedFill, colors.diffAddedText, "+")
                            DiffLineKind.REMOVED -> Triple(colors.diffRemovedFill, colors.diffRemovedText, "-")
                            DiffLineKind.CONTEXT -> Triple(Color.Transparent, colors.text, " ")
                        }
                        if (mode == DiffDisplayMode.UNIFIED) {
                            Text(
                                text = "$prefix ${row.text}",
                                style = OpenCodeTextStyles.caption1.copy(fontFamily = OpenCodeFonts.jetbrainsMono),
                                color = fg,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(bg)
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        } else {
                            Row(
                                modifier = Modifier
                                    .background(bg)
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(
                                    text = if (row.kind == DiffLineKind.ADDED) "" else "${row.lineNumberBefore ?: ""} ${row.text}",
                                    style = OpenCodeTextStyles.caption1.copy(fontFamily = OpenCodeFonts.jetbrainsMono),
                                    color = if (row.kind == DiffLineKind.REMOVED) fg else colors.text,
                                )
                                Text(
                                    text = if (row.kind == DiffLineKind.REMOVED) "" else "${row.lineNumberAfter ?: ""} ${row.text}",
                                    style = OpenCodeTextStyles.caption1.copy(fontFamily = OpenCodeFonts.jetbrainsMono),
                                    color = if (row.kind == DiffLineKind.ADDED) fg else colors.text,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
