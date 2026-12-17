package ai.opencode.app

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class OpenVibeM04AssetSmokeTest {
    @Test
    fun prootBinariesAreExecutableInNativeLibraryDirAndRootfsMetaLoads() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val prootBin = File(nativeDir, "libproot.so")
        val loaderBin = File(nativeDir, "libproot_loader.so")

        assertTrue("Missing libproot.so at ${prootBin.absolutePath}", prootBin.isFile && prootBin.canExecute())
        assertTrue("Missing libproot_loader.so at ${loaderBin.absolutePath}", loaderBin.isFile)

        // Execute libproot.so --version natively on Android to verify static libtalloc & zero shmem linking
        val proc = ProcessBuilder(prootBin.absolutePath, "--version")
            .apply {
                environment()["PROOT_LOADER"] = loaderBin.absolutePath
                redirectErrorStream(true)
            }
            .start()
        val output = proc.inputStream.bufferedReader().use { it.readText() }
        val exit = proc.waitFor()
        assertEquals("libproot.so --version failed ($exit): $output", 0, exit)
        assertTrue("Expected PRoot version banner, got: $output", output.contains("PRoot") || output.contains("v5.1.107.105"))

        val abi = Build.SUPPORTED_ABIS.first()
        val metaRaw = context.assets.open("runtime/rootfs-$abi.meta").bufferedReader().use { it.readText() }
        val meta = Json.parseToJsonElement(metaRaw).jsonObject
        assertEquals("2.5.1", meta["opencode_bundled_version"]?.jsonPrimitive?.content)
        assertEquals("24.24.0", meta["node_bundled_version"]?.jsonPrimitive?.content)
        assertEquals(27, meta["shim_count"]?.jsonPrimitive?.int)
    }
}
