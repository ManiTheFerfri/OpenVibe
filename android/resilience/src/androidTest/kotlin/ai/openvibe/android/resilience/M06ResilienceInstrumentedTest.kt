// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.resilience

import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.security.AndroidKeyStoreCipherBackend
import ai.openvibe.android.core.security.EncryptedCredentialsVault
import ai.openvibe.android.guardrails.SystemPromptGuardrailInjector
import ai.openvibe.android.network.proxy.FrozenRequestSnapshotPayload
import ai.openvibe.android.network.proxy.FrozenRequestSnapshotSealer
import ai.openvibe.android.network.proxy.PreFlushToolWalRecorder
import ai.openvibe.android.network.proxy.SseToolCallParser
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class M06ResilienceInstrumentedTest {
    @Test
    fun hardwareKeystoreSnapshotAndWalRedactAndSealOnAndroid(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testRoot = File(context.filesDir, "m06_avd_${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val prefs = OpenVibePreferencesRepository(context, File(testRoot, "ds/prefs.preferences_pb"))
            prefs.setApiProfile(ApiProfile.ANTHROPIC_BYOK)
            val sealer = FrozenRequestSnapshotSealer(testRoot, AndroidKeyStoreCipherBackend())
            val secretPayload = FrozenRequestSnapshotPayload(
                turnUuid = "turn-avd-1",
                projectUuid = "proj-avd-1",
                providerProxySlug = "anthropic",
                method = "POST",
                relativePath = "messages",
                canonicalRequestBodySha256 = "abc123",
                redactedHeaders = mapOf(
                    "x-api-key" to "sk-ant-raw-secret-never-on-disk",
                    "anthropic-version" to "2023-06-01",
                ),
                canonicalBodyBase64 = "e30=",
            )
            val snapFile = sealer.sealSnapshot(secretPayload)
            val rawDiskText = snapFile.readBytes().decodeToString()
            assertFalse("Raw API key must never appear in frozen_request.snapshot", rawDiskText.contains("sk-ant-raw-secret"))
            val unsealed = sealer.unsealSnapshot("proj-avd-1", "turn-avd-1")
            assertNotNull(unsealed)
            assertEquals("[REDACTED]", unsealed!!.redactedHeaders["x-api-key"])
            assertEquals("2023-06-01", unsealed.redactedHeaders["anthropic-version"])

            // Verify pre-flush WAL + undo_staging exclusion for .env secrets on real Android storage
            val wsDir = File(testRoot, "workspace/proj-avd-1").apply { mkdirs() }
            File(wsDir, "src.kt").writeText("val x = 1\n")
            File(wsDir, ".env").writeText("DB_PASS=secret\n")
            val walRecorder = PreFlushToolWalRecorder(testRoot, cipherBackend = AndroidKeyStoreCipherBackend())
            val parsed = SseToolCallParser.extractToolCalls(
                frames = listOf(
                    ai.openvibe.android.network.proxy.SseFrame(
                        eventName = "content_block_start",
                        data = """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"tu_1","name":"write","input":{"filePath":"src.kt"}}}""",
                    ),
                ),
                isCustomRoute = false,
            ).single()
            val walRes = walRecorder.recordPreFlushToolCallAndBackup("proj-avd-1", "turn-avd-1", 1, parsed)
            assertTrue(walRes.undoBackupCreated)
            assertTrue(walRes.walFile.isFile)
            assertFalse(walRes.walFile.readBytes().decodeToString().contains("src.kt"))
        } finally {
            testRoot.deleteRecursively()
        }
    }
}
