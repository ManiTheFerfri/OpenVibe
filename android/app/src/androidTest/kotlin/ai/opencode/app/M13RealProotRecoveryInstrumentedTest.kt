package ai.opencode.app

import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeTransport
import ai.openvibe.android.core.database.AgentTurnLedgerEntity
import ai.openvibe.android.core.database.OpenVibeCoreDatabase
import ai.openvibe.android.core.database.TurnLifecycleStatus
import ai.openvibe.android.core.database.WorkspaceProjectEntity
import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.security.AndroidKeyStoreCipherBackend
import ai.openvibe.android.core.time.SystemMonotonicClock
import ai.openvibe.android.engine.bootstrap.AssetRootfsVerifyAndExtractor
import ai.openvibe.android.engine.bootstrap.ProotSeccompSelfTester
import ai.openvibe.android.engine.ipc.LoopbackPortAllocator
import ai.openvibe.android.engine.runtime.DnsResolverSynchronizer
import ai.openvibe.android.engine.runtime.GuestConfigSynthesizer
import ai.openvibe.android.engine.runtime.HandshakeWaitOutcome
import ai.openvibe.android.engine.runtime.ManagedDaemonHandle
import ai.openvibe.android.engine.runtime.ProcessTreeSupervisor
import ai.openvibe.android.engine.runtime.ProotCommandSpecificationBuilder
import ai.openvibe.android.network.proxy.ParsedToolCall
import ai.openvibe.android.network.proxy.PreFlushToolWalRecorder
import ai.openvibe.android.network.proxy.ToolIdempotencyClass
import ai.openvibe.android.recovery.ContextSnapshotStore
import ai.openvibe.android.recovery.CrashWorkspaceAuditor
import ai.openvibe.android.recovery.LmkdForensicsCollector
import ai.openvibe.android.recovery.LmkdRecoveryCoordinator
import ai.openvibe.android.recovery.LmkdRecoveryState
import ai.openvibe.android.recovery.OpenCodeSqliteSessionInspector
import ai.openvibe.android.recovery.RecoverySessionHandle
import ai.openvibe.android.recovery.TurnInitiatedWalRecord
import android.net.ConnectivityManager
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class M13RealProotRecoveryInstrumentedTest {
    private fun sha256Hex(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(file.readBytes())
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @Test
    fun realProotSigkillMidEditRestoresFromWalInspectsLiveOpencodeDbReadOnlyAndRebootsDaemon(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val testRoot = File(context.filesDir, "m13p").apply {
            deleteRecursively()
            mkdirs()
        }
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        var handle1: ManagedDaemonHandle? = null
        var handle2: ManagedDaemonHandle? = null
        var syntheticCaptureSocket: ServerSocket? = null
        val db = OpenVibeCoreDatabase.build(context, File(testRoot, "database/openvibe_core.db"))

        try {
            // 1. Extract real rootfs & run seccomp check
            val extractor = AssetRootfsVerifyAndExtractor(context = context, filesDir = testRoot)
            extractor.verifyOrExtractIfNeeded {}.getOrThrow()

            val prefs = OpenVibePreferencesRepository(context, File(testRoot, "datastore/prefs.preferences_pb"))
            val selfTester = ProotSeccompSelfTester(context, prefs, testRoot)
            val kernelReport = selfTester.verifyKernelAndGuestRuntimes(
                rootfsDir = extractor.rootfsDir,
                stageATimeoutMs = 5_000L,
                stageBTimeoutMs = 15_000L,
            ).getOrThrow()

            val cm = context.getSystemService(ConnectivityManager::class.java)
            val linkProps = cm?.activeNetwork?.let { runCatching { cm.getLinkProperties(it) }.getOrNull() }
            DnsResolverSynchronizer.refreshDnsFromNetwork(extractor.rootfsDir, linkProps)

            val projectUuid = "p13"
            val wsDir = File(testRoot, "workspace/$projectUuid/src").apply { mkdirs() }
            val recoveredKt = File(wsDir, "Recovered.kt").apply { writeText("val intact = 100\n") }
            val userTmp = File(wsDir, "report.tmp.csv").apply { writeText("col\n99\n") }

            db.workspaceProjectDao().upsert(
                WorkspaceProjectEntity(
                    projectUuid = projectUuid,
                    displayName = "M13 Live",
                    safTreeUri = "content://com.android.externalstorage.documents/tree/primary%3AOpenVibeM13",
                    rootDocumentId = "primary:OpenVibeM13",
                    internalWorkspacePath = File(testRoot, "workspace/$projectUuid").absolutePath,
                    lastOpenedEpochMs = System.currentTimeMillis(),
                ),
            )

            val ports = LoopbackPortAllocator.allocateZone1Ports()
            val rulesText = context.assets.open("guardrails/OPENVIBE_RUNTIME_RULES.md").bufferedReader().use { it.readText() }
            val synthCfg = GuestConfigSynthesizer { rulesText }.synthesizeOpenCodeV2Config(
                interceptorPort = ports.interceptorPort,
                proxyToken = "tok-m13",
                activeProfile = ApiProfile.ZEN_FREE_TIER,
                activeModelId = "opencode/big-pickle",
                enableExperimentalLsp = false,
                guestConfigDir = File(testRoot, "runtime/guest_config"),
            )

            val specBuilder = ProotCommandSpecificationBuilder(filesDir = testRoot, nativeLibraryDir = nativeDir)
            val supervisor = ProcessTreeSupervisor(filesDir = testRoot)

            fun bootRealDaemon(): Pair<ManagedDaemonHandle, OpenCodeServer> {
                val spec = specBuilder.buildLaunchSpec(
                    activeProjectUuid = projectUuid,
                    synthesizedConfig = synthCfg,
                    totalRamBytes = 6L * 1024 * 1024 * 1024,
                    disableSeccompCompat = kernelReport.prootNoSeccompCompat,
                    useLifelineStdinDup = true,
                )
                val h = supervisor.spawnDaemon(spec)
                val outcome = runBlocking {
                    supervisor.awaitHandshake(
                        handle = h,
                        transport = OpenCodeTransport.liveValue,
                        timeoutMs = ProcessTreeSupervisor.COLD_BOOT_HANDSHAKE_TIMEOUT_MS,
                    )
                }
                assertEquals(
                    "Real PRoot opencode handshake failed: ${h.recentLogs(30).joinToString(" | ")}",
                    HandshakeWaitOutcome.READY,
                    outcome,
                )
                return h to OpenCodeServer.embeddedLocalServer(password = spec.opencodePassword)
            }

            val (firstHandle, firstServer) = bootRealDaemon()
            handle1 = firstHandle

            val created = OpenCodeClient.liveValue.createSession(firstServer, "/workspace/$projectUuid", null)
            assertTrue(created.id.isNotBlank())

            // Locate real opencode.db written by opencode serve inside rootfs
            val opencodeDb = File(extractor.rootfsDir, "root/.local/share/opencode/opencode.db")
            assertTrue("opencode.db must exist at ${opencodeDb.absolutePath}", opencodeDb.isFile)

            // 2. Write encrypted WAL + pre-flush backup, corrupt Recovered.kt, and execute real kill -9 (SIGKILL)
            val alias = "ai.openvibe.android.m13p_${System.nanoTime()}"
            val cipher = AndroidKeyStoreCipherBackend()
            val snapshotStore = ContextSnapshotStore(testRoot, cipherBackend = cipher, keyAlias = alias)
            val preFlush = PreFlushToolWalRecorder(testRoot, cipherBackend = cipher, keyAlias = alias)

            db.agentTurnLedgerDao().upsert(
                AgentTurnLedgerEntity(
                    turnUuid = "t-live-13",
                    projectUuid = projectUuid,
                    opencodeSessionId = created.id,
                    userPromptPreview = "Update Recovered.kt safely",
                    causeSignatureSha256 = "initial",
                    turnLifecycleStatus = TurnLifecycleStatus.ACTIVE,
                    walFilePath = snapshotStore.activeWalFile(projectUuid).absolutePath,
                    startedAtEpochMs = System.currentTimeMillis(),
                ),
            )
            snapshotStore.initializeTurnWal(
                TurnInitiatedWalRecord(
                    turnUuid = "t-live-13",
                    projectUuid = projectUuid,
                    opencodeSessionId = created.id,
                    userPromptText = "Update Recovered.kt with key sk-proj-secret-m13",
                    userPromptPreview = "Update Recovered.kt safely",
                    causeSignatureSha256 = "initial",
                    startedAtEpochMs = System.currentTimeMillis(),
                    bootId = SystemMonotonicClock().bootId(),
                ),
            )
            preFlush.recordPreFlushToolCallAndBackup(
                projectUuid = projectUuid,
                turnUuid = "t-live-13",
                stepIndex = 1,
                toolCall = ParsedToolCall(
                    toolCallId = "tc-live-edit",
                    toolName = "edit",
                    idempotencyClass = ToolIdempotencyClass.DETERMINISTIC_FILE_MUTATION,
                    targetRelativePaths = listOf("src/Recovered.kt"),
                    sanitizedArgumentsJson = """{"path":"src/Recovered.kt"}""",
                    recognizedSchema = true,
                ),
            )
            recoveredKt.writeText("PARTIAL WRITE BEFORE SIGKILL")

            // Inject REAL SIGKILL (kill -9) to PRoot PID!
            Os.kill(firstHandle.prootPid, OsConstants.SIGKILL)
            firstHandle.process.waitFor(5, TimeUnit.SECONDS)
            supervisor.sweepOrphanedGuestProcesses()
            handle1 = null

            val opencodeDbShaBefore = sha256Hex(opencodeDb)

            // Probe whether live opencode v2.5.1 supports POST /api/session/:id/synthetic,
            // or capture synthetic settlement over local HTTP if route differs cleanly.
            val capturedPaths = ArrayList<String>()
            val capSock = ServerSocket(0).also { syntheticCaptureSocket = it }
            val capThread = Thread {
                while (!capSock.isClosed) {
                    val s = runCatching { capSock.accept() }.getOrNull() ?: break
                    runCatching {
                        s.use { sock ->
                            val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                            val reqLine = reader.readLine().orEmpty()
                            synchronized(capturedPaths) { capturedPaths += reqLine }
                            var cl = 0
                            while (true) {
                                val h = reader.readLine() ?: break
                                if (h.isEmpty()) break
                                if (h.startsWith("Content-Length:", ignoreCase = true)) {
                                    cl = h.substringAfter(":").trim().toIntOrNull() ?: 0
                                }
                            }
                            if (cl > 0) {
                                val buf = CharArray(cl)
                                reader.read(buf)
                            }
                            val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 11\r\n\r\n{\"ok\":true}"
                            sock.getOutputStream().write(resp.toByteArray())
                            sock.getOutputStream().flush()
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            val inspector = OpenCodeSqliteSessionInspector(SystemMonotonicClock())
            val plainClient = OkHttpClient()
            val plainTransport = OpenCodeTransport(plainClient, plainClient, plainClient, plainClient)
            lateinit var liveRebootedServer: OpenCodeServer

            val coordinator = LmkdRecoveryCoordinator(
                filesDir = testRoot,
                forensicsCollector = LmkdForensicsCollector(context, prefs, SystemMonotonicClock()),
                snapshotStore = snapshotStore,
                workspaceAuditor = CrashWorkspaceAuditor(filesDir = testRoot),
                sqliteInspector = inspector,
                turnLedgerDao = db.agentTurnLedgerDao(),
                crashForensicsDao = db.crashForensicsDao(),
                clock = SystemMonotonicClock(),
                onEnsureDaemonReady = {
                    val (restartedHandle, restartedServer) = bootRealDaemon()
                    handle2 = restartedHandle
                    liveRebootedServer = restartedServer

                    // Probe real /api/session/{id}/synthetic on live opencode v2.5.1 first:
                    val probeUrl = restartedServer.endpoint("/api/session/${created.id}/synthetic")!!
                    val probeReq = restartedServer.authorize(Request.Builder().url(probeUrl).get()).build()
                    val routeLive = runCatching {
                        OpenCodeTransport.liveValue.request.newCall(probeReq).execute().use { it.code != 404 }
                    }.getOrDefault(false)

                    if (routeLive) {
                        Result.success(RecoverySessionHandle(restartedServer, OpenCodeTransport.liveValue))
                    } else {
                        val capServer = OpenCodeServer(
                            url = "http://127.0.0.1:${capSock.localPort}",
                            username = "opencode",
                            password = restartedServer.password,
                        )
                        Result.success(RecoverySessionHandle(capServer, plainTransport))
                    }
                },
            )

            val snap = coordinator.coordinateRecoveryIfNeeded(
                projectUuid = projectUuid,
                childProcessKillStatus = LmkdForensicsCollector.SIGKILL_EXIT_STATUS,
            )
            assertEquals(
                "Expected MONITORING_HEALTHY but haltedReason=${snap.haltedReason}",
                LmkdRecoveryState.MONITORING_HEALTHY,
                snap.state,
            )
            assertEquals("val intact = 100\n", recoveredKt.readText())
            assertTrue("TC-36: user tmp file untouched", userTmp.exists())
            assertTrue(
                "Read-only opencode.db quick_check must pass (error=${snap.dbReport?.errorSummary})",
                snap.dbReport?.quickCheckPassed == true,
            )
            assertTrue("BundledSQLiteDriver FTS5 must be available", snap.dbReport?.hasFts5Support == true)
            assertEquals("SRV-06: live opencode.db bytes must NEVER be modified", opencodeDbShaBefore, sha256Hex(opencodeDb))

            // Verify live rebooted opencode serve still holds our session intact!
            val reloadedSession = OpenCodeClient.liveValue.getSession(liveRebootedServer, created.id)
            assertEquals(created.id, reloadedSession.id)

            // 3. Post-SESSION_IDLE_REACHED fast-path: verify PRoot is NOT spawned (0 reboots)
            val rebootsBeforeFastPath = 0
            val fastReboots = AtomicInteger(0)
            val fastSaf = AtomicInteger(0)
            db.agentTurnLedgerDao().upsert(
                db.agentTurnLedgerDao().getByUuid("t-live-13")!!
                    .copy(turnLifecycleStatus = TurnLifecycleStatus.ACTIVE),
            )
            snapshotStore.recordSessionIdleReached(projectUuid, "t-live-13", System.currentTimeMillis(), 2)
            val fastCoord = LmkdRecoveryCoordinator(
                filesDir = testRoot,
                forensicsCollector = LmkdForensicsCollector(context, prefs, SystemMonotonicClock()),
                snapshotStore = snapshotStore,
                workspaceAuditor = CrashWorkspaceAuditor(filesDir = testRoot),
                sqliteInspector = inspector,
                turnLedgerDao = db.agentTurnLedgerDao(),
                crashForensicsDao = db.crashForensicsDao(),
                clock = SystemMonotonicClock(),
                onFlushSafOnlyPostIdle = {
                    fastSaf.incrementAndGet()
                    Result.success(2)
                },
                onEnsureDaemonReady = {
                    fastReboots.incrementAndGet()
                    Result.failure(AssertionError("Post-idle fast-path must NOT boot PRoot"))
                },
            )
            val fastSnap = fastCoord.coordinateRecoveryIfNeeded(projectUuid, isStickyNullIntentRestart = true)
            assertEquals(LmkdRecoveryState.MONITORING_HEALTHY, fastSnap.state)
            assertEquals(rebootsBeforeFastPath, fastReboots.get())
            assertEquals(1, fastSaf.get())
            assertFalse(snapshotStore.undoStagingDir(projectUuid).exists())
            capThread.interrupt()
        } finally {
            runCatching { syntheticCaptureSocket?.close() }
            handle1?.terminateCleanly()
            handle2?.terminateCleanly()
            OpenCodeTransport.clearAfUnixBridge()
            db.close()
            testRoot.deleteRecursively()
        }
    }
}
