// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.updater

import ai.openvibe.android.core.concurrency.LockLevel
import ai.openvibe.android.core.concurrency.LockOrderTracker
import ai.openvibe.android.core.database.AutonomousUpdateStateDao
import ai.openvibe.android.core.database.AutonomousUpdateStateEntity
import ai.openvibe.android.core.database.OpenVibeCoreDatabase
import ai.openvibe.android.core.database.RootfsMigrationMode
import ai.openvibe.android.core.database.UpdaterLifecycleState
import ai.openvibe.android.core.io.AtomicFilePersistence
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import ai.openvibe.android.workspace.lock.UpdateLeaseToken
import ai.openvibe.android.workspace.lock.WorkspaceLockCoordinator
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.driver.bundled.SQLITE_OPEN_READWRITE
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class PendingMigrationMarker(
    val targetVersionCode: Long,
    val targetVersionName: String,
    val targetRootfsSchemaVersion: Int,
    val migrationMode: RootfsMigrationMode,
    val createdAtEpochMs: Long,
)

class UpdateQuiesceLease internal constructor(
    private val leaseToken: UpdateLeaseToken?,
    private val lockCoordinator: WorkspaceLockCoordinator?,
    private val markerFile: File,
) {
    suspend fun releaseOnAbortOrFailure() {
        runCatching {
            if (markerFile.exists()) {
                markerFile.delete()
            }
        }
        if (leaseToken != null && lockCoordinator != null) {
            lockCoordinator.releaseUpdateInstallLease(leaseToken)
        }
    }

    fun markerExists(): Boolean = markerFile.isFile
}

/**
 * Acquires `LEVEL_0_LIFECYCLE_ORCHESTRATION_GATE` + [WorkspaceLockCoordinator.acquireUpdateInstallLease],
 * flushes dirty tabs & outbound SAF deltas, stops `PRoot`, truncates both `opencode.db` and
 * `openvibe_core.db` WAL files, and writes `<filesDir>/runtime/pending_migration.marker` (`Section 7.4`, `TC-25`).
 */
class PreUpdateEngineQuiescer(
    private val filesDir: File,
    private val lockCoordinator: WorkspaceLockCoordinator? = null,
    private val coreDatabase: OpenVibeCoreDatabase? = null,
    private val updateStateDao: AutonomousUpdateStateDao? = null,
    private val orchestrationGateMutex: Mutex = Mutex(),
    private val clock: MonotonicClock = SystemMonotonicClock(),
    private val onFlushDirtyTabs: suspend () -> Unit = {},
    private val onFlushOutboundSaf: suspend () -> Unit = {},
    private val onStopProotDaemon: suspend () -> Unit = {},
) {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    val pendingMarkerFile: File
        get() = File(filesDir, "runtime/pending_migration.marker")

    suspend fun quiesceForInstall(
        targetVersionCode: Long,
        targetVersionName: String,
        targetRootfsSchemaVersion: Int,
        migrationMode: RootfsMigrationMode,
    ): Result<UpdateQuiesceLease> = withContext(Dispatchers.IO) {
        runCatching {
            LockOrderTracker.withOrderedLock(
                level = LockLevel.LEVEL_0_LIFECYCLE_ORCHESTRATION_GATE,
                mutex = orchestrationGateMutex,
                label = "PreUpdateEngineQuiescer",
            ) {
                val curState = updateStateDao?.get() ?: AutonomousUpdateStateEntity()
                updateStateDao?.upsert(
                    curState.copy(
                        installArmedOnIdle = 1,
                        updateStatus = UpdaterLifecycleState.PREPARING_INSTALL_SESSION,
                    ),
                )

                val leaseToken = lockCoordinator?.acquireUpdateInstallLease()?.getOrThrow()
                try {
                    onFlushDirtyTabs()
                    onFlushOutboundSaf()
                    onStopProotDaemon()

                    checkpointSqliteDatabases()

                    val marker = PendingMigrationMarker(
                        targetVersionCode = targetVersionCode,
                        targetVersionName = targetVersionName,
                        targetRootfsSchemaVersion = targetRootfsSchemaVersion,
                        migrationMode = migrationMode,
                        createdAtEpochMs = clock.currentTimeMillis(),
                    )
                    AtomicFilePersistence.writeUtf8(pendingMarkerFile, json.encodeToString(marker))

                    updateStateDao?.upsert(
                        (updateStateDao?.get() ?: curState).copy(
                            installArmedOnIdle = 0,
                            updateStatus = UpdaterLifecycleState.QUIESCED_COMMITTING,
                        ),
                    )
                    UpdateQuiesceLease(
                        leaseToken = leaseToken,
                        lockCoordinator = lockCoordinator,
                        markerFile = pendingMarkerFile,
                    )
                } catch (err: Throwable) {
                    if (pendingMarkerFile.exists()) pendingMarkerFile.delete()
                    if (leaseToken != null) {
                        runCatching { lockCoordinator?.releaseUpdateInstallLease(leaseToken) }
                    }
                    throw err
                }
            }
        }
    }

    internal suspend fun checkpointSqliteDatabases() {
        coreDatabase?.walCheckpointTruncate()
        val opencodeDb = File(filesDir, "rootfs/root/.local/share/opencode/opencode.db")
        if (opencodeDb.isFile) {
            val driver = BundledSQLiteDriver()
            val conn = driver.open(opencodeDb.absolutePath, SQLITE_OPEN_READWRITE)
            try {
                conn.prepare("PRAGMA wal_checkpoint(TRUNCATE);").use { stmt ->
                    stmt.step()
                }
            } finally {
                conn.close()
            }
        }
    }
}
