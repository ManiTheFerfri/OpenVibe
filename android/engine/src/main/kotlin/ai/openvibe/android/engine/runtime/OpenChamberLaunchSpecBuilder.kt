// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.runtime

import ai.openvibe.android.core.thermal.ThermalMitigationRegistry
import ai.openvibe.android.engine.bootstrap.ProotSeccompSelfTester
import android.os.Build
import android.system.Os
import java.io.File

data class OpenChamberLaunchSpec(
    val args: List<String>,
    val hostEnv: Map<String, String>,
    val rootfsDir: File,
    val guestHomeDir: File,
    val guestConfigDir: File,
    val port: Int,
    val baseUrl: String,
    val uiPassword: String,
    val guestWorkDir: String,
    val hostWorkDir: String,
)

/**
 * Builds the `libproot.so` + `node @openchamber/web serve --foreground` launch specification.
 *
 * Uses OpenChamber's bundled UI/PTY/SSE stack (replacing the legacy `openvibe-opencode-bridge` +
 * native compose views for interactive UI) while keeping all PRoot kernel/glibc/seccomp/RO-config
 * hardening, read-only vault-backed BYOK proxy config (`/run/openvibe-config/opencode.json`),
 * file-based `OPENCHAMBER_UI_PASSWORD` loading (keeping secrets out of PRoot argv), and direct
 * host phone storage bind mounts intact.
 */
class OpenChamberLaunchSpecBuilder(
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
        port: Int,
        synthesizedConfig: SynthesizedGuestConfig,
        workspaceGuestDir: String,
        workspaceHostDir: String,
        extraBindMounts: List<Pair<String, String>> = emptyList(),
        uiPassword: String = ProotCommandSpecificationBuilder.generate256BitBase64UrlSecret(),
        totalRamBytes: Long,
        oomKillCount: Int = 0,
        disableSeccompCompat: Boolean = false,
        thermalEnvOverrides: Map<String, String> = ThermalMitigationRegistry.directives.value.guestEnvOverrides,
    ): OpenChamberLaunchSpec {
        require(port in 1..65535) { "Invalid OpenChamber port: $port" }
        require(uiPassword.isNotEmpty() && uiPassword.none { it == '\u0000' || it == '\r' || it == '\n' }) {
            "Invalid OpenChamber UI password: must be non-empty and free of NUL/CR/LF characters"
        }
        val cleanWorkDir = workspaceGuestDir.trim().ifEmpty { "/root/projects-private" }

        val prootBin = File(nativeLibraryDir, "libproot.so")
        val loaderBin = File(nativeLibraryDir, "libproot_loader.so")
        require(prootBin.isFile && loaderBin.isFile) {
            "Missing libproot.so or libproot_loader.so in ${nativeLibraryDir.absolutePath}"
        }

        val rootfsDir = File(filesDir, "rootfs")
        require(rootfsDir.isDirectory) { "Rootfs directory missing: ${rootfsDir.absolutePath}" }

        // Pre-spawn hygiene: clean temp dirs, prepare persistent guest home & caches
        val prootTmpDir = wipeAndRecreateDir(File(filesDir, "runtime/proot_tmp"), mode = 448) // 0700
        wipeAndRecreateDir(File(rootfsDir, "tmp"), mode = 1023) // 01777
        val guestHomeDir = File(filesDir, "runtime/guest_home").apply {
            mkdirs()
            File(this, "projects-private").mkdirs()
            File(this, ".config/openchamber").mkdirs()
            File(this, ".local/share/opencode").mkdirs()
        }
        val npmCacheDir = File(filesDir, "cache/npm_persistent").apply { mkdirs() }
        val credBrokerDir = File(filesDir, "runtime/cred_broker").apply {
            mkdirs()
            runCatching { Os.chmod(absolutePath, 448) }
        }
        require(!SafeGuestFileIo.isSymbolicLink(synthesizedConfig.configDir)) {
            "Refusing to write runtime credentials into symlinked config dir: ${synthesizedConfig.configDir.path}"
        }
        val uiPasswordFile = File(synthesizedConfig.configDir, UI_PASSWORD_FILENAME)
        SafeGuestFileIo.writeRegularFileAtomicNoFollow(
            target = uiPasswordFile,
            bytes = uiPassword.toByteArray(Charsets.UTF_8),
            mode = 256, // 0400
            stopAtRoot = filesDir,
        )

        val (maj, min, pat) = ProotSeccompSelfTester.parseKernelMajorMinorPatch(kernelReleaseProvider())
        val isArm64 = primaryAbiProvider() == "arm64-v8a"
        val unameArg = "$maj.$min.$pat-openvibe-${if (isArm64) "arm64" else "x86_64"}"

        val fakeProcBinds = if (!procStatReadableProvider()) {
            createSyntheticProcBinds(File(filesDir, "runtime/fake_proc"), cpuOnlineProvider(), unameArg)
        } else {
            emptyList()
        }

        val caps = ProotCommandSpecificationBuilder.computeMemoryCaps(totalRamBytes, oomKillCount)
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
                addBindMount(hostPath, guestPath)
            }
            addBindMount(guestHomeDir.absolutePath, "/root")
            addBindMount(npmCacheDir.absolutePath, "/var/cache/npm")
            addBindMount(synthesizedConfig.configDir.absolutePath, "/run/openvibe-config")
            addBindMount(credBrokerDir.absolutePath, "/run/openvibe-cred")

            val seenBinds = HashSet<String>()
            for ((hostPath, guestPath) in extraBindMounts) {
                val h = hostPath.trim()
                val g = guestPath.trim()
                if (h.isEmpty() || g.isEmpty()) continue
                requireBindPathSafe(h, "host")
                requireBindPathSafe(g, "guest")
                if (File(h).exists() && seenBinds.add("$h:$g")) {
                    add("-b")
                    add("$h:$g")
                }
            }
            add("-w")
            add(cleanWorkDir)

            add("/usr/bin/env")
            add("-i")
            add("HOME=/root")
            add("USER=root")
            add("LANG=C.UTF-8")
            add("LC_ALL=C.UTF-8")
            add("TERM=xterm-256color")
            add("COLORTERM=truecolor")
            add("DEBIAN_FRONTEND=noninteractive")
            add("GIT_TERMINAL_PROMPT=0")
            add("PIP_ONLY_BINARY=:all:")
            add("PIP_BREAK_SYSTEM_PACKAGES=1")
            add("SSH_AUTH_SOCK=/run/openvibe-cred/ssh-agent.sock")
            add("PATH=/opt/openvibe-shims/bin:/opt/opencode/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")

            // Kernel / JSC / glibc / libuv safety + SELinux netlink shim
            add("GIGACAGE_ENABLED=0")
            add("BUN_JSC_forceRAMSize=${caps.jscRamBytes}")
            add("BUN_FEATURE_FLAG_NO_ORPHANS=1")
            add("GLIBC_TUNABLES=glibc.pthread.rseq=0")
            add("UV_USE_IO_URING=0")
            add("UV_THREADPOOL_SIZE=2")
            add("npm_config_maxsockets=4")
            add(
                "NODE_OPTIONS=--max-old-space-size=${caps.nodeHeapMb} " +
                    "--dns-result-order=ipv4first --require /opt/openvibe/android-shim.cjs",
            )

            // OpenChamber + embedded OpenCode v2.5.1 config (secrets stay out of PRoot argv)
            add("OPENCHAMBER_HOST=127.0.0.1")
            add("OPENCHAMBER_PORT=$port")
            add("OPENCHAMBER_RELAY_HOST=off")
            add("OPENCHAMBER_DESKTOP_NOTIFY=true")
            add("OPENCODE_BINARY=/opt/opencode/bin/opencode")
            add("OPENCHAMBER_OPENCODE_BIN=/opt/opencode/bin/opencode")
            add("OPENCODE_CONFIG_DIR=/run/openvibe-config")
            add("OPENCODE_CONFIG=/run/openvibe-config/opencode.json")
            add("OPENCODE_DB=/root/.local/share/opencode/opencode.db")
            add("OPENCODE_DISABLE_CHANNEL_DB=1")
            add("OPENCODE_DISABLE_FILEWATCHER=1")
            add("OPENCODE_DISABLE_FFF=1")
            add("OPENCODE_DISABLE_AUTOUPDATE=true")
            for ((key, value) in thermalEnvOverrides.toSortedMap()) {
                require(key !in RESERVED_THERMAL_OVERRIDE_KEYS) {
                    "Refusing reserved environment override key: $key"
                }
                require(!value.contains('\u0000')) {
                    "Refusing NUL character in environment override value for key: $key"
                }
                if (key.isNotBlank() && !key.contains('=') && !key.contains('\u0000')) {
                    add("$key=$value")
                }
            }

            add("/bin/sh")
            add("-c")
            add("pw=\$(cat \"\$1\") || exit 1; export OPENCHAMBER_UI_PASSWORD=\"\$pw\"; unset pw; shift; exec \"\$@\"")
            add("_")
            add("/run/openvibe-config/$UI_PASSWORD_FILENAME")
            add("/usr/local/bin/node")
            add("/usr/local/lib/node_modules/@openchamber/web/build/bin/cli.js")
            add("serve")
            add("--foreground")
            add("--port")
            add(port.toString())
        }

        // Strict cleared host environment (never set PROOT_WITH_LIBANDROID_SHMEM)
        val hostEnv = LinkedHashMap<String, String>().apply {
            put("PROOT_TMP_DIR", prootTmpDir.absolutePath)
            put("PROOT_LOADER", loaderBin.absolutePath)
            put("OPENVIBE_RO_CONFIG_HOST_DIR", synthesizedConfig.configDir.canonicalPath)
            if (disableSeccompCompat) {
                put("PROOT_NO_SECCOMP", "1")
            }
        }

        return OpenChamberLaunchSpec(
            args = args,
            hostEnv = hostEnv,
            rootfsDir = rootfsDir,
            guestHomeDir = guestHomeDir,
            guestConfigDir = synthesizedConfig.configDir,
            port = port,
            baseUrl = "http://127.0.0.1:$port",
            uiPassword = uiPassword,
            guestWorkDir = cleanWorkDir,
            hostWorkDir = workspaceHostDir,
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
        val cpuCount = ProotCommandSpecificationBuilder.parseOnlineCpuCount(cpuOnline).coerceAtLeast(1)
        val statFile = File(fakeProcDir, "stat").apply {
            val cpus = (0 until cpuCount).joinToString("\n") { "cpu$it 100 0 100 10000 0 0 0 0 0 0" }
            writeText("cpu  ${cpuCount * 100} 0 ${cpuCount * 100} ${cpuCount * 10000} 0 0 0 0 0 0\n$cpus\nintr 0\nctxt 0\nbtime 1700000000\nprocesses 100\nprocs_running 1\nprocs_blocked 0\n")
        }
        val loadavgFile = File(fakeProcDir, "loadavg").apply { writeText("0.10 0.10 0.10 1/100 1\n") }
        val uptimeFile = File(fakeProcDir, "uptime").apply { writeText("120.00 120.00\n") }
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

    private fun MutableList<String>.addBindMount(hostPath: String, guestPath: String) {
        val h = requireBindPathSafe(hostPath, "host")
        val g = requireBindPathSafe(guestPath, "guest")
        add("-b")
        add("$h:$g")
    }

    private fun requireBindPathSafe(path: String, label: String): String {
        require(path.isNotEmpty() && path.none { it == ':' || it == '\u0000' || it == '\r' || it == '\n' }) {
            "Unsafe PRoot bind $label path: contains disallowed delimiter or control character"
        }
        return path
    }

    companion object {
        const val UI_PASSWORD_FILENAME = ".openchamber-ui-password"
        private val RESERVED_THERMAL_OVERRIDE_KEYS = setOf(
            "NODE_OPTIONS",
            "OPENCHAMBER_UI_PASSWORD",
            "OPENCODE_CONFIG",
            "LD_PRELOAD",
        )
    }
}
