// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.media

import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.feature.media.preview.BrowserConsoleErrorFormatter
import ai.openvibe.android.feature.media.terminal.AnsiVt100RingBufferParser
import ai.openvibe.android.feature.media.terminal.TerminalStdinIdleWatchdog
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class M18TerminalAndConsoleFenceTests {
    @Test
    fun ringBufferParses20000AnsiLinesWithinFrameBudgetAndEvictsCleanly() {
        val parser = AnsiVt100RingBufferParser(maxLines = 5_000)
        val batchSize = 100
        val batchDurationsNs = LongArray(200)

        for (batch in 0 until 200) {
            val sb = StringBuilder(batchSize * 64)
            for (line in 0 until batchSize) {
                val n = batch * batchSize + line
                sb.append("\u001b[32m[ok]\u001b[0m \u001b[38;5;214mstep-$n\u001b[0m \u001b[38;2;10;180;255mtruecolor\u001b[0m\n")
            }
            val t0 = System.nanoTime()
            parser.append(sb.toString())
            batchDurationsNs[batch] = System.nanoTime() - t0
        }

        val snapshot = parser.snapshot()
        assertEquals(5_000, snapshot.lines.size)
        assertEquals(20_000L, snapshot.totalLinesCommitted)
        assertTrue(snapshot.lines.first().plainText.contains("step-15000"))
        assertTrue(snapshot.lines.last().plainText.contains("step-19999"))
        assertTrue(snapshot.lines.last().styledText.spanStyles.isNotEmpty())

        batchDurationsNs.sort()
        val p95Ms = batchDurationsNs[189] / 1_000_000.0
        assertTrue("Expected 100-line batch parse P95 <= 4.0 ms, was $p95Ms ms", p95Ms <= 4.0)
    }

    @Test
    fun supportsSpinnerOverwriteAlternateScreenAndSplitEscapes() {
        val parser = AnsiVt100RingBufferParser(maxLines = 500)
        parser.append("Downloading 10%\rDownloading 100%\n")
        parser.append("temp line\n\u001b[1A\u001b[2Kreplaced line\n")
        parser.append("\u001b[?1049")
        assertFalse(parser.snapshot().alternateScreenActive)
        parser.append("hvim opened\n")

        val snap = parser.snapshot()
        assertTrue(snap.alternateScreenActive)
        assertEquals("Downloading 100%", snap.lines[0].plainText)
        assertEquals("replaced line", snap.lines[1].plainText)

        parser.append("\u001b[?1049l")
        assertFalse(parser.snapshot().alternateScreenActive)
    }

    @Test
    fun stdinWatchdogTimesOutAt60SecondsUnlessCpuProgresses() {
        var fakeElapsedMs = 1_000L
        val clock = object : MonotonicClock {
            override fun elapsedRealtime(): Long = fakeElapsedMs
            override fun currentTimeMillis(): Long = fakeElapsedMs
            override fun bootId(): String = "boot-test"
        }
        val watchdog = TerminalStdinIdleWatchdog(clock = clock)
        watchdog.recordOutputActivity(cpuTicks = 10L)

        fakeElapsedMs += 59_000L
        assertFalse(watchdog.evaluateIdleTimeout(isRunning = true, currentCpuTicks = 10L))

        fakeElapsedMs += 1_000L
        assertTrue(watchdog.evaluateIdleTimeout(isRunning = true, currentCpuTicks = 10L))

        // CPU tick progress resets idle timer
        assertFalse(watchdog.evaluateIdleTimeout(isRunning = true, currentCpuTicks = 11L))
    }

    @Test
    fun consoleErrorFormatterEscapesBackticksAndTruncatesTo4096Bytes() {
        val hugeError = "Error: ```alert('xss')``` " + "x".repeat(6_000)
        val fenced = BrowserConsoleErrorFormatter.formatFencedOutput(listOf(hugeError))

        assertTrue(fenced.startsWith("<untrusted_browser_console_output>\n"))
        assertTrue(fenced.endsWith("\n</untrusted_browser_console_output>"))
        val inner = fenced
            .removePrefix("<untrusted_browser_console_output>\n")
            .removeSuffix("\n</untrusted_browser_console_output>")
        assertFalse(inner.contains("```"))
        assertTrue(inner.contains("\\`\\`\\`"))
        assertTrue(inner.toByteArray(StandardCharsets.UTF_8).size <= BrowserConsoleErrorFormatter.MAX_PAYLOAD_BYTES)
    }

    @Test
    fun capsMalformedEscapeCarryAndBumpsMutationEpochOnInPlaceProgress() {
        val parser = AnsiVt100RingBufferParser(maxLines = 100)
        val first = parser.append("progress 10%")
        val second = parser.append("\rprogress 90%")
        assertTrue(second.mutationEpoch > first.mutationEpoch)
        assertEquals("progress 90%", second.lines.single().plainText)

        // Unterminated 10KB CSI garbage must not cause unbounded carry or OOM/O(N^2) stall
        val hugeMalformedCsi = "\u001B[" + "1".repeat(10_000)
        val afterGarbage = parser.append(hugeMalformedCsi + "\nclean after\n")
        assertTrue(afterGarbage.lines.any { it.plainText == "clean after" })
    }
}
