// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.resilience

import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeSession
import ai.openvibe.android.core.database.OpenVibeCoreDatabase
import ai.openvibe.android.core.database.WorkspaceProjectEntity
import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.security.AndroidKeyStoreCipherBackend
import ai.openvibe.android.network.proxy.ContextHandoverSource
import ai.openvibe.android.network.proxy.FrozenRequestSnapshotPayload
import ai.openvibe.android.network.proxy.FrozenRequestSnapshotSealer
import ai.openvibe.android.network.proxy.NetworkResilienceCoordinator
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class M12NetworkResilienceInstrumentedTest {
    @Test
    fun hardwareKeystoreFreezeResumeAndSummarizeUpdatesRoomCachedSessionOnAndroid(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testRoot = File(context.filesDir, "m12_avd_${UUID.randomUUID()}").apply { mkdirs() }
        val db = OpenVibeCoreDatabase.build(context, File(testRoot, "db/openvibe_core.db"))

        try {
            val projectUuid = "proj-m12-avd"
            db.workspaceProjectDao().upsert(
                WorkspaceProjectEntity(
                    projectUuid = projectUuid,
                    displayName = "M12Proj",
                    safTreeUri = "content://com.android.externalstorage.documents/tree/primary%3ADev%2FM12",
                    rootDocumentId = "primary:Dev/M12",
                    internalWorkspacePath = File(testRoot, "workspace/$projectUuid").apply { mkdirs() }.absolutePath,
                    lastOpenedEpochMs = 1_765_900_000_000L,
                ),
            )

            val prefs = OpenVibePreferencesRepository(context, File(testRoot, "ds/prefs.preferences_pb"))
            prefs.setApiProfile(ApiProfile.ZEN_FREE_TIER)

            val sealer = FrozenRequestSnapshotSealer(testRoot, AndroidKeyStoreCipherBackend())
            sealer.sealSnapshot(
                FrozenRequestSnapshotPayload(
                    turnUuid = "turn-avd-freeze",
                    projectUuid = projectUuid,
                    providerProxySlug = "opencode",
                    method = "POST",
                    relativePath = "chat/completions",
                    canonicalRequestBodySha256 = "sha",
                    redactedHeaders = emptyMap(),
                    canonicalBodyBase64 = "e30=",
                ),
            )

            val fakeClient = OpenCodeClient.testValue.copy(
                createSession = { _, dir, _ ->
                    OpenCodeSession(
                        id = "sess-handover-android",
                        serverTitle = "Handover",
                        projectID = projectUuid,
                        directory = dir,
                        updatedAt = java.time.Instant.now(),
                    )
                },
                sendDeliveredPrompt = { _, sid, _, _ -> sid },
            )
            val coord = NetworkResilienceCoordinator(
                filesDir = testRoot,
                snapshotSealer = sealer,
                preferencesRepository = prefs,
                projectDao = db.workspaceProjectDao(),
                openCodeClient = fakeClient,
                localServerProvider = { OpenCodeServer.embeddedLocalServer("pw-avd") },
            )

            prefs.setApiProfile(ApiProfile.ZEN_PRO_BYOK)
            assertTrue(coord.retryFrozenTurnNow(projectUuid, "turn-avd-freeze").isSuccess)

            val newSessionId = coord.summarizeAndContinueContext(
                projectUuid = projectUuid,
                saturatedSessionId = "sess-old-avd",
                handoverSource = ContextHandoverSource("Fix bug", "Identified NPE", listOf("read App.kt -> completed")),
            ).getOrThrow()
            assertEquals("sess-handover-android", newSessionId)

            val row = db.workspaceProjectDao().getByUuid(projectUuid)!!
            assertEquals("sess-handover-android", row.cachedOpencodeSessionId)
        } finally {
            db.close()
            testRoot.deleteRecursively()
        }
    }
}
