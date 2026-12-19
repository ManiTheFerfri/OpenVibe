// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.engine

import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.thermal.ThermalMitigationDirectives
import ai.openvibe.android.core.thermal.ThermalMitigationRegistry
import ai.openvibe.android.core.time.TestMonotonicClock
import ai.openvibe.android.engine.ipc.LoopbackPortAllocator
import ai.openvibe.android.engine.runtime.DnsResolverSynchronizer
import ai.openvibe.android.engine.runtime.GuestConfigSynthesizer
import ai.openvibe.android.engine.runtime.ProcessTreeSupervisor
import ai.openvibe.android.engine.runtime.ProotCommandSpecificationBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket

class M07EngineRuntimeTests {
    @get:Rule
    val tempDir = TemporaryFolder()

    @Test
    fun portAllocatorRespectsPreferredOrFallsBackToRange() {
        val ports = LoopbackPortAllocator.allocateZone1Ports()
        assertEquals(3, setOf(ports.interceptorPort, ports.previewProxyPort, ports.gitProxyPort).size)

        // Occupy 4097 so allocator falls back to 14096..14296 (or distinct free port)
        ServerSocket(ports.interceptorPort, 1, InetAddress.getByName("127.0.0.1")).use { occupied ->
            val fallback = LoopbackPortAllocator.reserveAvailablePort(occupied.localPort)
            assertTrue(fallback != occupied.localPort)
            assertTrue(fallback in LoopbackPortAllocator.FALLBACK_PORT_RANGE || fallback > 1024)
        }
    }

    @Test
    fun guestConfigSynthesizerEmitsValidOpenCodeV2JsonAcrossProfiles() {
        val configDir = tempDir.newFolder("guest_cfg")
        val synthesizer = GuestConfigSynthesizer { "[OPENVIBE-ANDROID-PROOT-CONSTITUTION-V3_3]\n1. Obey workspace.\n" }

        // 1. ZEN_FREE_TIER -> "apiKey": "public", lsp=false on 6 GiB device, empty plugins/mcp
        val zenCfg = synthesizer.synthesizeOpenCodeV2Config(
            interceptorPort = 4097,
            proxyToken = "tok-abc",
            activeProfile = ApiProfile.ZEN_FREE_TIER,
            activeModelId = "",
            enableExperimentalLsp = true, // Ignored because RAM <= 8 GiB
            totalRamBytes = 6L * 1024 * 1024 * 1024,
            guestConfigDir = configDir,
        )
        val zenRoot = Json.parseToJsonElement(zenCfg.opencodeJson).jsonObject
        assertEquals("disable", zenRoot["update"]?.jsonPrimitive?.content)
        assertFalse(zenRoot["lsp"]?.jsonPrimitive?.boolean ?: true)
        assertFalse(zenRoot["automations"]?.jsonPrimitive?.boolean ?: true)
        assertEquals(0, zenRoot["plugins"]?.jsonArray?.size)
        assertEquals(0, zenRoot["mcp"]?.jsonObject?.size)
        val opencodeProv = zenRoot["providers"]!!.jsonObject["opencode"]!!.jsonObject
        assertEquals("public", opencodeProv["settings"]!!.jsonObject["apiKey"]!!.jsonPrimitive.content)
        assertEquals(
            "http://127.0.0.1:4097/v1/proxy/zen-openai",
            opencodeProv["settings"]!!.jsonObject["baseURL"]!!.jsonPrimitive.content,
        )
        assertEquals("tok-abc", opencodeProv["headers"]!!.jsonObject["x-openvibe-proxy-token"]!!.jsonPrimitive.content)
        assertEquals(
            listOf("opencode"),
            zenRoot["enabled_providers"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(setOf("opencode"), zenRoot["providers"]!!.jsonObject.keys)

        // 2. CUSTOM_OPENAI_BYOK on > 8 GiB RAM with opt-in LSP -> lsp={}, package=@ai-sdk/openai-compatible
        val customCfg = synthesizer.synthesizeOpenCodeV2Config(
            interceptorPort = 14096,
            proxyToken = "tok-custom",
            activeProfile = ApiProfile.CUSTOM_OPENAI_BYOK,
            activeModelId = "custom/qwen-coder-32b",
            enableExperimentalLsp = true,
            totalRamBytes = 12L * 1024 * 1024 * 1024,
            guestConfigDir = configDir,
        )
        val customRoot = Json.parseToJsonElement(customCfg.opencodeJson).jsonObject
        assertTrue(customRoot["lsp"] is kotlinx.serialization.json.JsonObject)
        assertEquals(
            listOf("opencode", "custom"),
            customRoot["enabled_providers"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(setOf("opencode", "custom"), customRoot["providers"]!!.jsonObject.keys)
        val customProv = customRoot["providers"]!!.jsonObject["custom"]!!.jsonObject
        assertEquals("@ai-sdk/openai-compatible", customProv["package"]!!.jsonPrimitive.content)
        assertEquals(
            "openvibe-vault-managed",
            customProv["settings"]!!.jsonObject["apiKey"]!!.jsonPrimitive.content,
        )
        assertTrue(customProv["models"]!!.jsonObject.containsKey("qwen-coder-32b"))

        // 3. Opt-in enableOtherProviders = true -> omits enabled_providers and exposes all providers
        val allCfg = synthesizer.synthesizeOpenCodeV2Config(
            interceptorPort = 4097,
            proxyToken = "tok-all",
            activeProfile = ApiProfile.ZEN_FREE_TIER,
            activeModelId = "",
            enableExperimentalLsp = false,
            guestConfigDir = configDir,
            enableOtherProviders = true,
        )
        val allRoot = Json.parseToJsonElement(allCfg.opencodeJson).jsonObject
        assertFalse(allRoot.containsKey("enabled_providers"))
        assertEquals(
            setOf("opencode", "zen-anthropic", "zen-google", "anthropic", "openai", "google", "openrouter"),
            allRoot["providers"]!!.jsonObject.keys,
        )
    }

    @Test
    fun dnsSynchronizerAndProotSpecBuilderEnforceHardInvariants() {
        val filesDir = tempDir.newFolder("engine_files")
        val nativeDir = tempDir.newFolder("native_libs")
        File(nativeDir, "libproot.so").writeText("elf")
        File(nativeDir, "libproot_loader.so").writeText("elf")
        File(filesDir, "rootfs").mkdirs()

        // DNS write ordering: IPv4 before IPv6, fallback when empty
        val fallbackResolv = DnsResolverSynchronizer.writeResolvConf(File(filesDir, "rootfs"), emptyList())
        assertTrue(fallbackResolv.readText().contains("nameserver 1.1.1.1"))
        val v6 = InetAddress.getByName("2606:4700:4700::1111")
        val customResolv = DnsResolverSynchronizer.writeResolvConf(
            File(filesDir, "rootfs"),
            listOf(v6, InetAddress.getByName("9.9.9.9")),
        )
        val resolvLines = customResolv.readLines().filter { it.startsWith("nameserver") }
        assertEquals("nameserver 9.9.9.9", resolvLines[0])
        assertEquals("nameserver ${v6.hostAddress}", resolvLines[1])

        val cfg = GuestConfigSynthesizer { "[OPENVIBE-ANDROID-PROOT-CONSTITUTION-V3_3]\n" }.synthesizeOpenCodeV2Config(
            interceptorPort = 4097,
            proxyToken = "tok-1",
            activeProfile = ApiProfile.ZEN_FREE_TIER,
            activeModelId = "opencode/big-pickle",
            enableExperimentalLsp = false,
            guestConfigDir = File(filesDir, "runtime/guest_config"),
        )

        val builder = ProotCommandSpecificationBuilder(
            filesDir = filesDir,
            nativeLibraryDir = nativeDir,
            kernelReleaseProvider = { "6.6.30-android15-8-g1234" },
            primaryAbiProvider = { "arm64-v8a" },
            procStatReadableProvider = { false }, // Forces synthetic /proc binds
            cpuOnlineProvider = { "0-7" },
        )

        // Zero pre-project daemon warming
        try {
            builder.buildLaunchSpec(
                activeProjectUuid = null,
                synthesizedConfig = cfg,
                totalRamBytes = 6L * 1024 * 1024 * 1024,
            )
            fail("Expected IllegalArgumentException when activeProjectUuid is null")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        val spec = builder.buildLaunchSpec(
            activeProjectUuid = "proj-1",
            synthesizedConfig = cfg,
            opencodePassword = "pw-secure-value",
            proxyToken = "tok-1",
            totalRamBytes = 6L * 1024 * 1024 * 1024,
            disableSeccompCompat = true,
        )

        // Host environment invariants
        assertFalse(spec.hostEnv.containsKey("PROOT_WITH_LIBANDROID_SHMEM"))
        assertEquals(File(nativeDir, "libproot_loader.so").absolutePath, spec.hostEnv["PROOT_LOADER"])
        assertEquals("1", spec.hostEnv["PROOT_NO_SECCOMP"])
        assertEquals(cfg.configDir.absolutePath, spec.hostEnv["OPENVIBE_RO_CONFIG_HOST_DIR"])

        // PRoot args & guest env invariants
        assertTrue(spec.args.contains("6.6.30-openvibe-arm64"))
        assertTrue(spec.args.any { it.endsWith(":/proc/stat") })
        assertTrue(spec.args.contains("GIGACAGE_ENABLED=0"))
        assertTrue(spec.args.contains("BUN_JSC_forceRAMSize=${768L * 1024 * 1024}"))
        assertTrue(spec.args.contains("OPENCODE_CONFIG_DIR=/run/openvibe-config"))
        assertTrue(spec.args.contains("OPENCODE_CONFIG=/run/openvibe-config/opencode.json"))
        assertFalse(
            "OPENCODE_CONFIG_CONTENT must not be exposed in PRoot argv",
            spec.args.any { it.startsWith("OPENCODE_CONFIG_CONTENT=") },
        )
        assertTrue(spec.args.contains("OPENCODE_DISABLE_PROJECT_CONFIG=1"))
        assertTrue(spec.args.contains("OPENCODE_DISABLE_FFF=1"))
        assertTrue(spec.args.contains("OPENCODE_DISABLE_CHANNEL_DB=1"))
        assertFalse(spec.args.any { it.contains("--service") })

        // Verify 4 RAM tiers & OOM decay floors
        assertEquals(512L * 1024 * 1024, ProotCommandSpecificationBuilder.computeMemoryCaps(4L * 1024 * 1024 * 1024, 0).jscRamBytes)
        assertEquals(384L * 1024 * 1024, ProotCommandSpecificationBuilder.computeMemoryCaps(4L * 1024 * 1024 * 1024, 3).jscRamBytes)
        assertEquals(1536L * 1024 * 1024, ProotCommandSpecificationBuilder.computeMemoryCaps(12L * 1024 * 1024 * 1024, 0).jscRamBytes)

        // M14 Critical thermal mitigation injects OPENVIBE_MAX_TEST_WORKERS=1 into guest env
        assertFalse(spec.args.contains("OPENVIBE_MAX_TEST_WORKERS=1"))
        try {
            ThermalMitigationRegistry.update(ThermalMitigationDirectives.CRITICAL)
            val criticalSpec = builder.buildLaunchSpec(
                activeProjectUuid = "proj-1",
                synthesizedConfig = cfg,
                opencodePassword = "pw-secure-value",
                proxyToken = "tok-1",
                totalRamBytes = 6L * 1024 * 1024 * 1024,
            )
            assertTrue(criticalSpec.args.contains("OPENVIBE_MAX_TEST_WORKERS=1"))
        } finally {
            ThermalMitigationRegistry.reset()
        }
    }

    @Test
    fun processTreeSupervisorRefusesSelfPidSignalAndChecksStartTimeAndCpuTicks() {
        val filesDir = tempDir.newFolder("proc_sup")
        val procMock = tempDir.newFolder("mock_proc")
        val runtimeDir = File(filesDir, "runtime").apply { mkdirs() }

        val myPid = 12345
        val zombieProotPid = 22222
        val reusedOtherAppPid = 33333

        // Fake /proc entries
        File(procMock, "$myPid").mkdirs()
        File(procMock, "$myPid/stat").writeText("$myPid (ai.openvibe) S 1 1 1 0 -1 0 0 0 0 0 10 5 0 0 20 0 1 0 99999 0 0")
        File(procMock, "$myPid/cmdline").writeText("ai.openvibe.android\u0000")

        File(procMock, "$zombieProotPid").mkdirs()
        File(procMock, "$zombieProotPid/stat").writeText("$zombieProotPid (libproot.so) S $myPid 1 1 0 -1 0 0 0 0 0 42 8 0 0 20 0 1 0 888888 0 0")
        File(procMock, "$zombieProotPid/cmdline").writeText("/data/app/libproot.so\u0000--link2symlink\u0000")

        File(procMock, "$reusedOtherAppPid").mkdirs()
        File(procMock, "$reusedOtherAppPid/stat").writeText("$reusedOtherAppPid (com.other) S 1 1 1 0 -1 0 0 0 0 0 1 1 0 0 20 0 1 0 777777 0 0")
        File(procMock, "$reusedOtherAppPid/cmdline").writeText("com.other.app\u0000")

        // Seed proot_tree.pid with self PID (TC-35!), zombie proot PID, and stale/reused PID (wrong starttime)
        File(runtimeDir, "proot_tree.pid").writeText(
            """
            [
              {"pid":$myPid,"starttime":99999,"role":"malicious_self_seed"},
              {"pid":$zombieProotPid,"starttime":888888,"role":"proot_root"},
              {"pid":$reusedOtherAppPid,"starttime":111111,"role":"reused_pid"}
            ]
            """.trimIndent(),
        )

        val signaledPids = mutableListOf<Pair<Int, Int>>()
        val supervisor = ProcessTreeSupervisor(
            filesDir = filesDir,
            clock = TestMonotonicClock(),
            procRootDir = procMock,
            selfPidProvider = { myPid },
            selfUidProvider = { 10123 },
            signalSender = { pid, sig -> signaledPids.add(pid to sig) },
        )

        val parsed = supervisor.readProcStat(zombieProotPid)
        assertNotNull(parsed)
        assertEquals(myPid, parsed!!.ppid)
        assertEquals(50L, parsed.totalCpuTicks)
        assertEquals(888888L, parsed.starttime)

        supervisor.sweepOrphanedGuestProcesses()
        assertFalse("TC-35: Self JVM PID must NEVER be signaled", signaledPids.any { it.first == myPid })
        assertFalse("Reused PID with wrong starttime/cmdline must not be signaled", signaledPids.any { it.first == reusedOtherAppPid })
        assertTrue(signaledPids.any { it.first == zombieProotPid && it.second == android.system.OsConstants.SIGTERM })
        assertTrue(signaledPids.any { it.first == zombieProotPid && it.second == android.system.OsConstants.SIGKILL })
    }
}
