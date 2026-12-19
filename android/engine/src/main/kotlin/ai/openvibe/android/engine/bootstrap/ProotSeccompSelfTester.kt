// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine.bootstrap

import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import android.content.Context
import android.os.Build
import android.system.Os
import android.util.Log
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
        rootfsSha256Hex: String = "",
        onStageProgress: (String) -> Unit = {},
    ): Result<KernelSelfTestReport> = withContext(Dispatchers.IO) {
        runCatching {
            val kernelRelease = kernelReleaseProvider()
            val (major, minor, patch) = parseKernelMajorMinorPatch(kernelRelease)
            if (!isKernelSupported(major, minor)) {
                throw BootstrapFailureException(
                    BootstrapFailureReason.UNSUPPORTED_LEGACY_KERNEL,
                    "Unsupported Linux kernel '$kernelRelease' (minimum required: 3.18).",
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
            val sameFingerprint = currentPrefs.seccompTestedBuildFingerprint == fingerprint
            val clearStaleSeccomp = currentPrefs.prootDisableSeccompCompat &&
                (rootfsSha256Hex.isEmpty() || !sameFingerprint)
            if (clearStaleSeccomp) {
                preferencesRepository.setSeccompState(
                    disableSeccompCompat = false,
                    buildFingerprint = fingerprint,
                )
            }
            val initialDisableSeccomp = !clearStaleSeccomp &&
                currentPrefs.prootDisableSeccompCompat &&
                sameFingerprint

            // Fast-path cache hit: skip re-spawning 3 PRoot processes once this exact (Build.FINGERPRINT, rootfsSha256)
            // has already been verified on this device.
            if (rootfsSha256Hex.isNotEmpty() &&
                currentPrefs.verifiedRootfsSha256Hex.equals(rootfsSha256Hex, ignoreCase = true) &&
                sameFingerprint &&
                File(rootfsDir, "opt/opencode/bin/opencode").isFile &&
                File(rootfsDir, "usr/local/bin/node").isFile &&
                File(rootfsDir, "opt/openvibe/android-shim.cjs").isFile &&
                File(rootfsDir, "usr/local/lib/node_modules/@openchamber/web/build/bin/cli.js").isFile
            ) {
                return@runCatching KernelSelfTestReport(
                    kernelRelease = kernelRelease,
                    kernelMajor = major,
                    kernelMinor = minor,
                    kernelPatch = patch,
                    prootNoSeccompCompat = currentPrefs.prootDisableSeccompCompat,
                    hasHwcapCrc32 = hasCrc32,
                    opencodeVersion = expectedOpencodeVersion,
                    nodeCheckPassed = true,
                )
            }

            // Stage A: /bin/true + Stage B: opencode --version & node sanity check.
            // Any stage hitting SIGSYS (31 / exit 159) falls back to PROOT_NO_SECCOMP=1 once and persists it.
            var seccompCompat = initialDisableSeccomp

            suspend fun runStageProbeWithSeccompFallback(
                stageName: String,
                progressLabel: String,
                guestCmd: List<String>,
                timeoutMs: Long,
                validator: (ProotCommandResult) -> Boolean = { it.exitCode == 0 },
                failureDetail: (ProotCommandResult) -> String,
            ): ProotCommandResult {
                onStageProgress(progressLabel)
                runCatching { Log.i("OpenVibeBootstrap", "Running $stageName (seccompCompat=$seccompCompat, kernel=$kernelRelease)") }
                val first = runInProot(
                    prootBin = prootBin,
                    loaderBin = loaderBin,
                    prootTmpDir = prootTmpDir,
                    rootfsDir = rootfsDir,
                    unameRelease = unameArg,
                    disableSeccomp = seccompCompat,
                    guestCmd = guestCmd,
                    timeoutMs = timeoutMs,
                )
                if (validator(first)) return first

                val isSigsys = isSigsysExit(first.exitCode, first.output)
                if (!seccompCompat && isSigsys) {
                    onStageProgress("$progressLabel (seccomp compat fallback)")
                    runCatching { Log.w("OpenVibeBootstrap", "$stageName hit SIGSYS; retrying with PROOT_NO_SECCOMP=1") }
                    val retryTimeoutMs = maxOf(timeoutMs, stageBTimeoutMs)
                    val retried = runInProot(
                        prootBin = prootBin,
                        loaderBin = loaderBin,
                        prootTmpDir = prootTmpDir,
                        rootfsDir = rootfsDir,
                        unameRelease = unameArg,
                        disableSeccomp = true,
                        guestCmd = guestCmd,
                        timeoutMs = retryTimeoutMs,
                    )
                    if (validator(retried)) {
                        seccompCompat = true
                        preferencesRepository.setSeccompState(
                            disableSeccompCompat = true,
                            buildFingerprint = fingerprint,
                            rootfsSha256Hex = rootfsSha256Hex,
                        )
                        return retried
                    }
                    throw BootstrapFailureException(
                        BootstrapFailureReason.PROOT_SELF_TEST_FAILED,
                        "$stageName failed even with PROOT_NO_SECCOMP=1: ${failureDetail(retried)}",
                    )
                }
                throw BootstrapFailureException(
                    BootstrapFailureReason.PROOT_SELF_TEST_FAILED,
                    "$stageName failed: ${failureDetail(first)}",
                )
            }

            runStageProbeWithSeccompFallback(
                stageName = "Stage A PRoot /bin/true",
                progressLabel = "Verifying PRoot (/bin/true)...",
                guestCmd = listOf("/bin/true"),
                timeoutMs = stageATimeoutMs,
                failureDetail = { "exit=${it.exitCode}, timedOut=${it.timedOut}: ${it.output}" },
            )

            val opencodeProbe = runStageProbeWithSeccompFallback(
                stageName = "Stage B opencode --version probe",
                progressLabel = "Verifying OpenCode $expectedOpencodeVersion runtime...",
                guestCmd = listOf("/opt/opencode/bin/opencode", "--version"),
                timeoutMs = stageBTimeoutMs,
                validator = { it.exitCode == 0 && it.output.contains(expectedOpencodeVersion) },
                failureDetail = { "exit=${it.exitCode}, timedOut=${it.timedOut}, expected=$expectedOpencodeVersion: ${it.output}" },
            )

            runStageProbeWithSeccompFallback(
                stageName = "Stage B node self-test",
                progressLabel = "Verifying Node.js runtime...",
                guestCmd = listOf("/usr/local/bin/node", "-e", "if(1+1!==2)process.exit(1)"),
                timeoutMs = stageBTimeoutMs,
                failureDetail = { "exit=${it.exitCode}, timedOut=${it.timedOut}: ${it.output}" },
            )

            if (rootfsSha256Hex.isNotEmpty()) {
                preferencesRepository.setSeccompState(
                    disableSeccompCompat = seccompCompat,
                    buildFingerprint = fingerprint,
                    rootfsSha256Hex = rootfsSha256Hex,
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
        const val STAGE_A_TIMEOUT_MS = 5_000L
        const val STAGE_B_TIMEOUT_MS = 20_000L
        private const val AT_HWCAP = 16L
        private const val HWCAP_CRC32 = 1L shl 7
        private val SIGSYS_OUTPUT_REGEX = Regex(
            pattern = """(?:(?i:\bBad system call\b)|\bSIGSYS\b|(?i:\bsignal\s+31\b))""",
        )

        fun isSigsysExit(exitCode: Int, output: String): Boolean =
            exitCode == 159 || SIGSYS_OUTPUT_REGEX.containsMatchIn(output)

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

        const val MIN_SUPPORTED_KERNEL_MAJOR = 3
        const val MIN_SUPPORTED_KERNEL_MINOR = 18

        fun isKernelSupported(major: Int, minor: Int): Boolean =
            major > MIN_SUPPORTED_KERNEL_MAJOR ||
                (major == MIN_SUPPORTED_KERNEL_MAJOR && minor >= MIN_SUPPORTED_KERNEL_MINOR)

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
            // Note: fallback assumes CRC32 is present on ARM64 v8+ when both auxv and cpuinfo are unreadable
            // (e.g. restricted sandbox); this matches modern Android 13+ ARM64 devices and avoids false failures.
            runCatching { Log.w("OpenVibeBootstrap", "Unable to read /proc/self/auxv or /proc/cpuinfo; assuming ARM64 CRC32 available") }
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
        val finished = try {
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (err: InterruptedException) {
            process.destroyForcibly()
            runCatching { process.waitFor(300L, TimeUnit.MILLISECONDS) }
            runCatching { readerThread.join(300L) }
            Thread.currentThread().interrupt()
            val snapshot = synchronized(output) { output.toString() }
            return ProotCommandResult(exitCode = -1, output = snapshot, timedOut = true)
        }
        if (!finished) {
            process.destroyForcibly()
            runCatching { process.waitFor(300L, TimeUnit.MILLISECONDS) }
            runCatching { readerThread.join(500L) }
            val snapshot = synchronized(output) { output.toString() }
            return ProotCommandResult(exitCode = -1, output = snapshot, timedOut = true)
        }
        runCatching { readerThread.join(500L) }
        val snapshot = synchronized(output) { output.toString() }
        return ProotCommandResult(exitCode = process.exitValue(), output = snapshot, timedOut = false)
    }
}
