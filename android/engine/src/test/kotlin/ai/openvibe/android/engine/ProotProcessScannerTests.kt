// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine

import ai.openvibe.android.engine.runtime.ProotProcessScanner
import android.app.Application
import android.system.OsConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ProotProcessScannerTests {
    @get:Rule
    val tempDir = TemporaryFolder()

    private fun writeProc(
        procRoot: File,
        pid: Int,
        uid: Int,
        cmdArgs: List<String>,
        starttime: Long,
        state: Char = 'S',
    ) {
        val d = File(procRoot, pid.toString()).apply { mkdirs() }
        File(d, "status").writeText("Name:\ttest\nUid:\t$uid\t$uid\t$uid\t$uid\n")
        File(d, "cmdline").writeBytes(cmdArgs.joinToString("\u0000").toByteArray(Charsets.UTF_8))
        File(d, "stat").writeText("$pid (test) $state 1 1 1 0 -1 0 0 0 0 0 10 5 0 0 20 0 1 0 $starttime 100 10\n")
    }

    @Test
    fun redactsSecretsFromCmdlineSummary() {
        val redacted = ProotProcessScanner.redactCmdlineSummary(
            listOf(
                "/usr/bin/env",
                "OPENCHAMBER_UI_PASSWORD=super-secret-pw",
                "OPENCODE_CONFIG_CONTENT={\"headers\":{\"x-openvibe-proxy-token\":\"tok-xyz\"}}",
                "OPENCODE_PASSWORD=opencode-secret",
                "Authorization: Bearer bearer-secret-123",
                "x-openvibe-proxy-token: inline-tok",
            ),
        )
        assertFalse(redacted.contains("super-secret-pw"))
        assertFalse(redacted.contains("tok-xyz"))
        assertFalse(redacted.contains("opencode-secret"))
        assertFalse(redacted.contains("bearer-secret-123"))
        assertFalse(redacted.contains("inline-tok"))
        assertTrue(redacted.contains("[REDACTED]"))

        val extended = ProotProcessScanner.redactCmdlineSummary(
            listOf(
                "OPENCODE_CONFIG_CONTENT={\n  \"key\": \"multi-line-secret\"\n}",
                "{\"headers\":{\"x-openvibe-proxy-token\":\"json-tok-99\"}}",
                "\\\"x-openvibe-proxy-token\\\":\\\"escaped-tok-88\\\"",
                "api_key=sk-underscore-secret",
                "apiKey=sk-camel-secret",
                "Cookie: session=cookie-secret",
                "--password",
                "cli-pw-secret",
            ),
        )
        for (secret in listOf("multi-line-secret", "json-tok-99", "escaped-tok-88", "sk-underscore-secret", "sk-camel-secret", "cookie-secret", "cli-pw-secret")) {
            assertFalse("Secret leaked in summary ($secret): $extended", extended.contains(secret))
        }
    }

    @Test
    fun matchesOnlyStrictExecutableAndArgvTokensAndSkipsZombies() {
        val root = tempDir.newFolder("strict-scan")
        val filesRoot = File(root, "files").apply { mkdirs() }
        val procRoot = File(root, "proc").apply { mkdirs() }

        // Should match
        writeProc(
            procRoot,
            201,
            10042,
            listOf("/data/app/libproot.so", "-r", "${filesRoot.absolutePath}/rootfs"),
            1001L,
        )
        writeProc(
            procRoot,
            202,
            10042,
            listOf("/usr/local/bin/node", "/usr/local/lib/node_modules/@openchamber/web/build/bin/cli.js", "serve"),
            1002L,
        )
        writeProc(
            procRoot,
            203,
            10042,
            listOf("/bin/sh", "-c", "exec 3<&0 </dev/null; exec /usr/local/bin/node /opt/opencode/bin/openvibe-opencode-bridge.mjs"),
            1003L,
        )
        writeProc(
            procRoot,
            204,
            10042,
            listOf("/opt/opencode/bin/opencode", "serve", "--stdio"),
            1004L,
        )
        writeProc(
            procRoot,
            205,
            10042,
            listOf("/data/app/libproot.so", "--rootfs=${filesRoot.absolutePath}/rootfs"),
            1005L,
        )
        writeProc(
            procRoot,
            206,
            10042,
            listOf("/data/app/libproot.so", "-r${filesRoot.absolutePath}/rootfs"),
            1006L,
        )
        writeProc(
            procRoot,
            207,
            10042,
            listOf(
                "/bin/sh",
                "-c",
                "pw=\$(cat \"\$1\") || exit 1; export OPENCHAMBER_UI_PASSWORD=\"\$pw\"; unset pw; shift; exec \"\$@\"",
                "_",
                "/run/openvibe-config/.openchamber-ui-password",
                "/usr/local/bin/node",
                "/usr/local/lib/node_modules/@openchamber/web/build/bin/cli.js",
                "serve",
            ),
            1007L,
        )

        // Should NOT match (unrelated processes mentioning filesDir / @openchamber/web, or zombies)
        writeProc(procRoot, 301, 10042, listOf("/system/bin/cat", "${filesRoot.absolutePath}/logs.txt"), 2001L)
        writeProc(procRoot, 302, 10042, listOf("/usr/bin/grep", "@openchamber/web", "notes.txt"), 2002L)
        writeProc(procRoot, 303, 10042, listOf("/usr/local/bin/node", "other.js", "--note", "@openchamber/web"), 2003L)
        writeProc(procRoot, 304, 10042, listOf("/opt/opencode/bin/opencode", "serve"), 2004L, state = 'Z')
        writeProc(procRoot, 305, 10042, listOf("/opt/opencode/bin/opencode", "serve"), 2005L, state = 'X')
        writeProc(
            procRoot,
            306,
            10042,
            listOf("/bin/sh", "-c", "grep /usr/local/lib/node_modules/@openchamber/web/build/bin/cli.js log.txt"),
            2006L,
        )
        writeProc(
            procRoot,
            307,
            10042,
            listOf("/usr/local/bin/node", "tool.js", "--ref", "/usr/local/lib/node_modules/@openchamber/web/build/bin/cli.js"),
            2007L,
        )
        writeProc(
            procRoot,
            308,
            10042,
            listOf("/usr/local/bin/node", "-e", "console.log('/usr/local/lib/node_modules/@openchamber/web/build/bin/cli.js')"),
            2008L,
        )

        val scanner = ProotProcessScanner(
            filesDir = filesRoot,
            procRootDir = procRoot,
            selfPidProvider = { 100 },
            selfUidProvider = { 10042 },
            signalSender = { _, _ -> },
        )
        val pids = scanner.findOwnedRuntimeProcesses().map { it.pid }.toSet()
        assertEquals(setOf(201, 202, 203, 204, 205, 206, 207), pids)
    }

    @Test
    fun reapRechecksUidAndReturnsEarlyWithoutSigkillWhenInterrupted() {
        val root = tempDir.newFolder("reap-sec")
        val filesRoot = File(root, "files").apply { mkdirs() }
        val procRoot = File(root, "proc").apply { mkdirs() }

        writeProc(procRoot, 401, 10042, listOf("/opt/opencode/bin/opencode", "serve"), 4001L)

        // 1. Interrupt during wait must restore interrupt flag and NOT send SIGKILL
        val interruptSignals = CopyOnWriteArrayList<Pair<Int, Int>>()
        val sigtermSent = CountDownLatch(1)
        val scanner = ProotProcessScanner(
            filesDir = filesRoot,
            procRootDir = procRoot,
            selfPidProvider = { 100 },
            selfUidProvider = { 10042 },
            signalSender = { pid, sig ->
                interruptSignals += pid to sig
                if (sig == OsConstants.SIGTERM) sigtermSent.countDown()
            },
        )
        val interruptedAfterReturn = AtomicBoolean(false)
        val worker = Thread {
            scanner.reapOrphanedDaemons(waitMs = 5_000L)
            interruptedAfterReturn.set(Thread.currentThread().isInterrupted)
        }
        worker.start()
        assertTrue(sigtermSent.await(2, TimeUnit.SECONDS))
        worker.interrupt()
        worker.join(2_000L)

        assertTrue("Thread interrupt flag must be restored", interruptedAfterReturn.get())
        assertEquals(listOf(401 to OsConstants.SIGTERM), interruptSignals.toList())

        // 2. If UID changes during wait, SIGKILL must NOT be sent
        val uidSignals = CopyOnWriteArrayList<Pair<Int, Int>>()
        val uidScanner = ProotProcessScanner(
            filesDir = filesRoot,
            procRootDir = procRoot,
            selfPidProvider = { 100 },
            selfUidProvider = { 10042 },
            signalSender = { pid, sig ->
                uidSignals += pid to sig
                if (sig == OsConstants.SIGTERM) {
                    // Simulate PID reuse by another UID before wait finishes
                    writeProc(procRoot, 401, 10099, listOf("/opt/opencode/bin/opencode", "serve"), 4001L)
                }
            },
        )
        uidScanner.reapOrphanedDaemons(waitMs = 200L)
        assertEquals(listOf(401 to OsConstants.SIGTERM), uidSignals.toList())
    }
}
