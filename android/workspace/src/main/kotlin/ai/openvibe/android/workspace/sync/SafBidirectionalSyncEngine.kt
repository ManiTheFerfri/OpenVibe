// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.workspace.sync

import ai.openvibe.android.core.concurrency.LockLevel
import ai.openvibe.android.core.concurrency.LockOrderTracker
import ai.openvibe.android.core.thermal.ThermalMitigationRegistry
import ai.openvibe.android.core.database.JournalEntryKind
import ai.openvibe.android.core.database.JournalPolicyStatus
import ai.openvibe.android.core.database.SyncJournalAndCacheDao
import ai.openvibe.android.core.database.SyncMerkleJournalEntity
import ai.openvibe.android.core.database.WorkspaceConflictAndLockDao
import ai.openvibe.android.core.database.WorkspaceConflictEntity
import ai.openvibe.android.core.database.WorkspaceProjectEntity
import ai.openvibe.android.core.io.AtomicFilePersistence
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import ai.openvibe.android.workspace.lock.WorkspaceLockCoordinator
import ai.openvibe.android.workspace.lock.WorkspaceLockState
import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest

data class SyncFlushSummary(
    val pushedCount: Int = 0,
    val pulledCount: Int = 0,
    val deletedOnSafCount: Int = 0,
    val deletedInternalCount: Int = 0,
    val conflictCount: Int = 0,
    val caseCollisionCount: Int = 0,
    val failedVerifyCount: Int = 0,
    val deferredWhileLocked: Boolean = false,
    val pausedByThermalMitigation: Boolean = false,
)

class SymlinkEscapeException(message: String) : SecurityException(message)

interface SafDocumentIoDelegate {
    fun openInputStream(treeUri: Uri, documentId: String): InputStream
    fun writeDocumentWtAndVerify(
        treeUri: Uri,
        documentId: String,
        bytes: ByteArray,
    ): Boolean

    fun createDocument(
        treeUri: Uri,
        parentDocumentId: String,
        mimeType: String,
        displayName: String,
    ): SafDocumentNode

    fun ensureDirectory(
        treeUri: Uri,
        rootDocumentId: String,
        relativeDirPath: String,
    ): String

    fun deleteDocument(treeUri: Uri, documentId: String): Boolean
}

class ContentResolverSafDocumentIoDelegate(
    private val contentResolver: ContentResolver,
) : SafDocumentIoDelegate {
    override fun openInputStream(treeUri: Uri, documentId: String): InputStream {
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
        return contentResolver.openInputStream(docUri)
            ?: throw FileNotFoundException("Unable to open SAF input stream for $documentId")
    }

    override fun writeDocumentWtAndVerify(
        treeUri: Uri,
        documentId: String,
        bytes: ByteArray,
    ): Boolean {
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
        var wrote = false
        val wtPfd = runCatching { contentResolver.openFileDescriptor(docUri, "wt") }.getOrNull()
        if (wtPfd != null) {
            wtPfd.use { fd ->
                FileOutputStream(fd.fileDescriptor).use { fos ->
                    fos.write(bytes)
                    fos.flush()
                    runCatching { fos.fd.sync() }
                    wrote = true
                }
            }
        } else {
            val wtStream = runCatching { contentResolver.openOutputStream(docUri, "wt") }.getOrNull()
            if (wtStream != null) {
                wtStream.use { out ->
                    out.write(bytes)
                    out.flush()
                    if (out is FileOutputStream) {
                        runCatching { out.fd.sync() }
                    }
                    wrote = true
                }
            } else {
                val pfd = contentResolver.openFileDescriptor(docUri, "rw")
                    ?: throw IOException("Unable to open FileDescriptor rw for $docUri")
                pfd.use { fd ->
                    FileOutputStream(fd.fileDescriptor).use { fos ->
                        val ch = fos.channel
                        ch.position(0L)
                        fos.write(bytes)
                        ch.truncate(bytes.size.toLong())
                        fos.flush()
                        fd.fileDescriptor.sync()
                        wrote = true
                    }
                }
            }
        }
        if (!wrote) return false

        // Mandatory verify-after-write read-back check (length + SHA-256, Section 2.6.4)
        val expectedHash = MessageDigest.getInstance("SHA-256").digest(bytes)
        var actualLen = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        openInputStream(treeUri, documentId).use { verifyIn ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = verifyIn.read(buf)
                if (n < 0) break
                actualLen += n
                digest.update(buf, 0, n)
            }
        }
        return actualLen == bytes.size.toLong() && digest.digest().contentEquals(expectedHash)
    }

    override fun createDocument(
        treeUri: Uri,
        parentDocumentId: String,
        mimeType: String,
        displayName: String,
    ): SafDocumentNode {
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocumentId)
        val createdUri = DocumentsContract.createDocument(contentResolver, parentUri, mimeType, displayName)
            ?: throw IOException("Failed creating SAF document '$displayName' in $parentDocumentId")
        val docId = DocumentsContract.getDocumentId(createdUri)
        return SafDocumentNode(
            documentId = docId,
            displayName = displayName,
            mimeType = mimeType,
            lastModifiedEpochMs = System.currentTimeMillis(),
            sizeBytes = 0L,
            relativePath = displayName,
            parentDocumentId = parentDocumentId,
        )
    }

    override fun ensureDirectory(
        treeUri: Uri,
        rootDocumentId: String,
        relativeDirPath: String,
    ): String {
        val segments = relativeDirPath.trim('/').split('/').filter { it.isNotEmpty() }
        var curDocId = rootDocumentId
        for (segment in segments) {
            val childUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, curDocId)
            var foundId: String? = null
            contentResolver.query(
                childUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.getString(1) == segment) {
                        foundId = cursor.getString(0)
                        break
                    }
                }
            }
            curDocId = foundId ?: createDocument(treeUri, curDocId, DocumentsContract.Document.MIME_TYPE_DIR, segment).documentId
        }
        return curDocId
    }

    override fun deleteDocument(treeUri: Uri, documentId: String): Boolean {
        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
        return DocumentsContract.deleteDocument(contentResolver, docUri)
    }
}

/**
 * Serialized verify-after-write bidirectional SAF <-> Internal sync engine implementing the
 * 9-row Merkle matrix, `Os.lstat`/`Os.readlink` symlink escape rejection (`TC-33`),
 * verify-after-write 3x `[1s, 2s, 4s]` retry, internal-only conflict staging, and
 * lock-awareness (Section 2.6, 2.8, 2.9).
 */
class SafBidirectionalSyncEngine(
    private val filesDir: File,
    private val scanner: FastDocumentsTreeScanner,
    private val ioDelegate: SafDocumentIoDelegate,
    private val journalDao: SyncJournalAndCacheDao,
    private val conflictDao: WorkspaceConflictAndLockDao,
    private val lockCoordinator: WorkspaceLockCoordinator? = null,
    private val registry: SafProjectRegistry? = null,
    private val deferredQueue: DeferredSafDeltaQueue? = null,
    private val clock: MonotonicClock = SystemMonotonicClock(),
    private val writeRetryDelaysMs: List<Long> = listOf(1_000L, 2_000L, 4_000L),
    private val isBackgroundInboundSafPaused: () -> Boolean = {
        ThermalMitigationRegistry.directives.value.pauseBackgroundInboundSafSync
    },
) {
    private val syncMutex = Mutex()
    private val serialDispatcher = Dispatchers.IO.limitedParallelism(1)

    suspend fun reconcileProject(
        project: WorkspaceProjectEntity,
        gitignoreBuildDistPatterns: Set<String> = emptySet(),
        isBackgroundInbound: Boolean = false,
    ): Result<SyncFlushSummary> = withContext(serialDispatcher) {
        runCatching {
            LockOrderTracker.withOrderedLock(LockLevel.LEVEL_4_SERIAL_IO_LANE, syncMutex) {
                if (isBackgroundInbound && isBackgroundInboundSafPaused()) {
                    return@withOrderedLock SyncFlushSummary(pausedByThermalMitigation = true)
                }
                val curLock = lockCoordinator?.lockState?.value ?: WorkspaceLockState.UNLOCKED_USER_EDITABLE
                if (curLock == WorkspaceLockState.LOCKED_AGENT_EXCLUSIVE) {
                    registry?.setTelemetryState(SafSyncTelemetryState.DEFERRED_LOCKED)
                    return@withOrderedLock SyncFlushSummary(deferredWhileLocked = true)
                }

                registry?.setTelemetryState(SafSyncTelemetryState.SYNCING_OUTBOUND)
                val treeUri = Uri.parse(project.safTreeUri)
                val wsRoot = File(project.internalWorkspacePath).apply { mkdirs() }
                val canonRoot = wsRoot.canonicalPath

                val scan = try {
                    scanner.scanTree(
                        projectUuid = project.projectUuid,
                        treeUri = treeUri,
                        rootDocumentId = project.rootDocumentId,
                        syncHeavyDependencies = project.syncHeavyDependencies != 0,
                        gitignoreBuildDistPatterns = gitignoreBuildDistPatterns,
                    )
                } catch (disconnected: SafTreeDisconnectedException) {
                    registry?.markSafDisconnectedInternalSafe(disconnected)
                    throw disconnected
                }

                val safFilesByRel = scan.files.associateBy { it.relativePath }
                val internalFilesByRel = scanInternalFilesValidated(
                    wsRoot = wsRoot,
                    canonRoot = canonRoot,
                    syncHeavy = project.syncHeavyDependencies != 0,
                    gitignoreBuildDistPatterns = gitignoreBuildDistPatterns,
                )

                val allRelPaths = LinkedHashSet<String>().apply {
                    val journalRows = journalDao.listJournalForProject(project.projectUuid)
                    journalRows.forEach { row ->
                        if (project.syncHeavyDependencies != 0 ||
                            !HeavyDependencyPolicyController.isHeavyDirectoryOrChild(row.relativePath, gitignoreBuildDistPatterns)
                        ) {
                            add(row.relativePath)
                        }
                    }
                    addAll(safFilesByRel.keys)
                    addAll(internalFilesByRel.keys)
                }

                val collisions = ThreeWayMerkleReconciler.detectCaseCollisions(
                    internalFilesByRel.keys,
                    safBackingCaseSensitive = project.safBackingCaseSensitive != 0,
                )
                val journalByRel = journalDao.listJournalForProject(project.projectUuid).associateBy { it.relativePath }

                var pushed = 0
                var pulled = 0
                var delSaf = 0
                var delInternal = 0
                var conflicts = 0
                var caseCols = 0
                var failedVerify = 0

                val upserts = ArrayList<SyncMerkleJournalEntity>()

                for (rel in allRelPaths.sorted()) {
                    if (!FastDocumentsTreeScanner.isSafeRelativePath(rel)) {
                        throw SecurityException("Unsafe relative path rejected in reconcileProject: '$rel'")
                    }
                    val internalEntry = internalFilesByRel[rel]
                    val safNode = safFilesByRel[rel]
                    val base = journalByRel[rel]

                    val physicalFile = internalEntry?.physicalFileOrStubTarget
                    val detection = SafContentChangeTracker.detectChanges(
                        baseline = base,
                        internalFile = physicalFile,
                        safNode = safNode,
                        providerMtimeReliable = project.providerMtimeReliable != 0,
                        safInputStreamOpener = if (safNode != null) {
                            { ioDelegate.openInputStream(treeUri, safNode.documentId) }
                        } else {
                            null
                        },
                    )
                    val decision = ThreeWayMerkleReconciler.decideRow(
                        relativePath = rel,
                        baseline = base,
                        internalExists = internalEntry != null,
                        safExists = safNode != null,
                        detection = detection,
                        isCaseCollision = rel in collisions,
                        epochMs = clock.currentTimeMillis(),
                    )

                    when (decision.action) {
                        ReconcileAction.NO_OP -> {
                            if (base != null && internalEntry == null && safNode == null) {
                                journalDao.deleteJournalEntry(project.projectUuid, rel)
                            }
                        }

                        ReconcileAction.CASE_COLLISION_CONFLICT -> {
                            caseCols++
                            if (internalEntry != null) {
                                val sha = computeEntrySha256(internalEntry)
                                val sizeForMeta = if (internalEntry.kind == JournalEntryKind.SYMLINK_STUB) {
                                    (internalEntry.symlinkTargetPath ?: "").toByteArray(Charsets.UTF_8).size.toLong() + 1L
                                } else {
                                    physicalFile!!.length()
                                }
                                upserts.add(
                                    SyncMerkleJournalEntity(
                                        projectUuid = project.projectUuid,
                                        relativePath = rel,
                                        caseFoldedPath = decision.caseFoldedPath,
                                        entryKind = internalEntry.kind,
                                        safDocumentId = safNode?.documentId,
                                        parentSafDocumentId = safNode?.parentDocumentId,
                                        baselineSha256 = base?.baselineSha256 ?: sha,
                                        internalMtimeEpochMs = physicalFile!!.lastModified(),
                                        internalSizeBytes = sizeForMeta,
                                        internalPosixMode = internalEntry.posixMode,
                                        safMtimeEpochMs = safNode?.lastModifiedEpochMs,
                                        safSizeBytes = safNode?.sizeBytes,
                                        policyStatus = JournalPolicyStatus.CASE_COLLISION_CONFLICT,
                                    ),
                                )
                            }
                        }

                        ReconcileAction.CONVERGENT_METADATA_UPDATE -> {
                            val sha = decision.internalSha256 ?: base?.baselineSha256 ?: ByteArray(32)
                            upserts.add(
                                SyncMerkleJournalEntity(
                                    projectUuid = project.projectUuid,
                                    relativePath = rel,
                                    caseFoldedPath = decision.caseFoldedPath,
                                    entryKind = internalEntry?.kind ?: JournalEntryKind.FILE,
                                    safDocumentId = safNode?.documentId,
                                    parentSafDocumentId = safNode?.parentDocumentId,
                                    baselineSha256 = sha,
                                    internalMtimeEpochMs = physicalFile?.lastModified() ?: 0L,
                                    internalSizeBytes = physicalFile?.length() ?: 0L,
                                    internalPosixMode = internalEntry?.posixMode ?: ThreeWayMerkleReconciler.POSIX_MODE_FILE,
                                    safMtimeEpochMs = safNode?.lastModifiedEpochMs,
                                    safSizeBytes = safNode?.sizeBytes,
                                    policyStatus = JournalPolicyStatus.SYNCED,
                                ),
                            )
                        }

                        ReconcileAction.PUSH_INTERNAL_TO_SAF -> {
                            val srcFile = internalEntry!!.physicalFileOrStubTarget
                            val bytes = if (internalEntry.kind == JournalEntryKind.SYMLINK_STUB) {
                                "${internalEntry.symlinkTargetPath}\n".toByteArray(Charsets.UTF_8)
                            } else {
                                srcFile.readBytes()
                            }
                            val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
                            val targetDoc = safNode ?: run {
                                val parentRel = rel.substringBeforeLast('/', missingDelimiterValue = "")
                                val parentDocId = if (parentRel.isEmpty()) {
                                    project.rootDocumentId
                                } else {
                                    ioDelegate.ensureDirectory(treeUri, project.rootDocumentId, parentRel)
                                }
                                val safFileName = if (internalEntry.kind == JournalEntryKind.SYMLINK_STUB) {
                                    "${rel.substringAfterLast('/')}.openvibe-symlink"
                                } else {
                                    rel.substringAfterLast('/')
                                }
                                ioDelegate.createDocument(treeUri, parentDocId, "application/octet-stream", safFileName)
                            }

                            val verified = writeWithRetries(treeUri, targetDoc.documentId, bytes)
                            if (verified) {
                                pushed++
                                upserts.add(
                                    SyncMerkleJournalEntity(
                                        projectUuid = project.projectUuid,
                                        relativePath = rel,
                                        caseFoldedPath = decision.caseFoldedPath,
                                        entryKind = internalEntry.kind,
                                        safDocumentId = targetDoc.documentId,
                                        parentSafDocumentId = targetDoc.parentDocumentId,
                                        baselineSha256 = sha,
                                        internalMtimeEpochMs = srcFile.lastModified(),
                                        internalSizeBytes = bytes.size.toLong(),
                                        internalPosixMode = internalEntry.posixMode,
                                        safMtimeEpochMs = clock.currentTimeMillis(),
                                        safSizeBytes = bytes.size.toLong(),
                                        policyStatus = JournalPolicyStatus.SYNCED,
                                    ),
                                )
                            } else {
                                // Do NOT advance baseline_sha256 on verify failure (Section 2.6.4)
                                failedVerify++
                                upserts.add(
                                    SyncMerkleJournalEntity(
                                        projectUuid = project.projectUuid,
                                        relativePath = rel,
                                        caseFoldedPath = decision.caseFoldedPath,
                                        entryKind = internalEntry.kind,
                                        safDocumentId = targetDoc.documentId,
                                        parentSafDocumentId = targetDoc.parentDocumentId,
                                        baselineSha256 = base?.baselineSha256 ?: ByteArray(32),
                                        internalMtimeEpochMs = srcFile.lastModified(),
                                        internalSizeBytes = srcFile.length(),
                                        internalPosixMode = internalEntry.posixMode,
                                        safMtimeEpochMs = targetDoc.lastModifiedEpochMs,
                                        safSizeBytes = targetDoc.sizeBytes,
                                        policyStatus = JournalPolicyStatus.FAILED_VERIFY,
                                    ),
                                )
                            }
                        }

                        ReconcileAction.DELETE_ON_SAF -> {
                            val docId = safNode?.documentId ?: base?.safDocumentId
                            if (docId != null) {
                                ioDelegate.deleteDocument(treeUri, docId)
                            }
                            delSaf++
                            journalDao.deleteJournalEntry(project.projectUuid, rel)
                        }

                        ReconcileAction.PULL_SAF_TO_INTERNAL -> {
                            val dst = resolveSafeWorkspaceTarget(wsRoot, canonRoot, rel)
                            val bytes = ioDelegate.openInputStream(treeUri, safNode!!.documentId).use { readBounded(it) }
                            val sha = MessageDigest.getInstance("SHA-256").digest(bytes)
                            val mode = ThreeWayMerkleReconciler.resolveInboundPosixMode(dst, safNode.displayName, bytes)
                            AtomicFilePersistence.writeBytesBlocking(dst, bytes)
                            runCatching { Os.chmod(dst.absolutePath, mode) }
                            pulled++
                            upserts.add(
                                SyncMerkleJournalEntity(
                                    projectUuid = project.projectUuid,
                                    relativePath = rel,
                                    caseFoldedPath = decision.caseFoldedPath,
                                    entryKind = JournalEntryKind.FILE,
                                    safDocumentId = safNode.documentId,
                                    parentSafDocumentId = safNode.parentDocumentId,
                                    baselineSha256 = sha,
                                    internalMtimeEpochMs = dst.lastModified(),
                                    internalSizeBytes = dst.length(),
                                    internalPosixMode = mode,
                                    safMtimeEpochMs = safNode.lastModifiedEpochMs,
                                    safSizeBytes = safNode.sizeBytes,
                                    policyStatus = JournalPolicyStatus.SYNCED,
                                ),
                            )
                        }

                        ReconcileAction.DELETE_INTERNAL -> {
                            val target = resolveSafeWorkspaceTarget(wsRoot, canonRoot, rel)
                            target.delete()
                            delInternal++
                            journalDao.deleteJournalEntry(project.projectUuid, rel)
                        }

                        ReconcileAction.DIVERGENT_CONFLICT_INTERNAL_BACKUP -> {
                            val safBytes = ioDelegate.openInputStream(treeUri, safNode!!.documentId).use { readBounded(it) }
                            val safSha = MessageDigest.getInstance("SHA-256").digest(safBytes)
                            val agentSha = computeEntrySha256(internalEntry!!)

                            // Write external SAF bytes ONLY to internal .external-conflict-* file (never clobber agent's file or SAF!)
                            val backupRel = decision.conflictBackupRelativePath!!
                            val backupTarget = resolveSafeWorkspaceTarget(wsRoot, canonRoot, backupRel)
                            AtomicFilePersistence.writeBytesBlocking(backupTarget, safBytes)
                            conflictDao.insertConflict(
                                WorkspaceConflictEntity(
                                    projectUuid = project.projectUuid,
                                    relativePath = rel,
                                    conflictBackupRelativePath = backupRel,
                                    agentSha256 = agentSha,
                                    externalSafSha256 = safSha,
                                    detectedAtEpochMs = clock.currentTimeMillis(),
                                ),
                            )
                            conflicts++
                        }

                        ReconcileAction.PULL_SAF_TO_INTERNAL_RESTORED -> {
                            val safBytes = ioDelegate.openInputStream(treeUri, safNode!!.documentId).use { readBounded(it) }
                            val restoredRel = decision.conflictBackupRelativePath!!
                            val restoredTarget = resolveSafeWorkspaceTarget(wsRoot, canonRoot, restoredRel)
                            AtomicFilePersistence.writeBytesBlocking(restoredTarget, safBytes)
                            pulled++
                        }
                    }
                }

                if (upserts.isNotEmpty()) {
                    journalDao.upsertJournalEntries(upserts)
                }
                deferredQueue?.drainAll(project.projectUuid)

                val finalTelemetry = when {
                    conflicts > 0 -> SafSyncTelemetryState.CONFLICT_DETECTED
                    else -> SafSyncTelemetryState.IDLE_IN_SYNC
                }
                registry?.setTelemetryState(finalTelemetry)

                SyncFlushSummary(
                    pushedCount = pushed,
                    pulledCount = pulled,
                    deletedOnSafCount = delSaf,
                    deletedInternalCount = delInternal,
                    conflictCount = conflicts,
                    caseCollisionCount = caseCols,
                    failedVerifyCount = failedVerify,
                )
            }
        }
    }

    private suspend fun writeWithRetries(
        treeUri: Uri,
        documentId: String,
        bytes: ByteArray,
    ): Boolean {
        if (runCatching { ioDelegate.writeDocumentWtAndVerify(treeUri, documentId, bytes) }.getOrDefault(false)) {
            return true
        }
        for (delayMs in writeRetryDelaysMs) {
            delay(delayMs)
            if (runCatching { ioDelegate.writeDocumentWtAndVerify(treeUri, documentId, bytes) }.getOrDefault(false)) {
                return true
            }
        }
        return false
    }

    private data class InternalEntry(
        val relativePath: String,
        val kind: JournalEntryKind,
        val physicalFileOrStubTarget: File,
        val posixMode: Int,
        val symlinkTargetPath: String? = null,
    )

    private fun scanInternalFilesValidated(
        wsRoot: File,
        canonRoot: String,
        syncHeavy: Boolean,
        gitignoreBuildDistPatterns: Set<String>,
    ): Map<String, InternalEntry> {
        val out = LinkedHashMap<String, InternalEntry>()
        fun walk(dir: File, relPrefix: String) {
            val children = dir.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                val rel = if (relPrefix.isEmpty()) child.name else "$relPrefix/${child.name}"
                if (child.name == ".git" && child.isDirectory) continue
                if (HeavyDependencyPolicyController.isAlwaysInternalEphemeral(rel, child.name)) continue

                // TC-33 Symlink Escape Defense via Os.lstat + canonical resolution
                val lstat = runCatching { Os.lstat(child.absolutePath) }.getOrNull()
                if (lstat != null && OsConstants.S_ISLNK(lstat.st_mode)) {
                    val targetLink = runCatching { Os.readlink(child.absolutePath) }.getOrNull() ?: ""
                    val resolvedCanon = runCatching { child.canonicalPath }.getOrNull()
                    if (resolvedCanon == null ||
                        (!resolvedCanon.startsWith(canonRoot + File.separator) && resolvedCanon != canonRoot)
                    ) {
                        throw SymlinkEscapeException("SYMLINK_ESCAPE_REJECTED: '$rel' -> '$targetLink'")
                    }
                    if (!HeavyDependencyPolicyController.isHeavyDirectoryOrChild(rel, gitignoreBuildDistPatterns)) {
                        out[rel] = InternalEntry(
                            relativePath = rel,
                            kind = JournalEntryKind.SYMLINK_STUB,
                            physicalFileOrStubTarget = child,
                            posixMode = ThreeWayMerkleReconciler.POSIX_MODE_FILE,
                            symlinkTargetPath = targetLink,
                        )
                    }
                    continue
                }

                if (child.isDirectory) {
                    if (!syncHeavy && HeavyDependencyPolicyController.isExcludedDirectory(rel, child.name, gitignoreBuildDistPatterns)) {
                        continue
                    }
                    walk(child, rel)
                } else if (child.isFile) {
                    val mode = if (child.canExecute()) ThreeWayMerkleReconciler.POSIX_MODE_EXEC else ThreeWayMerkleReconciler.POSIX_MODE_FILE
                    out[rel] = InternalEntry(
                        relativePath = rel,
                        kind = JournalEntryKind.FILE,
                        physicalFileOrStubTarget = child,
                        posixMode = mode,
                    )
                }
            }
        }
        walk(wsRoot, "")
        return out
    }

    private fun resolveSafeWorkspaceTarget(
        wsRoot: File,
        canonRoot: String,
        relativePath: String,
    ): File {
        if (!FastDocumentsTreeScanner.isSafeRelativePath(relativePath)) {
            throw SecurityException("Unsafe relative workspace path: '$relativePath'")
        }
        var current = wsRoot
        for (segment in relativePath.split('/')) {
            current = File(current, segment)
            if (Files.isSymbolicLink(current.toPath())) {
                throw SymlinkEscapeException("SYMLINK_TARGET_REJECTED: '$relativePath'")
            }
            if (current.exists()) {
                val curCanon = runCatching { current.canonicalPath }.getOrNull()
                if (curCanon == null || !curCanon.startsWith(canonRoot + File.separator)) {
                    throw SymlinkEscapeException("WORKSPACE_ESCAPE_REJECTED: '$relativePath'")
                }
            }
        }
        val parentCanon = runCatching { (current.parentFile ?: wsRoot).canonicalPath }.getOrNull()
        if (parentCanon == null || (parentCanon != canonRoot && !parentCanon.startsWith(canonRoot + File.separator))) {
            throw SymlinkEscapeException("WORKSPACE_PARENT_ESCAPE_REJECTED: '$relativePath'")
        }
        return current
    }

    private fun computeEntrySha256(entry: InternalEntry): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        if (entry.kind == JournalEntryKind.SYMLINK_STUB) {
            return digest.digest("${entry.symlinkTargetPath}\n".toByteArray(Charsets.UTF_8))
        }
        entry.physicalFileOrStubTarget.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest()
    }

    private fun readBounded(input: InputStream, maxBytes: Long = MAX_INBOUND_SAF_FILE_BYTES): ByteArray {
        val buffer = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(chunk)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                throw IOException("Inbound SAF file exceeds bounded $maxBytes byte cap")
            }
            buffer.write(chunk, 0, n)
        }
        return buffer.toByteArray()
    }

    companion object {
        const val MAX_INBOUND_SAF_FILE_BYTES: Long = 64L * 1024L * 1024L
    }
}
