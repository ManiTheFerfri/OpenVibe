// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.recovery

import ai.openvibe.android.core.database.AgentTurnLedgerEntity
import ai.openvibe.android.core.database.OpenVibeCoreDatabase
import ai.openvibe.android.core.database.TurnLifecycleStatus
import ai.openvibe.android.core.database.WorkspaceProjectEntity
import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.security.AndroidKeyStoreCipherBackend
import ai.openvibe.android.core.time.SystemMonotonicClock
import ai.openvibe.android.network.proxy.ParsedToolCall
import ai.openvibe.android.network.proxy.PreFlushToolWalRecorder
import ai.openvibe.android.network.proxy.ToolIdempotencyClass
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeTransport
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_CREATE
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READWRITE
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class M13RecoveryModuleInstrumentedTest {
    @Test
    fun realAndroidKeystoreWalAndBundledSqliteReadOnlyFts5AndCoordinatorRecoverOnDevice(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testRoot = File(context.filesDir, "m13-module-test").apply {
            deleteRecursively()
            mkdirs()
        }
        val ws = File(testRoot, "workspace/proj-dev").apply { mkdirs() }
        val targetFile = File(ws, "src/Main.kt").apply {
            parentFile?.mkdirs()
            writeText("fun healthy() = 42\n")
        }
        val userTmp = File(ws, "src/report.tmp.csv").apply { writeText("a,b\n1,2\n") }

        val prefs = OpenVibePreferencesRepository(context, File(testRoot, "datastore/prefs.preferences_pb"))
        val db = OpenVibeCoreDatabase.build(context, File(testRoot, "database/openvibe_core.db"))
        val mockServer = MockWebServer().apply {
            enqueue(MockResponse().setResponseCode(200)) // settle orphan
            enqueue(MockResponse().setResponseCode(200)) // 5-clause synthetic continuation
            start()
        }

        try {
            db.workspaceProjectDao().upsert(
                WorkspaceProjectEntity(
                    projectUuid = "proj-dev",
                    displayName = "Device Project",
                    safTreeUri = "content://com.android.externalstorage.documents/tree/primary%3AOpenVibe",
                    rootDocumentId = "primary:OpenVibe",
                    internalWorkspacePath = ws.absolutePath,
                    lastOpenedEpochMs = 1_000L,
                ),
            )

            // Seed real opencode.db using BundledSQLiteDriver with FTS5 (critical API 33 gate, TC-49 / SRV-06)
            val opencodeDbDir = File(testRoot, "rootfs/root/.local/share/opencode").apply { mkdirs() }
            val opencodeDb = File(opencodeDbDir, "opencode.db")
            BundledSQLiteDriver().open(opencodeDb.absolutePath, SQLITE_OPEN_READWRITE or SQLITE_OPEN_CREATE).use { conn ->
                conn.prepare("CREATE TABLE session_v2 (id TEXT PRIMARY KEY, time_suspended INTEGER);").use { it.step() }
                conn.prepare("INSERT INTO session_v2 VALUES ('sess-dev', 987654);").use { it.step() }
                conn.prepare("CREATE TABLE session_part (id TEXT PRIMARY KEY, session_id TEXT, message_id TEXT, data TEXT);").use { it.step() }
                conn.prepare(
                    "INSERT INTO session_part VALUES ('p1', 'sess-dev', 'm1', '{\"tool\":\"edit\",\"callID\":\"call-edit-1\",\"state\":{\"status\":\"running\"}}');",
                ).use { it.step() }
                conn.prepare("CREATE VIRTUAL TABLE search_fts USING fts5(body);").use { it.step() }
                conn.prepare("INSERT INTO search_fts(body) VALUES ('device fts5 verified');").use { it.step() }
            }
            val dbShaBefore = MessageDigest.getInstance("SHA-256").digest(opencodeDb.readBytes())
                .joinToString("") { "%02x".format(it) }

            // Use real AndroidKeyStore cipher backend on device/AVD!
            val keystoreAlias = "ai.openvibe.android.test_m13_${System.nanoTime()}"
            val cipher = AndroidKeyStoreCipherBackend()
            val snapshotStore = ContextSnapshotStore(filesDir = testRoot, cipherBackend = cipher, keyAlias = keystoreAlias)
            val preFlush = PreFlushToolWalRecorder(filesDir = testRoot, cipherBackend = cipher, keyAlias = keystoreAlias)

            db.agentTurnLedgerDao().upsert(
                AgentTurnLedgerEntity(
                    turnUuid = "turn-dev-1",
                    projectUuid = "proj-dev",
                    opencodeSessionId = "sess-dev",
                    userPromptPreview = "Edit Main.kt safely",
                    causeSignatureSha256 = "initial",
                    turnLifecycleStatus = TurnLifecycleStatus.ACTIVE,
                    walFilePath = snapshotStore.activeWalFile("proj-dev").absolutePath,
                    startedAtEpochMs = System.currentTimeMillis(),
                ),
            )
            snapshotStore.initializeTurnWal(
                TurnInitiatedWalRecord(
                    turnUuid = "turn-dev-1",
                    projectUuid = "proj-dev",
                    opencodeSessionId = "sess-dev",
                    userPromptText = "Edit Main.kt with key sk-proj-device-secret-999",
                    userPromptPreview = "Edit Main.kt safely",
                    selectedModelId = "claude-sonnet-4",
                    apiProfile = ApiProfile.ZEN_FREE_TIER.prefValue,
                    causeSignatureSha256 = "initial",
                    startedAtEpochMs = System.currentTimeMillis(),
                    bootId = "dev-boot",
                ),
            )
            preFlush.recordPreFlushToolCallAndBackup(
                projectUuid = "proj-dev",
                turnUuid = "turn-dev-1",
                stepIndex = 1,
                toolCall = ParsedToolCall(
                    toolCallId = "call-edit-1",
                    toolName = "edit",
                    idempotencyClass = ToolIdempotencyClass.DETERMINISTIC_FILE_MUTATION,
                    targetRelativePaths = listOf("src/Main.kt"),
                    sanitizedArgumentsJson = """{"path":"src/Main.kt"}""",
                    recognizedSchema = true,
                ),
            )
            // Corrupt Main.kt mid-edit before SIGKILL
            targetFile.writeText("PARTIAL BROKEN")

            val client = OkHttpClient()
            val transport = OpenCodeTransport(client, client, client, client)
            val server = OpenCodeServer(url = mockServer.url("/").toString().trimEnd('/'), username = "opencode", password = "pw")
            val reboots = AtomicInteger(0)

            val coordinator = LmkdRecoveryCoordinator(
                filesDir = testRoot,
                forensicsCollector = LmkdForensicsCollector(context, prefs, SystemMonotonicClock()),
                snapshotStore = snapshotStore,
                workspaceAuditor = CrashWorkspaceAuditor(filesDir = testRoot),
                sqliteInspector = OpenCodeSqliteSessionInspector(SystemMonotonicClock()),
                turnLedgerDao = db.agentTurnLedgerDao(),
                crashForensicsDao = db.crashForensicsDao(),
                clock = SystemMonotonicClock(),
                onEnsureDaemonReady = {
                    reboots.incrementAndGet()
                    Result.success(RecoverySessionHandle(server, transport))
                },
            )

            // Simulate guest SIGKILL (137) caught while host stays alive
            val result = coordinator.coordinateRecoveryIfNeeded(
                projectUuid = "proj-dev",
                childProcessKillStatus = LmkdForensicsCollector.SIGKILL_EXIT_STATUS,
            )
            assertEquals(
                "Expected MONITORING_HEALTHY but haltedReason=${result.haltedReason}",
                LmkdRecoveryState.MONITORING_HEALTHY,
                result.state,
            )
            assertEquals(1, reboots.get())
            assertEquals("fun healthy() = 42\n", targetFile.readText())
            assertTrue(userTmp.exists())
            assertTrue(result.dbReport?.quickCheckPassed == true)
            assertTrue(result.dbReport?.hasFts5Support == true)

            val dbShaAfter = MessageDigest.getInstance("SHA-256").digest(opencodeDb.readBytes())
                .joinToString("") { "%02x".format(it) }
            assertEquals("SRV-06: opencode.db bytes must never change", dbShaBefore, dbShaAfter)

            val rawWal = snapshotStore.activeWalFile("proj-dev").readBytes().decodeToString()
            assertFalse("TC-37: WAL must be encrypted", rawWal.contains("sk-proj-device-secret-999"))
        } finally {
            mockServer.shutdown()
            db.close()
            testRoot.deleteRecursively()
        }
    }
}
