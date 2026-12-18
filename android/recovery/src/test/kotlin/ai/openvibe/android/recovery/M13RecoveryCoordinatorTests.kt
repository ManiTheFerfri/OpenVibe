// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.recovery

import ai.openvibe.android.core.database.AgentTurnLedgerEntity
import ai.openvibe.android.core.database.CrashRecoveryOutcome
import ai.openvibe.android.core.database.OpenVibeCoreDatabase
import ai.openvibe.android.core.database.TurnLifecycleStatus
import ai.openvibe.android.core.database.WorkspaceProjectEntity
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.security.AndroidKeyStoreCipherBackend
import ai.openvibe.android.core.security.VaultCipherBackend
import ai.openvibe.android.core.time.TestMonotonicClock
import ai.openvibe.android.network.proxy.ParsedToolCall
import ai.openvibe.android.network.proxy.PreFlushToolWalRecorder
import ai.openvibe.android.network.proxy.ToolIdempotencyClass
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeTransport
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.ComponentCallbacks2
import android.system.OsConstants
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure-SHA256 authenticated envelope fake for Robolectric tests where SunJCE `javax.crypto.Cipher`
 * triggers Robolectric sandbox jar-verification SecurityException. Real AES-256-GCM hardware & JVM
 * tests run in `M13RecoveryTests` and `M13RecoveryModuleInstrumentedTest`.
 */
private class RobolectricEnvelopeCipherBackend : VaultCipherBackend {
    private var counter = 1L

    override fun encrypt(
        alias: String,
        aad: ByteArray,
        plaintext: ByteArray,
        requireUserAuth: Boolean,
    ): ByteArray {
        val iv = ByteArray(AndroidKeyStoreCipherBackend.IV_BYTES)
        val seq = counter++
        iv[0] = ((seq ushr 8) and 0xFF).toByte()
        iv[1] = (seq and 0xFF).toByte()
        val mask = keystream(alias, aad, iv, plaintext.size)
        val ct = ByteArray(plaintext.size) { idx -> (plaintext[idx].toInt() xor mask[idx].toInt()).toByte() }
        val tag = tag16(alias, aad, iv, ct)
        return ByteArray(1 + iv.size + ct.size + tag.size).apply {
            this[0] = AndroidKeyStoreCipherBackend.FORMAT_VERSION
            System.arraycopy(iv, 0, this, 1, iv.size)
            System.arraycopy(ct, 0, this, 1 + iv.size, ct.size)
            System.arraycopy(tag, 0, this, 1 + iv.size + ct.size, tag.size)
        }
    }

    override fun decrypt(alias: String, aad: ByteArray, iv: ByteArray, ciphertextWithTag: ByteArray): ByteArray {
        require(ciphertextWithTag.size >= 16) { "Truncated envelope" }
        val ct = ciphertextWithTag.copyOfRange(0, ciphertextWithTag.size - 16)
        val actualTag = ciphertextWithTag.copyOfRange(ciphertextWithTag.size - 16, ciphertextWithTag.size)
        val expectedTag = tag16(alias, aad, iv, ct)
        require(MessageDigest.isEqual(expectedTag, actualTag)) { "Envelope authentication tag mismatch" }
        val mask = keystream(alias, aad, iv, ct.size)
        return ByteArray(ct.size) { idx -> (ct[idx].toInt() xor mask[idx].toInt()).toByte() }
    }

    override fun deleteKey(alias: String) = Unit

    private fun keystream(alias: String, aad: ByteArray, iv: ByteArray, len: Int): ByteArray {
        val out = ByteArray(len)
        var offset = 0
        var block = 0
        while (offset < len) {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(alias.toByteArray(Charsets.UTF_8))
            md.update(aad)
            md.update(iv)
            md.update(byteArrayOf(block.toByte()))
            val digest = md.digest()
            val copy = minOf(digest.size, len - offset)
            System.arraycopy(digest, 0, out, offset, copy)
            offset += copy
            block++
        }
        return out
    }

    private fun tag16(alias: String, aad: ByteArray, iv: ByteArray, ct: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(alias.toByteArray(Charsets.UTF_8))
        md.update(aad)
        md.update(iv)
        md.update(ct)
        return md.digest().copyOfRange(0, 16)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class M13RecoveryCoordinatorTests {
    @get:Rule
    val tempDir = TemporaryFolder()

    private fun newPrefs(): OpenVibePreferencesRepository {
        val state = MutableStateFlow(emptyPreferences())
        val lock = Mutex()
        val store = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = state
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                lock.withLock {
                    val next = transform(state.value)
                    state.value = next
                    next
                }
        }
        return OpenVibePreferencesRepository(
            dataStore = store,
            totalRamBytesProvider = { 6L * 1024 * 1024 * 1024 },
        )
    }

    private fun openTestDb(root: File): OpenVibeCoreDatabase {
        val db = OpenVibeCoreDatabase.build(RuntimeEnvironment.getApplication(), File(root, "database/openvibe_core.db"))
        runBlocking {
            db.workspaceProjectDao().upsert(
                WorkspaceProjectEntity(
                    projectUuid = "proj-1",
                    displayName = "Test Project",
                    safTreeUri = "content://com.android.externalstorage.documents/tree/primary%3AOpenVibe",
                    rootDocumentId = "primary:OpenVibe",
                    internalWorkspacePath = File(root, "workspace/proj-1").absolutePath,
                    lastOpenedEpochMs = 1_000L,
                ),
            )
        }
        return db
    }

    @Test
    fun lmkdCoordinatorHandlesForceStopPostIdleFastPathShellGateAndThreeStrikeCircuitBreaker() = runBlocking {
        val root = tempDir.newFolder("coord")
        val db = openTestDb(root)
        val prefs = newPrefs()
        val clock = TestMonotonicClock()
        val cipher = RobolectricEnvelopeCipherBackend()
        val snapshotStore = ContextSnapshotStore(filesDir = root, cipherBackend = cipher)
        val preFlush = PreFlushToolWalRecorder(filesDir = root, cipherBackend = cipher)

        var nextExitSample: ProcessExitSample? = null
        val exitProvider = object : ProcessExitInfoProvider {
            override fun getRecentExitReasons(maxCount: Int): List<ProcessExitSample> =
                listOfNotNull(nextExitSample)
            override fun isLowMemoryKillReportSupported(): Boolean = true
            override fun setProcessStateSummary(summary: ByteArray) = Unit
        }
        val forensics = LmkdForensicsCollector(exitProvider, prefs, clock)

        val mockServer = MockWebServer().apply { start() }
        try {
            val client = OkHttpClient()
            val transport = OpenCodeTransport(client, client, client, client)
            val server = OpenCodeServer(url = mockServer.url("/").toString().trimEnd('/'), username = "opencode", password = "pw")
            val daemonBoots = AtomicInteger(0)
            val safFlushes = AtomicInteger(0)
            val unlocks = AtomicInteger(0)

            val coord = LmkdRecoveryCoordinator(
                filesDir = root,
                forensicsCollector = forensics,
                snapshotStore = snapshotStore,
                workspaceAuditor = CrashWorkspaceAuditor(filesDir = root),
                sqliteInspector = OpenCodeSqliteSessionInspector(clock),
                turnLedgerDao = db.agentTurnLedgerDao(),
                crashForensicsDao = db.crashForensicsDao(),
                clock = clock,
                onFlushSafOnlyPostIdle = {
                    safFlushes.incrementAndGet()
                    Result.success(3)
                },
                onUnlockWorkspace = { unlocks.incrementAndGet() },
                onEnsureDaemonReady = {
                    daemonBoots.incrementAndGet()
                    Result.success(RecoverySessionHandle(server, transport))
                },
            )

            // 1. Force-Stop (REASON_USER_REQUESTED) -> never auto-spawns PRoot (TC-20)
            nextExitSample = ProcessExitSample(
                reason = ApplicationExitInfo.REASON_USER_REQUESTED,
                status = 0,
                timestampMs = 1_000L,
                pid = 400,
                pssKb = 100L,
                rssKb = 200L,
            )
            val forceStopSnap = coord.coordinateRecoveryIfNeeded("proj-1")
            assertEquals(LmkdRecoveryState.AWAITING_MANUAL_USER_RESUME_OR_HALTED_LOOP, forceStopSnap.state)
            assertEquals(0, daemonBoots.get())

            // 2. Post-SESSION_IDLE_REACHED fast-path -> SAF flush ONLY, zero PRoot reboot (TC-19)
            db.agentTurnLedgerDao().upsert(
                AgentTurnLedgerEntity(
                    turnUuid = "turn-idle",
                    projectUuid = "proj-1",
                    opencodeSessionId = "s-idle",
                    userPromptPreview = "Create readme",
                    causeSignatureSha256 = "cause-idle",
                    turnLifecycleStatus = TurnLifecycleStatus.ACTIVE,
                    walFilePath = snapshotStore.activeWalFile("proj-1").absolutePath,
                    startedAtEpochMs = 2_000L,
                ),
            )
            snapshotStore.initializeTurnWal(
                TurnInitiatedWalRecord(
                    turnUuid = "turn-idle",
                    projectUuid = "proj-1",
                    opencodeSessionId = "s-idle",
                    userPromptText = "Create readme",
                    userPromptPreview = "Create readme",
                    causeSignatureSha256 = "cause-idle",
                    startedAtEpochMs = 2_000L,
                    bootId = "b1",
                ),
            )
            snapshotStore.recordSessionIdleReached("proj-1", "turn-idle", 2_500L, 3)

            nextExitSample = ProcessExitSample(
                reason = ApplicationExitInfo.REASON_LOW_MEMORY,
                status = OsConstants.SIGKILL,
                timestampMs = 3_000L,
                pid = 401,
                pssKb = 900_000L,
                rssKb = 1_100_000L,
            )
            val fastSnap = coord.coordinateRecoveryIfNeeded("proj-1", isStickyNullIntentRestart = true)
            assertEquals(LmkdRecoveryState.MONITORING_HEALTHY, fastSnap.state)
            assertEquals(1, safFlushes.get())
            assertEquals(1, unlocks.get())
            assertEquals(0, daemonBoots.get())
            assertNotNull(snapshotStore.readAndSanitizeActiveWal("proj-1")!!.turnCompletedCleanly)

            // 3. Interrupted shell -> pauses in AWAITING_USER_SHELL_RECOVERY_APPROVAL, resumes on approval (TC-20)
            db.agentTurnLedgerDao().upsert(
                AgentTurnLedgerEntity(
                    turnUuid = "turn-shell",
                    projectUuid = "proj-1",
                    opencodeSessionId = "s-shell",
                    userPromptPreview = "Run npm test",
                    causeSignatureSha256 = "cause-shell",
                    turnLifecycleStatus = TurnLifecycleStatus.ACTIVE,
                    walFilePath = snapshotStore.activeWalFile("proj-1").absolutePath,
                    startedAtEpochMs = 4_000L,
                ),
            )
            snapshotStore.initializeTurnWal(
                TurnInitiatedWalRecord(
                    turnUuid = "turn-shell",
                    projectUuid = "proj-1",
                    opencodeSessionId = "s-shell",
                    userPromptText = "Run npm test",
                    userPromptPreview = "Run npm test",
                    causeSignatureSha256 = "cause-shell",
                    startedAtEpochMs = 4_000L,
                    bootId = "b1",
                ),
            )
            preFlush.recordPreFlushToolCallAndBackup(
                projectUuid = "proj-1",
                turnUuid = "turn-shell",
                stepIndex = 1,
                toolCall = ParsedToolCall(
                    toolCallId = "tc-sh-1",
                    toolName = "shell",
                    idempotencyClass = ToolIdempotencyClass.SIDE_EFFECTING_SHELL_OR_NET,
                    targetRelativePaths = emptyList(),
                    sanitizedArgumentsJson = """{"command":"npm test"}""",
                    recognizedSchema = true,
                ),
            )
            forensics.onMemoryTrimReceived(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
            nextExitSample = ProcessExitSample(
                reason = ApplicationExitInfo.REASON_SIGNALED,
                status = OsConstants.SIGKILL,
                timestampMs = 5_000L,
                pid = 402,
                pssKb = 850_000L,
                rssKb = 950_000L,
            )
            val shellGateSnap = coord.coordinateRecoveryIfNeeded("proj-1")
            assertEquals(LmkdRecoveryState.AWAITING_USER_SHELL_RECOVERY_APPROVAL, shellGateSnap.state)
            assertEquals(0, daemonBoots.get())

            mockServer.enqueue(MockResponse().setResponseCode(200))
            mockServer.enqueue(MockResponse().setResponseCode(200))
            val resumedSnap = coord.approveShellRecoveryAndResume("proj-1")
            assertEquals(LmkdRecoveryState.MONITORING_HEALTHY, resumedSnap.state)
            assertEquals(1, daemonBoots.get())
            assertEquals(0.8, resumedSnap.ramStepDownFactor, 0.001)
            val settleReq = mockServer.takeRequest()
            val contReq = mockServer.takeRequest()
            assertEquals("/api/session/s-shell/synthetic", settleReq.path)
            assertTrue(contReq.body.readUtf8().contains("[Clause 1"))

            db.agentTurnLedgerDao().upsert(
                db.agentTurnLedgerDao().getByUuid("turn-shell")!!
                    .copy(turnLifecycleStatus = TurnLifecycleStatus.COMPLETED, completedAtEpochMs = 5_500L),
            )

            // 4. Per-cause 3-attempt circuit breaker halts on 4th crash (TC-21)
            db.agentTurnLedgerDao().upsert(
                AgentTurnLedgerEntity(
                    turnUuid = "turn-loop",
                    projectUuid = "proj-1",
                    opencodeSessionId = "s-loop",
                    userPromptPreview = "Loop edit",
                    causeSignatureSha256 = "cause-loop",
                    turnLifecycleStatus = TurnLifecycleStatus.ACTIVE,
                    walFilePath = snapshotStore.activeWalFile("proj-1").absolutePath,
                    recoveryAttempts = 3,
                    startedAtEpochMs = 6_000L,
                ),
            )
            snapshotStore.initializeTurnWal(
                TurnInitiatedWalRecord(
                    turnUuid = "turn-loop",
                    projectUuid = "proj-1",
                    opencodeSessionId = "s-loop",
                    userPromptText = "Loop edit",
                    userPromptPreview = "Loop edit",
                    causeSignatureSha256 = "cause-loop",
                    startedAtEpochMs = 6_000L,
                    bootId = "b1",
                    recoveryAttemptCounter = 3,
                ),
            )
            nextExitSample = ProcessExitSample(
                reason = ApplicationExitInfo.REASON_LOW_MEMORY,
                status = OsConstants.SIGKILL,
                timestampMs = 7_000L,
                pid = 403,
                pssKb = 999_000L,
                rssKb = 1_111_000L,
            )
            val loopHaltSnap = coord.coordinateRecoveryIfNeeded("proj-1")
            assertEquals(LmkdRecoveryState.AWAITING_MANUAL_USER_RESUME_OR_HALTED_LOOP, loopHaltSnap.state)
            assertEquals(1, daemonBoots.get())
            assertNull(mockServer.takeRequest(100, TimeUnit.MILLISECONDS))
            assertTrue(
                db.crashForensicsDao().listAllOrdered()
                    .any { it.recoveryOutcome == CrashRecoveryOutcome.CRASH_LOOP_HALTED },
            )

            // 5. Synthetic settlement / continuation HTTP failure transitions cleanly to MANUAL_PROMPTED without throwing
            db.agentTurnLedgerDao().upsert(
                AgentTurnLedgerEntity(
                    turnUuid = "turn-http-err",
                    projectUuid = "proj-1",
                    opencodeSessionId = "s-http-err",
                    userPromptPreview = "Continue edit",
                    causeSignatureSha256 = "cause-http-err",
                    turnLifecycleStatus = TurnLifecycleStatus.ACTIVE,
                    walFilePath = snapshotStore.activeWalFile("proj-1").absolutePath,
                    startedAtEpochMs = 8_000L,
                ),
            )
            snapshotStore.initializeTurnWal(
                TurnInitiatedWalRecord(
                    turnUuid = "turn-http-err",
                    projectUuid = "proj-1",
                    opencodeSessionId = "s-http-err",
                    userPromptText = "Continue edit",
                    userPromptPreview = "Continue edit",
                    causeSignatureSha256 = "cause-http-err",
                    startedAtEpochMs = 8_000L,
                    bootId = "b1",
                ),
            )
            mockServer.enqueue(MockResponse().setResponseCode(500))
            nextExitSample = ProcessExitSample(
                reason = ApplicationExitInfo.REASON_LOW_MEMORY,
                status = OsConstants.SIGKILL,
                timestampMs = 8_500L,
                pid = 404,
                pssKb = 500_000L,
                rssKb = 600_000L,
            )
            val errSnap = coord.coordinateRecoveryIfNeeded("proj-1")
            assertEquals(LmkdRecoveryState.AWAITING_MANUAL_USER_RESUME_OR_HALTED_LOOP, errSnap.state)
            assertEquals(errSnap, coord.snapshot.value)
            assertTrue(errSnap.haltedReason?.contains("500") == true)
        } finally {
            mockServer.shutdown()
            db.close()
        }
    }
}
