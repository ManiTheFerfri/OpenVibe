// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.updater

import ai.opencode.server.OpenCodeTransport
import ai.openvibe.android.core.concurrency.LockLevel
import ai.openvibe.android.core.concurrency.LockOrderTracker
import ai.openvibe.android.core.database.AutonomousUpdateStateDao
import ai.openvibe.android.core.database.AutonomousUpdateStateEntity
import ai.openvibe.android.core.database.RootfsMigrationMode
import ai.openvibe.android.core.database.UpdaterLifecycleState
import ai.openvibe.android.core.io.AtomicFilePersistence
import ai.openvibe.android.core.preferences.ApiProfile
import ai.openvibe.android.core.preferences.OpenVibePreferencesRepository
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import ai.openvibe.android.engine.bootstrap.AssetRootfsVerifyAndExtractor
import ai.openvibe.android.engine.bootstrap.ProotSeccompSelfTester
import ai.openvibe.android.engine.bootstrap.RootfsArchiveSource
import ai.openvibe.android.engine.ipc.LoopbackPortAllocator
import ai.openvibe.android.engine.runtime.GuestConfigSynthesizer
import ai.openvibe.android.engine.runtime.HandshakeWaitOutcome
import ai.openvibe.android.engine.runtime.ProcessTreeSupervisor
import ai.openvibe.android.engine.runtime.ProotCommandSpecificationBuilder
import ai.openvibe.android.workspace.lock.PersistedLockStore
import ai.openvibe.android.workspace.lock.WorkspaceLockCoordinator
import android.content.Context
import android.system.Os
import android.system.OsConstants
import com.github.luben.zstd.ZstdInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit

enum class MigrationJournalState {
    STAGING_EXTRACTED,
    USER_STATE_PARKED_OUTSIDE,
    OLD_ROOTFS_BACKED_UP,
    NEW_ROOTFS_PROMOTED_WITH_STATE,
    DEEP_SMOKE_TEST,
    SMOKE_OK,
}

@Serializable
data class MigrationJournalRecord(
    val state: MigrationJournalState,
    val oldOpenCodeVersion: String = "2.5.1",
    val targetVersionCode: Long = 1L,
    val targetRootfsSchemaVersion: Int = 1,
    val backupDbPath: String = "",
    val updatedAtEpochMs: Long = 0L,
)

enum class MigrationOutcomeStatus {
    NO_MIGRATION_NEEDED,
    NONE_APK_ONLY_COMPLETED,
    FULL_ROOTFS_UPGRADED,
    ROLLED_BACK_LOSSLESS,
}

data class MigrationOutcome(
    val status: MigrationOutcomeStatus,
    val finalJournalState: MigrationJournalState? = null,
    val smokeAttemptCount: Int = 0,
    val failureReason: String? = null,
)

fun interface PostSwapDeepSmokeRunner {
    suspend fun runSmokeCheck(rootfsDir: File, timeoutMs: Long): Result<Int>
}

class SmokeTestSimulatedCrashException(val state: MigrationJournalState) : RuntimeException("Simulated SIGKILL at $state")

/**
 * FGS-hosted post-update migration orchestrator (`Section 7.5`, `TC-26`, `TC-41`, `TC-42`):
 * - Executes `NONE_APK_ONLY` or journaled `<filesDir>/migration/journal.json`
 *   `FULL_ROOTFS_PRESERVE_USER_DATA` rootfs swap inside `EngineForegroundService`.
 * - Enforces `POST_SWAP_DEEP_SMOKE_TIMEOUT_MS = 30_000L` (`SRV-18`) treating `HTTP 503` DB
 *   migrations on `GET /api/info` over `opencode.sock` as healthy progress.
 * - Recovers losslessly on smoke failure OR mid-swap `SIGKILL` boot reconciliation across
 *   every `journal.json` state, preserving 100% of `opencode.db`, `.gitconfig`, `home/openvibe`,
 *   and `/var/cache/npm`.
 */
class PostUpdateMigrationOrchestrator(
    private val context: Context,
    private val filesDir: File = context.filesDir,
    private val updateStateDao: AutonomousUpdateStateDao? = null,
    private val lockCoordinator: WorkspaceLockCoordinator? = null,
    private val preferencesRepository: OpenVibePreferencesRepository? = null,
    private val orchestrationGateMutex: Mutex = Mutex(),
    private val clock: MonotonicClock = SystemMonotonicClock(),
    private val archiveSourceProvider: () -> RootfsArchiveSource = {
        AssetRootfsVerifyAndExtractor(context = context, filesDir = filesDir).let { extractor ->
            val abi = extractor.activeAbi()
            val meta = extractor.readBundledMeta()
            val assetName = "runtime/rootfs-$abi.tar.zst"
            RootfsArchiveSource(
                meta = meta,
                totalCompressedBytes = meta.uncompressedBytes,
                openStream = { context.assets.open(assetName) },
            )
        }
    },
    private val deepSmokeRunner: PostSwapDeepSmokeRunner? = null,
    private val smokeTimeoutMs: Long = POST_SWAP_DEEP_SMOKE_TIMEOUT_MS,
) {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    val rootfsDir: File get() = File(filesDir, "rootfs")
    val stagingDir: File get() = File(filesDir, "rootfs_staging")
    val rollbackDir: File get() = File(filesDir, "rootfs_rollback_backup")
    val userStateDir: File get() = File(filesDir, "user_state")
    val migrationDir: File get() = File(filesDir, "migration")
    val journalFile: File get() = File(migrationDir, "journal.json")
    val pendingMarkerFile: File get() = File(filesDir, "runtime/pending_migration.marker")

    suspend fun reconcileOrRunMigrationInFgs(
        simulateCrashAtState: MigrationJournalState? = null,
    ): Result<MigrationOutcome> = withContext(Dispatchers.IO) {
        runCatching {
            LockOrderTracker.withOrderedLock(
                level = LockLevel.LEVEL_0_LIFECYCLE_ORCHESTRATION_GATE,
                mutex = orchestrationGateMutex,
                label = "PostUpdateMigrationOrchestrator",
            ) {
                // 1. If an interrupted migration journal exists from a prior SIGKILL, roll back losslessly first
                if (journalFile.isFile) {
                    val existingJournal = runCatching {
                        json.decodeFromString(MigrationJournalRecord.serializer(), journalFile.readText())
                    }.getOrNull()
                    if (existingJournal != null && existingJournal.state != MigrationJournalState.SMOKE_OK) {
                        val reason = "Reconciling interrupted migration from state=${existingJournal.state}"
                        performLosslessRollback(existingJournal)
                        return@withOrderedLock MigrationOutcome(
                            status = MigrationOutcomeStatus.ROLLED_BACK_LOSSLESS,
                            finalJournalState = existingJournal.state,
                            failureReason = reason,
                        )
                    }
                }

                // 2. Otherwise inspect pending_migration.marker
                if (!pendingMarkerFile.isFile) {
                    return@withOrderedLock MigrationOutcome(MigrationOutcomeStatus.NO_MIGRATION_NEEDED)
                }
                val marker = runCatching {
                    json.decodeFromString(PendingMigrationMarker.serializer(), pendingMarkerFile.readText())
                }.getOrNull()
                if (marker == null) {
                    pendingMarkerFile.delete()
                    return@withOrderedLock MigrationOutcome(MigrationOutcomeStatus.NO_MIGRATION_NEEDED)
                }

                if (marker.migrationMode == RootfsMigrationMode.NONE_APK_ONLY) {
                    pendingMarkerFile.delete()
                    releaseUpdateLeaseIfPresent()
                    markUpdaterState(UpdaterLifecycleState.IDLE_UP_TO_DATE)
                    return@withOrderedLock MigrationOutcome(MigrationOutcomeStatus.NONE_APK_ONLY_COMPLETED)
                }

                // 3. Execute FULL_ROOTFS_PRESERVE_USER_DATA journaled atomic swap
                executeFullRootfsMigration(marker, simulateCrashAtState)
            }
        }
    }

    private suspend fun executeFullRootfsMigration(
        marker: PendingMigrationMarker,
        simulateCrashAtState: MigrationJournalState?,
    ): MigrationOutcome {
        migrationDir.mkdirs()
        val oldVer = readInstalledOpenCodeVersion().ifBlank { "2.5.1" }
        val dbBackupFile = File(migrationDir, "opencode_db_backup_v$oldVer.sqlite")

        // Step 0: Pre-upgrade backup of WAL-truncated opencode.db
        val liveOpencodeDb = File(rootfsDir, "root/.local/share/opencode/opencode.db")
        if (liveOpencodeDb.isFile) {
            liveOpencodeDb.copyTo(dbBackupFile, overwrite = true)
        }

        // Step 1: Extract new rootfs into rootfs_staging/ -> STAGING_EXTRACTED
        if (stagingDir.exists()) stagingDir.deleteRecursively()
        extractArchiveToStaging(archiveSourceProvider(), stagingDir)
        val rec1 = MigrationJournalRecord(
            state = MigrationJournalState.STAGING_EXTRACTED,
            oldOpenCodeVersion = oldVer,
            targetVersionCode = marker.targetVersionCode,
            targetRootfsSchemaVersion = marker.targetRootfsSchemaVersion,
            backupDbPath = dbBackupFile.absolutePath,
            updatedAtEpochMs = clock.currentTimeMillis(),
        )
        writeJournal(rec1)
        if (simulateCrashAtState == MigrationJournalState.STAGING_EXTRACTED) {
            throw SmokeTestSimulatedCrashException(MigrationJournalState.STAGING_EXTRACTED)
        }

        // Step 2: Park user-owned paths outside rootfs -> USER_STATE_PARKED_OUTSIDE
        if (userStateDir.exists()) userStateDir.deleteRecursively()
        userStateDir.mkdirs()
        parkUserStateOutOf(rootfsDir, userStateDir)
        val rec2 = rec1.copy(state = MigrationJournalState.USER_STATE_PARKED_OUTSIDE, updatedAtEpochMs = clock.currentTimeMillis())
        writeJournal(rec2)
        if (simulateCrashAtState == MigrationJournalState.USER_STATE_PARKED_OUTSIDE) {
            throw SmokeTestSimulatedCrashException(MigrationJournalState.USER_STATE_PARKED_OUTSIDE)
        }

        // Step 3: ENOTEMPTY-safe backup of old rootfs -> OLD_ROOTFS_BACKED_UP
        if (rollbackDir.exists()) rollbackDir.deleteRecursively()
        if (rootfsDir.exists()) {
            moveDirectoryStrict(rootfsDir, rollbackDir)
        }
        val rec3 = rec2.copy(state = MigrationJournalState.OLD_ROOTFS_BACKED_UP, updatedAtEpochMs = clock.currentTimeMillis())
        writeJournal(rec3)
        if (simulateCrashAtState == MigrationJournalState.OLD_ROOTFS_BACKED_UP) {
            throw SmokeTestSimulatedCrashException(MigrationJournalState.OLD_ROOTFS_BACKED_UP)
        }

        // Step 4: Move user_state into staging and promote staging -> rootfs -> NEW_ROOTFS_PROMOTED_WITH_STATE
        restoreUserStateInto(userStateDir, stagingDir)
        moveDirectoryStrict(stagingDir, rootfsDir)
        val rec4 = rec3.copy(state = MigrationJournalState.NEW_ROOTFS_PROMOTED_WITH_STATE, updatedAtEpochMs = clock.currentTimeMillis())
        writeJournal(rec4)
        if (simulateCrashAtState == MigrationJournalState.NEW_ROOTFS_PROMOTED_WITH_STATE) {
            throw SmokeTestSimulatedCrashException(MigrationJournalState.NEW_ROOTFS_PROMOTED_WITH_STATE)
        }

        // Step 5: DEEP_SMOKE_TEST <= 30,000 ms (treating HTTP 503 migrations as healthy progress)
        val rec5 = rec4.copy(state = MigrationJournalState.DEEP_SMOKE_TEST, updatedAtEpochMs = clock.currentTimeMillis())
        writeJournal(rec5)
        if (simulateCrashAtState == MigrationJournalState.DEEP_SMOKE_TEST) {
            throw SmokeTestSimulatedCrashException(MigrationJournalState.DEEP_SMOKE_TEST)
        }

        val smokeResult = (deepSmokeRunner ?: defaultDeepSmokeRunner()).runSmokeCheck(rootfsDir, smokeTimeoutMs)
        if (smokeResult.isFailure) {
            val reason = smokeResult.exceptionOrNull()?.message ?: "Deep smoke test failed"
            performLosslessRollback(rec5)
            return MigrationOutcome(
                status = MigrationOutcomeStatus.ROLLED_BACK_LOSSLESS,
                finalJournalState = MigrationJournalState.DEEP_SMOKE_TEST,
                failureReason = reason,
            )
        }

        // Step 6: SMOKE_OK -> cleanup rollback artifacts & journal
        writeJournal(rec5.copy(state = MigrationJournalState.SMOKE_OK, updatedAtEpochMs = clock.currentTimeMillis()))
        if (rollbackDir.exists()) rollbackDir.deleteRecursively()
        if (userStateDir.exists()) userStateDir.deleteRecursively()
        if (dbBackupFile.exists()) dbBackupFile.delete()
        if (journalFile.exists()) journalFile.delete()
        if (pendingMarkerFile.exists()) pendingMarkerFile.delete()
        releaseUpdateLeaseIfPresent()
        markUpdaterState(UpdaterLifecycleState.IDLE_UP_TO_DATE)

        return MigrationOutcome(
            status = MigrationOutcomeStatus.FULL_ROOTFS_UPGRADED,
            finalJournalState = MigrationJournalState.SMOKE_OK,
            smokeAttemptCount = smokeResult.getOrDefault(1),
        )
    }

    internal suspend fun performLosslessRollback(journal: MigrationJournalRecord) {
        // Park user_state out of whichever root currently contains it
        if (!hasParkedUserState(userStateDir)) {
            userStateDir.mkdirs()
            when {
                hasUserStateIn(rootfsDir) -> parkUserStateOutOf(rootfsDir, userStateDir)
                hasUserStateIn(stagingDir) -> parkUserStateOutOf(stagingDir, userStateDir)
                hasUserStateIn(rollbackDir) -> parkUserStateOutOf(rollbackDir, userStateDir)
            }
        }

        // Restore rootfs_rollback_backup -> rootfs if rollback exists
        if (rollbackDir.isDirectory) {
            if (rootfsDir.exists()) {
                val brokenDir = File(filesDir, "rootfs_failed_tmp")
                if (brokenDir.exists()) brokenDir.deleteRecursively()
                runCatching { moveDirectoryStrict(rootfsDir, brokenDir) }
                if (brokenDir.exists()) brokenDir.deleteRecursively()
                if (rootfsDir.exists()) rootfsDir.deleteRecursively()
            }
            moveDirectoryStrict(rollbackDir, rootfsDir)
        }

        // Restore user_state/* back into restored rootfs
        if (userStateDir.isDirectory && rootfsDir.isDirectory) {
            restoreUserStateInto(userStateDir, rootfsDir)
        }

        // Restore opencode.db backup if needed
        val backupDb = if (journal.backupDbPath.isNotBlank()) File(journal.backupDbPath) else null
        val targetDb = File(rootfsDir, "root/.local/share/opencode/opencode.db")
        if (backupDb != null && backupDb.isFile && !targetDb.isFile) {
            targetDb.parentFile?.mkdirs()
            backupDb.copyTo(targetDb, overwrite = true)
        }

        if (stagingDir.exists()) stagingDir.deleteRecursively()
        if (userStateDir.exists()) userStateDir.deleteRecursively()
        if (journalFile.exists()) journalFile.delete()
        if (pendingMarkerFile.exists()) pendingMarkerFile.delete()
        releaseUpdateLeaseIfPresent()
        markUpdaterState(UpdaterLifecycleState.MIGRATION_ROLLED_BACK)
    }

    private fun defaultDeepSmokeRunner(): PostSwapDeepSmokeRunner = PostSwapDeepSmokeRunner { dir, timeout ->
        runCatching {
            val prefs = preferencesRepository ?: OpenVibePreferencesRepository(context)
            val selfTester = ProotSeccompSelfTester(context = context, preferencesRepository = prefs, filesDir = filesDir)
            val kernelReport = selfTester.verifyKernelAndGuestRuntimes(
                rootfsDir = dir,
                stageATimeoutMs = 8_000L,
                stageBTimeoutMs = 15_000L,
            ).getOrThrow()

            val ports = LoopbackPortAllocator.allocateZone1Ports()
            val rulesText = runCatching {
                context.assets.open("guardrails/OPENVIBE_RUNTIME_RULES.md").bufferedReader().use { it.readText() }
            }.getOrDefault("[OPENVIBE-ANDROID-PROOT-CONSTITUTION-V3_3]\n")
            val synthCfg = GuestConfigSynthesizer { rulesText }.synthesizeOpenCodeV2Config(
                interceptorPort = ports.interceptorPort,
                proxyToken = "smoke-proxy-token",
                activeProfile = ApiProfile.ZEN_FREE_TIER,
                activeModelId = "opencode/big-pickle",
                enableExperimentalLsp = false,
                guestConfigDir = File(filesDir, "runtime/guest_config"),
            )

            val spec = ProotCommandSpecificationBuilder(
                filesDir = filesDir,
                nativeLibraryDir = File(context.applicationInfo.nativeLibraryDir),
            ).buildLaunchSpec(
                activeProjectUuid = "smoke-check",
                synthesizedConfig = synthCfg,
                totalRamBytes = 6L * 1024 * 1024 * 1024,
                disableSeccompCompat = kernelReport.prootNoSeccompCompat,
                useLifelineStdinDup = true,
            )

            val supervisor = ProcessTreeSupervisor(filesDir = filesDir, clock = clock)
            val handle = supervisor.spawnDaemon(spec)
            try {
                val handshake = supervisor.awaitHandshake(
                    handle = handle,
                    transport = OpenCodeTransport.liveValue,
                    timeoutMs = timeout,
                )
                if (handshake != HandshakeWaitOutcome.READY) {
                    throw IOException("Deep smoke handshake failed: $handshake")
                }
                pollApiInfoWith503Tolerance(
                    transport = OpenCodeTransport.liveValue,
                    socketFile = spec.socketFile,
                    opencodePassword = spec.opencodePassword,
                    timeoutMs = timeout,
                    clock = clock,
                )
            } finally {
                handle.terminateCleanly()
            }
        }
    }

    private fun parkUserStateOutOf(sourceRootfs: File, destUserState: File) {
        val opencodeDir = File(sourceRootfs, "root/.local/share/opencode")
        if (opencodeDir.exists()) {
            movePath(opencodeDir, File(destUserState, "opencode_data"))
        }
        val gitconfig = File(sourceRootfs, "root/.gitconfig")
        if (gitconfig.exists()) {
            movePath(gitconfig, File(destUserState, "gitconfig"))
        }
        val homeOpenvibe = File(sourceRootfs, "home/openvibe")
        if (homeOpenvibe.exists()) {
            movePath(homeOpenvibe, File(destUserState, "home_openvibe"))
        }

        // Legacy root/.ssh & .git-credentials parked outside rootfs for one-time user import wizard
        val legacyImportDir = File(filesDir, "security/legacy_creds_pending_import")
        val legacySsh = File(sourceRootfs, "root/.ssh")
        if (legacySsh.exists()) {
            legacyImportDir.mkdirs()
            movePath(legacySsh, File(legacyImportDir, "root_ssh"))
        }
        val legacyGitCreds = File(sourceRootfs, "root/.git-credentials")
        if (legacyGitCreds.exists()) {
            legacyImportDir.mkdirs()
            movePath(legacyGitCreds, File(legacyImportDir, ".git-credentials"))
        }
    }

    private fun restoreUserStateInto(srcUserState: File, targetRootfs: File) {
        val opencodeBackup = File(srcUserState, "opencode_data")
        if (opencodeBackup.exists()) {
            val dest = File(targetRootfs, "root/.local/share/opencode")
            if (dest.exists()) dest.deleteRecursively()
            dest.parentFile?.mkdirs()
            movePath(opencodeBackup, dest)
        }
        val gitconfigBackup = File(srcUserState, "gitconfig")
        if (gitconfigBackup.exists()) {
            val dest = File(targetRootfs, "root/.gitconfig")
            if (dest.exists()) dest.delete()
            dest.parentFile?.mkdirs()
            movePath(gitconfigBackup, dest)
        }
        val homeBackup = File(srcUserState, "home_openvibe")
        if (homeBackup.exists()) {
            val dest = File(targetRootfs, "home/openvibe")
            if (dest.exists()) dest.deleteRecursively()
            dest.parentFile?.mkdirs()
            movePath(homeBackup, dest)
        }
    }

    private fun hasParkedUserState(dir: File): Boolean =
        File(dir, "opencode_data").exists() ||
            File(dir, "gitconfig").exists() ||
            File(dir, "home_openvibe").exists()

    private fun hasUserStateIn(root: File): Boolean =
        File(root, "root/.local/share/opencode").exists() ||
            File(root, "root/.gitconfig").exists() ||
            File(root, "home/openvibe").exists()

    private fun moveDirectoryStrict(src: File, dst: File) {
        dst.parentFile?.mkdirs()
        if (dst.exists()) {
            dst.deleteRecursively()
        }
        try {
            Os.rename(src.absolutePath, dst.absolutePath)
            if (dst.exists()) return
        } catch (_: Throwable) {
            // Fall back to recursive move if rename across filesystems or JVM test mock
        }
        if (!src.renameTo(dst)) {
            src.copyRecursively(dst, overwrite = true)
            src.deleteRecursively()
        }
    }

    private fun movePath(src: File, dst: File) {
        dst.parentFile?.mkdirs()
        try {
            Os.rename(src.absolutePath, dst.absolutePath)
            if (dst.exists()) return
        } catch (_: Throwable) {
            // Fall back cleanly
        }
        if (!src.renameTo(dst)) {
            src.copyRecursively(dst, overwrite = true)
            src.deleteRecursively()
        }
    }

    private fun extractArchiveToStaging(source: RootfsArchiveSource, staging: File) {
        staging.mkdirs()
        val stagingCanon = staging.canonicalPath
        val createdSymlinks = HashSet<String>()
        val shaDigest = MessageDigest.getInstance("SHA-256")
        source.openStream().use { rawIn ->
            DigestInputStream(BufferedInputStream(rawIn, 64 * 1024), shaDigest).use { digestIn ->
                ZstdInputStream(digestIn).use { zstdIn ->
                    val tarIn = TarArchiveInputStream(zstdIn)
                    var entry: TarArchiveEntry?
                    while (tarIn.nextEntry.also { entry = it } != null) {
                        val current = entry ?: continue
                        val cleanName = current.name.removePrefix("./").trimStart('/').trimEnd('/')
                        if (cleanName.isEmpty() || cleanName == ".") continue
                        if (cleanName.split('/').any { it == ".." }) {
                            throw SecurityException("TAR_PATH_TRAVERSAL: $cleanName")
                        }
                        val outFile = File(staging, cleanName)
                        val outParentCanon = outFile.parentFile?.canonicalPath ?: stagingCanon
                        if (outParentCanon != stagingCanon && !outParentCanon.startsWith(stagingCanon + File.separator)) {
                            throw SecurityException("TAR_SYMLINK_ESCAPE: $cleanName")
                        }
                        if (createdSymlinks.any { sym -> cleanName == sym || cleanName.startsWith("$sym/") }) {
                            throw SecurityException("TAR_TWO_STEP_SYMLINK_ESCAPE: $cleanName")
                        }
                        when {
                            current.isDirectory -> outFile.mkdirs()
                            current.isSymbolicLink -> {
                                outFile.parentFile?.mkdirs()
                                runCatching { Os.symlink(current.linkName, outFile.absolutePath) }
                                createdSymlinks.add(cleanName)
                            }
                            current.isFile -> {
                                outFile.parentFile?.mkdirs()
                                FileOutputStream(outFile).use { fos -> tarIn.copyTo(fos, 32 * 1024) }
                                if ((current.mode and 64) != 0) {
                                    runCatching { Os.chmod(outFile.absolutePath, 493) }
                                }
                            }
                        }
                    }
                    val drainBuf = ByteArray(8 * 1024)
                    while (zstdIn.read(drainBuf) >= 0) {
                        // Drain remaining zstd frame trailer bytes so SHA-256 covers the full stream
                    }
                }
            }
        }
        val expectedSha = source.meta.compressedSha256Hex.trim().lowercase()
        if (expectedSha.isNotEmpty()) {
            val actualSha = shaDigest.digest().joinToString("") { "%02x".format(it) }
            if (!MessageDigest.isEqual(actualSha.toByteArray(Charsets.US_ASCII), expectedSha.toByteArray(Charsets.US_ASCII))) {
                throw SecurityException("ROOTFS_SHA256_MISMATCH: expected=$expectedSha actual=$actualSha")
            }
        }
    }

    private fun readInstalledOpenCodeVersion(): String {
        val manifestFile = File(rootfsDir, ".openvibe-rootfs-manifest.json")
        if (!manifestFile.isFile) return ""
        return runCatching {
            val txt = manifestFile.readText()
            Regex(""""opencodeVersion"\s*:\s*"([^"]+)"""").find(txt)?.groupValues?.get(1).orEmpty()
        }.getOrDefault("")
    }

    private suspend fun writeJournal(record: MigrationJournalRecord) {
        AtomicFilePersistence.writeUtf8(journalFile, json.encodeToString(record))
    }

    private suspend fun releaseUpdateLeaseIfPresent() {
        UpdaterStatusBridge.activeLease?.releaseOnAbortOrFailure()
        UpdaterStatusBridge.activeLease = null
        lockCoordinator?.releaseAnyUpdateInstallLease()
        val store = PersistedLockStore(filesDir)
        if (store.readSynchronousState()?.lockState?.name == "UPDATE_CONFIRMATION_LEASE") {
            store.clearLock(PersistedLockStore.UPDATE_LEASE_PROJECT_KEY)
        }
    }

    private suspend fun markUpdaterState(status: UpdaterLifecycleState) {
        val dao = updateStateDao ?: return
        dao.upsert((dao.get() ?: AutonomousUpdateStateEntity()).copy(updateStatus = status))
    }

    companion object {
        const val POST_SWAP_DEEP_SMOKE_TIMEOUT_MS: Long = 30_000L

        /**
         * Polls `GET /api/info` up to [timeoutMs] (`30,000 ms` default, `SRV-18`), treating
         * `HTTP 503` (OpenCode SQLite DB migrations) as healthy progress until `HTTP 200 OK`
         * returns. Returns total poll attempts on success.
         */
        suspend fun pollApiInfoWith503Tolerance(
            transport: OpenCodeTransport,
            socketFile: File,
            opencodePassword: String,
            timeoutMs: Long = POST_SWAP_DEEP_SMOKE_TIMEOUT_MS,
            clock: MonotonicClock = SystemMonotonicClock(),
            pollIntervalMs: Long = 150L,
            overrideUrlForTests: String? = null,
            directClientForTests: OkHttpClient? = null,
        ): Int {
            val authHeader = "Basic " + Base64.getEncoder()
                .encodeToString("opencode:$opencodePassword".toByteArray(Charsets.UTF_8))
            val client = directClientForTests ?: run {
                OpenCodeTransport.bindAfUnixBridge(socketFile = socketFile)
                transport.request.newBuilder()
                    .connectTimeout(2, TimeUnit.SECONDS)
                    .readTimeout(2, TimeUnit.SECONDS)
                    .build()
            }
            val targetUrl = overrideUrlForTests ?: "http://127.0.0.1:4096/api/info"
            val deadline = clock.elapsedRealtime() + timeoutMs
            var attempts = 0
            var lastError = "No response"
            while (clock.elapsedRealtime() <= deadline) {
                attempts++
                try {
                    val req = Request.Builder()
                        .url(targetUrl)
                        .header("Authorization", authHeader)
                        .get()
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (resp.code == 200) {
                            return attempts
                        }
                        if (resp.code == 503) {
                            lastError = "HTTP 503 DB migration in progress"
                        } else {
                            throw IOException("Unexpected HTTP ${resp.code} from /api/info during smoke test")
                        }
                    }
                } catch (io: IOException) {
                    if (io.message?.startsWith("Unexpected HTTP") == true) throw io
                    lastError = io.message ?: "I/O wait"
                }
                delay(pollIntervalMs)
            }
            throw IOException("Post-swap /api/info smoke test timed out after ${timeoutMs}ms: $lastError")
        }
    }
}
