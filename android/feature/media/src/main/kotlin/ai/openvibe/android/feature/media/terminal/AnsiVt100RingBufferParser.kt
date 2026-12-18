// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.media.terminal

import ai.openvibe.android.ui.state.UiHarnessConstants
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import java.util.concurrent.atomic.AtomicLong

@Immutable
data class TerminalLineModel(
    val absoluteLineId: Long,
    val plainText: String,
    val styledText: AnnotatedString,
)

@Immutable
data class TerminalSnapshot(
    val lines: List<TerminalLineModel>,
    val alternateScreenActive: Boolean,
    val totalLinesCommitted: Long,
    val mutationEpoch: Long = 0L,
)

/**
 * High-speed VT100/ANSI SGR ring-buffer parser (`§4.3`, `M18`):
 * - Pre-computes [AnnotatedString] spans outside Compose composition/draw phases.
 * - Supports 16-color, xterm 256-color (`38;5;n` / `48;5;n`), and 24-bit TrueColor (`38;2;r;g;b`).
 * - Handles `\r` in-place overwrites, `\x1b[2K` / `\x1b[K` erases, `\x1b[1A` cursor-up overwrite,
 *   and tracks `\x1b[?1049h` / `\x1b[?1049l` alternate screen advisory state.
 * - Caps buffered lines with `O(1)` head eviction for predictable memory & `<= 4.0 ms` P95 frame times.
 */
class AnsiVt100RingBufferParser(
    private val maxLines: Int = DEFAULT_RING_CAPACITY,
) {
    init {
        require(maxLines > 0) { "maxLines must be positive" }
    }

    private data class SgrAttributes(
        var foreground: Color = Color.Unspecified,
        var background: Color = Color.Unspecified,
        var bold: Boolean = false,
        var dim: Boolean = false,
        var italic: Boolean = false,
        var underline: Boolean = false,
    ) {
        fun reset() {
            foreground = Color.Unspecified
            background = Color.Unspecified
            bold = false
            dim = false
            italic = false
            underline = false
        }

        fun toSpanStyleOrNull(): SpanStyle? {
            if (foreground == Color.Unspecified &&
                background == Color.Unspecified &&
                !bold &&
                !dim &&
                !italic &&
                !underline
            ) {
                return null
            }
            val effectiveFg = if (dim && foreground != Color.Unspecified) {
                foreground.copy(alpha = 0.65f)
            } else {
                foreground
            }
            return SpanStyle(
                color = effectiveFg,
                background = background,
                fontWeight = if (bold) FontWeight.Bold else null,
                fontStyle = if (italic) FontStyle.Italic else null,
                textDecoration = if (underline) TextDecoration.Underline else null,
            )
        }
    }

    private class ActiveLineBuilder {
        val text = StringBuilder()
        val spans = mutableListOf<AnnotatedString.Range<SpanStyle>>()

        fun clear() {
            text.setLength(0)
            spans.clear()
        }

        fun appendSegment(segment: String, attrs: SgrAttributes) {
            if (segment.isEmpty()) return
            val start = text.length
            text.append(segment)
            val end = text.length
            attrs.toSpanStyleOrNull()?.let { style ->
                spans.add(AnnotatedString.Range(style, start, end))
            }
        }

        fun build(lineId: Long): TerminalLineModel {
            val plain = text.toString()
            val annotated = if (spans.isEmpty()) {
                AnnotatedString(plain)
            } else {
                AnnotatedString(text = plain, spanStyles = spans.toList())
            }
            return TerminalLineModel(
                absoluteLineId = lineId,
                plainText = plain,
                styledText = annotated,
            )
        }
    }

    private val lock = Any()
    private val lineIdCounter = AtomicLong(1L)
    private val mutationCounter = AtomicLong(0L)
    private val ring = ArrayDeque<TerminalLineModel>(minOf(maxLines, 256))
    private val current = ActiveLineBuilder()
    private val attrs = SgrAttributes()
    private var currentLineId: Long = lineIdCounter.getAndIncrement()
    private var alternateScreenActive: Boolean = false
    private var pendingCarry: String = ""
    private var overwriteOnNextChar: Boolean = false

    fun append(chunk: String): TerminalSnapshot = synchronized(lock) {
        if (chunk.isEmpty()) return snapshotLocked()
        val input = if (pendingCarry.isNotEmpty()) {
            val combined = pendingCarry + chunk
            pendingCarry = ""
            combined
        } else {
            chunk
        }

        // Fast path for plain multi-line ASCII output with no escape or carriage return
        if (input.indexOf('\u001b') == -1 && input.indexOf('\r') == -1) {
            appendPlainFastLocked(input)
            return snapshotLocked()
        }

        var idx = 0
        val len = input.length
        while (idx < len) {
            val escIdx = findNextControlIndex(input, idx)
            if (escIdx > idx) {
                val seg = input.substring(idx, escIdx)
                if (overwriteOnNextChar) {
                    current.clear()
                    overwriteOnNextChar = false
                }
                current.appendSegment(seg, attrs)
                idx = escIdx
                continue
            }

            when (val ch = input[idx]) {
                '\n' -> {
                    overwriteOnNextChar = false
                    commitCurrentLineLocked()
                    idx++
                }
                '\r' -> {
                    // \r\n behaves as normal newline; standalone \r rewinds active line for overwrite
                    if (idx + 1 < len && input[idx + 1] == '\n') {
                        overwriteOnNextChar = false
                        commitCurrentLineLocked()
                        idx += 2
                    } else {
                        overwriteOnNextChar = true
                        idx++
                    }
                }
                '\u001b' -> {
                    val parsed = parseEscapeSequenceLocked(input, idx)
                    if (parsed < 0) {
                        // Incomplete ANSI escape sequence split across stream chunks
                        pendingCarry = input.substring(idx)
                        break
                    }
                    idx = parsed
                }
                else -> idx++
            }
        }
        mutationCounter.incrementAndGet()
        return snapshotLocked()
    }

    fun clear() = synchronized(lock) {
        ring.clear()
        current.clear()
        attrs.reset()
        alternateScreenActive = false
        pendingCarry = ""
        overwriteOnNextChar = false
        currentLineId = lineIdCounter.getAndIncrement()
        mutationCounter.incrementAndGet()
    }

    fun snapshot(): TerminalSnapshot = synchronized(lock) { snapshotLocked() }

    private fun appendPlainFastLocked(input: String) {
        var start = 0
        while (true) {
            val nl = input.indexOf('\n', start)
            if (nl == -1) {
                if (start < input.length) {
                    if (overwriteOnNextChar) {
                        current.clear()
                        overwriteOnNextChar = false
                    }
                    current.appendSegment(input.substring(start), attrs)
                }
                break
            }
            if (nl > start) {
                if (overwriteOnNextChar) {
                    current.clear()
                    overwriteOnNextChar = false
                }
                current.appendSegment(input.substring(start, nl), attrs)
            } else if (overwriteOnNextChar) {
                current.clear()
                overwriteOnNextChar = false
            }
            commitCurrentLineLocked()
            start = nl + 1
        }
    }

    private fun findNextControlIndex(s: String, start: Int): Int {
        for (i in start until s.length) {
            val c = s[i]
            if (c == '\u001b' || c == '\n' || c == '\r') return i
        }
        return s.length
    }

    private fun commitCurrentLineLocked() {
        if (ring.size >= maxLines) {
            ring.removeFirst()
        }
        ring.addLast(current.build(currentLineId))
        current.clear()
        currentLineId = lineIdCounter.getAndIncrement()
    }

    private fun snapshotLocked(): TerminalSnapshot {
        val list = ArrayList<TerminalLineModel>(ring.size + 1)
        list.addAll(ring)
        if (current.text.isNotEmpty() || ring.isEmpty()) {
            list.add(current.build(currentLineId))
        }
        return TerminalSnapshot(
            lines = list,
            alternateScreenActive = alternateScreenActive,
            totalLinesCommitted = (currentLineId - 1L).coerceAtLeast(0L),
            mutationEpoch = mutationCounter.get(),
        )
    }

    /**
     * Parses CSI (`\x1b[...<final>`), OSC (`\x1b]...\x07` / `\x1b\\`), or 2-byte ESC sequence.
     * Returns index after sequence, or `-1` if incomplete at chunk boundary.
     */
    private fun parseEscapeSequenceLocked(input: String, escPos: Int): Int {
        val len = input.length
        if (escPos + 1 >= len) return -1
        return when (input[escPos + 1]) {
            '[' -> {
                var i = escPos + 2
                while (i < len && (i - escPos) <= MAX_ESCAPE_SEQUENCE_CHARS) {
                    val c = input[i]
                    if (c in '@'..'~') {
                        val params = input.substring(escPos + 2, i)
                        handleCsiLocked(params, c)
                        return i + 1
                    }
                    i++
                }
                if (i - escPos > MAX_ESCAPE_SEQUENCE_CHARS) i else -1
            }
            ']' -> {
                var i = escPos + 2
                while (i < len && (i - escPos) <= MAX_ESCAPE_SEQUENCE_CHARS) {
                    if (input[i] == '\u0007') return i + 1
                    if (input[i] == '\u001b' && i + 1 < len && input[i + 1] == '\\') return i + 2
                    i++
                }
                if (i - escPos > MAX_ESCAPE_SEQUENCE_CHARS) i else -1
            }
            else -> escPos + 2
        }
    }

    private fun handleCsiLocked(params: String, finalChar: Char) {
        when (finalChar) {
            'm' -> applySgrLocked(params)
            'K' -> {
                val mode = params.toIntOrNull() ?: 0
                if (mode == 2 || mode == 0 && overwriteOnNextChar) {
                    current.clear()
                    overwriteOnNextChar = false
                }
            }
            'A' -> {
                // Cursor Up (commonly \x1b[1A followed by \x1b[2K for spinner redraw)
                val count = (params.toIntOrNull() ?: 1).coerceIn(1, 32)
                for (step in 0 until count) {
                    if (ring.isNotEmpty()) {
                        val popped = ring.removeLast()
                        current.clear()
                        current.text.append(popped.plainText)
                        current.spans.addAll(popped.styledText.spanStyles)
                        currentLineId = popped.absoluteLineId
                        overwriteOnNextChar = true
                    }
                }
            }
            'h' -> if (params == "?1049" || params == "?47" || params == "?1047") {
                alternateScreenActive = true
            }
            'l' -> if (params == "?1049" || params == "?47" || params == "?1047") {
                alternateScreenActive = false
            }
        }
    }

    private fun applySgrLocked(rawParams: String) {
        if (rawParams.isEmpty()) {
            attrs.reset()
            return
        }
        val codes = rawParams.split(';').map { it.toIntOrNull() ?: 0 }
        var i = 0
        while (i < codes.size) {
            when (val code = codes[i]) {
                0 -> attrs.reset()
                1 -> attrs.bold = true
                2 -> attrs.dim = true
                3 -> attrs.italic = true
                4 -> attrs.underline = true
                22 -> {
                    attrs.bold = false
                    attrs.dim = false
                }
                23 -> attrs.italic = false
                24 -> attrs.underline = false
                in 30..37 -> attrs.foreground = BASIC_16_COLORS[code - 30]
                39 -> attrs.foreground = Color.Unspecified
                in 40..47 -> attrs.background = BASIC_16_COLORS[code - 40]
                49 -> attrs.background = Color.Unspecified
                in 90..97 -> attrs.foreground = BASIC_16_COLORS[(code - 90) + 8]
                in 100..107 -> attrs.background = BASIC_16_COLORS[(code - 100) + 8]
                38, 48 -> {
                    val isFg = code == 38
                    val mode = codes.getOrNull(i + 1)
                    if (mode == 5 && i + 2 < codes.size) {
                        val color = xterm256Color(codes[i + 2])
                        if (isFg) attrs.foreground = color else attrs.background = color
                        i += 2
                    } else if (mode == 2 && i + 4 < codes.size) {
                        val r = codes[i + 2].coerceIn(0, 255)
                        val g = codes[i + 3].coerceIn(0, 255)
                        val b = codes[i + 4].coerceIn(0, 255)
                        val color = Color(red = r, green = g, blue = b)
                        if (isFg) attrs.foreground = color else attrs.background = color
                        i += 4
                    }
                }
            }
            i++
        }
    }

    companion object {
        const val DEFAULT_RING_CAPACITY: Int = 20_000
        const val PER_TOOL_CAPACITY: Int = UiHarnessConstants.TERMINAL_MAX_RING_LINES_PER_TOOL
        const val COMBINED_CAPACITY: Int = UiHarnessConstants.TERMINAL_COMBINED_MAX_LINES
        const val MAX_ESCAPE_SEQUENCE_CHARS: Int = 256

        private val BASIC_16_COLORS = arrayOf(
            Color(0xFF1E1E1E), // Black
            Color(0xFFCD3131), // Red
            Color(0xFF0DBC79), // Green
            Color(0xFFE5E510), // Yellow
            Color(0xFF2472C8), // Blue
            Color(0xFFBC3FBC), // Magenta
            Color(0xFF11A8CD), // Cyan
            Color(0xFFE5E5E5), // White
            Color(0xFF666666), // Bright Black
            Color(0xFFF14C4C), // Bright Red
            Color(0xFF23D18B), // Bright Green
            Color(0xFFF5F543), // Bright Yellow
            Color(0xFF3B8EEA), // Bright Blue
            Color(0xFFD670D6), // Bright Magenta
            Color(0xFF29B8DB), // Bright Cyan
            Color(0xFFFFFFFF), // Bright White
        )

        private val CUBE_LEVELS = intArrayOf(0, 95, 135, 175, 215, 255)

        fun xterm256Color(index: Int): Color {
            val idx = index.coerceIn(0, 255)
            return when {
                idx < 16 -> BASIC_16_COLORS[idx]
                idx < 232 -> {
                    val v = idx - 16
                    val r = CUBE_LEVELS[(v / 36) % 6]
                    val g = CUBE_LEVELS[(v / 6) % 6]
                    val b = CUBE_LEVELS[v % 6]
                    Color(red = r, green = g, blue = b)
                }
                else -> {
                    val gray = 8 + (idx - 232) * 10
                    Color(red = gray, green = gray, blue = gray)
                }
            }
        }
    }
}
