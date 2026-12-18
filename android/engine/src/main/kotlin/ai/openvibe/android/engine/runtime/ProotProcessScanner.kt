// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.runtime

import android.os.Process as AndroidProcess
import android.system.Os
import android.system.OsConstants
import java.io.File

data class OrphanProcessMatch(
    val pid: Int,
    val starttime: Long,
    val cmdlineSummary: String,
)

/**
 * Enumerates `/proc/<pid>` strictly owned by this app UID (`myUid`) and matching OpenVibe's
 * isolated `filesDir` guest runtime (`libproot.so`, `@openchamber/web`, `openvibe-opencode-bridge.mjs`,
 * `/opt/opencode/bin/opencode`), verifying `starttime` before sending signals so stale PIDs
 * after crashes are reaped safely without PID-reuse hazards.
 */
class ProotProcessScanner(
    private val filesDir: File,
    private val procRootDir: File = File("/proc"),
    private val selfPidProvider: () -> Int = { Os.getpid() },
    private val selfUidProvider: () -> Int = { AndroidProcess.myUid() },
    private val signalSender: (pid: Int, signal: Int) -> Unit = { pid, sig -> Os.kill(pid, sig) },
) {
    fun findOwnedRuntimeProcesses(): List<OrphanProcessMatch> {
        val selfPid = selfPidProvider()
        val selfUid = selfUidProvider()
        val filesPrefix = runCatching { filesDir.canonicalPath }.getOrDefault(filesDir.absolutePath)
        val entries = procRootDir.listFiles() ?: return emptyList()
        val matches = mutableListOf<OrphanProcessMatch>()

        for (procEntry in entries) {
            val pid = procEntry.name.toIntOrNull() ?: continue
            if (pid <= 1 || pid == selfPid) continue
            if (readRealUid(procEntry) != selfUid) continue
            val cmdArgs = readCmdlineArgs(procEntry) ?: continue
            val cmdJoined = cmdArgs.joinToString(" ")
            val belongsToFilesDir = cmdJoined.contains(filesPrefix) || cmdJoined.contains(filesDir.absolutePath)
            val isOpenVibeGuest = cmdJoined.contains("@openchamber/web") ||
                cmdJoined.contains("openvibe-opencode-bridge.mjs") ||
                cmdJoined.contains("/opt/opencode/bin/opencode")
            if (!belongsToFilesDir && !isOpenVibeGuest) continue
            val starttime = readStarttime(procEntry) ?: continue
            matches += OrphanProcessMatch(
                pid = pid,
                starttime = starttime,
                cmdlineSummary = cmdJoined.take(180),
            )
        }
        return matches
    }

    fun reapOrphanedDaemons(waitMs: Long = 600L): Int {
        val orphans = findOwnedRuntimeProcesses()
        if (orphans.isEmpty()) return 0

        for (match in orphans) {
            val procDir = File(procRootDir, match.pid.toString())
            if (readStarttime(procDir) == match.starttime && readRealUid(procDir) == selfUidProvider()) {
                runCatching { signalSender(match.pid, OsConstants.SIGTERM) }
            }
        }

        val deadlineNs = System.nanoTime() + waitMs * 1_000_000L
        while (System.nanoTime() < deadlineNs) {
            val remaining = orphans.filter { match ->
                val procDir = File(procRootDir, match.pid.toString())
                readStarttime(procDir) == match.starttime
            }
            if (remaining.isEmpty()) return orphans.size
            try {
                Thread.sleep(50L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }

        for (match in orphans) {
            val procDir = File(procRootDir, match.pid.toString())
            if (readStarttime(procDir) == match.starttime && readRealUid(procDir) == selfUidProvider()) {
                runCatching { signalSender(match.pid, OsConstants.SIGKILL) }
            }
        }
        return orphans.size
    }

    private fun readRealUid(procDir: File): Int? {
        val statusFile = File(procDir, "status")
        val lines = runCatching { statusFile.readLines() }.getOrNull() ?: return null
        val uidLine = lines.firstOrNull { it.startsWith("Uid:") } ?: return null
        return uidLine.removePrefix("Uid:").trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull()
    }

    private fun readCmdlineArgs(procDir: File): List<String>? {
        val bytes = runCatching { File(procDir, "cmdline").readBytes() }.getOrNull() ?: return null
        if (bytes.isEmpty()) return null
        return bytes.toString(Charsets.UTF_8)
            .split('\u0000')
            .filter { it.isNotEmpty() }
            .takeIf { it.isNotEmpty() }
    }

    private fun readStarttime(procDir: File): Long? {
        val raw = runCatching { File(procDir, "stat").readText() }.getOrNull() ?: return null
        val closeParen = raw.lastIndexOf(')')
        if (closeParen < 0 || closeParen + 2 >= raw.length) return null
        val tail = raw.substring(closeParen + 2).trim().split(Regex("\\s+"))
        // Field 22 is starttime (index 19 in zero-based tail after comm + space).
        return tail.getOrNull(19)?.toLongOrNull()
    }
}
