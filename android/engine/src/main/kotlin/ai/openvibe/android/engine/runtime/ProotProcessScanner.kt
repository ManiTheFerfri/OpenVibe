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
 * `/opt/opencode/bin/opencode`), verifying `starttime`, process state (skipping zombies), and UID
 * before sending signals so stale PIDs after crashes are reaped safely without PID-reuse hazards.
 *
 * Secret env vars and auth headers are redacted from [OrphanProcessMatch.cmdlineSummary].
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
        val canonicalFilesPrefix = runCatching { filesDir.canonicalPath }.getOrDefault(filesDir.absolutePath).trimEnd('/')
        val rawFilesPrefix = filesDir.absolutePath.trimEnd('/')
        val entries = procRootDir.listFiles() ?: return emptyList()
        val matches = mutableListOf<OrphanProcessMatch>()

        for (procEntry in entries) {
            val pid = procEntry.name.toIntOrNull() ?: continue
            if (pid <= 1 || pid == selfPid) continue
            if (readRealUid(procEntry) != selfUid) continue
            val cmdArgs = readCmdlineArgs(procEntry) ?: continue
            if (!matchesOwnedRuntime(cmdArgs, canonicalFilesPrefix, rawFilesPrefix)) continue
            val procStat = readProcStateAndStarttime(procEntry) ?: continue
            if (isExitedState(procStat.state)) continue
            matches += OrphanProcessMatch(
                pid = pid,
                starttime = procStat.starttime,
                cmdlineSummary = redactCmdlineSummary(cmdArgs),
            )
        }
        return matches
    }

    fun reapOrphanedDaemons(waitMs: Long = 600L): Int {
        val selfUid = selfUidProvider()
        val orphans = findOwnedRuntimeProcesses()
        if (orphans.isEmpty()) return 0

        var signaledCount = 0
        for (match in orphans) {
            val procDir = File(procRootDir, match.pid.toString())
            if (isLiveMatchingProcess(procDir, match.starttime, selfUid)) {
                runCatching {
                    signalSender(match.pid, OsConstants.SIGTERM)
                    signaledCount++
                }
            }
        }

        val deadlineNs = System.nanoTime() + waitMs * 1_000_000L
        while (System.nanoTime() < deadlineNs) {
            val remaining = orphans.filter { match ->
                val procDir = File(procRootDir, match.pid.toString())
                isLiveMatchingProcess(procDir, match.starttime, selfUid)
            }
            if (remaining.isEmpty()) return signaledCount
            try {
                Thread.sleep(50L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return signaledCount
            }
        }

        for (match in orphans) {
            val procDir = File(procRootDir, match.pid.toString())
            if (isLiveMatchingProcess(procDir, match.starttime, selfUid)) {
                runCatching { signalSender(match.pid, OsConstants.SIGKILL) }
            }
        }
        return signaledCount
    }

    private fun isLiveMatchingProcess(procDir: File, expectedStarttime: Long, expectedUid: Int): Boolean {
        val procStat = readProcStateAndStarttime(procDir) ?: return false
        if (isExitedState(procStat.state)) return false
        if (procStat.starttime != expectedStarttime) return false
        return readRealUid(procDir) == expectedUid
    }

    private fun isExitedState(state: Char): Boolean =
        state == 'Z' || state == 'X' || state == 'x'

    private fun matchesOwnedRuntime(
        cmdArgs: List<String>,
        canonicalFilesPrefix: String,
        rawFilesPrefix: String,
    ): Boolean {
        if (cmdArgs.isEmpty()) return false
        val arg0 = cmdArgs[0]
        val exeName = arg0.substringAfterLast('/')

        val isProotExe = exeName == "libproot.so" || exeName == "proot"
        if (isProotExe) {
            if (startsWithPathPrefix(arg0, canonicalFilesPrefix) || startsWithPathPrefix(arg0, rawFilesPrefix)) {
                return true
            }
            var i = 1
            while (i < cmdArgs.size) {
                val token = cmdArgs[i]
                when {
                    token == "-r" || token == "--rootfs" -> {
                        val rootArg = cmdArgs.getOrNull(i + 1)
                        if (rootArg != null &&
                            (startsWithPathPrefix(rootArg, canonicalFilesPrefix) || startsWithPathPrefix(rootArg, rawFilesPrefix))
                        ) {
                            return true
                        }
                        i += 2
                        continue
                    }
                    token.startsWith("--rootfs=") -> {
                        val rootArg = token.removePrefix("--rootfs=")
                        if (startsWithPathPrefix(rootArg, canonicalFilesPrefix) || startsWithPathPrefix(rootArg, rawFilesPrefix)) {
                            return true
                        }
                    }
                    token.startsWith("-r") && token.length > 2 -> {
                        val rootArg = token.removePrefix("-r")
                        if (startsWithPathPrefix(rootArg, canonicalFilesPrefix) || startsWithPathPrefix(rootArg, rawFilesPrefix)) {
                            return true
                        }
                    }
                }
                i++
            }
            return false
        }

        if (exeName == "opencode" && arg0 == OPENCODE_GUEST_BIN) {
            return true
        }

        if (exeName == "node") {
            val scriptArg = extractNodeEntryScript(cmdArgs) ?: return false
            return scriptArg == OPENCHAMBER_CLI_PATH || scriptArg == BRIDGE_SCRIPT_PATH
        }

        if (exeName == "sh" || exeName == "dash" || exeName == "bash") {
            var i = 1
            while (i < cmdArgs.size) {
                val token = cmdArgs[i]
                if (token == "--") break
                if (token == "-c" && i + 1 < cmdArgs.size) {
                    val script = cmdArgs[i + 1]
                    if (SHELL_EXEC_LAUNCHER_REGEX.containsMatchIn(script)) {
                        return true
                    }
                    if (script.contains("exec \"\$@\"") &&
                        i + 5 < cmdArgs.size &&
                        cmdArgs[i + 4].substringAfterLast('/') == "node" &&
                        cmdArgs[i + 5] == OPENCHAMBER_CLI_PATH
                    ) {
                        return true
                    }
                    return false
                }
                if (token == BRIDGE_SCRIPT_PATH || token == OPENCHAMBER_CLI_PATH) {
                    return true
                }
                if (!token.startsWith("-")) return false
                i++
            }
        }
        return false
    }

    private fun extractNodeEntryScript(cmdArgs: List<String>): String? {
        var i = 1
        while (i < cmdArgs.size) {
            val token = cmdArgs[i]
            if (token == "--") {
                return cmdArgs.getOrNull(i + 1)
            }
            if (token == "-e" || token == "--eval" || token == "-p" || token == "--print" || token == "-c" || token == "--check") {
                return null
            }
            if (token in NODE_OPTIONS_WITH_VALUE) {
                i += 2
                continue
            }
            if (token.startsWith("-")) {
                i++
                continue
            }
            return token
        }
        return null
    }

    private fun startsWithPathPrefix(path: String, prefix: String): Boolean {
        if (prefix.isEmpty()) return false
        return path == prefix || path.startsWith("$prefix/")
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

    private fun readProcStateAndStarttime(procDir: File): ProcStatInfo? {
        val raw = runCatching { File(procDir, "stat").readText() }.getOrNull() ?: return null
        val closeParen = raw.lastIndexOf(')')
        if (closeParen < 0 || closeParen + 2 >= raw.length) return null
        val tail = raw.substring(closeParen + 2).trim().split(Regex("\\s+"))
        val state = tail.getOrNull(0)?.firstOrNull() ?: return null
        // Field 22 is starttime (index 19 in zero-based tail after comm + space).
        val starttime = tail.getOrNull(19)?.toLongOrNull() ?: return null
        return ProcStatInfo(state = state, starttime = starttime)
    }

    private data class ProcStatInfo(
        val state: Char,
        val starttime: Long,
    )

    companion object {
        private const val OPENCODE_GUEST_BIN = "/opt/opencode/bin/opencode"
        private const val OPENCHAMBER_CLI_PATH = "/usr/local/lib/node_modules/@openchamber/web/build/bin/cli.js"
        private const val BRIDGE_SCRIPT_PATH = "/opt/opencode/bin/openvibe-opencode-bridge.mjs"
        private const val MAX_SUMMARY_LENGTH = 180

        private val NODE_OPTIONS_WITH_VALUE = setOf(
            "-r",
            "--require",
            "--loader",
            "--experimental-loader",
            "--import",
            "--input-type",
            "--conditions",
            "-C",
            "--env-file",
            "--env-file-if-exists",
            "--title",
            "--max-old-space-size",
            "--redirect-warnings",
            "--diagnostic-dir",
        )

        private val SHELL_EXEC_LAUNCHER_REGEX = Regex(
            pattern = "(?:^|[;&|]{1,2})\\s*(?:exec\\s+)?(?:(?:\\S*/)?node\\s+(?:--?[A-Za-z0-9._=-]+\\s+)*)?(?:${Regex.escape(BRIDGE_SCRIPT_PATH)}|${Regex.escape(OPENCHAMBER_CLI_PATH)})(?:\\s|$|;|&)",
        )

        private val SECRET_ENV_ARG_REGEX = Regex(
            pattern = "^(OPENCHAMBER_UI_PASSWORD|OPENCODE_CONFIG_CONTENT|OPENCODE_PASSWORD|AUTHORIZATION|X[-_]OPENVIBE[-_]PROXY[-_]TOKEN)=.*$",
            options = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val INLINE_SECRET_KV_REGEX = Regex(
            pattern = "(?i)(--password|OPENCHAMBER_UI_PASSWORD|OPENCODE_CONFIG_CONTENT|OPENCODE_PASSWORD|x-openvibe-proxy-token|authorization|api_key|apiKey|Cookie)(\\s*(?:\\\\?[\"'])?\\s*[:=]\\s*|\\s+)(\\\\\"(?:[^\\\\]|\\\\(?!\"))*\\\\\"|\"[^\"]*\"|'[^']*'|(?i:bearer|basic)\\s+[^\\s,;]+|[^\\s,;}\"']+)",
        )

        internal fun redactCmdlineSummary(cmdArgs: List<String>): String {
            val redacted = mutableListOf<String>()
            var redactNext = false
            for (arg in cmdArgs) {
                if (redactNext) {
                    redacted += "[REDACTED]"
                    redactNext = false
                    continue
                }
                if (arg.equals("--password", ignoreCase = true)) {
                    redacted += arg
                    redactNext = true
                    continue
                }
                val envMatch = SECRET_ENV_ARG_REGEX.matchEntire(arg)
                redacted += if (envMatch != null) {
                    "${envMatch.groupValues[1]}=[REDACTED]"
                } else {
                    INLINE_SECRET_KV_REGEX.replace(arg) { m ->
                        "${m.groupValues[1]}${m.groupValues[2]}[REDACTED]"
                    }
                }
            }
            return redacted.joinToString(" ").take(MAX_SUMMARY_LENGTH)
        }
    }
}
