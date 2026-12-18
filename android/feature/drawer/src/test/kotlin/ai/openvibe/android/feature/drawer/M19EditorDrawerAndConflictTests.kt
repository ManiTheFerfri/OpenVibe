// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.feature.drawer

import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeTransport
import ai.openvibe.android.core.database.WorkspaceLockState
import ai.openvibe.android.feature.drawer.conflict.AbortAndUnlockCoordinator
import ai.openvibe.android.feature.drawer.editor.CodeEditorSessionManager
import ai.openvibe.android.feature.drawer.tree.WorkspaceFileBadgeResolver
import ai.openvibe.android.feature.drawer.tree.WorkspaceFileMutationController
import ai.openvibe.android.network.proxy.ToolIdempotencyClass
import ai.openvibe.android.recovery.OrphanedToolSettlementItem
import ai.openvibe.android.ui.state.FileDrawerBadgeKind
import ai.openvibe.android.workspace.lock.ActiveFileLockDescriptor
import ai.openvibe.android.workspace.lock.FileAccessKind
import ai.openvibe.android.workspace.lock.PauseAndEditReconciler
import ai.openvibe.android.workspace.lock.PersistedLockStore
import ai.openvibe.android.workspace.lock.WorkspaceLockCoordinator
import java.io.File
import java.nio.charset.StandardCharsets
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

class M19EditorDrawerAndConflictTests {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun workspaceSetup(): Pair<File, WorkspaceLockCoordinator> {
        val filesDir = tempFolder.newFolder("files")
        val projDir = File(File(filesDir, "workspace"), "proj-1").apply { mkdirs() }
        for (i in 1..10) {
            File(projDir, "file_$i.kt").writeText("fun f$i() = $i", StandardCharsets.UTF_8)
        }
        val lockCoordinator = WorkspaceLockCoordinator(
            lockStore = PersistedLockStore(filesDir),
            pauseReconciler = PauseAndEditReconciler(filesDir),
        )
        return filesDir to lockCoordinator
    }

    @Test
    fun eightTabCapEvictsOldestCleanTabWhilePreservingDirtyTabsAndRefusesAllDirtyOverflow() = runBlocking {
        val (filesDir, lockCoordinator) = workspaceSetup()
        val manager = CodeEditorSessionManager(filesDir = filesDir, lockCoordinator = lockCoordinator)

        for (i in 1..8) {
            assertTrue(manager.openOrFocusTab("proj-1", "file_$i.kt").isSuccess)
        }
        // Make tab #1 dirty; tab #2 is now the oldest clean tab
        manager.updateTabContent("file_1.kt", "fun f1() = 999")
        assertTrue(manager.openTabs.value.first { it.relativePath == "file_1.kt" }.isDirty)

        // Opening 9th tab must evict clean file_2.kt while preserving dirty file_1.kt
        assertTrue(manager.openOrFocusTab("proj-1", "file_9.kt").isSuccess)
        val openPaths = manager.openTabs.value.map { it.relativePath }
        assertEquals(8, openPaths.size)
        assertTrue("file_1.kt" in openPaths)
        assertFalse("file_2.kt" in openPaths)
        assertTrue("file_9.kt" in openPaths)

        // Mark all remaining 8 tabs dirty -> 9th open MUST refuse cleanly without dropping unsaved changes
        openPaths.forEach { path -> manager.updateTabContent(path, "// dirty $path") }
        val overflowResult = manager.openOrFocusTab("proj-1", "file_10.kt")
        assertTrue(overflowResult.isFailure)
        assertNotNull(manager.tabCapErrorNotice.value)
        assertEquals(8, manager.openTabs.value.size)
    }

    @Test
    fun binarySniffMaxSizeAndLockEnforcementProtectWorkspace() = runBlocking {
        val (filesDir, lockCoordinator) = workspaceSetup()
        val projDir = File(File(filesDir, "workspace"), "proj-1")
        File(projDir, "app.bin").writeBytes(byteArrayOf(0x41, 0x00, 0x42, 0x43))
        File(projDir, "huge.txt").writeBytes(ByteArray(2_097_200) { 'a'.code.toByte() })

        val manager = CodeEditorSessionManager(filesDir = filesDir, lockCoordinator = lockCoordinator)
        assertTrue(manager.openOrFocusTab("proj-1", "app.bin").isFailure)
        assertTrue(manager.openOrFocusTab("proj-1", "huge.txt").isFailure)

        assertTrue(manager.openOrFocusTab("proj-1", "file_1.kt").isSuccess)
        manager.updateTabContent("file_1.kt", "fun f1() = 42")

        // Acquire exclusive agent lock -> manual save & drawer mutations fail closed
        val token = lockCoordinator.acquireForAgentTurn("proj-1", "sess-m19", "turn-1").getOrThrow()
        assertFalse(lockCoordinator.isManualEditPermitted)
        assertTrue(manager.saveTab("file_1.kt").isFailure)

        val mutations = WorkspaceFileMutationController(filesDir, lockCoordinator)
        assertTrue(mutations.createNewFile("proj-1", "new.kt").isFailure)
        assertTrue(mutations.deletePath("proj-1", "file_3.kt").isFailure)

        // Pre-turn flush gate writes dirty buffer before agent run when unlocked -> unlock first to test save
        lockCoordinator.pauseTurnForManualEdit("proj-1", token.turnUuid).getOrThrow()
        assertTrue(manager.saveTab("file_1.kt").isSuccess)
        assertTrue(manager.flushAllDirtyTabsWithinDeadline().isSuccess)
    }

    @Test
    fun resolvesAllFiveFileTreeBadgesDeterministically() {
        val locks = mapOf(
            "src/Main.kt" to ActiveFileLockDescriptor("src/Main.kt", FileAccessKind.WRITE, "t1", 10L),
            "README.md" to ActiveFileLockDescriptor("README.md", FileAccessKind.READ, "t1", 10L),
        )
        val modified = setOf("src/Helper.kt")
        val conflicts = setOf("src/Shared.kt")

        assertEquals(
            FileDrawerBadgeKind.WRITING,
            WorkspaceFileBadgeResolver.resolveBadge("src/Main.kt", locks, modified, conflicts, syncHeavyDependencies = false),
        )
        assertEquals(
            FileDrawerBadgeKind.READING,
            WorkspaceFileBadgeResolver.resolveBadge("README.md", locks, modified, conflicts, syncHeavyDependencies = false),
        )
        assertEquals(
            FileDrawerBadgeKind.MODIFIED,
            WorkspaceFileBadgeResolver.resolveBadge("src/Helper.kt", locks, modified, conflicts, syncHeavyDependencies = false),
        )
        assertEquals(
            FileDrawerBadgeKind.CONFLICT,
            WorkspaceFileBadgeResolver.resolveBadge("src/Shared.kt", locks, modified, conflicts, syncHeavyDependencies = false),
        )
        assertEquals(
            FileDrawerBadgeKind.INTERNAL_ONLY,
            WorkspaceFileBadgeResolver.resolveBadge("node_modules/pkg/index.js", locks, modified, conflicts, syncHeavyDependencies = false),
        )
    }

    @Test
    fun abortAndUnlockSettlesOrphansViaOfficialSyntheticEndpointBeforeUnlocking() = runBlocking {
        val (filesDir, lockCoordinator) = workspaceSetup()
        val token = lockCoordinator.acquireForAgentTurn("proj-1", "sess_m19", "turn-abort-1").getOrThrow()
        assertEquals(WorkspaceLockState.LOCKED_AGENT_EXCLUSIVE, lockCoordinator.lockState.value)

        val mockServer = MockWebServer()
        mockServer.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        mockServer.start()
        try {
            val baseUrl = mockServer.url("/").toString().removeSuffix("/")
            val server = OpenCodeServer(url = baseUrl, username = "opencode", password = "secret")
            val okHttp = OkHttpClient()
            val transport = OpenCodeTransport(
                request = okHttp,
                measuredRequest = okHttp,
                longPoll = okHttp,
                eventStream = okHttp,
            )
            var halted = false
            val coordinator = AbortAndUnlockCoordinator(
                lockCoordinator = lockCoordinator,
                haltActiveTurn = {
                    halted = true
                    true
                },
            )

            val res = coordinator.abortTurnSettleOrphansAndUnlock(
                transport = transport,
                server = server,
                sessionId = "sess_m19",
                turnToken = token,
                inFlightOrphans = listOf(
                    OrphanedToolSettlementItem(
                        toolCallId = "call_1",
                        toolName = "shell",
                        idempotencyClass = ToolIdempotencyClass.SIDE_EFFECTING_SHELL_OR_NET,
                        targetRelativePaths = emptyList(),
                        restoredFiles = emptyList(),
                        reviewRequiredFiles = emptyList(),
                        sanitizedArgumentsJson = "{}",
                    ),
                ),
            )

            assertTrue(res.isSuccess)
            assertTrue(halted)
            assertEquals(1, res.getOrThrow().orphanedToolsSettled)
            assertEquals(WorkspaceLockState.UNLOCKED_USER_EDITABLE, lockCoordinator.lockState.value)

            val recorded = mockServer.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/session/sess_m19/synthetic", recorded.path)
        } finally {
            mockServer.shutdown()
        }
    }

    @Test
    fun renameAndEditorRejectPathTraversalAndDoubleDotInSegments() {
        val (filesDir, lockCoordinator) = workspaceSetup()
        val outsideSecret = File(File(filesDir, "security"), "secrets.bin").apply {
            parentFile?.mkdirs()
            writeText("SECRET_KEY_VALUE", StandardCharsets.UTF_8)
        }
        val mutations = WorkspaceFileMutationController(filesDir, lockCoordinator)
        assertTrue(mutations.renamePath("proj-1", "../../security/secrets.bin", "stolen.bin").isFailure)
        assertTrue(outsideSecret.exists())

        val manager = CodeEditorSessionManager(filesDir = filesDir, lockCoordinator = lockCoordinator)
        val dotFile = File(File(filesDir, "workspace"), "proj-1/my..notes.txt").apply {
            writeText("valid double dot filename", StandardCharsets.UTF_8)
        }
        assertTrue(dotFile.exists())
        val openResult = runBlocking { manager.openOrFocusTab("proj-1", "my..notes.txt") }
        assertTrue(openResult.isSuccess)
    }
}
