// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.workspace.sync

import ai.openvibe.android.core.database.WorkspaceProjectDao
import ai.openvibe.android.core.database.WorkspaceProjectEntity
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import ai.openvibe.android.workspace.lock.WorkspaceLockCoordinator
import ai.openvibe.android.workspace.lock.WorkspaceLockState
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Process
import android.os.UserManager
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

enum class SafSyncTelemetryState {
    IDLE_IN_SYNC,
    IMPORTING,
    SYNCING_OUTBOUND,
    SYNCING_INBOUND,
    DEFERRED_LOCKED,
    SAF_PERMISSION_LOST,
    SAF_DISCONNECTED_INTERNAL_SAFE,
    CONFLICT_DETECTED,
}

data class GrantReconciliationReport(
    val activePersistedGrants: Int,
    val approachingCapWarning: Boolean,
    val maxCapExceeded: Boolean,
    val lostProjectUuids: List<String>,
)

interface PersistedUriGrantAccess {
    fun listPersistedTreeUris(): List<Uri>
    fun takePersistableReadWrite(uri: Uri)
    fun releasePersistableReadWrite(uri: Uri)
    fun supportsDirectoryCreate(treeUri: Uri): Boolean
}

class AndroidPersistedUriGrantAccess(
    private val context: Context,
) : PersistedUriGrantAccess {
    private val resolver: ContentResolver = context.contentResolver

    override fun listPersistedTreeUris(): List<Uri> =
        resolver.persistedUriPermissions.mapNotNull { perm ->
            if (perm.isReadPermission && perm.isWritePermission) perm.uri else null
        }

    override fun takePersistableReadWrite(uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        resolver.takePersistableUriPermission(uri, flags)
    }

    override fun releasePersistableReadWrite(uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { resolver.releasePersistableUriPermission(uri, flags) }
    }

    override fun supportsDirectoryCreate(treeUri: Uri): Boolean {
        val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return false
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
        return runCatching {
            resolver.query(docUri, arrayOf(DocumentsContract.Document.COLUMN_FLAGS), null, null, null)?.use { c ->
                if (!c.moveToFirst()) return@use false
                val flags = c.getInt(0)
                (flags and DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE) != 0
            } ?: false
        }.getOrDefault(false)
    }
}

/**
 * Manages SAF folder selection validation, `512`-grant reconciliation (`450`-grant warning),
 * case-sensitivity detection, `SAF_DISCONNECTED_INTERNAL_SAFE` isolation, and internal Export-ZIP
 * rescue (Section 2.3 & 2.9, `TC-07`).
 */
class SafProjectRegistry(
    private val filesDir: File,
    private val grantAccess: PersistedUriGrantAccess,
    private val projectDao: WorkspaceProjectDao? = null,
    private val contentResolver: ContentResolver? = null,
    private val clock: MonotonicClock = SystemMonotonicClock(),
    private val userManagerProvider: () -> UserManager? = { null },
    private val lockCoordinator: WorkspaceLockCoordinator? = null,
) {
    private val _syncTelemetry = MutableStateFlow(SafSyncTelemetryState.IDLE_IN_SYNC)
    val syncTelemetry: StateFlow<SafSyncTelemetryState> = _syncTelemetry.asStateFlow()

    private val _approachingGrantCapWarning = MutableStateFlow(false)
    val approachingGrantCapWarning: StateFlow<Boolean> = _approachingGrantCapWarning.asStateFlow()

    fun setTelemetryState(state: SafSyncTelemetryState) {
        _syncTelemetry.value = state
    }

    fun isWorkProfile(): Boolean = runCatching {
        userManagerProvider()?.isManagedProfile == true
    }.getOrDefault(false)

    suspend fun importOrAttachProject(
        treeUri: Uri?,
        explicitDisplayName: String? = null,
        caseSensitiveProbe: suspend (Uri, String) -> Boolean = { _, _ -> false },
    ): Result<WorkspaceProjectEntity> = withContext(Dispatchers.IO) {
        runCatching {
            require(treeUri != null) { "SAF directory URI cannot be null" }
            val rootDocId = extractAndValidateTreeDocumentId(treeUri)
            require(grantAccess.supportsDirectoryCreate(treeUri)) {
                "Selected SAF folder does not support directory/file creation (FLAG_DIR_SUPPORTS_CREATE missing)"
            }
            grantAccess.takePersistableReadWrite(treeUri)

            val existing = projectDao?.getBySafTreeUri(treeUri.toString())
            if (existing != null) {
                return@runCatching existing
            }

            val projectUuid = "proj-${UUID.randomUUID()}"
            val workspaceDir = File(File(filesDir, "workspace"), projectUuid).apply { mkdirs() }
            val isCaseSensitive = runCatching { caseSensitiveProbe(treeUri, rootDocId) }.getOrDefault(false)
            val fallbackName = rootDocId.substringAfter(':').substringAfterLast('/').ifBlank { "Workspace" }

            val entity = WorkspaceProjectEntity(
                projectUuid = projectUuid,
                displayName = explicitDisplayName?.takeIf { it.isNotBlank() } ?: fallbackName,
                safTreeUri = treeUri.toString(),
                rootDocumentId = rootDocId,
                internalWorkspacePath = workspaceDir.absolutePath,
                safBackingCaseSensitive = if (isCaseSensitive) 1 else 0,
                lastOpenedEpochMs = clock.currentTimeMillis(),
            )
            projectDao?.upsert(entity)
            reconcilePersistedGrants()
            entity
        }
    }

    suspend fun removeProject(projectUuid: String) {
        if (lockCoordinator != null &&
            lockCoordinator.lockState.value != WorkspaceLockState.UNLOCKED_USER_EDITABLE &&
            lockCoordinator.activeLockedProjectUuid.value == projectUuid
        ) {
            throw IllegalStateException("Cannot remove project '$projectUuid' while workspace lock is ${lockCoordinator.lockState.value}")
        }
        val project = projectDao?.getByUuid(projectUuid)
        if (project != null) {
            grantAccess.releasePersistableReadWrite(Uri.parse(project.safTreeUri))
            projectDao.deleteByUuid(projectUuid)
        }
        File(File(filesDir, "workspace"), projectUuid).deleteRecursively()
        reconcilePersistedGrants()
    }

    suspend fun reconcilePersistedGrants(): GrantReconciliationReport {
        val persistedSet = grantAccess.listPersistedTreeUris().map { it.toString() }.toSet()
        val count = persistedSet.size
        val warn = count >= SAF_GRANT_WARN_THRESHOLD
        val exceeded = count >= SAF_MAX_PERSISTED_GRANTS
        _approachingGrantCapWarning.value = warn

        val lost = ArrayList<String>()
        for (project in projectDao?.listAll().orEmpty()) {
            if (project.safTreeUri !in persistedSet) {
                lost.add(project.projectUuid)
            }
        }
        if (lost.isNotEmpty() && _syncTelemetry.value == SafSyncTelemetryState.IDLE_IN_SYNC) {
            _syncTelemetry.value = SafSyncTelemetryState.SAF_PERMISSION_LOST
        }
        return GrantReconciliationReport(
            activePersistedGrants = count,
            approachingCapWarning = warn,
            maxCapExceeded = exceeded,
            lostProjectUuids = lost,
        )
    }

    fun markSafDisconnectedInternalSafe(cause: Throwable? = null) {
        _syncTelemetry.value = SafSyncTelemetryState.SAF_DISCONNECTED_INTERNAL_SAFE
    }

    suspend fun exportInternalWorkspaceAsZip(
        projectUuid: String,
        targetZipUri: Uri? = null,
        targetZipFile: File? = null,
        includeHeavyDirs: Boolean = false,
    ): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            val wsRoot = File(File(filesDir, "workspace"), projectUuid)
            require(wsRoot.isDirectory) { "Internal workspace directory missing for $projectUuid" }
            val canonRoot = wsRoot.canonicalPath

            val outStream = when {
                targetZipFile != null -> {
                    targetZipFile.parentFile?.mkdirs()
                    targetZipFile.outputStream()
                }
                targetZipUri != null -> {
                    requireNotNull(contentResolver?.openOutputStream(targetZipUri, "w")) {
                        "Unable to open target ZIP output URI: $targetZipUri"
                    }
                }
                else -> throw IllegalArgumentException("Either targetZipUri or targetZipFile must be provided")
            }

            var totalRawBytes = 0L
            val targetZipCanon = runCatching { targetZipFile?.canonicalPath }.getOrNull()
            val visitedDirs = HashSet<String>()
            runCatching { wsRoot.canonicalPath }.getOrNull()?.let { visitedDirs.add(it) }
            outStream.use { rawOut ->
                ZipOutputStream(BufferedOutputStream(rawOut)).use { zos ->
                    fun walkAndZip(dir: File, relPrefix: String) {
                        val children = dir.listFiles()?.sortedBy { it.name } ?: return
                        for (child in children) {
                            val rel = if (relPrefix.isEmpty()) child.name else "$relPrefix/${child.name}"
                            if (HeavyDependencyPolicyController.isAlwaysInternalEphemeral(rel, child.name)) {
                                continue
                            }
                            if (targetZipCanon != null && runCatching { child.canonicalPath }.getOrNull() == targetZipCanon) {
                                continue
                            }
                            val lstat = runCatching { Os.lstat(child.absolutePath) }.getOrNull()
                            val isSymlink = lstat != null && OsConstants.S_ISLNK(lstat.st_mode)
                            if (isSymlink) {
                                val targetCanon = runCatching { child.canonicalPath }.getOrNull()
                                if (targetCanon == null || !targetCanon.startsWith(canonRoot + File.separator)) {
                                    // Never follow symlinks escaping internal workspace during Export-ZIP
                                    continue
                                }
                                if (child.isDirectory) {
                                    // Never traverse symlinked directories in Export-ZIP (prevents symlink cycles)
                                    continue
                                }
                            }
                            if (child.isDirectory) {
                                val childCanon = runCatching { child.canonicalPath }.getOrNull() ?: continue
                                if (!visitedDirs.add(childCanon)) {
                                    continue
                                }
                                if (!includeHeavyDirs && HeavyDependencyPolicyController.isExcludedDirectory(
                                        relativePath = rel,
                                        dirName = child.name,
                                        gitignoreBuildDistPatterns = setOf("dist", "build"),
                                    )
                                ) {
                                    continue
                                }
                                zos.putNextEntry(ZipEntry("$rel/"))
                                zos.closeEntry()
                                walkAndZip(child, rel)
                            } else if (child.isFile) {
                                val entry = ZipEntry(rel)
                                zos.putNextEntry(entry)
                                child.inputStream().use { input ->
                                    totalRawBytes += input.copyTo(zos, bufferSize = 32_768)
                                }
                                zos.closeEntry()
                            }
                        }
                    }
                    walkAndZip(wsRoot, "")
                }
            }
            totalRawBytes
        }
    }

    companion object {
        const val SAF_MAX_PERSISTED_GRANTS = 512
        const val SAF_GRANT_WARN_THRESHOLD = 450

        private val FORBIDDEN_ROOT_DOC_IDS = setOf(
            "primary:",
            "primary:/",
            "primary:android/data",
            "primary:download",
            "home:",
        )

        fun extractAndValidateTreeDocumentId(treeUri: Uri): String {
            val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
                ?: treeUri.lastPathSegment?.substringAfter("tree/")
                ?: throw IllegalArgumentException("Malformed SAF tree URI: $treeUri")
            val trimmed = docId.trim()
            val lower = trimmed.lowercase().trimEnd('/')
            if (trimmed.isEmpty() ||
                trimmed.endsWith(":") ||
                "$lower/" in FORBIDDEN_ROOT_DOC_IDS ||
                lower in FORBIDDEN_ROOT_DOC_IDS ||
                Regex("^[a-z0-9-]+:$").matches(lower)
            ) {
                throw IllegalArgumentException("Selecting a volume root or system root folder ('$trimmed') is prohibited")
            }
            return trimmed
        }
    }
}
