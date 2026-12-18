// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.runtime

import android.os.Build
import android.system.Os
import ai.openvibe.android.core.thermal.ThermalMitigationRegistry
import ai.openvibe.android.engine.bootstrap.ProotSeccompSelfTester
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import kotlin.math.pow
import kotlin.math.roundToLong

data class MemoryCapsSpec(
    val jscRamBytes: Long,
    val nodeHeapMb: Int,
)

data class ProotLaunchSpec(
    val args: List<String>,
    val hostEnv: Map<String, String>,
    val rootfsDir: File,
    val bridgeDir: File,
    val socketFile: File,
    val guestRootPidFile: File,
    val prootTreePidFile: File,
    val guestConfigDir: File,
    val workspaceProjectDir: File,
    val opencodePassword: String,
    val proxyToken: String,
)

/**
 * Constructs least-privilege `libproot.so` arguments, sanitized `/usr/bin/env -i` environment,
 * synthetic `/proc` fallback binds under Android `hidepid=2`, and dual-runtime memory caps
 * (Section 1.4). Refuses spawning unless `activeProjectUuid` is strictly specified.
 */
class ProotCommandSpecificationBuilder(
    private val filesDir: File,
    private val nativeLibraryDir: File,
    private val kernelReleaseProvider: () -> String = { Os.uname().release },
    private val primaryAbiProvider: () -> String = { Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a" },
    private val procStatReadableProvider: () -> Boolean = { File("/proc/stat").let { it.exists() && it.canRead() } },
    private val cpuOnlineProvider: () -> String = {
        runCatching { File("/sys/devices/system/cpu/online").readText().trim() }.getOrDefault("0-3")
    },
) {
    fun buildLaunchSpec(
        activeProjectUuid: String?,
        synthesizedConfig: SynthesizedGuestConfig,
        opencodePassword: String = generate256BitBase64UrlSecret(),
        proxyToken: String = "",
        totalRamBytes: Long,
        oomKillCount: Int = 0,
        disableSeccompCompat: Boolean = false,
        useLifelineStdinDup: Boolean = true,
        thermalEnvOverrides: Map<String, String> = ThermalMitigationRegistry.directives.value.guestEnvOverrides,
    ): ProotLaunchSpec {
        val projectUuid = activeProjectUuid?.trim().orEmpty()
        require(projectUuid.isNotEmpty() && !projectUuid.contains('/') && !projectUuid.contains("..")) {
            "No pre-project daemon warming permitted: valid activeProjectUuid is required"
        }

        val prootBin = File(nativeLibraryDir, "libproot.so")
        val loaderBin = File(nativeLibraryDir, "libproot_loader.so")
        require(prootBin.isFile && loaderBin.isFile) {
            "Missing libproot.so or libproot_loader.so in ${nativeLibraryDir.absolutePath}"
        }

        val rootfsDir = File(filesDir, "rootfs")
        require(rootfsDir.isDirectory) { "Rootfs directory missing: ${rootfsDir.absolutePath}" }

        // 1. Pre-spawn hygiene: wipe both proot_tmp and guest /tmp; recreate 0700 bridge dir
        val prootTmpDir = wipeAndRecreateDir(File(filesDir, "runtime/proot_tmp"), mode = 448) // 0700
        wipeAndRecreateDir(File(rootfsDir, "tmp"), mode = 1023) // 01777
        val bridgeDir = wipeAndRecreateDir(File(filesDir, "runtime/opencode_bridge"), mode = 448) // 0700
        val socketFile = File(bridgeDir, "opencode.sock").apply { delete() }
        val bridgeCanonPath = socketFile.absoluteFile.parentFile!!.canonicalPath
        if (bridgeCanonPath.startsWith("/")) {
            val socketHostBytes = bridgeCanonPath.toByteArray(Charsets.UTF_8).size + 1 + socketFile.name.toByteArray(Charsets.UTF_8).size
            require(socketHostBytes <= 107) {
                "Host AF_UNIX opencode.sock path ($socketHostBytes bytes) exceeds Linux 107-byte sun_path limit: $bridgeCanonPath/${socketFile.name}"
            }
        }
        val guestRootPidFile = File(bridgeDir, "guest_root.pid").apply { delete() }
        val prootTreePidFile = File(filesDir, "runtime/proot_tree.pid")

        val npmCacheDir = File(filesDir, "cache/npm_persistent").apply { mkdirs() }
        val credBrokerDir = File(filesDir, "runtime/cred_broker").apply {
            mkdirs()
            runCatching { Os.chmod(absolutePath, 448) } // 0700
        }
        val workspaceProjectDir = File(filesDir, "workspace/$projectUuid").apply { mkdirs() }
        File(rootfsDir, "workspace/$projectUuid").mkdirs()

        // 2. Host-matched -k release string
        val (maj, min, pat) = ProotSeccompSelfTester.parseKernelMajorMinorPatch(kernelReleaseProvider())
        val abi = primaryAbiProvider()
        val isArm64 = abi == "arm64-v8a"
        val unameArg = "$maj.$min.$pat-openvibe-${if (isArm64) "arm64" else "x86_64"}"

        // 3. Synthetic /proc fallback under hidepid=2 if /proc/stat is unreadable
        val fakeProcBinds = if (!procStatReadableProvider()) {
            createSyntheticProcBinds(File(filesDir, "runtime/fake_proc"), cpuOnlineProvider(), unameArg)
        } else {
            emptyList()
        }

        // 4. Dual-runtime dynamic memory sizing
        val caps = computeMemoryCaps(totalRamBytes, oomKillCount)

        // 5. Ordered PRoot argument & clean `/usr/bin/env -i` vector
        val args = buildList {
            add(prootBin.absolutePath)
            add("--link2symlink")
            add("-0")
            add("-r")
            add(rootfsDir.absolutePath)
            add("-k")
            add(unameArg)
            add("--kill-on-exit")
            add("-b")
            add("/dev")
            add("-b")
            add("/dev/urandom:/dev/random")
            add("-b")
            add("/sys")
            add("-b")
            add("/proc")
            for ((hostPath, guestPath) in fakeProcBinds) {
                add("-b")
                add("$hostPath:$guestPath")
            }
            add("-b")
            add("${npmCacheDir.absolutePath}:/var/cache/npm")
            add("-b")
            add("${bridgeDir.absolutePath}:/run/openvibe-bridge")
            add("-b")
            add("${synthesizedConfig.configDir.absolutePath}:/run/openvibe-config")
            add("-b")
            add("${credBrokerDir.absolutePath}:/run/openvibe-cred")
            add("-b")
            add("${workspaceProjectDir.absolutePath}:/workspace/$projectUuid")
            add("-w")
            add("/workspace/$projectUuid")

            add("/usr/bin/env")
            add("-i")
            add("HOME=/root")
            add("USER=root")
            add("LANG=C.UTF-8")
            add("LC_ALL=C.UTF-8")
            add("TERM=xterm-256color")
            add("CI=true")
            add("DEBIAN_FRONTEND=noninteractive")
            add("GIT_TERMINAL_PROMPT=0")
            add("PIP_ONLY_BINARY=:all:")
            add("PIP_BREAK_SYSTEM_PACKAGES=1")
            add("SSH_AUTH_SOCK=/run/openvibe-cred/ssh-agent.sock")
            add("PATH=/opt/openvibe-shims/bin:/opt/opencode/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")

            // Kernel / Bun / JSC / glibc / libuv safety
            add("GIGACAGE_ENABLED=0")
            add("BUN_JSC_forceRAMSize=${caps.jscRamBytes}")
            add("BUN_FEATURE_FLAG_NO_ORPHANS=1")
            add("GLIBC_TUNABLES=glibc.pthread.rseq=0")
            add("UV_USE_IO_URING=0")
            add("UV_THREADPOOL_SIZE=2")
            add("npm_config_maxsockets=4")
            add("NODE_OPTIONS=--max-old-space-size=${caps.nodeHeapMb} --dns-result-order=ipv4first")

            // OpenCode v2.5.1 config & security isolation
            add("OPENCODE_PASSWORD=$opencodePassword")
            add("OPENCODE_CONFIG_DIR=/run/openvibe-config")
            add("OPENCODE_CONFIG=/run/openvibe-config/opencode.json")
            add("OPENCODE_CONFIG_CONTENT=${synthesizedConfig.opencodeJson}")
            add("OPENCODE_DB=/root/.local/share/opencode/opencode.db")
            add("OPENCODE_DISABLE_CHANNEL_DB=1")
            add("OPENCODE_DISABLE_PROJECT_CONFIG=1")
            add("OPENCODE_DISABLE_FILEWATCHER=1")
            add("OPENCODE_DISABLE_FFF=1")
            add("OPENCODE_DISABLE_AUTOUPDATE=1")
            add("OPENCODE_DISABLE_EMBEDDED_WEB_UI=1")
            add("OPENVIBE_BRIDGE_DIR=/run/openvibe-bridge")
            add("OPENVIBE_BRIDGE_SOCK=/run/openvibe-bridge/opencode.sock")
            add("OPENVIBE_LIFELINE_FD=3")
            for ((key, value) in thermalEnvOverrides.toSortedMap()) {
                if (key.isNotBlank()) {
                    add("$key=$value")
                }
            }

            if (useLifelineStdinDup) {
                // Bind parent ProcessBuilder stdin pipe onto FD 3 so kernel closes FD 3 on JVM death
                add("/bin/sh")
                add("-c")
                add("exec 3<&0 </dev/null; exec /usr/local/bin/node /opt/opencode/bin/openvibe-opencode-bridge.mjs")
            } else {
                add("/usr/local/bin/node")
                add("/opt/opencode/bin/openvibe-opencode-bridge.mjs")
            }
        }

        // Strict cleared host environment (never inherit Android Zygote env or set PROOT_WITH_LIBANDROID_SHMEM)
        val hostEnv = LinkedHashMap<String, String>().apply {
            put("PROOT_TMP_DIR", prootTmpDir.absolutePath)
            put("PROOT_LOADER", loaderBin.absolutePath)
            put("OPENVIBE_RO_CONFIG_HOST_DIR", synthesizedConfig.configDir.canonicalPath)
            if (disableSeccompCompat) {
                put("PROOT_NO_SECCOMP", "1")
            }
        }

        return ProotLaunchSpec(
            args = args,
            hostEnv = hostEnv,
            rootfsDir = rootfsDir,
            bridgeDir = bridgeDir,
            socketFile = socketFile,
            guestRootPidFile = guestRootPidFile,
            prootTreePidFile = prootTreePidFile,
            guestConfigDir = synthesizedConfig.configDir,
            workspaceProjectDir = workspaceProjectDir,
            opencodePassword = opencodePassword,
            proxyToken = proxyToken,
        )
    }

    private fun wipeAndRecreateDir(dir: File, mode: Int): File {
        if (dir.exists()) {
            dir.deleteRecursively()
        }
        dir.mkdirs()
        runCatching { Os.chmod(dir.absolutePath, mode) }
        return dir
    }

    private fun createSyntheticProcBinds(
        fakeProcDir: File,
        cpuOnline: String,
        unameArg: String,
    ): List<Pair<String, String>> {
        wipeAndRecreateDir(fakeProcDir, mode = 493) // 0755
        val cpuCount = parseOnlineCpuCount(cpuOnline).coerceAtLeast(1)
        val statFile = File(fakeProcDir, "stat").apply {
            val cpus = (0 until cpuCount).joinToString("\n") { "cpu$it 100 0 100 10000 0 0 0 0 0 0" }
            writeText("cpu  ${cpuCount * 100} 0 ${cpuCount * 100} ${cpuCount * 10000} 0 0 0 0 0 0\n$cpus\nintr 0\nctxt 0\nbtime 1700000000\nprocesses 100\nprocs_running 1\nprocs_blocked 0\n")
        }
        val loadavgFile = File(fakeProcDir, "loadavg").apply {
            writeText("0.10 0.10 0.10 1/100 1\n")
        }
        val uptimeFile = File(fakeProcDir, "uptime").apply {
            writeText("120.00 120.00\n")
        }
        val versionFile = File(fakeProcDir, "version").apply {
            writeText("Linux version $unameArg (openvibe@android) #1 SMP PREEMPT\n")
        }
        return listOf(
            statFile.absolutePath to "/proc/stat",
            loadavgFile.absolutePath to "/proc/loadavg",
            uptimeFile.absolutePath to "/proc/uptime",
            versionFile.absolutePath to "/proc/version",
        )
    }

    companion object {
        private val secureRandom = SecureRandom()
        private const val GIB = 1024L * 1024L * 1024L
        private const val MIB = 1024L * 1024L

        fun generate256BitBase64UrlSecret(): String {
            val bytes = ByteArray(32)
            secureRandom.nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }

        fun computeMemoryCaps(totalRamBytes: Long, oomKillCount: Int = 0): MemoryCapsSpec {
            val (baseJscBytes, jscFloorBytes, baseNodeMb, nodeFloorMb) = when {
                totalRamBytes <= 4L * GIB -> Quad(512L * MIB, 384L * MIB, 512, 384)
                totalRamBytes <= 6L * GIB -> Quad(768L * MIB, 512L * MIB, 896, 512)
                totalRamBytes <= 8L * GIB -> Quad(1024L * MIB, 640L * MIB, 1280, 640)
                else -> Quad(1536L * MIB, 768L * MIB, 1792, 768)
            }
            val factor = 0.80.pow(oomKillCount.coerceIn(0, 4))
            val jscBytes = maxOf(jscFloorBytes, (baseJscBytes.toDouble() * factor).roundToLong())
            val nodeMb = maxOf(nodeFloorMb, (baseNodeMb.toDouble() * factor).toInt())
            return MemoryCapsSpec(jscRamBytes = jscBytes, nodeHeapMb = nodeMb)
        }

        internal fun parseOnlineCpuCount(raw: String): Int {
            val range = Regex("""(\d+)-(\d+)""").find(raw)
            if (range != null) {
                val start = range.groupValues[1].toInt()
                val end = range.groupValues[2].toInt()
                return (end - start + 1).coerceAtLeast(1)
            }
            return raw.split(',').count { it.trim().isNotEmpty() }.coerceAtLeast(1)
        }

        private data class Quad(
            val baseJsc: Long,
            val floorJsc: Long,
            val baseNodeMb: Int,
            val floorNodeMb: Int,
        )
    }
}
