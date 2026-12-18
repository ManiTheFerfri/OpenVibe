package ai.opencode.app

import ai.opencode.core.testing.TestIsolationRule
import android.app.Application
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class OpenVibeM04PipelineTests {
    @get:Rule val isolation = TestIsolationRule()

    private val expectedShims = listOf(
        "docker", "dockerd", "docker-compose", "podman", "lxc",
        "qemu-system-aarch64", "qemu-system-x86_64", "vagrant", "kubectl", "minikube",
        "systemctl", "sudo", "su", "apt", "apt-get", "dpkg",
        "cargo", "rustc", "rustup", "gcc", "g++", "cc", "c++", "clang", "clang++", "javac", "gradle",
    )

    @Test
    fun runtimeRulesConstitutionContainsSentinelAllSixClausesAndAll27Shims() {
        val rules = RuntimeEnvironment.getApplication().assets
            .open("guardrails/OPENVIBE_RUNTIME_RULES.md")
            .bufferedReader()
            .use { it.readText() }

        assertTrue(rules.contains("[OPENVIBE-ANDROID-PROOT-CONSTITUTION-V3_3]"))
        assertTrue(rules.contains("2. **Approved Tools"))
        assertTrue(rules.contains("6. **Credential & Git Safety**"))
        assertTrue(rules.contains("/etc/pip-openvibe-pure-allowlist.txt"))
        assertEquals(27, expectedShims.size)
        for (shim in expectedShims) {
            assertTrue("Expected shim '$shim' documented in constitution", rules.contains("`$shim`"))
        }
    }

    @Test
    fun activeFlavorRootfsMetadataMatchesPinnedVersionsAndShimCount() {
        val assets = RuntimeEnvironment.getApplication().assets
        val runtimeFiles = assets.list("runtime")?.toList().orEmpty()
        val metaFiles = runtimeFiles.filter { it.endsWith(".meta") }
        assertTrue("Expected at least one rootfs-*.meta asset, found $runtimeFiles", metaFiles.isNotEmpty())

        for (metaFile in metaFiles) {
            val raw = assets.open("runtime/$metaFile").bufferedReader().use { it.readText() }
            val json = Json.parseToJsonElement(raw).jsonObject
            assertEquals(2, json["rootfs_schema_version"]?.jsonPrimitive?.int)
            assertEquals("2.5.1", json["opencode_bundled_version"]?.jsonPrimitive?.content)
            assertEquals("24.24.0", json["node_bundled_version"]?.jsonPrimitive?.content)
            assertEquals("2.10.2", json["openchamber_bundled_version"]?.jsonPrimitive?.content)
            assertEquals(27, json["shim_count"]?.jsonPrimitive?.int)
            assertTrue((json["uncompressed_bytes"]?.jsonPrimitive?.long ?: 0L) > 100_000_000L)
            assertEquals(64, json["compressed_sha256_hex"]?.jsonPrimitive?.content?.length)
        }
    }
}
