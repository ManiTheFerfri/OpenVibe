// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.transcript

import ai.openvibe.android.feature.transcript.diff.DiffBreakerTrigger
import ai.openvibe.android.feature.transcript.diff.DiffCircuitBreaker
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class M19DiffCircuitBreakerTests {
    @Test
    fun allThreeDiffCircuitBreakerTriggersTripWithoutFullRender() {
        // Trigger 1: > 2,500 lines
        val linesOver2500 = buildString {
            repeat(1_300) { append("line $it\n") }
        }
        val lineTrip = DiffCircuitBreaker.evaluate(linesOver2500, linesOver2500)
        assertTrue(lineTrip.tripped)
        assertEquals(DiffBreakerTrigger.LINE_COUNT_EXCEEDED, lineTrip.trigger)

        // Trigger 2: > 512,000 B (500 KiB) under 2,500 lines
        val lineOf300Chars = "x".repeat(300)
        val largeBytes = buildString {
            repeat(1_000) { append(lineOf300Chars).append('\n') }
        }
        val bytesTrip = DiffCircuitBreaker.evaluate(largeBytes, largeBytes)
        assertTrue(bytesTrip.tripped)
        assertEquals(DiffBreakerTrigger.BYTE_SIZE_EXCEEDED, bytesTrip.trigger)

        // Trigger 3: single line > 4,096 chars (e.g. minified JS bundle)
        val minifiedLine = "var a=1;".repeat(600) // 4,800 chars
        val lineWidthTrip = DiffCircuitBreaker.evaluate("before\n", "$minifiedLine\n")
        assertTrue(lineWidthTrip.tripped)
        assertEquals(DiffBreakerTrigger.SINGLE_LINE_CHARS_EXCEEDED, lineWidthTrip.trigger)

        // Small clean file does NOT trip
        val clean = DiffCircuitBreaker.evaluate("val x = 1\n", "val x = 2\n")
        assertFalse(clean.tripped)

        // Bounded line extractor caps at 200 lines & safely truncates >4096 char single lines
        val bounded = DiffCircuitBreaker.extractBoundedLines("$minifiedLine\nline2", maxLines = 200)
        assertEquals(2, bounded.size)
        assertTrue(bounded[0].endsWith("… [truncated]"))

        // Verify O(1) inline UTF-8 byte counter matches String.toByteArray(UTF_8) across ASCII, Persian, and 4-byte emoji
        val unicodeSample = "سلام دنیا 🚀 test\nخط دوم 😊\n"
        val unicodeResult = DiffCircuitBreaker.evaluate(unicodeSample, "")
        assertEquals(unicodeSample.toByteArray(StandardCharsets.UTF_8).size.toLong(), unicodeResult.totalBytes)
    }
}
