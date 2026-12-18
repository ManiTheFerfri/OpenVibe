// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.app

import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.engine.bootstrap.AssetRootfsVerifyAndExtractor
import ai.openvibe.android.engine.bootstrap.BootstrapFailureReason
import ai.openvibe.android.engine.bootstrap.EngineBootstrapController
import ai.openvibe.android.engine.bootstrap.InstalledRootfsManifest
import ai.openvibe.android.engine.bootstrap.ProotCommandResult
import ai.openvibe.android.engine.bootstrap.ProotProcessExecutor
import ai.openvibe.android.engine.bootstrap.ProotSeccompSelfTester
import ai.openvibe.android.engine.runtime.EngineLifecycleRepository
import ai.openvibe.android.engine.runtime.EngineRuntimeState
import android.app.Application
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class EmbeddedEngineRuntimeControllerTests {
    @get:Rule
    val tempDir = TemporaryFolder()

    private val json = Json { prettyPrint = true }

    private fun prepareController(
        label: String,
        executor: ProotProcessExecutor,
    ): Pair<EmbeddedEngineRuntimeController, EngineLifecycleRepository> {
        val app = RuntimeEnvironment.getApplication()
        val filesRoot = tempDir.newFolder("files_$label")
        val nativeDir = File(filesRoot, "native").apply { mkdirs() }
        File(nativeDir, "libproot.so").writeText("elf")
        File(nativeDir, "libproot_loader.so").writeText("elf")

        val extractor = AssetRootfsVerifyAndExtractor(
            context = app,
            filesDir = filesRoot,
            abiOverride = "x86_64",
        )
        val meta = extractor.readBundledMeta()
        val rootfs = extractor.rootfsDir.apply { mkdirs() }
        File(rootfs, "opt/opencode/bin").mkdirs()
        File(rootfs, "usr/local/bin").mkdirs()
        File(rootfs, "opt/openvibe").mkdirs()
        File(rootfs, "usr/local/lib/node_modules/@openchamber/web/build/bin").mkdirs()
        File(rootfs, "opt/opencode/bin/opencode").apply {
            writeText("stub")
            setExecutable(true)
        }
        File(rootfs, "usr/local/bin/node").apply {
            writeText("stub")
            setExecutable(true)
        }
        File(rootfs, "opt/opencode/bin/openvibe-opencode-bridge.mjs").writeText("stub")
        File(rootfs, "opt/openvibe/android-shim.cjs").writeText("stub")
        File(rootfs, "usr/local/lib/node_modules/@openchamber/web/build/bin/cli.js").writeText("stub")

        val installed = InstalledRootfsManifest(
            rootfsSchemaVersion = meta.rootfsSchemaVersion,
            abi = meta.abi,
            opencodeBundledVersion = meta.opencodeBundledVersion,
            nodeBundledVersion = meta.nodeBundledVersion,
            compressedSha256Hex = meta.compressedSha256Hex,
            installedAtEpochMs = 1_700_000_000_000L,
            link2symlinkRequired = false,
            extractedEntries = meta.inodeCount.toInt(),
            openchamberBundledVersion = meta.openchamberBundledVersion,
        )
        File(rootfs, AssetRootfsVerifyAndExtractor.MANIFEST_FILENAME)
            .writeText(json.encodeToString(InstalledRootfsManifest.serializer(), installed))

        val prefsRepo = OpenVibePreferencesRepository(
            dataStore = PreferenceDataStoreFactory.create(
                produceFile = { File(tempDir.newFolder("ds_$label"), "prefs.preferences_pb") },
            ),
            totalRamBytesProvider = { 8L * 1024L * 1024L * 1024L },
        )
        val selfTester = ProotSeccompSelfTester(
            context = app,
            preferencesRepository = prefsRepo,
            filesDir = filesRoot,
            nativeLibraryDir = nativeDir,
            kernelReleaseProvider = { "4.14.190-perf-g7da93debc0ee" },
            primaryAbiProvider = { "x86_64" },
            processExecutor = executor,
        )
        val engineRepo = EngineLifecycleRepository()
        val controller = EmbeddedEngineRuntimeController(
            context = app,
            engineRepoOverride = engineRepo,
            bootstrapControllerOverride = EngineBootstrapController(extractor, selfTester),
        )
        return controller to engineRepo
    }

    @Test
    fun bootstrapIfNeededAlwaysReachesReadyIdleOrFailedWithoutHangingInVerifying() = runBlocking {
        repeat(10) { iter ->
            val (controller, engineRepo) = prepareController("ok_$iter") { args, _, _ ->
                if (args.contains("--version")) ProotCommandResult(0, "2.5.1\n") else ProotCommandResult(0, "")
            }
            val res = controller.bootstrapIfNeeded()
            assertTrue("Expected bootstrapIfNeeded to succeed on iter $iter: ${res.exceptionOrNull()}", res.isSuccess)
            val snap = engineRepo.snapshot.value
            assertEquals("Must not remain stuck in VERIFYING_ROOTFS (iter=$iter)", EngineRuntimeState.READY_IDLE, snap.runtimeState)
            assertNull(snap.bootstrapFailureReason)
        }

        repeat(5) { iter ->
            val (controller, engineRepo) = prepareController("fail_$iter") { _, _, _ ->
                ProotCommandResult(1, "probe-error")
            }
            val res = controller.bootstrapIfNeeded()
            assertTrue(res.isFailure)
            val snap = engineRepo.snapshot.value
            assertEquals(EngineRuntimeState.BOOTSTRAP_FAILED, snap.runtimeState)
            assertEquals(BootstrapFailureReason.PROOT_SELF_TEST_FAILED, snap.bootstrapFailureReason)
            assertTrue(snap.actionLine.contains("probe-error"))
        }
    }
}
