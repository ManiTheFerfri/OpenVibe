package ai.opencode.app

import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.engine.bootstrap.AssetRootfsVerifyAndExtractor
import ai.openvibe.android.engine.bootstrap.ProotSeccompSelfTester
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class M05RealRootfsInstrumentedTest {
    @Test
    fun extractsBundledRootfsAndExecutesRealOpencodeAndNodeAndShimsInsideProot(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testRoot = File(context.filesDir, "m05_e2e_${UUID.randomUUID()}").apply { mkdirs() }

        try {
            val extractor = AssetRootfsVerifyAndExtractor(
                context = context,
                filesDir = testRoot,
            )
            var progressUpdates = 0
            val manifest = extractor.verifyOrExtractIfNeeded {
                progressUpdates++
            }.getOrThrow()
            assertEquals("2.5.1", manifest.opencodeBundledVersion)
            assertEquals("24.24.0", manifest.nodeBundledVersion)
            assertTrue("Expected extraction progress callbacks", progressUpdates > 0)
            assertTrue(File(extractor.rootfsDir, "opt/opencode/bin/opencode").canExecute())
            assertTrue(File(extractor.rootfsDir, "usr/local/bin/node").canExecute())
            assertFalse("/etc/opencode must remain absent", File(extractor.rootfsDir, "etc/opencode").exists())

            // Idempotent second call hits valid manifest immediately with zero re-extraction
            var secondProgress = 0
            val cached = extractor.verifyOrExtractIfNeeded { secondProgress++ }.getOrThrow()
            assertEquals(manifest.compressedSha256Hex, cached.compressedSha256Hex)
            assertEquals(0, secondProgress)

            // Real PRoot Stage A (/bin/true) + Stage B (/opt/opencode/bin/opencode --version + /usr/local/bin/node)
            val prefsRepo = OpenVibePreferencesRepository(
                context = context,
                file = File(testRoot, "datastore/prefs.preferences_pb"),
            )
            val selfTester = ProotSeccompSelfTester(
                context = context,
                preferencesRepository = prefsRepo,
                filesDir = testRoot,
            )
            val report = selfTester.verifyKernelAndGuestRuntimes(
                rootfsDir = extractor.rootfsDir,
                stageATimeoutMs = 5_000L,
                stageBTimeoutMs = 15_000L,
            ).getOrThrow()

            assertTrue(
                "Kernel must be >= 3.18, was ${report.kernelRelease}",
                ProotSeccompSelfTester.isKernelSupported(report.kernelMajor, report.kernelMinor),
            )
            assertTrue("Expected opencode version output to contain 2.5.1, got: ${report.opencodeVersion}", report.opencodeVersion.contains("2.5.1"))
            assertTrue(report.nodeCheckPassed)

            // Also verify 27 exit-126 guardrail shims AND Patch B -EROFS inside real PRoot!
            val nativeDir = File(context.applicationInfo.nativeLibraryDir)
            val roConfigDir = File(testRoot, "runtime/guest_config").apply { mkdirs() }
            File(roConfigDir, "OPENVIBE_RUNTIME_RULES.md").writeText("[OPENVIBE-ANDROID-PROOT-CONSTITUTION-V3_3]\n")
            val guestCheck = ProcessBuilder(
                File(nativeDir, "libproot.so").absolutePath,
                "--link2symlink",
                "-0",
                "-r", extractor.rootfsDir.absolutePath,
                "--kill-on-exit",
                "-b", "/dev",
                "-b", "/proc",
                "-b", "/sys",
                "-b", "${roConfigDir.absolutePath}:/run/openvibe-config",
                "-w", "/root",
                "/usr/bin/env", "-i",
                "HOME=/root",
                "PATH=/opt/openvibe-shims/bin:/opt/opencode/bin:/usr/local/bin:/usr/bin:/bin",
                "/bin/sh", "-c",
                "gcc >/dev/null 2>&1; gcc_ec=\$?; docker ps >/dev/null 2>&1; docker_ec=\$?; " +
                    "touch /run/openvibe-config/pwn 2>/dev/null; ro_ec=\$?; " +
                    "printf '%d %d %d\\n' \$gcc_ec \$docker_ec \$ro_ec",
            ).apply {
                environment().clear()
                environment()["PROOT_TMP_DIR"] = File(testRoot, "runtime/proot_tmp").apply { mkdirs() }.absolutePath
                environment()["PROOT_LOADER"] = File(nativeDir, "libproot_loader.so").absolutePath
                environment()["OPENVIBE_RO_CONFIG_HOST_DIR"] = roConfigDir.canonicalPath
                if (report.prootNoSeccompCompat) {
                    environment()["PROOT_NO_SECCOMP"] = "1"
                }
                redirectErrorStream(true)
            }.start()
            val out = guestCheck.inputStream.bufferedReader().use { it.readText() }.trim()
            val code = guestCheck.waitFor()
            assertEquals("Guest probe exit=$code out=$out", 0, code)
            val parts = out.lines().last().trim().split(" ")
            assertEquals("Expected gcc=126 docker=126 ro_touch!=0, got: $out", 3, parts.size)
            assertEquals("126", parts[0])
            assertEquals("126", parts[1])
            assertTrue("Writing to -EROFS /run/openvibe-config must fail", parts[2] != "0")
            assertFalse(File(roConfigDir, "pwn").exists())
        } finally {
            testRoot.deleteRecursively()
        }
    }
}
