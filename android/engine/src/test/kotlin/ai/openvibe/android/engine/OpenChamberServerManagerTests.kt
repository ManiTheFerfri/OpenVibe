// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine

import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.engine.bootstrap.GitProxyRule
import ai.openvibe.android.engine.bootstrap.ProotCommandResult
import ai.openvibe.android.engine.bootstrap.ProotProcessExecutor
import ai.openvibe.android.engine.bootstrap.ProotSeccompSelfTester
import ai.openvibe.android.engine.runtime.EngineLifecycleRepository
import ai.openvibe.android.engine.runtime.GuestConfigSynthesizer
import ai.openvibe.android.engine.runtime.ManagedProcess
import ai.openvibe.android.engine.runtime.OpenChamberHealthProber
import ai.openvibe.android.engine.runtime.OpenChamberHealthStatus
import ai.openvibe.android.engine.runtime.OpenChamberLaunchSpecBuilder
import ai.openvibe.android.engine.runtime.OpenChamberNotificationEvent
import ai.openvibe.android.engine.runtime.OpenChamberProcessStarter
import ai.openvibe.android.engine.runtime.OpenChamberServerManager
import ai.openvibe.android.engine.runtime.OpenChamberServerState
import ai.openvibe.android.engine.runtime.OpenChamberStartConfig
import ai.openvibe.android.engine.runtime.ProotProcessScanner
import android.app.Application
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class OpenChamberServerManagerTests {
    @get:Rule
    val tempDir = TemporaryFolder()

    private fun newPrefs(name: String): OpenVibePreferencesRepository =
        OpenVibePreferencesRepository(
            RuntimeEnvironment.getApplication(),
            file = File(tempDir.newFolder("ds-$name"), "prefs.preferences_pb"),
        )

    @Test
    fun specBuilderConstructsHardenedOpenChamberCommandWithoutForbiddenFlags() {
        val root = tempDir.newFolder("spec")
        val nativeDir = File(root, "native").apply { mkdirs() }
        File(nativeDir, "libproot.so").writeText("elf")
        File(nativeDir, "libproot_loader.so").writeText("elf")
        val filesRoot = File(root, "files").apply { mkdirs() }
        File(filesRoot, "rootfs").mkdirs()

        val cfg = GuestConfigSynthesizer { "[OPENVIBE-ANDROID-PROOT-CONSTITUTION-V3_3]\n" }
            .synthesizeOpenCodeV2Config(
                interceptorPort = 4097,
                proxyToken = "tok123",
                activeProfile = ApiProfile.ZEN_FREE_TIER,
                activeModelId = "opencode/big-pickle",
                enableExperimentalLsp = false,
                totalRamBytes = 6L * 1024L * 1024L * 1024L,
                guestConfigDir = File(filesRoot, "runtime/guest_config"),
            )

        val builder = OpenChamberLaunchSpecBuilder(
            filesDir = filesRoot,
            nativeLibraryDir = nativeDir,
            kernelReleaseProvider = { "4.14.190-perf-g7da93debc0ee" },
            primaryAbiProvider = { "arm64-v8a" },
            procStatReadableProvider = { true },
        )
        val spec = builder.buildLaunchSpec(
            port = 4197,
            synthesizedConfig = cfg,
            workspaceGuestDir = "/storage/emulated/0/OpenVibe/projects",
            workspaceHostDir = "/storage/emulated/0/OpenVibe/projects",
            totalRamBytes = 6L * 1024L * 1024L * 1024L,
            disableSeccompCompat = true,
        )

        assertEquals("http://127.0.0.1:4197", spec.baseUrl)
        assertFalse(spec.hostEnv.containsKey("PROOT_WITH_LIBANDROID_SHMEM"))
        assertEquals("1", spec.hostEnv["PROOT_NO_SECCOMP"])
        assertEquals(cfg.configDir.canonicalPath, spec.hostEnv["OPENVIBE_RO_CONFIG_HOST_DIR"])
        assertTrue(spec.args.contains("--link2symlink"))
        assertTrue(spec.args.contains("4.14.190-openvibe-arm64"))
        assertTrue(spec.args.any { it.contains("--require /opt/openvibe/android-shim.cjs") })
        assertTrue(spec.args.contains("OPENCODE_BINARY=/opt/opencode/bin/opencode"))
        assertTrue(spec.args.contains("OPENCODE_CONFIG=/run/openvibe-config/opencode.json"))
        assertTrue(spec.args.contains("OPENCODE_CONFIG_DIR=/run/openvibe-config"))
        assertFalse(
            "OPENCODE_CONFIG_CONTENT must not be exposed in PRoot argv",
            spec.args.any { it.startsWith("OPENCODE_CONFIG_CONTENT=") },
        )
        assertFalse(
            "OPENCHAMBER_UI_PASSWORD must not be exposed in PRoot argv",
            spec.args.any { it.startsWith("OPENCHAMBER_UI_PASSWORD=") || it.contains(spec.uiPassword) },
        )
        assertFalse(
            "OPENCHAMBER_UI_PASSWORD must not be exposed in hostEnv",
            spec.hostEnv.containsKey("OPENCHAMBER_UI_PASSWORD"),
        )
        val pwFile = File(cfg.configDir, OpenChamberLaunchSpecBuilder.UI_PASSWORD_FILENAME)
        assertTrue(pwFile.isFile)
        assertEquals(spec.uiPassword, pwFile.readText().trim())
        assertTrue(spec.args.contains("OPENCHAMBER_HOST=127.0.0.1"))
        assertTrue(spec.args.contains("OPENCHAMBER_PORT=4197"))
        assertTrue(spec.args.contains("/usr/local/lib/node_modules/@openchamber/web/build/bin/cli.js"))

        // Reject literal ':' in PRoot -b bind specs
        val colonRejected = runCatching {
            builder.buildLaunchSpec(
                port = 4197,
                synthesizedConfig = cfg,
                workspaceGuestDir = "/root/projects-private",
                workspaceHostDir = "/root/projects-private",
                extraBindMounts = listOf("/tmp/evil:bind" to "/guest"),
                totalRamBytes = 6L * 1024L * 1024L * 1024L,
            )
        }
        assertTrue("Expected colon in host bind path to be rejected", colonRejected.isFailure)
        val guestColonRejected = runCatching {
            builder.buildLaunchSpec(
                port = 4197,
                synthesizedConfig = cfg,
                workspaceGuestDir = "/root/projects-private",
                workspaceHostDir = "/root/projects-private",
                extraBindMounts = listOf(filesRoot.absolutePath to "/guest:evil"),
                totalRamBytes = 6L * 1024L * 1024L * 1024L,
            )
        }
        assertTrue("Expected colon in guest bind path to be rejected", guestColonRejected.isFailure)
    }

    @Test
    fun gitConfigRejectsIniInjectionAndRefusesSymlinks() {
        val root = tempDir.newFolder("gitcfg-sec")
        val nativeDir = File(root, "native").apply { mkdirs() }
        File(nativeDir, "libproot.so").writeText("elf")
        File(nativeDir, "libproot_loader.so").writeText("elf")
        val filesRoot = File(root, "files").apply { mkdirs() }
        File(filesRoot, "rootfs").mkdirs()
        val guestHome = File(filesRoot, "runtime/guest_home").apply { mkdirs() }

        val manager = OpenChamberServerManager(
            filesDir = filesRoot,
            specBuilder = OpenChamberLaunchSpecBuilder(
                filesDir = filesRoot,
                nativeLibraryDir = nativeDir,
                kernelReleaseProvider = { "5.10.168-android13" },
                primaryAbiProvider = { "arm64-v8a" },
                procStatReadableProvider = { true },
            ),
            preferencesRepository = newPrefs("gitcfg-sec"),
        )

        manager.writeGuestHomeGitConfig(
            guestHomeDir = guestHome,
            workspaceGuestDir = "/storage/emulated/0/proj\n[core]\n\tsshCommand = pwned",
            userName = "Alice\n[alias]\n\tst = !evil",
            userEmail = "alice@example.com\r\n[http]\n\tsslVerify = false",
            gitProxyRules = listOf(
                GitProxyRule(allowedHost = "github.com", gitProxyPort = 4099),
                GitProxyRule(allowedHost = "evil.com/\"]\n[core]\n\tsshCommand=pwned", gitProxyPort = 4099),
                GitProxyRule(allowedHost = "-badhost.com", gitProxyPort = 4099),
                GitProxyRule(allowedHost = "host.com:99999", gitProxyPort = 4099),
            ),
        )
        val rendered = File(guestHome, ".gitconfig").readText()
        assertFalse("Injected sshCommand must not appear", rendered.contains("sshCommand"))
        assertFalse("Injected alias section must not appear", rendered.contains("[alias]"))
        assertFalse("Injected http section must not appear", rendered.contains("[http]"))
        assertFalse("Invalid -badhost must not appear", rendered.contains("-badhost.com"))
        assertFalse("Out-of-range port host must not appear", rendered.contains("99999"))
        assertTrue("Valid proxy host must remain", rendered.contains("insteadOf = https://github.com/"))

        // Symlinked .gitconfig must be refused without modifying the link target
        val victim = File(root, "victim.txt").apply { writeText("untouched") }
        val symHome = File(root, "sym_home").apply { mkdirs() }
        val symConfig = File(symHome, ".gitconfig").toPath()
        Files.createSymbolicLink(symConfig, victim.toPath())
        val symErr = runCatching {
            manager.writeGuestHomeGitConfig(
                guestHomeDir = symHome,
                workspaceGuestDir = "/root/projects-private",
                userName = "Alice",
                userEmail = "alice@example.com",
                gitProxyRules = emptyList(),
            )
        }
        assertTrue("Expected SecurityException on symlinked .gitconfig", symErr.exceptionOrNull() is SecurityException)
        assertEquals("untouched", victim.readText())
    }

    @Test
    fun selfTesterFastCacheSkipsRepeatProotSpawns() = runBlocking {
        val root = tempDir.newFolder("cache")
        val nativeDir = File(root, "native").apply { mkdirs() }
        File(nativeDir, "libproot.so").writeText("elf")
        File(nativeDir, "libproot_loader.so").writeText("elf")
        val rootfs = File(root, "rootfs").apply {
            File(this, "opt/opencode/bin").mkdirs()
            File(this, "usr/local/bin").mkdirs()
            File(this, "opt/openvibe").mkdirs()
            File(this, "usr/local/lib/node_modules/@openchamber/web/build/bin").mkdirs()
            File(this, "opt/opencode/bin/opencode").writeText("oc")
            File(this, "usr/local/bin/node").writeText("nd")
            File(this, "opt/openvibe/android-shim.cjs").writeText("// shim")
            File(this, "usr/local/lib/node_modules/@openchamber/web/build/bin/cli.js").writeText("// cli")
        }
        val spawnCount = AtomicInteger(0)
        val tester = ProotSeccompSelfTester(
            context = RuntimeEnvironment.getApplication(),
            preferencesRepository = newPrefs("fastcache"),
            filesDir = root,
            nativeLibraryDir = nativeDir,
            kernelReleaseProvider = { "5.10.168-android13" },
            primaryAbiProvider = { "arm64-v8a" },
            processExecutor = ProotProcessExecutor { args, _, _ ->
                spawnCount.incrementAndGet()
                if (args.any { it.contains("opencode") }) ProotCommandResult(0, "2.5.1\n") else ProotCommandResult(0, "")
            },
        )

        val sha = "a".repeat(64)
        tester.verifyKernelAndGuestRuntimes(rootfs, rootfsSha256Hex = sha).getOrThrow()
        assertEquals(3, spawnCount.get())

        // Second verification for identical fingerprint + rootfs sha must short-circuit with 0 spawns
        tester.verifyKernelAndGuestRuntimes(rootfs, rootfsSha256Hex = sha).getOrThrow()
        assertEquals(3, spawnCount.get())

        // Removing android-shim.cjs must invalidate cache and trigger re-verification
        File(rootfs, "opt/openvibe/android-shim.cjs").delete()
        tester.verifyKernelAndGuestRuntimes(rootfs, rootfsSha256Hex = sha).getOrThrow()
        assertEquals(6, spawnCount.get())
    }

    @Test
    fun sigsysDetectionIsStrictAndSeccompFallbackOnlyPersistsAfterRetrySuccess() = runBlocking {
        assertFalse(ProotSeccompSelfTester.isSigsysExit(1, "user prompt mentioned sigsys documentation"))
        assertFalse(ProotSeccompSelfTester.isSigsysExit(1, "desigsys helper error"))
        assertTrue(ProotSeccompSelfTester.isSigsysExit(159, ""))
        assertTrue(ProotSeccompSelfTester.isSigsysExit(1, "Bad system call"))
        assertTrue(ProotSeccompSelfTester.isSigsysExit(1, "killed by SIGSYS"))
        assertTrue(ProotSeccompSelfTester.isSigsysExit(1, "Terminated by signal 31"))

        val root = tempDir.newFolder("seccomp-fail-retry")
        val nativeDir = File(root, "native").apply { mkdirs() }
        File(nativeDir, "libproot.so").writeText("elf")
        File(nativeDir, "libproot_loader.so").writeText("elf")
        val rootfs = File(root, "rootfs").apply { mkdirs() }
        val prefs = newPrefs("seccomp-fail-retry")

        val tester = ProotSeccompSelfTester(
            context = RuntimeEnvironment.getApplication(),
            preferencesRepository = prefs,
            filesDir = root,
            nativeLibraryDir = nativeDir,
            kernelReleaseProvider = { "5.10.168-android13" },
            primaryAbiProvider = { "arm64-v8a" },
            processExecutor = ProotProcessExecutor { args, env, _ ->
                if (args.any { it.contains("opencode") }) {
                    if (env["PROOT_NO_SECCOMP"] == "1") ProotCommandResult(1, "still broken")
                    else ProotCommandResult(159, "Bad system call")
                } else {
                    ProotCommandResult(0, "")
                }
            },
        )
        val res = tester.verifyKernelAndGuestRuntimes(rootfs, rootfsSha256Hex = "b".repeat(64))
        assertTrue(res.isFailure)
        assertFalse("Must NOT persist prootDisableSeccompCompat when retry fails", prefs.current().prootDisableSeccompCompat)
    }

    @Test
    fun serverManagerCancelOnStopAndUniqueInstanceIdAndSingleReap() = runBlocking {
        val root = tempDir.newFolder("cancel-stop")
        val nativeDir = File(root, "native").apply { mkdirs() }
        File(nativeDir, "libproot.so").writeText("elf")
        File(nativeDir, "libproot_loader.so").writeText("elf")
        val filesRoot = File(root, "files").apply { mkdirs() }
        File(filesRoot, "rootfs").mkdirs()

        val cfg = GuestConfigSynthesizer { "[OPENVIBE-ANDROID-PROOT-CONSTITUTION-V3_3]\n" }
            .synthesizeOpenCodeV2Config(
                interceptorPort = 4097,
                proxyToken = "tok123",
                activeProfile = ApiProfile.ZEN_FREE_TIER,
                activeModelId = "opencode/big-pickle",
                enableExperimentalLsp = false,
                guestConfigDir = File(filesRoot, "runtime/guest_config"),
            )

        val scanCount = AtomicInteger(0)
        val fakeProc = File(root, "proc").apply { mkdirs() }
        val scanner = ProotProcessScanner(
            filesDir = filesRoot,
            procRootDir = fakeProc,
            selfPidProvider = { 100 },
            selfUidProvider = { 10042 },
            signalSender = { _, _ -> scanCount.incrementAndGet() },
        )
        val processStarted = CountDownLatch(1)
        val manager = OpenChamberServerManager(
            filesDir = filesRoot,
            specBuilder = OpenChamberLaunchSpecBuilder(
                filesDir = filesRoot,
                nativeLibraryDir = nativeDir,
                kernelReleaseProvider = { "5.10.168-android13" },
                primaryAbiProvider = { "arm64-v8a" },
                procStatReadableProvider = { true },
            ),
            preferencesRepository = newPrefs("cancel-stop"),
            lifecycleRepository = EngineLifecycleRepository(),
            processScanner = scanner,
            processStarter = OpenChamberProcessStarter {
                processStarted.countDown()
                object : ManagedProcess {
                    @Volatile var alive = true
                    override val pidCompat: Int = 7001
                    override val isAlive: Boolean get() = alive
                    override val exitCodeOrNull: Int? get() = if (alive) null else 0
                    override fun readOutputLines(onLine: (String) -> Unit): Thread =
                        Thread {}.apply { start() }
                    override fun destroyTree(scanner: ProotProcessScanner?) {
                        alive = false
                    }
                }
            },
            healthProber = OpenChamberHealthProber { null },
            portAllocator = { 14557 },
        )

        val req = OpenChamberStartConfig(
            synthesizedConfig = cfg,
            workspaceGuestDir = "/root/projects-private",
            workspaceHostDir = "/root/projects-private",
        )
        val startScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val startJob = startScope.async { manager.startOrReuse(req) }
        try {
            assertTrue("Expected process to start quickly", processStarted.await(3, TimeUnit.SECONDS))
            val stopStartMs = System.currentTimeMillis()
            manager.stop()
            val elapsedMs = System.currentTimeMillis() - stopStartMs
            assertTrue("stop() must cancel active startup quickly, took ${elapsedMs}ms", elapsedMs < 5_000L)
            assertEquals(OpenChamberServerState.Stopped, manager.state.value)
        } finally {
            startJob.cancel()
            startScope.cancel()
        }
        assertEquals(0, scanCount.get())
    }

    @Test
    fun scannerSignalsOnlySameUidOwnedRuntimeProcessesWithMatchingStarttime() {
        val root = tempDir.newFolder("scan")
        val filesRoot = File(root, "files").apply { mkdirs() }
        val fakeProc = File(root, "proc").apply { mkdirs() }

        fun writeProc(pid: Int, uid: Int, cmdline: String, starttime: Long) {
            val d = File(fakeProc, pid.toString()).apply { mkdirs() }
            File(d, "status").writeText("Name:\tnode\nUid:\t$uid\t$uid\t$uid\t$uid\n")
            File(d, "cmdline").writeBytes(cmdline.replace(' ', '\u0000').toByteArray())
            File(d, "stat").writeText("$pid (node) S 1 1 1 0 -1 0 0 0 0 0 10 5 0 0 20 0 1 0 $starttime 100 10\n")
        }

        writeProc(100, 10042, "/bin/sh self", 1111L)
        writeProc(201, 10042, "${filesRoot.absolutePath}/native/libproot.so @openchamber/web", 2222L)
        writeProc(202, 10043, "${filesRoot.absolutePath}/native/libproot.so @openchamber/web", 3333L)
        writeProc(203, 10042, "/system/bin/unrelated", 4444L)

        val signals = mutableListOf<Pair<Int, Int>>()
        val scanner = ProotProcessScanner(
            filesDir = filesRoot,
            procRootDir = fakeProc,
            selfPidProvider = { 100 },
            selfUidProvider = { 10042 },
            signalSender = { pid, sig -> signals += pid to sig },
        )
        val matches = scanner.findOwnedRuntimeProcesses()
        assertEquals(listOf(201), matches.map { it.pid })
        scanner.reapOrphanedDaemons(waitMs = 50L)
        assertTrue(signals.all { it.first == 201 })
    }

    @Test
    fun serverManagerHandlesSigsysRetryNotificationsAndFuseSafeGitConfig() = runBlocking {
        val root = tempDir.newFolder("mgr")
        val nativeDir = File(root, "native").apply { mkdirs() }
        File(nativeDir, "libproot.so").writeText("elf")
        File(nativeDir, "libproot_loader.so").writeText("elf")
        val filesRoot = File(root, "files").apply { mkdirs() }
        File(filesRoot, "rootfs").mkdirs()

        val prefs = newPrefs("mgr")
        val specsSeen = CopyOnWriteArrayList<Map<String, String>>()
        val eventsSeen = CopyOnWriteArrayList<OpenChamberNotificationEvent>()
        val notifyLatch = CountDownLatch(1)

        val cfg = GuestConfigSynthesizer { "[OPENVIBE-ANDROID-PROOT-CONSTITUTION-V3_3]\n" }
            .synthesizeOpenCodeV2Config(
                interceptorPort = 4097,
                proxyToken = "tok123",
                activeProfile = ApiProfile.ZEN_FREE_TIER,
                activeModelId = "opencode/big-pickle",
                enableExperimentalLsp = false,
                guestConfigDir = File(filesRoot, "runtime/guest_config"),
            )

        val attemptCount = AtomicInteger(0)
        val manager = OpenChamberServerManager(
            filesDir = filesRoot,
            specBuilder = OpenChamberLaunchSpecBuilder(
                filesDir = filesRoot,
                nativeLibraryDir = nativeDir,
                kernelReleaseProvider = { "4.14.190-perf" },
                primaryAbiProvider = { "arm64-v8a" },
                procStatReadableProvider = { true },
            ),
            preferencesRepository = prefs,
            lifecycleRepository = EngineLifecycleRepository(),
            processStarter = OpenChamberProcessStarter { spec ->
                specsSeen += spec.hostEnv
                val attempt = attemptCount.incrementAndGet()
                object : ManagedProcess {
                    @Volatile var alive = attempt >= 2
                    override val pidCompat: Int = 5000 + attempt
                    override val isAlive: Boolean get() = alive
                    override val exitCodeOrNull: Int? get() = if (attempt == 1) 159 else if (alive) null else 0
                    override fun readOutputLines(onLine: (String) -> Unit): Thread =
                        Thread {
                            if (attempt == 1) {
                                onLine("SIGSYS bad syscall")
                            } else {
                                onLine("[OpenChamberDesktopNotify] Turn Done | Ready to review")
                            }
                        }.apply { start() }
                    override fun destroyTree(scanner: ProotProcessScanner?) {
                        alive = false
                    }
                }
            },
            healthProber = OpenChamberHealthProber {
                if (attemptCount.get() >= 2) {
                    OpenChamberHealthStatus(statusOk = true, isOpenCodeReady = true, openchamberVersion = "2.10.2")
                } else {
                    null
                }
            },
            portAllocator = { 14555 },
            onDesktopNotification = { ev ->
                eventsSeen += ev
                if (ev.title == "Turn Done") notifyLatch.countDown()
            },
        )

        val running = manager.startOrReuse(
            OpenChamberStartConfig(
                synthesizedConfig = cfg,
                workspaceGuestDir = "/storage/emulated/0/OpenVibe/projects",
                workspaceHostDir = "/storage/emulated/0/OpenVibe/projects",
            ),
        ).getOrThrow()

        assertTrue(manager.state.value is OpenChamberServerState.Running)
        assertTrue("instanceId must be non-blank", running.instanceId.isNotBlank())
        assertEquals("http://127.0.0.1:14555", running.baseUrl)
        assertEquals(2, specsSeen.size)
        assertFalse(specsSeen[0].containsKey("PROOT_NO_SECCOMP"))
        assertEquals("1", specsSeen[1]["PROOT_NO_SECCOMP"])
        assertTrue(prefs.current().prootDisableSeccompCompat)
        assertTrue("Timed out waiting for desktop notification callback", notifyLatch.await(3, TimeUnit.SECONDS))
        assertTrue(eventsSeen.any { it.title == "Turn Done" })

        val gitCfg = File(filesRoot, "runtime/guest_home/.gitconfig").readText()
        assertTrue(gitCfg.contains("fileMode = false"))
        assertTrue(gitCfg.contains("symlinks = false"))
        assertTrue(gitCfg.contains("createObject = rename"))
        assertTrue(gitCfg.contains("directory = /storage/emulated/0/OpenVibe/projects"))
        assertFalse(gitCfg.contains("directory = *"))

        manager.stop()
        assertEquals(OpenChamberServerState.Stopped, manager.state.value)
        assertEquals(Build.VERSION_CODES.BASE >= 0, true)
    }

    @Test
    fun serverManagerClearsStaleLogsBetweenStartsAndExposesExitDetails() = runBlocking {
        val root = tempDir.newFolder("logs-reset")
        val nativeDir = File(root, "native").apply { mkdirs() }
        File(nativeDir, "libproot.so").writeText("elf")
        File(nativeDir, "libproot_loader.so").writeText("elf")
        val filesRoot = File(root, "files").apply { mkdirs() }
        File(filesRoot, "rootfs").mkdirs()

        val cfg = GuestConfigSynthesizer { "[OPENVIBE-ANDROID-PROOT-CONSTITUTION-V3_3]\n" }
            .synthesizeOpenCodeV2Config(
                interceptorPort = 4097,
                proxyToken = "tok123",
                activeProfile = ApiProfile.ZEN_FREE_TIER,
                activeModelId = "opencode/big-pickle",
                enableExperimentalLsp = false,
                guestConfigDir = File(filesRoot, "runtime/guest_config"),
            )

        val attemptCount = AtomicInteger(0)
        val manager = OpenChamberServerManager(
            filesDir = filesRoot,
            specBuilder = OpenChamberLaunchSpecBuilder(
                filesDir = filesRoot,
                nativeLibraryDir = nativeDir,
                kernelReleaseProvider = { "4.14.190-perf" },
                primaryAbiProvider = { "arm64-v8a" },
                procStatReadableProvider = { true },
            ),
            preferencesRepository = newPrefs("logs-reset"),
            lifecycleRepository = EngineLifecycleRepository(),
            processStarter = OpenChamberProcessStarter {
                val attempt = attemptCount.incrementAndGet()
                object : ManagedProcess {
                    override val pidCompat: Int = 6000 + attempt
                    override val isAlive: Boolean = false
                    override val exitCodeOrNull: Int = 42
                    override fun readOutputLines(onLine: (String) -> Unit): Thread =
                        Thread {
                            if (attempt == 1) onLine("STALE_RUN_ONE_MARKER") else onLine("FRESH_RUN_TWO_MARKER")
                        }.apply {
                            start()
                            join(1_000L)
                        }
                    override fun destroyTree(scanner: ProotProcessScanner?) = Unit
                }
            },
            healthProber = object : OpenChamberHealthProber {
                override fun probeHealth(port: Int): OpenChamberHealthStatus? = null
                override fun lastDiagnostic(): String = "SocketTimeoutException: read timed out"
            },
            portAllocator = { 14556 },
        )

        val req = OpenChamberStartConfig(
            synthesizedConfig = cfg,
            workspaceGuestDir = "/storage/emulated/0/OpenVibe/projects",
            workspaceHostDir = "/storage/emulated/0/OpenVibe/projects",
        )
        val firstErr = manager.startOrReuse(req).exceptionOrNull()?.message.orEmpty()
        assertTrue(firstErr.contains("STALE_RUN_ONE_MARKER"))

        val secondErr = manager.startOrReuse(req).exceptionOrNull()?.message.orEmpty()
        assertTrue(secondErr.contains("FRESH_RUN_TWO_MARKER"))
        assertFalse("Expected stale logs from prior attempt to be cleared", secondErr.contains("STALE_RUN_ONE_MARKER"))
    }

    @Test
    fun safeGuestFileIoAndSpecBuilderEnforceValidationCapsAndReservedKeys() {
        val root = tempDir.newFolder("safe-io-reg")
        val filesRoot = File(root, "files").apply { mkdirs() }
        val nativeDir = File(root, "native").apply { mkdirs() }
        File(nativeDir, "libproot.so").writeText("elf")
        File(nativeDir, "libproot_loader.so").writeText("elf")
        File(filesRoot, "rootfs").mkdirs()

        // sanitizeGitUserField rejects backslash, quotes, semicolon, and hash
        assertEquals("OpenVibe", ai.openvibe.android.engine.runtime.SafeGuestFileIo.sanitizeGitUserField("bad\\", "OpenVibe"))
        assertEquals("OpenVibe", ai.openvibe.android.engine.runtime.SafeGuestFileIo.sanitizeGitUserField("bad\"name", "OpenVibe"))
        assertEquals("OpenVibe", ai.openvibe.android.engine.runtime.SafeGuestFileIo.sanitizeGitUserField("bad;name", "OpenVibe"))
        assertEquals("OpenVibe", ai.openvibe.android.engine.runtime.SafeGuestFileIo.sanitizeGitUserField("bad#name", "OpenVibe"))

        // readRegularFileLinesNoFollow rejects files exceeding maxBytes
        val bigFile = File(root, "big.txt").apply { writeBytes(ByteArray(1024) { 'a'.code.toByte() }) }
        assertTrue(
            ai.openvibe.android.engine.runtime.SafeGuestFileIo.readRegularFileLinesNoFollow(bigFile, maxBytes = 128L) == null,
        )

        // OpenChamberLaunchSpecBuilder rejects empty/NUL/newline password & reserved/NUL thermal env overrides
        val cfg = GuestConfigSynthesizer { "[RULES]\n" }.synthesizeOpenCodeV2Config(
            interceptorPort = 4097,
            proxyToken = "tok123",
            activeProfile = ApiProfile.ZEN_FREE_TIER,
            activeModelId = "opencode/big-pickle",
            enableExperimentalLsp = false,
            totalRamBytes = 6L * 1024L * 1024L * 1024L,
            guestConfigDir = File(filesRoot, "runtime/guest_config"),
        )
        val builder = OpenChamberLaunchSpecBuilder(
            filesDir = filesRoot,
            nativeLibraryDir = nativeDir,
            kernelReleaseProvider = { "5.15.0" },
            primaryAbiProvider = { "arm64-v8a" },
            procStatReadableProvider = { true },
        )
        for (badPw in listOf("", "pw\u0000x", "pw\n", "pw\r")) {
            val failed = runCatching {
                builder.buildLaunchSpec(
                    port = 4197,
                    synthesizedConfig = cfg,
                    workspaceGuestDir = "/root/projects-private",
                    workspaceHostDir = root.absolutePath,
                    uiPassword = badPw,
                    totalRamBytes = 6L * 1024L * 1024L * 1024L,
                )
            }
            assertTrue("Expected bad password rejected", failed.isFailure)
        }
        for (badEnv in listOf(
            mapOf("LD_PRELOAD" to "/evil.so"),
            mapOf("NODE_OPTIONS" to "--eval 1"),
            mapOf("OPENCHAMBER_UI_PASSWORD" to "hijack"),
            mapOf("OPENCODE_CONFIG" to "/evil.json"),
            mapOf("SAFE_KEY" to "val\u0000bad"),
        )) {
            val failed = runCatching {
                builder.buildLaunchSpec(
                    port = 4197,
                    synthesizedConfig = cfg,
                    workspaceGuestDir = "/root/projects-private",
                    workspaceHostDir = root.absolutePath,
                    totalRamBytes = 6L * 1024L * 1024L * 1024L,
                    thermalEnvOverrides = badEnv,
                )
            }
            assertTrue("Expected bad thermal env override rejected: $badEnv", failed.isFailure)
        }
    }

    @Test
    fun clearsStaleManagedOpencodeRegistryWithoutFollowingSymlinksAndRestartsWhenStuck(): Unit = runBlocking {
        val root = tempDir.newFolder("managed-registry-cleanup")
        val filesRoot = File(root, "files").apply { mkdirs() }
        val nativeDir = File(root, "native").apply { mkdirs() }
        File(nativeDir, "libproot.so").writeText("elf")
        File(nativeDir, "libproot_loader.so").writeText("elf")
        File(filesRoot, "rootfs").mkdirs()

        val guestHome = File(filesRoot, "runtime/guest_home").apply { mkdirs() }
        val webRegDir = File(guestHome, ".config/openchamber/managed-opencode/web").apply { mkdirs() }
        val staleJson = File(webRegDir, "7863.json").apply { writeText("{\"pid\":7863}") }
        val staleTmp = File(webRegDir, "7863.json.tmp-7676").apply { writeText("{") }
        val unrelated = File(guestHome, ".config/openchamber/settings.json").apply { writeText("{}") }
        val outsideVictim = File(root, "victim.json").apply { writeText("keep") }
        Files.createSymbolicLink(File(webRegDir, "link.json").toPath(), outsideVictim.toPath())

        val cfg = GuestConfigSynthesizer { "[RULES]\n" }.synthesizeOpenCodeV2Config(
            interceptorPort = 4097,
            proxyToken = "tok123",
            activeProfile = ApiProfile.ZEN_FREE_TIER,
            activeModelId = "opencode/big-pickle",
            enableExperimentalLsp = false,
            guestConfigDir = File(filesRoot, "runtime/guest_config"),
        )

        val nowMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val fakeClock = object : ai.openvibe.android.core.time.MonotonicClock {
            override fun elapsedRealtime(): Long = nowMs.get()
            override fun currentTimeMillis(): Long = nowMs.get()
            override fun bootId(): String = "boot-test"
        }
        val spawnCount = AtomicInteger(0)
        val manager = OpenChamberServerManager(
            filesDir = filesRoot,
            specBuilder = OpenChamberLaunchSpecBuilder(
                filesDir = filesRoot,
                nativeLibraryDir = nativeDir,
                kernelReleaseProvider = { "5.10.168-android13" },
                primaryAbiProvider = { "arm64-v8a" },
                procStatReadableProvider = { true },
            ),
            preferencesRepository = newPrefs("managed-reg-cleanup"),
            processStarter = OpenChamberProcessStarter {
                spawnCount.incrementAndGet()
                object : ManagedProcess {
                    override val pidCompat: Int = 5000 + spawnCount.get()
                    override val isAlive: Boolean = true
                    override val exitCodeOrNull: Int? = null
                    override fun readOutputLines(onLine: (String) -> Unit): Thread =
                        Thread {}.apply { start() }
                    override fun destroyTree(scanner: ProotProcessScanner?) = Unit
                }
            },
            healthProber = OpenChamberHealthProber {
                OpenChamberHealthStatus(statusOk = true, isOpenCodeReady = false, serverId = "srv-1")
            },
            portAllocator = { 14557 },
            clock = fakeClock,
        )

        val req = OpenChamberStartConfig(
            synthesizedConfig = cfg,
            workspaceGuestDir = "/root/projects-private",
            workspaceHostDir = guestHome.absolutePath,
        )
        val first = manager.startOrReuse(req).getOrThrow()
        assertFalse(first.opencodeReady)
        assertEquals(1, spawnCount.get())
        assertFalse("Stale managed-opencode JSON must be removed before boot", staleJson.exists())
        assertFalse("Stale managed-opencode tmp file must be removed before boot", staleTmp.exists())
        assertTrue("Non-registry settings.json must remain untouched", unrelated.exists())
        assertEquals("Symlink target must remain untouched", "keep", outsideVictim.readText())
        assertTrue(manager.logsSnapshot().any { it.contains("Cleared 2 stale OpenChamber managed-opencode") })

        // Before 90s threshold, startOrReuse keeps the warming instance
        nowMs.set(50_000L)
        manager.startOrReuse(req).getOrThrow()
        assertEquals(1, spawnCount.get())

        // Past 90s stuck unready threshold, startOrReuse forces a clean restart
        nowMs.set(95_000L)
        manager.startOrReuse(req).getOrThrow()
        assertEquals(2, spawnCount.get())

        // Symlinked managed-opencode directory must be refused without touching target
        val symHome = File(root, "sym_home").apply { mkdirs() }
        val symOcDir = File(symHome, ".config/openchamber").apply { mkdirs() }
        val realTargetDir = File(root, "real_target").apply { mkdirs() }
        val victimInDir = File(realTargetDir, "9999.json").apply { writeText("keep") }
        Files.createSymbolicLink(File(symOcDir, "managed-opencode").toPath(), realTargetDir.toPath())
        assertEquals(0, manager.clearStaleOpenChamberManagedRegistry(symHome))
        assertTrue(victimInDir.exists())

        manager.stop()
    }
}
