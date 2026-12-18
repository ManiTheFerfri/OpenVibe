// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.ipc

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class M18GuestPortScannerTests {
    @Test
    fun detectsAnsiStrippedUrlsAndBannersWhileExcludingInternalEnginePorts() = runBlocking {
        val scanner = GuestPortScanner(
            tcpProbe = { host, port, _ ->
                when (port) {
                    5173 -> host == "127.0.0.1"
                    3000 -> host == "::1"
                    8080 -> true
                    else -> false
                }
            },
        )

        val stdout = """
            Starting OpenCode daemon on http://127.0.0.1:4096
            Interceptor at http://127.0.0.1:4097
            \u001b[32mVITE v6.1.0\u001b[0m  ready in 140 ms
            \u001b[36m  ➜  Local:   http://localhost:5173/\u001b[0m
            Server listening on http://[::1]:3000
            Started on port 8080
        """.trimIndent().replace("\\u001b", "\u001B")

        val detected = scanner.ingestToolOutput(stdout, "npm run dev")
        assertEquals(listOf(5173, 3000, 8080), detected.map { it.port })
        assertEquals(LoopbackFamily.IPV4, detected[0].family)
        assertEquals(LoopbackFamily.IPV6, detected[1].family)
        assertEquals(LoopbackFamily.DUAL_STACK, detected[2].family)
        assertEquals(3, scanner.observeDetectedGuestPorts().value.size)
    }

    @Test
    fun manualProbeRejectsReservedInternalAndPrivilegedPorts() = runBlocking {
        val scanner = GuestPortScanner(
            tcpProbe = { _, port, _ -> port == 5173 },
        )

        assertTrue(scanner.probeManualPort(80).isFailure)
        assertTrue(scanner.probeManualPort(4096).isFailure)
        assertTrue(scanner.probeManualPort(4097).isFailure)
        assertTrue(scanner.probeManualPort(4098).isFailure)
        assertTrue(scanner.probeManualPort(4099).isFailure)

        val ok = scanner.probeManualPort(5173)
        assertTrue(ok.isSuccess)
        assertTrue(ok.getOrThrow().isManual)
        assertEquals(5173, ok.getOrThrow().port)
    }
}
