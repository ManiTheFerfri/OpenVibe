package ai.openvibe.android.engine.bootstrap

import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import android.content.Context
import android.os.Build
import android.system.Os
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

data class ProotCommandResult(
    val exitCode: Int,
    val output: String,
    val timedOut: Boolean = false,
)

fun interface ProotProcessExecutor {
    fun run(
        args: List<String>,
        env: Map<String, String>,
        timeoutMs: Long,
    ): ProotCommandResult
}

class ProotSeccompSelfTester(
    private val context: Context,
    private val preferencesRepository: OpenVibePreferencesRepository,
    private val filesDir: File = context.filesDir,
    private val nativeLibraryDir: File = File(context.applicationInfo.nativeLibraryDir),
    private val kernelReleaseProvider: () -> String = { Os.uname().release },
    private val primaryAbiProvider: () -> String = { Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a" },
    private val processExecutor: ProotProcessExecutor = DefaultProotProcessExecutor,
) {
    suspend fun verifyKernelAndGuestRuntimes(
        rootfsDir: File,
        expectedOpencodeVersion: String = BUNDLED_OPENCODE_VERSION,
        stageATimeoutMs: Long = STAGE_A_TIMEOUT_MS,
        stageBTimeoutMs: Long = STAGE_B_TIMEOUT_MS,
    ): Result<KernelSelfTestReport> = withContext(Dispatchers.IO) {
        runCatching {
            val kernelRelease = kernelReleaseProvider()
            val (major, minor, patch) = parseKernelMajorMinorPatch(kernelRelease)
            if (!isKernelSupported(major, minor)) {
                throw BootstrapFailureException(
                    BootstrapFailureReason.UNSUPPORTED_LEGACY_KERNEL,
                    "Unsupported Linux kernel '$kernelRelease' (minimum required: 4.19).",
                )
            }

            val abi = primaryAbiProvider()
            val isArm64 = abi == "arm64-v8a"
            val hasCrc32 = if (isArm64) detectArm64HwcapCrc32() else true

            val prootBin = File(nativeLibraryDir, "libproot.so")
            val loaderBin = File(nativeLibraryDir, "libproot_loader.so")
            if (!prootBin.isFile || !loaderBin.isFile) {
                throw BootstrapFailureException(
                    BootstrapFailureReason.PROOT_SELF_TEST_FAILED,
                    "Missing native PRoot binaries in ${nativeLibraryDir.absolutePath}",
                )
            }

            val prootTmpDir = File(filesDir, "runtime/proot_tmp").apply {
                if (exists()) deleteRecursively()
                mkdirs()
                setReadable(true, true)
                setWritable(true, true)
                setExecutable(true, true)
            }

            val unameSuffix = if (isArm64) "arm64" else "x86_64"
            val unameArg = "$major.$minor.$patch-openvibe-$unameSuffix"
            val currentPrefs = preferencesRepository.current()
            val fingerprint = Build.FINGERPRINT ?: ""
            val initialDisableSeccomp = currentPrefs.prootDisableSeccompCompat &&
                currentPrefs.seccompTestedBuildFingerprint == fingerprint

            // Stage A: /bin/true with automatic SIGSYS (31 / exit 159) seccomp compatibility fallback
            var seccompCompat = initialDisableSeccomp
            val stageA = runInProot(
                prootBin = prootBin,
                loaderBin = loaderBin,
                prootTmpDir = prootTmpDir,
                rootfsDir = rootfsDir,
                unameRelease = unameArg,
                disableSeccomp = seccompCompat,
                guestCmd = listOf("/bin/true"),
                timeoutMs = stageATimeoutMs,
            )
            if (stageA.exitCode != 0) {
                val isSigsys = stageA.exitCode == 159 || stageA.output.contains("SIGSYS", ignoreCase = true)
                if (!seccompCompat && isSigsys) {
                    seccompCompat = true
                    preferencesRepository.setSeccompState(
                        disableSeccompCompat = true,
                        buildFingerprint = fingerprint,
                    )
                    val retryA = runInProot(
                        prootBin = prootBin,
                        loaderBin = loaderBin,
                        prootTmpDir = prootTmpDir,
                        rootfsDir = rootfsDir,
                        unameRelease = unameArg,
                        disableSeccomp = true,
                        guestCmd = listOf("/bin/true"),
                        timeoutMs = stageBTimeoutMs,
                    )
                    if (retryA.exitCode != 0) {
                        throw BootstrapFailureException(
                            BootstrapFailureReason.PROOT_SELF_TEST_FAILED,
                            "Stage A PRoot self-test failed even with PROOT_NO_SECCOMP=1 (exit=${retryA.exitCode}): ${retryA.output}",
                        )
                    }
                } else {
                    throw BootstrapFailureException(
                        BootstrapFailureReason.PROOT_SELF_TEST_FAILED,
                        "Stage A PRoot /bin/true failed (exit=${stageA.exitCode}, timedOut=${stageA.timedOut}): ${stageA.output}",
                    )
                }
            }

            // Stage B: verify opencode --version and node inside PRoot
            val opencodeProbe = runInProot(
                prootBin = prootBin,
                loaderBin = loaderBin,
                prootTmpDir = prootTmpDir,
                rootfsDir = rootfsDir,
                unameRelease = unameArg,
                disableSeccomp = seccompCompat,
                guestCmd = listOf("/opt/opencode/bin/opencode", "--version"),
                timeoutMs = stageBTimeoutMs,
            )
            if (opencodeProbe.exitCode != 0 || !opencodeProbe.output.contains(expectedOpencodeVersion)) {
                throw BootstrapFailureException(
                    BootstrapFailureReason.PROOT_SELF_TEST_FAILED,
                    "Stage B opencode --version probe failed (exit=${opencodeProbe.exitCode}, expected=$expectedOpencodeVersion): ${opencodeProbe.output}",
                )
            }

            val nodeProbe = runInProot(
                prootBin = prootBin,
                loaderBin = loaderBin,
                prootTmpDir = prootTmpDir,
                rootfsDir = rootfsDir,
                unameRelease = unameArg,
                disableSeccomp = seccompCompat,
                guestCmd = listOf("/usr/local/bin/node", "-e", "if(1+1!==2)process.exit(1)"),
                timeoutMs = stageBTimeoutMs,
            )
            if (nodeProbe.exitCode != 0) {
                throw BootstrapFailureException(
                    BootstrapFailureReason.PROOT_SELF_TEST_FAILED,
                    "Stage B node self-test failed (exit=${nodeProbe.exitCode}): ${nodeProbe.output}",
                )
            }

            KernelSelfTestReport(
                kernelRelease = kernelRelease,
                kernelMajor = major,
                kernelMinor = minor,
                kernelPatch = patch,
                prootNoSeccompCompat = seccompCompat,
                hasHwcapCrc32 = hasCrc32,
                opencodeVersion = opencodeProbe.output.trim(),
                nodeCheckPassed = true,
            )
        }
    }

    private fun runInProot(
        prootBin: File,
        loaderBin: File,
        prootTmpDir: File,
        rootfsDir: File,
        unameRelease: String,
        disableSeccomp: Boolean,
        guestCmd: List<String>,
        timeoutMs: Long,
    ): ProotCommandResult {
        val args = buildList {
            add(prootBin.absolutePath)
            add("--link2symlink")
            add("-0")
            add("-r")
            add(rootfsDir.absolutePath)
            add("-k")
            add(unameRelease)
            add("--kill-on-exit")
            add("-b")
            add("/dev")
            add("-b")
            add("/sys")
            add("-b")
            add("/proc")
            add("-w")
            add("/root")
            add("/usr/bin/env")
            add("-i")
            add("HOME=/root")
            add("USER=root")
            add("LANG=C.UTF-8")
            add("LC_ALL=C.UTF-8")
            add("PATH=/opt/openvibe-shims/bin:/opt/opencode/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            add("GIGACAGE_ENABLED=0")
            add("BUN_JSC_forceRAMSize=536870912")
            add("GLIBC_TUNABLES=glibc.pthread.rseq=0")
            add("UV_USE_IO_URING=0")
            add("OPENCODE_DISABLE_AUTOUPDATE=1")
            addAll(guestCmd)
        }
        val env = LinkedHashMap<String, String>().apply {
            put("PROOT_TMP_DIR", prootTmpDir.absolutePath)
            put("PROOT_LOADER", loaderBin.absolutePath)
            if (disableSeccomp) {
                put("PROOT_NO_SECCOMP", "1")
            }
            // Note: PROOT_WITH_LIBANDROID_SHMEM must remain strictly UNSET.
        }
        return processExecutor.run(args, env, timeoutMs)
    }

    companion object {
        const val BUNDLED_OPENCODE_VERSION = "2.5.1"
        const val STAGE_A_TIMEOUT_MS = 2_000L
        const val STAGE_B_TIMEOUT_MS = 8_000L
        private const val AT_HWCAP = 16L
        private const val HWCAP_CRC32 = 1L shl 7

        fun parseKernelMajorMinorPatch(release: String): Triple<Int, Int, Int> {
            val match = Regex("""^(\d+)\.(\d+)(?:\.(\d+))?""").find(release.trim())
                ?: throw BootstrapFailureException(
                    BootstrapFailureReason.UNSUPPORTED_LEGACY_KERNEL,
                    "Unable to parse Linux kernel release string: '$release'",
                )
            val major = match.groupValues[1].toInt()
            val minor = match.groupValues[2].toInt()
            val patch = match.groupValues[3].toIntOrNull() ?: 0
            return Triple(major, minor, patch)
        }

        fun isKernelSupported(major: Int, minor: Int): Boolean =
            major > 4 || (major == 4 && minor >= 19)

        fun detectArm64HwcapCrc32(): Boolean {
            val auxv = File("/proc/self/auxv")
            if (auxv.isFile && auxv.canRead()) {
                val bytes = runCatching { auxv.readBytes() }.getOrNull()
                if (bytes != null && bytes.size >= 16) {
                    val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                    while (buf.remaining() >= 16) {
                        val type = buf.long
                        val value = buf.long
                        if (type == 0L) break
                        if (type == AT_HWCAP) {
                            return (value and HWCAP_CRC32) != 0L
                        }
                    }
                }
            }
            val cpuinfo = File("/proc/cpuinfo")
            if (cpuinfo.isFile && cpuinfo.canRead()) {
                val featuresLine = runCatching {
                    cpuinfo.useLines { lines -> lines.firstOrNull { it.startsWith("Features") } }
                }.getOrNull()
                if (featuresLine != null) {
                    return featuresLine.split(Regex("""\s+""")).contains("crc32")
                }
            }
            return true
        }
    }
}

object DefaultProotProcessExecutor : ProotProcessExecutor {
    private const val MAX_CAPTURED_OUTPUT_CHARS = 65_536

    override fun run(
        args: List<String>,
        env: Map<String, String>,
        timeoutMs: Long,
    ): ProotCommandResult {
        val pb = ProcessBuilder(args)
        pb.environment().clear()
        pb.environment().putAll(env)
        pb.redirectErrorStream(true)
        val process = pb.start()
        runCatching { process.outputStream.close() }
        val output = StringBuilder()
        val readerThread = Thread {
            runCatching {
                process.inputStream.bufferedReader().use { r ->
                    val buf = CharArray(4096)
                    while (true) {
                        val n = r.read(buf)
                        if (n < 0) break
                        synchronized(output) {
                            val remaining = MAX_CAPTURED_OUTPUT_CHARS - output.length
                            if (remaining > 0) {
                                output.append(buf, 0, minOf(n, remaining))
                            }
                        }
                    }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            readerThread.join(500)
            val snapshot = synchronized(output) { output.toString() }
            return ProotCommandResult(exitCode = -1, output = snapshot, timedOut = true)
        }
        readerThread.join(500)
        val snapshot = synchronized(output) { output.toString() }
        return ProotCommandResult(exitCode = process.exitValue(), output = snapshot, timedOut = false)
    }
}
