// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine

import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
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
        assertTrue(spec.args.contains("OPENCHAMBER_HOST=127.0.0.1"))
        assertTrue(spec.args.contains("OPENCHAMBER_PORT=4197"))
        assertTrue(spec.args.contains("/usr/local/lib/node_modules/@openchamber/web/build/bin/cli.js"))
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
            File(this, "opt/opencode/bin/opencode").writeText("oc")
            File(this, "usr/local/bin/node").writeText("nd")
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
}
