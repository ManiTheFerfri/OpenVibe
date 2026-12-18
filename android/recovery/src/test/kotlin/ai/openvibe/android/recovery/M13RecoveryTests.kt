// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.recovery

import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.security.InMemoryTestCipherBackend
import ai.openvibe.android.core.time.TestMonotonicClock
import ai.openvibe.android.network.proxy.ParsedToolCall
import ai.openvibe.android.network.proxy.PreFlushToolWalRecorder
import ai.openvibe.android.network.proxy.SseToolCallParser
import ai.openvibe.android.network.proxy.ToolIdempotencyClass
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeTransport
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_CREATE
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READWRITE
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Base64

class M13RecoveryTests {
    @get:Rule
    val tempDir = TemporaryFolder()

    private fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(file.readBytes())
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @Test
    fun sevenRecordEncryptedWalInteroperatesWithPreFlushDropsCorruptTailAndHidesSecrets() = runBlocking {
        val root = tempDir.newFolder("wal")
        val ws = File(root, "workspace/proj-1/src").apply { mkdirs() }
        val appFile = File(ws, "app.kt").apply { writeText("val v = 1\n") }

        val cipher = InMemoryTestCipherBackend()
        val store = ContextSnapshotStore(filesDir = root, cipherBackend = cipher)
        val preFlush = PreFlushToolWalRecorder(filesDir = root, cipherBackend = cipher)

        val walFile = store.initializeTurnWal(
            TurnInitiatedWalRecord(
                turnUuid = "turn-1",
                projectUuid = "proj-1",
                opencodeSessionId = "sess-1",
                userPromptText = "Fix bug using key sk-proj-topsecret9876543210",
                userPromptPreview = "Fix bug using key sk-proj-topsecret9876543210",
                selectedModelId = "claude-sonnet-4",
                apiProfile = ApiProfile.ANTHROPIC_BYOK.prefValue,
                causeSignatureSha256 = "cause-abc",
                startedAtEpochMs = 10_000L,
                bootId = "boot-1",
            ),
        )
        store.recordLlmStepStarted("proj-1", "turn-1", LlmStepStartedWalRecord(1, "msg-1", 10_050L))
        store.recordReasoningCheckpoint("proj-1", "turn-1", 1, "R".repeat(5_000))

        val pfResult = preFlush.recordPreFlushToolCallAndBackup(
            projectUuid = "proj-1",
            turnUuid = "turn-1",
            stepIndex = 1,
            toolCall = ParsedToolCall(
                toolCallId = "tc-edit-1",
                toolName = "edit",
                idempotencyClass = ToolIdempotencyClass.DETERMINISTIC_FILE_MUTATION,
                targetRelativePaths = listOf("/workspace/proj-1/src/app.kt"),
                sanitizedArgumentsJson = """{"path":"src/app.kt"}""",
                recognizedSchema = true,
            ),
        )
        assertTrue(pfResult.undoBackupCreated)

        store.recordToolCallCompleted(
            projectUuid = "proj-1",
            turnUuid = "turn-1",
            stepIndex = 1,
            toolCallId = "tc-edit-1",
            exitStatus = "completed",
            postToolFileHashes = mapOf("src/app.kt" to sha256Hex(appFile)),
            rawResultText = "A".repeat(3_000) + "sk-ant-leaked-secret" + "Z".repeat(3_000),
        )

        FileOutputStream(walFile, true).use { it.write(byteArrayOf(0, 0, 0, 99, 1, 2, 3, 4)) }

        val decoded = store.readAndSanitizeActiveWal("proj-1")
        assertNotNull(decoded)
        assertEquals(5, decoded!!.validatedRecordCount)
        assertEquals(1, decoded.truncatedCorruptTailFrames)
        assertEquals(4_000, decoded.latestReasoning!!.accumulatedReasoningSummary.length)
        assertEquals(1, decoded.dispatchedTools.size)
        assertEquals(1, decoded.completedTools.size)
        assertTrue(decoded.inFlightTools.isEmpty())

        val rawWalText = walFile.readBytes().decodeToString()
        assertFalse(rawWalText.contains("sk-proj-topsecret"))
        assertFalse(rawWalText.contains("Fix bug"))
        assertFalse(rawWalText.contains("sk-ant-leaked-secret"))
    }

    @Test
    fun crashAuditorRestoresSmallEditProtectsUserTmpAndFailsClosedOnOversizedOrUnknownTools() = runBlocking {
        val root = tempDir.newFolder("audit")
        val ws = File(root, "workspace/proj-1").apply { mkdirs() }
        val targetKt = File(ws, "src/main.kt").apply {
            parentFile?.mkdirs()
            writeText("original clean kotlin code")
        }
        val userTmp = File(ws, "src/report.tmp.csv").apply { writeText("col1,col2\n1,2\n") }
        File(ws, ".openvibe-tmp-dead").writeText("garbage")
        File(ws, "draft.openvibe.swap").writeText("garbage")
        val gitDir = File(ws, ".git").apply { mkdirs() }
        File(gitDir, "HEAD").writeText("ref: refs/heads/main\n")
        val gitLock = File(gitDir, "index.lock").apply { writeText("locked") }

        val bigFile = File(ws, "assets/model.bin").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(PreFlushToolWalRecorder.MAX_UNDO_BACKUP_FILE_BYTES.toInt() + 16) { 0x11 })
        }

        val cipher = InMemoryTestCipherBackend()
        val store = ContextSnapshotStore(filesDir = root, cipherBackend = cipher)
        val preFlush = PreFlushToolWalRecorder(filesDir = root, cipherBackend = cipher)

        store.initializeTurnWal(
            TurnInitiatedWalRecord(
                turnUuid = "turn-audit",
                projectUuid = "proj-1",
                opencodeSessionId = "sess-a",
                userPromptText = "edit main.kt",
                userPromptPreview = "edit main.kt",
                causeSignatureSha256 = "c1",
                startedAtEpochMs = 5_000L,
                bootId = "boot-a",
            ),
        )
        preFlush.recordPreFlushToolCallAndBackup(
            projectUuid = "proj-1",
            turnUuid = "turn-audit",
            stepIndex = 1,
            toolCall = ParsedToolCall(
                toolCallId = "tc-small",
                toolName = "edit",
                idempotencyClass = ToolIdempotencyClass.DETERMINISTIC_FILE_MUTATION,
                targetRelativePaths = listOf("src/main.kt"),
                sanitizedArgumentsJson = "{}",
                recognizedSchema = true,
            ),
        )
        targetKt.writeText("HALF CORRUPTED CONTENT")

        val transcript = store.readAndSanitizeActiveWal("proj-1")!!
        val auditorWithAliveGuest = CrashWorkspaceAuditor(filesDir = root, hasActiveGuestProcesses = { true })
        auditorWithAliveGuest.auditAndScrub("proj-1", transcript)
        assertTrue(gitLock.exists())

        val auditorStopped = CrashWorkspaceAuditor(filesDir = root, hasActiveGuestProcesses = { false })
        val audit1 = auditorStopped.auditAndScrub("proj-1", transcript)
        assertEquals(RecoveryGateDecision.AUTO_RESUME_ALLOWED, audit1.gateDecision)
        assertEquals("original clean kotlin code", targetKt.readText())
        assertTrue("TC-36: User *.tmp.* file must remain untouched", userTmp.exists())
        assertFalse(File(ws, ".openvibe-tmp-dead").exists())
        assertFalse(File(ws, "draft.openvibe.swap").exists())
        assertFalse(gitLock.exists())

        preFlush.recordPreFlushToolCallAndBackup(
            projectUuid = "proj-1",
            turnUuid = "turn-audit",
            stepIndex = 2,
            toolCall = ParsedToolCall(
                toolCallId = "tc-big",
                toolName = "write",
                idempotencyClass = ToolIdempotencyClass.DETERMINISTIC_FILE_MUTATION,
                targetRelativePaths = listOf("assets/model.bin"),
                sanitizedArgumentsJson = "{}",
                recognizedSchema = true,
            ),
        )
        bigFile.appendBytes(byteArrayOf(0x22))
        val audit2 = auditorStopped.auditAndScrub("proj-1", store.readAndSanitizeActiveWal("proj-1")!!)
        assertEquals(RecoveryGateDecision.NEEDS_USER_FILE_REVIEW, audit2.gateDecision)
        assertTrue(audit2.reviewRequiredFiles.contains("assets/model.bin"))

        preFlush.recordPreFlushToolCallAndBackup(
            projectUuid = "proj-1",
            turnUuid = "turn-audit",
            stepIndex = 3,
            toolCall = ParsedToolCall(
                toolCallId = "tc-unknown",
                toolName = "unregistered_exec_tool",
                idempotencyClass = SseToolCallParser.classifyTool("unregistered_exec_tool", "{}"),
                targetRelativePaths = emptyList(),
                sanitizedArgumentsJson = """{"cmd":"npm test"}""",
                recognizedSchema = true,
            ),
        )
        val audit3 = auditorStopped.auditAndScrub("proj-1", store.readAndSanitizeActiveWal("proj-1")!!)
        assertEquals(RecoveryGateDecision.AWAITING_USER_SHELL_RECOVERY_APPROVAL, audit3.gateDecision)
    }

    @Test
    fun readOnlySqliteInspectorReadsFts5WithoutMutatingBytesAndSettlesViaSyntheticApi() = runBlocking {
        val root = tempDir.newFolder("sqlite")
        val opencodeDb = File(root, "opencode.db")
        val driver = BundledSQLiteDriver()
        driver.open(opencodeDb.absolutePath, SQLITE_OPEN_READWRITE or SQLITE_OPEN_CREATE).use { conn ->
            conn.prepare("CREATE TABLE session_v2 (id TEXT PRIMARY KEY, time_suspended INTEGER);").use { it.step() }
            conn.prepare("INSERT INTO session_v2 (id, time_suspended) VALUES ('sess-9', 123456);").use { it.step() }
            conn.prepare("CREATE TABLE session_part (id TEXT PRIMARY KEY, session_id TEXT, message_id TEXT, data TEXT);").use { it.step() }
            conn.prepare(
                "INSERT INTO session_part VALUES ('part-1', 'sess-9', 'msg-9', '{\"tool\":\"edit\",\"callID\":\"call-9\",\"state\":{\"status\":\"running\"}}');",
            ).use { it.step() }
            conn.prepare("CREATE VIRTUAL TABLE message_fts USING fts5(content);").use { it.step() }
            conn.prepare("INSERT INTO message_fts(content) VALUES ('hello opencode fts5');").use { it.step() }
        }
        val shaBefore = sha256Hex(opencodeDb)

        val inspector = OpenCodeSqliteSessionInspector(clock = TestMonotonicClock())
        val report = inspector.inspectReadOnly(opencodeDb).getOrThrow()

        val shaAfter = sha256Hex(opencodeDb)
        assertEquals(shaBefore, shaAfter)
        assertTrue(report.quickCheckPassed)
        assertTrue(report.hasFts5Support)
        assertEquals(1, report.fts5TableCount)
        assertEquals(listOf("sess-9"), report.suspendedSessionIds)
        assertEquals(1, report.orphanedRunningParts.size)
        assertEquals("call-9", report.orphanedRunningParts.first().callId)

        val mockServer = MockWebServer().apply {
            enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
            start()
        }
        try {
            val client = OkHttpClient()
            val transport = OpenCodeTransport(client, client, client, client)
            val server = OpenCodeServer(url = mockServer.url("/").toString().trimEnd('/'), username = "opencode", password = "pw-test")
            val settled = inspector.settleOrphanedToolsViaApi(
                transport = transport,
                server = server,
                sessionId = "sess-9",
                turnUuid = "turn-9",
                orphans = listOf(
                    OrphanedToolSettlementItem(
                        toolCallId = "call-9",
                        toolName = "edit",
                        idempotencyClass = ToolIdempotencyClass.DETERMINISTIC_FILE_MUTATION,
                        targetRelativePaths = listOf("src/a.kt"),
                        restoredFiles = listOf("src/a.kt"),
                        reviewRequiredFiles = emptyList(),
                        sanitizedArgumentsJson = "{}",
                    ),
                ),
            ).getOrThrow()
            assertEquals(1, settled)
            val req = mockServer.takeRequest()
            assertEquals("/api/session/sess-9/synthetic", req.path)
            val expectedAuth = "Basic " + Base64.getEncoder().encodeToString("opencode:pw-test".toByteArray())
            assertEquals(expectedAuth, req.getHeader("Authorization"))
            assertTrue(req.body.readUtf8().contains("\"call-9\""))
        } finally {
            mockServer.shutdown()
        }

        val corruptDb = File(root, "corrupt.db").apply { writeText("NOT A SQLITE DATABASE BYTES") }
        val corruptReport = inspector.inspectReadOnly(corruptDb).getOrThrow()
        assertFalse(corruptReport.quickCheckPassed)
        assertNotNull(corruptReport.archivedCorruptDbPath)
        assertFalse(corruptDb.exists())
        assertTrue(File(corruptReport.archivedCorruptDbPath!!).exists())
    }
}
