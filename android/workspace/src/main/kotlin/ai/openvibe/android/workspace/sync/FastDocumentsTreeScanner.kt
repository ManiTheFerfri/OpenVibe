// SPDX-License-Identifier: Apache-2.0
package ai.openvibe.android.workspace.sync

import ai.openvibe.android.core.database.SafDirectoryIdCacheEntity
import ai.openvibe.android.core.database.SyncJournalAndCacheDao
import ai.openvibe.android.core.time.MonotonicClock
import ai.openvibe.android.core.time.SystemMonotonicClock
import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import java.io.FileNotFoundException

data class SafDocumentNode(
    val documentId: String,
    val displayName: String,
    val mimeType: String,
    val lastModifiedEpochMs: Long,
    val sizeBytes: Long,
    val relativePath: String,
    val parentDocumentId: String,
) {
    val isDirectory: Boolean
        get() = mimeType == DocumentsContract.Document.MIME_TYPE_DIR
}

data class SafScanResult(
    val files: List<SafDocumentNode>,
    val directories: List<SafDocumentNode>,
    val prunedExcludedDirs: List<String>,
    val durationMs: Long,
    val directoryCacheEntries: List<SafDirectoryIdCacheEntity>,
)

class SafTreeDisconnectedException(
    val treeUri: Uri,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

fun interface SafChildrenQueryDelegate {
    fun listChildren(treeUri: Uri, parentDocumentId: String): List<SafDocumentNode>
}

class ContentResolverSafChildrenQueryDelegate(
    private val contentResolver: ContentResolver,
) : SafChildrenQueryDelegate {
    override fun listChildren(treeUri: Uri, parentDocumentId: String): List<SafDocumentNode> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocumentId)
        val out = ArrayList<SafDocumentNode>()
        try {
            contentResolver.query(childrenUri, PROJECTION, null, null, null)?.use { cursor ->
                val idxId = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val idxName = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val idxMime = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val idxMtime = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                val idxSize = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)
                while (cursor.moveToNext()) {
                    val docId = cursor.getString(idxId) ?: continue
                    val name = cursor.getString(idxName) ?: continue
                    val mime = cursor.getString(idxMime) ?: "application/octet-stream"
                    val mtime = if (cursor.isNull(idxMtime)) 0L else cursor.getLong(idxMtime)
                    val size = if (cursor.isNull(idxSize)) 0L else cursor.getLong(idxSize)
                    out.add(
                        SafDocumentNode(
                            documentId = docId,
                            displayName = name,
                            mimeType = mime,
                            lastModifiedEpochMs = mtime,
                            sizeBytes = size,
                            relativePath = name,
                            parentDocumentId = parentDocumentId,
                        ),
                    )
                }
            } ?: throw SafTreeDisconnectedException(treeUri, "DocumentsContract returned null cursor for $parentDocumentId")
        } catch (err: Exception) {
            if (err is SecurityException || err is FileNotFoundException || err is IllegalStateException || err is IllegalArgumentException) {
                throw SafTreeDisconnectedException(treeUri, "SAF folder unreachable: ${err.message}", err)
            }
            throw err
        }
        return out
    }

    companion object {
        val PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_SIZE,
        )
    }
}

/**
 * High-throughput `DocumentsContract` batched BFS tree scanner (`DocumentFile` strictly banned,
 * `0 ms` BFS heavy-directory pruning, reboot-safe `saf_directory_id_cache`, Section 2.5).
 */
class FastDocumentsTreeScanner(
    private val queryDelegate: SafChildrenQueryDelegate,
    private val cacheDao: SyncJournalAndCacheDao? = null,
    private val clock: MonotonicClock = SystemMonotonicClock(),
) {
    private data class DirQueueEntry(
        val documentId: String,
        val relPrefix: String,
    )

    suspend fun scanTree(
        projectUuid: String,
        treeUri: Uri,
        rootDocumentId: String,
        syncHeavyDependencies: Boolean,
        gitignoreBuildDistPatterns: Set<String> = emptySet(),
    ): SafScanResult {
        val startElapsed = clock.elapsedRealtime()
        val nowEpoch = clock.currentTimeMillis()
        val bootId = clock.bootId()

        val files = ArrayList<SafDocumentNode>(256)
        val dirs = ArrayList<SafDocumentNode>(64)
        val prunedDirs = ArrayList<String>()
        val cacheEntries = ArrayList<SafDirectoryIdCacheEntity>(64)
        cacheEntries.add(
            SafDirectoryIdCacheEntity(
                projectUuid = projectUuid,
                relativeDirPath = "",
                safDocumentId = rootDocumentId,
                verifiedAtEpochMs = nowEpoch,
                verifiedBootId = bootId,
            ),
        )

        val queue = ArrayDeque<DirQueueEntry>()
        queue.addLast(DirQueueEntry(rootDocumentId, ""))

        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val rawChildren = try {
                queryDelegate.listChildren(treeUri, current.documentId)
            } catch (err: SafTreeDisconnectedException) {
                throw err
            } catch (err: Exception) {
                if (err is SecurityException || err is FileNotFoundException || err is IllegalStateException || err is IllegalArgumentException) {
                    throw SafTreeDisconnectedException(treeUri, "SAF folder unreachable: ${err.message}", err)
                }
                throw err
            }
            for (child in rawChildren) {
                val segment = child.displayName
                if (segment.isBlank() || segment == ".") {
                    continue
                }
                if (!isSafeSingleSegmentName(segment)) {
                    throw SecurityException("Unsafe SAF displayName '$segment' under parent '${current.documentId}'")
                }
                val relPath = if (current.relPrefix.isEmpty()) segment else "${current.relPrefix}/$segment"
                if (HeavyDependencyPolicyController.isAlwaysInternalEphemeral(relPath, segment)) {
                    continue
                }
                val resolvedChild = child.copy(relativePath = relPath, parentDocumentId = current.documentId)
                if (resolvedChild.isDirectory) {
                    if (!syncHeavyDependencies && HeavyDependencyPolicyController.isExcludedDirectory(
                            relativePath = relPath,
                            dirName = child.displayName,
                            gitignoreBuildDistPatterns = gitignoreBuildDistPatterns,
                        )
                    ) {
                        // Zero-ms BFS prune: never enqueue heavy folder into DocumentsContract query queue
                        prunedDirs.add(relPath)
                        continue
                    }
                    dirs.add(resolvedChild)
                    cacheEntries.add(
                        SafDirectoryIdCacheEntity(
                            projectUuid = projectUuid,
                            relativeDirPath = relPath,
                            safDocumentId = child.documentId,
                            verifiedAtEpochMs = nowEpoch,
                            verifiedBootId = bootId,
                        ),
                    )
                    queue.addLast(DirQueueEntry(child.documentId, relPath))
                } else {
                    files.add(resolvedChild)
                }
            }
        }

        for (entry in cacheEntries) {
            cacheDao?.upsertDirCache(entry)
        }

        val durationMs = (clock.elapsedRealtime() - startElapsed).coerceAtLeast(0L)
        return SafScanResult(
            files = files,
            directories = dirs,
            prunedExcludedDirs = prunedDirs,
            durationMs = durationMs,
            directoryCacheEntries = cacheEntries,
        )
    }

    companion object {
        fun isSafeSingleSegmentName(name: String): Boolean {
            if (name.isBlank() || name == "." || name == "..") return false
            if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf('\u0000') >= 0) {
                return false
            }
            return true
        }

        fun isSafeRelativePath(relativePath: String): Boolean {
            if (relativePath.isBlank() || relativePath.startsWith('/') || relativePath.indexOf('\\') >= 0 || relativePath.indexOf('\u0000') >= 0) {
                return false
            }
            val segments = relativePath.split('/')
            return segments.isNotEmpty() && segments.all { isSafeSingleSegmentName(it) }
        }
    }
}
